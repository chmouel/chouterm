use super::*;
use russh::{
    ChannelId, Pty,
    keys::{Algorithm, PrivateKey},
    server::{self, Session, VerifiedPublicKey},
};
use std::sync::atomic::{AtomicUsize, Ordering};
use tokio::net::TcpListener;

struct Peer(Arc<AtomicUsize>, russh::keys::PublicKey);

impl server::Handler for Peer {
    type Error = russh::Error;

    async fn auth_password(
        &mut self,
        user: &str,
        password: &str,
    ) -> Result<server::Auth, Self::Error> {
        self.0.fetch_add(1, Ordering::SeqCst);
        Ok(if user == "test" && password == "fixture" {
            server::Auth::Accept
        } else {
            server::Auth::reject()
        })
    }

    async fn auth_publickey(
        &mut self,
        user: &str,
        verified: VerifiedPublicKey<'_>,
    ) -> Result<server::Auth, Self::Error> {
        self.0.fetch_add(1, Ordering::SeqCst);
        Ok(if user == "test" && verified.public_key == &self.1 {
            server::Auth::Accept
        } else {
            server::Auth::reject()
        })
    }

    async fn channel_open_session(
        &mut self,
        _: Channel<server::Msg>,
        reply: server::ChannelOpenHandle,
        _: &mut Session,
    ) -> Result<(), Self::Error> {
        reply.accept().await;
        Ok(())
    }

    async fn pty_request(
        &mut self,
        id: ChannelId,
        term: &str,
        cols: u32,
        rows: u32,
        w: u32,
        h: u32,
        _: &[(Pty, u32)],
        session: &mut Session,
    ) -> Result<(), Self::Error> {
        if term == "xterm-256color" && [cols, rows, w, h] == [80, 24, 800, 480] {
            session.channel_success(id)
        } else {
            session.channel_failure(id)
        }
    }

    async fn window_change_request(
        &mut self,
        id: ChannelId,
        cols: u32,
        rows: u32,
        w: u32,
        h: u32,
        session: &mut Session,
    ) -> Result<(), Self::Error> {
        session.data(id, format!("{cols}x{rows} {w}x{h}").into_bytes())
    }

    async fn shell_request(
        &mut self,
        id: ChannelId,
        session: &mut Session,
    ) -> Result<(), Self::Error> {
        session.channel_success(id)
    }

    async fn data(
        &mut self,
        id: ChannelId,
        bytes: &[u8],
        session: &mut Session,
    ) -> Result<(), Self::Error> {
        session.data(id, bytes.to_vec())
    }
}

fn key() -> PrivateKey {
    PrivateKey::random(&mut rand::rng(), Algorithm::Ed25519).unwrap()
}

async fn fixture(client: &PrivateKey) -> (Host, Arc<AtomicUsize>) {
    let allowed = client.public_key().clone();
    let socket = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let key = key();
    let host = Host {
        address: "127.0.0.1".into(),
        port: socket.local_addr().unwrap().port(),
        user: "test".into(),
        fingerprint: key.public_key().fingerprint(HashAlg::Sha256).to_string(),
    };
    let config = Arc::new(server::Config {
        keys: vec![key],
        auth_rejection_time: Duration::ZERO,
        auth_rejection_time_initial: Some(Duration::ZERO),
        ..Default::default()
    });
    let count = Arc::new(AtomicUsize::new(0));
    let attempts = count.clone();
    tokio::spawn(async move {
        while let Ok((stream, _)) = socket.accept().await {
            let config = config.clone();
            let peer = Peer(attempts.clone(), allowed.clone());
            tokio::spawn(async move {
                if let Ok(session) = server::run_stream(config, stream, peer).await {
                    let _ = session.await;
                }
            });
        }
    });
    (host, count)
}

#[tokio::test]
async fn requires_pin_before_authentication() {
    let (mut host, count) = fixture(&key()).await;
    let expected = std::mem::take(&mut host.fingerprint);
    let auth = || Auth::Password("fixture".into());
    assert_eq!(
        Connection::connect(&host, auth()).await.err(),
        Some(Failure::FirstUse(expected.clone()))
    );
    host.fingerprint = "different".into();
    assert_eq!(
        Connection::connect(&host, auth()).await.err(),
        Some(Failure::Changed(expected.clone()))
    );
    assert_eq!(count.load(Ordering::SeqCst), 0);
    host.fingerprint = expected;
    assert_eq!(
        Connection::connect(&host, Auth::Password("wrong".into()))
            .await
            .err(),
        Some(Failure::Authentication)
    );
    let connection = Connection::connect(&host, auth()).await.unwrap();
    let size = PtySize {
        cols: 80,
        rows: 24,
        width: 800,
        height: 480,
    };
    assert!(matches!(
        connection.shell(PtySize { rows: 1, ..size }).await,
        Err(Failure::Shell)
    ));
    let mut a = connection.shell(size).await.unwrap();
    let mut b = connection.shell(size).await.unwrap();
    a.data(&b"first"[..]).await.unwrap();
    b.data(&b"second"[..]).await.unwrap();
    assert_echo(&mut a, b"first").await;
    a.window_change(90, 30, 900, 600).await.unwrap();
    assert_echo(&mut a, b"90x30 900x600").await;
    a.close().await.unwrap();
    assert_echo(&mut b, b"second").await;
    b.data(&b"active"[..]).await.unwrap();
    assert_echo(&mut b, b"active").await;
}

async fn assert_echo(shell: &mut Channel<Msg>, expected: &[u8]) {
    let msg = timeout(Duration::from_secs(3), shell.wait()).await.unwrap();
    assert!(matches!(msg,Some(ChannelMsg::Data{data}) if data.as_ref()==expected));
}

#[tokio::test]
async fn private_key_authentication() {
    let client = key();
    let (host, count) = fixture(&client).await;
    let auth = |key: &PrivateKey, phrase: &str| Auth::Key {
        private_key: key.to_openssh(Default::default()).unwrap().to_string(),
        passphrase: phrase.to_owned(),
    };
    assert_eq!(
        Connection::connect(&host, auth(&key(), "")).await.err(),
        Some(Failure::Authentication)
    );
    let encrypted = client.encrypt(&mut rand::rng(), "sample").unwrap();
    assert_eq!(
        Connection::connect(&host, auth(&encrypted, "wrong"))
            .await
            .err(),
        Some(Failure::InvalidKey)
    );
    Connection::connect(&host, auth(&encrypted, "sample"))
        .await
        .unwrap();
    assert_eq!(count.load(Ordering::SeqCst), 2);
}

#[tokio::test]
async fn rsa_authentication() {
    let client = PrivateKey::random(&mut rand::rng(), Algorithm::Rsa { hash: None }).unwrap();
    let (host, _) = fixture(&client).await;
    let auth = Auth::Key {
        private_key: client.to_openssh(Default::default()).unwrap().to_string(),
        passphrase: String::new(),
    };
    Connection::connect(&host, auth).await.unwrap();
}
