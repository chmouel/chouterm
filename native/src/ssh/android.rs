use super::*;
use jni::{
    JNIEnv,
    objects::{JByteArray, JObject, JString},
    sys::{jboolean, jbyteArray, jint, jlong, jstring},
};
use russh::{ChannelReadHalf, ChannelWriteHalf};
use std::{
    collections::HashMap,
    ptr::null_mut,
    sync::{LazyLock, Mutex},
};
use tokio::{
    runtime::Runtime,
    sync::{Mutex as AsyncMutex, Notify},
};

struct Shell {
    connection: Arc<Connection>,
    reader: AsyncMutex<ChannelReadHalf>,
    writer: ChannelWriteHalf<Msg>,
    stop: Notify,
}

static IO: LazyLock<Runtime> = LazyLock::new(|| {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .expect("SSH runtime")
});
enum Slot {
    Opening(Arc<Notify>),
    Active(Arc<Shell>),
}
static SHELLS: LazyLock<Mutex<HashMap<i64, Slot>>> = LazyLock::new(Mutex::default);

fn lookup(id: i64) -> Option<Arc<Shell>> {
    match SHELLS.lock().ok()?.get(&id)? {
        Slot::Active(shell) => Some(shell.clone()),
        Slot::Opening(_) => None,
    }
}

