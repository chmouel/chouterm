mod android;
mod core;
#[cfg(test)]
mod tests;
mod upload;
use russh::{
    Channel, ChannelMsg,
    client::{self, Handle, Msg},
    keys::{HashAlg, PrivateKeyWithHashAlg, PublicKeyOrCertificate, decode_secret_key},
};
use std::sync::{Arc, OnceLock};
use std::time::Duration;
use tokio::time::timeout;

pub struct Host {
    pub address: String,
    pub port: u16,
    pub user: String,
    pub fingerprint: String,
}

pub enum Auth {
    Password(String),
    Key {
        private_key: String,
        passphrase: String,
    },
}

#[derive(Debug, PartialEq)]
pub enum Failure {
    FirstUse(String),
    Changed(String),
    Authentication,
    InvalidKey,
    Transport,
    Shell,
    Core,
    Rex,
    Timeout,
}

impl From<russh::Error> for Failure {
    fn from(_: russh::Error) -> Self {
        Self::Transport
    }
}

struct Verifier {
    expected: String,
    rejected: Arc<OnceLock<String>>,
}

impl client::Handler for Verifier {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        let fingerprint = key.public_key().fingerprint(HashAlg::Sha256).to_string();
        if self.expected == fingerprint {
            return Ok(true);
        }
        let _ = self.rejected.set(fingerprint);
        Ok(false)
    }
}

#[derive(Clone, Copy)]
pub struct PtySize {
    pub cols: u32,
    pub rows: u32,
    pub width: u32,
    pub height: u32,
}

pub struct Connection(Handle<Verifier>);

impl Connection {
    pub async fn connect(host: &Host, auth: Auth) -> Result<Self, Failure> {
        timeout(Duration::from_secs(30), Self::authenticate(host, auth))
            .await
            .map_err(|_| Failure::Timeout)?
    }

    async fn authenticate(host: &Host, auth: Auth) -> Result<Self, Failure> {
        let rejected = Arc::new(OnceLock::new());
        let client = Verifier {
            expected: host.fingerprint.clone(),
            rejected: rejected.clone(),
        };
        let config = client::Config {
            keepalive_interval: Some(Duration::from_secs(90)),
            ..Default::default()
        };
        let mut handle =
            client::connect(Arc::new(config), (host.address.as_str(), host.port), client)
                .await
                .map_err(|_| match rejected.get() {
                    Some(key) if host.fingerprint.is_empty() => Failure::FirstUse(key.clone()),
                    Some(key) => Failure::Changed(key.clone()),
                    None => Failure::Transport,
                })?;
        let result = match auth {
            Auth::Password(password) => handle.authenticate_password(&host.user, password).await?,
            Auth::Key {
                private_key,
                passphrase,
            } => {
                let key = decode_secret_key(
                    &private_key,
                    (!passphrase.is_empty()).then_some(passphrase.as_str()),
                )
                .map_err(|_| Failure::InvalidKey)?;
                let algorithm = handle.best_supported_rsa_hash().await?.flatten();
                let key = PrivateKeyWithHashAlg::new(Arc::new(key), algorithm);
                handle.authenticate_publickey(&host.user, key).await?
            }
        };
        if !result.success() {
            return Err(Failure::Authentication);
        }
        Ok(Self(handle))
    }

    pub async fn shell(&self, size: PtySize) -> Result<Channel<Msg>, Failure> {
        let deadline = tokio::time::Instant::now() + Duration::from_secs(15);
        let mut channel = tokio::time::timeout_at(deadline, self.0.channel_open_session())
            .await
            .map_err(|_| Failure::Timeout)??;
        let result = tokio::time::timeout_at(deadline, async {
            channel
                .request_pty(
                    true,
                    "xterm-256color",
                    size.cols,
                    size.rows,
                    size.width,
                    size.height,
                    &[],
                )
                .await?;
            accepted(&mut channel).await?;
            channel.request_shell(true).await?;
            accepted(&mut channel).await
        })
        .await
        .unwrap_or(Err(Failure::Timeout));
        if let Err(failure) = result {
            let _ = timeout(Duration::from_secs(2), channel.close()).await;
            return Err(failure);
        }
        Ok(channel)
    }
}

async fn accepted(channel: &mut Channel<Msg>) -> Result<(), Failure> {
    loop {
        match channel.wait().await {
            Some(ChannelMsg::Success) => return Ok(()),
            Some(ChannelMsg::WindowAdjusted { .. }) => continue,
            _ => return Err(Failure::Shell),
        }
    }
}
