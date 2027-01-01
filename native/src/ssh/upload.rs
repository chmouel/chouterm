use super::{Connection, core::probe};
use russh_sftp::{
    client::{RawSftpSession, error::Error},
    protocol::{FileAttributes, OpenFlags, StatusCode},
};
use std::{fs::File, io::Read, time::Duration};
use tokio::time::timeout;

const DIRECTORY_PREFIX: &str = "/tmp/chouterm-";
const UNSAFE_DIR: &str = "Cannot verify the private ChouTerm upload directory for this SSH user.";
const FAILED: &str = "SFTP upload failed. No path was inserted.";

fn directory_path(uid: u32) -> String {
    format!("{DIRECTORY_PREFIX}{uid}")
}

fn safe_directory(attrs: &FileAttributes, uid: u32) -> bool {
    attrs.uid == Some(uid)
        && attrs.permissions.is_some_and(|mode| {
            mode & 0o170000 == 0o040000 && mode & 0o077 == 0 && mode & 0o300 == 0o300
        })
}

async fn directory(sftp: &RawSftpSession, uid: u32) -> Result<String, &'static str> {
    let path = directory_path(uid);
    let dir = match sftp.lstat(&path).await {
        Ok(dir) => dir,
        Err(Error::Status(status)) if status.status_code == StatusCode::NoSuchFile => {
            sftp.mkdir(
                &path,
                FileAttributes {
                    permissions: Some(0o700),
                    ..FileAttributes::empty()
                },
            )
            .await
            .map_err(|_| UNSAFE_DIR)?;
            sftp.lstat(&path).await.map_err(|_| UNSAFE_DIR)?
        }
        Err(_) => return Err(UNSAFE_DIR),
    };
    if safe_directory(&dir.attrs, uid) { Ok(path) } else { Err(UNSAFE_DIR) }
}

pub async fn upload(
    connection: &Connection,
    mut file: File,
    name: &str,
    stop: &tokio::sync::Notify,
) -> Result<String, &'static str> {
    if name.is_empty()
        || name.starts_with('.')
        || !name.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'.')
    {
        return Err(FAILED);
    }
    let prepare = async {
        let user = probe(connection, "id -u".into(), 64)
            .await
            .map_err(|_| UNSAFE_DIR)?;
        let uid = std::str::from_utf8(&user)
            .ok()
            .and_then(|s| s.trim().parse::<u32>().ok())
            .ok_or(UNSAFE_DIR)?;
        let channel = connection
            .0
            .channel_open_session()
            .await
            .map_err(|_| FAILED)?;
        channel
            .request_subsystem(true, "sftp")
            .await
            .map_err(|_| FAILED)?;
        let sftp = RawSftpSession::new(channel.into_stream());
        sftp.init()
            .await
            .map_err(|_| "This host did not start SFTP.")?;
        let directory = directory(&sftp, uid).await?;
        Ok::<_, &'static str>((sftp, uid, directory))
    };
    let (sftp, uid, directory) = tokio::select! {
        _ = stop.notified() => return Err(FAILED),
        result = timeout(Duration::from_secs(30),prepare) => result.map_err(|_| FAILED)??,
    };
    let path = format!("{directory}/{name}");
    let handle = timeout(
        Duration::from_secs(10),
        sftp.open(
            &path,
            OpenFlags::WRITE | OpenFlags::CREATE | OpenFlags::EXCLUDE,
            FileAttributes {
                permissions: Some(0o600),
                ..FileAttributes::empty()
            },
        ),
    )
    .await
    .map_err(|_| FAILED)?
    .map_err(|_| FAILED)?
    .handle;
    let transfer = async {
        let attrs = sftp.fstat(&handle).await.map_err(|_| FAILED)?.attrs;
        if attrs.uid != Some(uid) || !attrs.permissions.is_some_and(|m| m & 0o177777 == 0o100600) {
            return Err(FAILED);
        }
        let mut offset = 0;
        let mut buf = [0; 32768];
        loop {
            let count = file.read(&mut buf).map_err(|_| FAILED)?;
            if count == 0 {
                break;
            }
            sftp.write(&handle, offset, buf[..count].to_vec())
                .await
                .map_err(|_| FAILED)?;
            offset += count as u64;
        }
        Ok(())
    };
    let result = tokio::select! {
        _ = stop.notified() => Err(FAILED),
        result = timeout(Duration::from_secs(600),transfer) => result.unwrap_or(Err(FAILED)),
    };
    let cleanup = Duration::from_secs(5);
    let closed = timeout(cleanup, sftp.close(handle)).await;
    if result.is_err() || !matches!(closed, Ok(Ok(_))) {
        let _ = timeout(cleanup, sftp.remove(path)).await;
        return Err(FAILED);
    }
    Ok(path)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn upload_directory_requires_verified_type_owner_and_permissions() {
        let mut attrs = FileAttributes {
            uid: Some(42),
            permissions: Some(0o040700),
            ..FileAttributes::empty()
        };
        assert!(safe_directory(&attrs, 42));
        assert!(!safe_directory(&attrs, 43));
        for mode in [0o120700, 0o100700, 0o040755, 0o040750, 0o040777, 0o040775, 0o040500] {
            attrs.permissions = Some(mode);
            assert!(!safe_directory(&attrs, 42));
        }
        attrs.permissions = None;
        assert!(!safe_directory(&attrs, 42));
    }

    #[test]
    fn upload_directory_is_private_to_each_remote_user() {
        assert_eq!(directory_path(42), "/tmp/chouterm-42");
        assert_ne!(directory_path(42), directory_path(43));
    }
}
