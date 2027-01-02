use super::core::{Core, Input};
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
    backend: Backend,
    stop: Notify,
    stop_upload: Notify,
}
enum Backend {
    Pty(AsyncMutex<ChannelReadHalf>, ChannelWriteHalf<Msg>),
    Core(Core),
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

async fn open(
    id: i64,
    share: i64,
    host: Host,
    auth: Auth,
    size: PtySize,
    focus: Option<String>,
    rex_socket: String,
) -> Result<(), Failure> {
    let stop = match SHELLS.lock().map_err(|_| Failure::Transport)?.get(&id) {
        Some(Slot::Opening(stop)) => stop.clone(),
        _ => return Err(Failure::Transport),
    };
    let result = tokio::select! {
        biased;
        _ = stop.notified() => return Err(Failure::Transport),
        result = start(share, host, auth, size, focus, rex_socket) => result,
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

async fn start(
    share: i64,
    host: Host,
    auth: Auth,
    size: PtySize,
    focus: Option<String>,
    rex_socket: String,
) -> Result<Arc<Shell>, Failure> {
    // The model only supplies a sibling from the same immutable host profile.
    let connection = if share == 0 {
        Arc::new(Connection::connect(&host, auth).await?)
    } else {
        lookup(share).ok_or(Failure::Transport)?.connection.clone()
    };
    let backend = if let Some(saved) = focus.as_deref().and_then(|s| s.strip_prefix("rex:")) {
        Backend::Core(super::core::rex::open(connection.clone(), size, saved, &rex_socket).await?)
    } else if let Some(saved) = focus {
        Backend::Core(Core::open(&connection, size, &saved).await?)
    } else {
        let (reader, writer) = connection.shell(size).await?.split();
        Backend::Pty(AsyncMutex::new(reader), writer)
    };
    let shell = Shell {
        connection,
        backend,
        stop: Notify::new(),
        stop_upload: Notify::new(),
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
    focus: JString,
    rex_socket: JString,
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
    let Ok(rex_socket) = read(&rex_socket) else {
        return null_mut();
    };
    let resume = if focus.is_null() {
        None
    } else {
        Some(read(&focus).unwrap_or_default())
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
    let message = match IO.block_on(open(id, share, host, auth, size, resume, rex_socket)) {
        Ok(()) => return null_mut(),
        Err(Failure::FirstUse(key)) => format!("first {key}"),
        Err(Failure::Changed(key)) => format!("Host key changed. Connection blocked.\n{key}"),
        Err(Failure::Authentication) => "Authentication failed".into(),
        Err(Failure::InvalidKey) => "Invalid key or passphrase".into(),
        Err(Failure::Rex) => {
            "Cannot open Rex. Check rex __internal dial-stdio and the configured socket path on this host.".into()
        }
        Err(Failure::Core) => "Cannot open Herdr Core. Check hc on this host.".into(),
        Err(Failure::Shell) => "Server refused the terminal".into(),
        Err(Failure::Timeout) => "retry Connection timed out".into(),
        Err(Failure::Transport) => "retry Could not connect".into(),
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
        let reader = match &shell.backend {
            Backend::Pty(reader, _) => reader,
            Backend::Core(core) => {
                let mut output = core.output.lock().await;
                return tokio::select! {
                    _=shell.stop.notified()=>None,
                    bytes=output.recv()=>bytes,
                };
            }
        };
        let mut reader = reader.lock().await;
        loop {
            let msg = tokio::select! {
                _=shell.stop.notified()=> return None,
                msg=reader.wait()=>msg,
            };
            match msg {
                Some(ChannelMsg::Data { data } | ChannelMsg::ExtendedData { data, .. }) => {
                    return Some(data.to_vec());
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

fn send<E>(future: impl Future<Output = Result<(), E>>) -> jboolean {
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
    channel: jlong,
) -> jboolean {
    let (Some(shell), Ok(bytes)) = (lookup(id), env.convert_byte_array(data)) else {
        return 0;
    };
    match &shell.backend {
        Backend::Pty(_, writer) => send(writer.data_bytes(bytes)),
        Backend::Core(core) => send(core.commands.send(Input::Data(channel as u32, bytes))),
    }
}

// Keep paths as bytes. Git permits non-UTF-8 names, tabs and embedded newlines.
fn git_command(args: &[u8]) -> Vec<u8> {
    use herdr_protocol::hc::endpoint::posix_command;
    let mut command = format!("{} sh", posix_command(include_str!("git.sh"))).into_bytes();
    for arg in args.split(|&b| b == 0) {
        command.extend_from_slice(b" '");
        for &b in arg {
            if b == b'\'' {
                command.extend_from_slice(b"'\"'\"'");
            } else if b == b'\\' {
                command.extend_from_slice(br#"'"\\"'"#);
            } else {
                command.push(b);
            }
        }
        command.push(b'\'');
    }
    command
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_git(
    mut env: JNIEnv,
    _: JObject,
    id: jlong,
    args: JByteArray,
    active: JObject,
) -> jbyteArray {
    let (Some(shell), Ok(args)) = (lookup(id), env.convert_byte_array(args)) else {
        return null_mut();
    };
    let command = git_command(&args);
    let bytes = IO.block_on(async {
        let deadline = tokio::time::sleep(Duration::from_secs(10));
        tokio::pin!(deadline);
        let cancelled = async {
            loop {
                let running = env
                    .call_method(&active, "getAsBoolean", "()Z", &[])
                    .and_then(|v| v.z());
                if !matches!(running, Ok(true)) {
                    return;
                }
                tokio::time::sleep(Duration::from_millis(100)).await;
            }
        };
        tokio::pin!(cancelled);
        let Ok(mut channel) = (tokio::select! {
            biased;
            _ = &mut cancelled => return None,
            _ = &mut deadline => return Some(b"timeout\0".to_vec()),
            result = shell.connection.0.channel_open_session() => result,
        }) else {
            return None;
        };
        let result = tokio::select! {
            _ = cancelled => None,
            _ = deadline => Some(b"timeout\0".to_vec()),
            result = core::read_probe(&mut channel, command, 512 * 1024 + 1) => result.ok(),
        };
        let _ = timeout(Duration::from_millis(250), channel.close()).await;
        result
    });
    bytes
        .and_then(|data| env.byte_array_from_slice(&data).ok())
        .map_or(null_mut(), |s| s.into_raw())
}

fn projects_command(root: &str) -> String {
    use herdr_protocol::hc::endpoint::{posix_command, shell_quote};
    format!(
        "{} sh {}",
        posix_command(include_str!("projects.sh")),
        shell_quote(root)
    )
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_projects(
    mut env: JNIEnv,
    _: JObject,
    id: jlong,
    root: JString,
) -> jbyteArray {
    let Some(shell) = lookup(id) else {
        return null_mut();
    };
    let Ok(root) = env.get_string(&root).map(String::from) else {
        return null_mut();
    };
    let scan = core::probe(&shell.connection, projects_command(&root), 1024 * 1024);
    let Ok(Ok(bytes)) = IO.block_on(timeout_io(scan)) else {
        return null_mut();
    };
    env.byte_array_from_slice(&bytes)
        .map_or(null_mut(), |s| s.into_raw())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_upload(
    mut env: JNIEnv,
    _: JObject,
    id: jlong,
    fd: jint,
    name: JString,
) -> jstring {
    use std::os::fd::BorrowedFd;
    let result = (|| {
        let failure = "Could not start file transfer.";
        let shell = lookup(id).ok_or(failure)?;
        let name = env
            .get_string(&name)
            .map(String::from)
            .map_err(|_| failure)?;
        // Kotlin keeps its private staging descriptor open throughout this call.
        if fd < 0 {
            return Err(failure);
        }
        let file = unsafe { BorrowedFd::borrow_raw(fd) }
            .try_clone_to_owned()
            .map_err(|_| failure)?;
        IO.block_on(upload::upload(
            &shell.connection,
            file.into(),
            &name,
            &shell.stop_upload,
        ))
    })();
    match result {
        Ok(path) => env.new_string(format!("ok:{path}")).map_or(null_mut(), |s| s.into_raw()),
        Err(message) => env.new_string(format!("err:{message}")).map_or(null_mut(), |s| s.into_raw()),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_insert(
    env: JNIEnv,
    _: JObject,
    id: jlong,
    data: JByteArray,
    channel: jlong,
) -> jboolean {
    let (Some(shell), Ok(bytes)) = (lookup(id), env.convert_byte_array(data)) else {
        return 0;
    };
    match &shell.backend {
        Backend::Pty(_, writer) => send(writer.data_bytes(bytes)),
        Backend::Core(core) => send(async {
            let (done, written) = tokio::sync::oneshot::channel();
            core.commands
                .send(Input::Insert(channel as u32, bytes, done))
                .await
                .map_err(|_| ())?;
            written.await.map_err(|_| ())
        }),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_select(
    mut env: JNIEnv,
    _: JObject,
    id: jlong,
    command: JString,
) -> jboolean {
    let Some(shell) = lookup(id) else { return 0 };
    let Backend::Core(core) = &shell.backend else {
        return 0;
    };
    let Ok(value) = env.get_string(&command).map(String::from) else {
        return 0;
    };
    let Ok(selection) = serde_json::from_str(&value) else {
        return 0;
    };
    send(core.commands.send(Input::Select(selection)))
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
    match &shell.backend {
        Backend::Pty(_, writer) => {
            send(writer.window_change(cols as u32, rows as u32, w as u32, h as u32))
        }
        Backend::Core(core) => send(core.commands.send(Input::Resize(PtySize {
            cols: cols as u32,
            rows: rows as u32,
            width: w as u32,
            height: h as u32,
        }))),
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_close(_: JNIEnv, _: JObject, id: jlong) {
    close(id);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_chmouel_chouterm_SshNative_checkKey(
    mut env: JNIEnv,
    _: JObject,
    key: JString,
    passphrase: JString,
) -> jboolean {
    let Ok(private_key) = env.get_string(&key).map(String::from) else {
        return 0;
    };
    let Ok(passphrase) = env.get_string(&passphrase).map(String::from) else {
        return 0;
    };
    decode_secret_key(
        &private_key,
        (!passphrase.is_empty()).then_some(passphrase.as_str()),
    )
    .is_ok() as jboolean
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
    shell.stop_upload.notify_one();
    IO.spawn(async move {
        if let Backend::Pty(_, writer) = &shell.backend {
            let _ = timeout_io(writer.close()).await;
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn git_reads_literal_paths_from_the_pane_without_touching_the_index() {
        use std::{ffi::OsStr, fs, os::unix::ffi::OsStrExt, process::Command};
        let root = std::env::temp_dir().join(format!("git-{}'s repo", rand::random::<u64>()));
        let pane = root.join("subdir");
        fs::create_dir_all(&pane).unwrap();
        let git = |args: &[&str]| {
            assert!(
                Command::new("git")
                    .current_dir(&root)
                    .env("HOME", &root)
                    .args(args)
                    .status()
                    .unwrap()
                    .success()
            );
        };
        git(&["init", "-q"]);
        let name = ":(glob)* '$HOME' $(false)\t\n";
        fs::write(root.join(name), "original\n").unwrap();
        git(&["add", "--all"]);
        fs::write(root.join(name), "review\n").unwrap();
        let unusual = OsStr::from_bytes(b"new-\xff");
        fs::write(root.join(unusual), "untracked\n").unwrap();
        let index = || fs::read(root.join(".git/index")).unwrap();
        let before = index();
        let run = |op: &str, expected: &std::path::Path, path: &OsStr| {
            let args = [
                pane.as_os_str().as_bytes(),
                op.as_bytes(),
                expected.as_os_str().as_bytes(),
                path.as_bytes(),
            ]
            .join(&0);
            let output = Command::new("sh")
                .env("HOME", &root)
                .arg("-c")
                .arg(OsStr::from_bytes(&git_command(&args)))
                .output()
                .unwrap();
            assert!(output.status.success(), "{:?}", output.stderr);
            String::from_utf8_lossy(&output.stdout).into_owned()
        };
        let status = run("status", &root, name.as_ref());
        assert!(status.contains(&format!("1\t0\t{name}\0\0")));
        assert!(status.contains(&format!("1\t1\t{name}\0\0")));
        let staged = run("staged", &root, name.as_ref());
        assert!(staged.contains("+original\n"));
        assert!(!staged.contains("+review\n"));
        assert!(run("unstaged", &root, name.as_ref()).contains("-original\n+review\n"));
        assert!(run("untracked", &root, unusual).contains("+untracked\n"));
        assert!(run("counts", &root, unusual).contains("1\t0\t\0/dev/null\0"));
        assert_eq!(run("unstaged", &pane, name.as_ref()), "changed\0");
        assert_eq!(before, index());
        fs::remove_dir_all(&root).unwrap();
    }

    #[test]
    fn projects_include_nested_checkouts_without_remote_credentials() {
        use std::{fs, process::Command};
        let home = std::env::temp_dir().join(format!("projects-{}", rand::random::<u64>()));
        let root = home.join("Sam's $(false)");
        let git = |dir: &str, args: &[&str]| {
            let path = root.join(dir);
            fs::create_dir_all(&path).unwrap();
            assert!(
                Command::new("git")
                    .current_dir(path)
                    .env("HOME", &home)
                    .args(args)
                    .status()
                    .unwrap()
                    .success()
            );
        };
        git("one", &["init", "-q"]);
        git(
            "one",
            &[
                "remote",
                "add",
                "origin",
                "https://user:secret@github.com/org/app.git?token=hidden",
            ],
        );
        git("one/sub project", &["init", "-q"]);
        git(
            "one/sub project",
            &[
                "remote",
                "add",
                "upstream",
                "git@gitlab.com:group/team/sub.git",
            ],
        );
        git("two", &["init", "-q"]);
        let output = Command::new("sh")
            .env("HOME", &home)
            .args(["-c", &projects_command("~/Sam's $(false)")])
            .output()
            .unwrap();
        fs::remove_dir_all(&home).unwrap();
        assert!(output.status.success());
        let data = String::from_utf8(output.stdout).unwrap();
        assert!(data.starts_with(&format!("{}\0", root.display())));
        assert!(data.contains("./one\0org/app\0\0"));
        assert!(data.contains("./one/sub project\0group/team/sub\0\0"));
        assert!(data.contains("./two\0\0\0"));
        assert!(data.ends_with("\0\0"));
        assert!(!data.contains("secret") && !data.contains("hidden"));
    }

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
        let task = tokio::spawn(open(
            123,
            0,
            host,
            Auth::Password(String::new()),
            size,
            None,
            String::new(),
        ));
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