fn reserve(id: i64) {
    if let Ok(mut slots) = SHELLS.lock() {
        slots.insert(id, Slot::Opening(Arc::new(Notify::new())));
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_reserve(
    _: JNIEnv,
    _: JObject,
    id: jlong,
) {
    reserve(id);
}

async fn open(id: i64, share: i64, host: Host, auth: Auth, size: PtySize) -> Result<(), Failure> {
    let stop = match SHELLS.lock().map_err(|_| Failure::Transport)?.get(&id) {
        Some(Slot::Opening(stop)) => stop.clone(),
        _ => return Err(Failure::Transport),
    };
    let result = tokio::select! {
        biased;
        _ = stop.notified() => return Err(Failure::Transport),
        result = start(share, host, auth, size) => result,
    };
    let mut slots = SHELLS.lock().map_err(|_| Failure::Transport)?;
    if slots.remove(&id).is_none() {
        drop(slots);
        if let Ok(shell) = result {
            shutdown(shell);
        }
        return Err(Failure::Transport);
    }
    slots.insert(id, Slot::Active(result?));
    Ok(())
}

async fn start(share: i64, host: Host, auth: Auth, size: PtySize) -> Result<Arc<Shell>, Failure> {
    // The model only supplies a sibling from the same immutable host profile.
    let connection = if share == 0 {
        Arc::new(Connection::connect(&host, auth).await?)
    } else {
        lookup(share).ok_or(Failure::Transport)?.connection.clone()
    };
    let (reader, writer) = connection.shell(size).await?.split();
    let shell = Shell {
        connection,
        reader: AsyncMutex::new(reader),
        writer,
        stop: Notify::new(),
    };
    Ok(Arc::new(shell))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_open(
    mut env: JNIEnv,
    _: JObject,
    id: jlong,
    share: jlong,
    address: JString,
    port: jint,
    user: JString,
    fingerprint: JString,
    password: JString,
    key: JString,
    cols: jint,
    rows: jint,
    width: jint,
    height: jint,
) -> jstring {
    let mut read = |s: &JString| env.get_string(s).map(String::from);
    let Ok(address) = read(&address) else {
        return null_mut();
    };
    let Ok(user) = read(&user) else {
        return null_mut();
    };
    let Ok(fingerprint) = read(&fingerprint) else {
        return null_mut();
    };
    let Ok(password) = read(&password) else {
        return null_mut();
    };
    let Ok(private_key) = read(&key) else {
        return null_mut();
    };
    let auth = if private_key.is_empty() {
        Auth::Password(password)
    } else {
        Auth::Key {
            private_key,
            passphrase: password,
        }
    };
    let host = Host {
        address,
        port: port as u16,
        user,
        fingerprint,
    };
    let size = PtySize {
        cols: cols as u32,
        rows: rows as u32,
        width: width as u32,
        height: height as u32,
    };
    let message = match IO.block_on(open(id, share, host, auth, size)) {
        Ok(()) => return null_mut(),
        Err(Failure::FirstUse(key)) => format!("first {key}"),
        Err(Failure::Changed(key)) => format!("Host key changed. Connection blocked.\n{key}"),
        Err(Failure::Authentication) => "Authentication failed".into(),
        Err(Failure::InvalidKey) => "Invalid key or passphrase".into(),
        Err(Failure::Shell) => "Server refused the terminal".into(),
        Err(Failure::Timeout) => "Connection timed out".into(),
        Err(Failure::Transport) => "Could not connect".into(),
    };
    env.new_string(message).map_or(null_mut(), |s| s.into_raw())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_read(
    env: JNIEnv,
    _: JObject,
    id: jlong,
) -> jbyteArray {
    let Some(shell) = lookup(id) else {
        return null_mut();
    };
    let result = IO.block_on(async {
        let mut reader = shell.reader.lock().await;
        loop {
            let msg = tokio::select! {
                _=shell.stop.notified()=> return None,
                msg=reader.wait()=>msg,
            };
            match msg {
                Some(ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, .. }) => {
                    return Some(data);
                }
                Some(ChannelMsg::Close | ChannelMsg::Eof) | None => return None,
                _ => {}
            }
        }
    });
    result
        .and_then(|data| env.byte_array_from_slice(&data).ok())
        .map_or(null_mut(), |s| s.into_raw())
}

fn send(future: impl Future<Output = Result<(), russh::Error>>) -> jboolean {
    matches!(IO.block_on(timeout_io(future)), Ok(Ok(()))) as jboolean
}

async fn timeout_io<F: Future>(future: F) -> Result<F::Output, tokio::time::error::Elapsed> {
    timeout(Duration::from_secs(10), future).await
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_send(
    env: JNIEnv,
    _: JObject,
    id: jlong,
    data: JByteArray,
) -> jboolean {
    let (Some(shell), Ok(bytes)) = (lookup(id), env.convert_byte_array(data)) else {
        return 0;
    };
    send(shell.writer.data_bytes(bytes))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_resize(
    _: JNIEnv,
    _: JObject,
    id: jlong,
    cols: jint,
    rows: jint,
    w: jint,
    h: jint,
) -> jboolean {
    let Some(shell) = lookup(id) else { return 0 };
    send(
        shell
            .writer
            .window_change(cols as u32, rows as u32, w as u32, h as u32),
    )
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_close(_: JNIEnv, _: JObject, id: jlong) {
    close(id);
}

fn close(id: i64) {
    let slot = SHELLS.lock().ok().and_then(|mut map| map.remove(&id));
    match slot {
        Some(Slot::Opening(cancel)) => cancel.notify_one(),
        Some(Slot::Active(shell)) => shutdown(shell),
        None => {}
    }
}

fn shutdown(shell: Arc<Shell>) {
    shell.stop.notify_one();
    IO.spawn(async move {
        let _ = timeout_io(shell.writer.close()).await;
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test]
    async fn closing_during_handshake_cancels_the_connection() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let host = Host {
            address: "127.0.0.1".into(),
            port: listener.local_addr().unwrap().port(),
            user: "test".into(),
            fingerprint: String::new(),
        };
        let size = PtySize {
            cols: 80,
            rows: 24,
            width: 800,
            height: 480,
        };
        reserve(123);
        let task = tokio::spawn(open(123, 0, host, Auth::Password(String::new()), size));
        let _peer = timeout(Duration::from_secs(2), listener.accept())
            .await
            .unwrap()
            .unwrap();
        close(123);
        assert_eq!(
            timeout(Duration::from_secs(2), task)
                .await
                .unwrap()
                .unwrap(),
            Err(Failure::Transport)
        );
        assert!(!SHELLS.lock().unwrap().contains_key(&123));
    }
}
