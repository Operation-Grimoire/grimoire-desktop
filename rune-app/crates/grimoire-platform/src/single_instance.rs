//! Per-library election and bounded, acknowledged argv forwarding.
//! Keep the returned guard alive on a Tokio runtime until shutdown.
use anyhow::{Result, ensure};
use std::{
    fs::{self, File, TryLockError},
    io,
    path::Path,
    time::Duration,
};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    task::JoinHandle,
    time::{sleep, timeout},
};

const MAX_BYTES: usize = 64 * 1024;
const DEADLINE: Duration = Duration::from_secs(3);

pub struct Primary {
    listener: JoinHandle<()>,
    _lock: File,
}

impl Drop for Primary {
    fn drop(&mut self) {
        self.listener.abort();
    }
}

/// Pass the private sidecar data directory and the complete argv. On None the
/// existing instance accepted the message and this process should exit.
/// Dispatch should enqueue a UI event and return immediately.
pub async fn acquire_or_forward(
    data_dir: &Path,
    args: &[String],
    dispatch: impl Fn(Vec<String>) + Send + Sync + 'static,
) -> Result<Option<Primary>> {
    let dir = data_dir.join(".instance");
    let mut builder = fs::DirBuilder::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        builder.mode(0o700);
    }
    builder.recursive(true).create(&dir)?;
    let lock = File::options()
        .create(true)
        .truncate(false)
        .read(true)
        .write(true)
        .open(dir.join("primary.lock"))?;
    match lock.try_lock() {
        Ok(()) => {
            let listener = transport::listen(&dir)?;
            let listener = tokio::spawn(async move {
                let mut listener = listener;
                loop {
                    match transport::accept(&mut listener).await {
                        Ok(stream) => {
                            let _ = timeout(DEADLINE, receive(stream, &dispatch)).await;
                        }
                        Err(_) => sleep(Duration::from_millis(100)).await,
                    }
                }
            });
            Ok(Some(Primary {
                listener,
                _lock: lock,
            }))
        }
        Err(TryLockError::WouldBlock) => {
            let bytes = serde_json::to_vec(args)?;
            ensure!(bytes.len() <= MAX_BYTES, "argument list too large");
            timeout(DEADLINE, async {
                // Election precedes bind. Retry only the connection, never a sent message.
                let mut stream = loop {
                    match transport::connect(&dir).await {
                        Ok(stream) => break stream,
                        Err(_) => sleep(Duration::from_millis(30)).await,
                    }
                };
                stream.write_u32(bytes.len() as u32).await?;
                stream.write_all(&bytes).await?;
                ensure!(stream.read_u8().await? == 1, "forwarding failed");
                Ok::<_, anyhow::Error>(())
            })
            .await??;
            Ok(None)
        }
        Err(TryLockError::Error(e)) => Err(e.into()),
    }
}

async fn receive(
    mut stream: impl AsyncRead + AsyncWrite + Unpin,
    dispatch: &impl Fn(Vec<String>),
) -> Result<()> {
    let size = stream.read_u32().await? as usize;
    ensure!(size <= MAX_BYTES, "argument list too large");
    let mut bytes = vec![0; size];
    stream.read_exact(&mut bytes).await?;
    dispatch(serde_json::from_slice(&bytes)?);
    stream.write_u8(1).await?;
    Ok(())
}

#[cfg(unix)]
mod transport {
    use super::*;
    use tokio::net::{UnixListener, UnixStream};

    pub fn listen(dir: &Path) -> io::Result<UnixListener> {
        let path = dir.join("app.sock");
        // Only the exclusive lock holder can remove a stale socket after a crash.
        if let Err(e) = fs::remove_file(&path)
            && e.kind() != io::ErrorKind::NotFound
        {
            return Err(e);
        }
        UnixListener::bind(path)
    }

    pub async fn accept(listener: &mut UnixListener) -> io::Result<UnixStream> {
        Ok(listener.accept().await?.0)
    }

    pub async fn connect(dir: &Path) -> io::Result<UnixStream> {
        UnixStream::connect(dir.join("app.sock")).await
    }
}

#[cfg(windows)]
mod transport {
    use super::*;
    use tokio::net::windows::named_pipe::{
        ClientOptions, NamedPipeClient, NamedPipeServer, ServerOptions,
    };

    pub struct Listener {
        name: String,
        next: NamedPipeServer,
    }

    fn name(id: &str) -> String {
        format!(r"\\.\pipe\io.grimoire.desktop-{id}")
    }

    pub fn listen(dir: &Path) -> io::Result<Listener> {
        // Only publish this process's random local pipe name in the user profile.
        let file = tempfile::Builder::new()
            .prefix("")
            .rand_bytes(32)
            .tempfile_in(dir)?;
        let id = file.path().file_name().unwrap().to_string_lossy();
        let name = name(&id);
        let next = ServerOptions::new()
            .reject_remote_clients(true)
            .first_pipe_instance(true)
            .create(&name)?;
        fs::write(dir.join("pipe"), id.as_bytes())?;
        Ok(Listener { name, next })
    }

    pub async fn accept(listener: &mut Listener) -> io::Result<NamedPipeServer> {
        listener.next.connect().await?;
        let next = ServerOptions::new()
            .reject_remote_clients(true)
            .create(&listener.name)?;
        Ok(std::mem::replace(&mut listener.next, next))
    }

    pub async fn connect(dir: &Path) -> io::Result<NamedPipeClient> {
        ClientOptions::new().open(name(&fs::read_to_string(dir.join("pipe"))?))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn forwards_args_and_reacquires_after_shutdown() {
        let dir = tempfile::tempdir().unwrap();
        let (send, recv) = std::sync::mpsc::channel();
        let primary = acquire_or_forward(dir.path(), &[], move |args| send.send(args).unwrap())
            .await
            .unwrap()
            .unwrap();
        let args = [
            "Grimoire".to_owned(),
            "grimoire://add-repo?name=My+books&url=https://example.org/index.json".to_owned(),
        ];
        for _ in 0..2 {
            assert!(
                acquire_or_forward(dir.path(), &args, |_| unreachable!())
                    .await
                    .unwrap()
                    .is_none()
            );
            let received = recv.try_recv().unwrap();
            assert_eq!(received, args);
            assert_eq!(
                crate::deep_link::from_args(&received).unwrap().name,
                "My books"
            );
        }
        drop(primary);
        assert!(
            acquire_or_forward(dir.path(), &[], |_| {})
                .await
                .unwrap()
                .is_some()
        );
    }

    #[tokio::test]
    async fn bounds_frame_before_allocating() {
        let (mut tx, rx) = tokio::io::duplex(16);
        tx.write_u32(u32::MAX).await.unwrap();
        assert!(receive(rx, &|_| unreachable!()).await.is_err());
    }
}
