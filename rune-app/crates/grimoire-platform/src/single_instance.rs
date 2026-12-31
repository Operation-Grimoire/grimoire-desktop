//! Per-library election and bounded, acknowledged argv forwarding.
//! Keep the returned guard alive on a Tokio runtime until shutdown.
use anyhow::{Result, ensure};
use std::{
    fs::{self, File, TryLockError},
    io,
    path::{Path, PathBuf},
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
    listener: Option<JoinHandle<()>>,
    /// Where other launches reach this one, removed when it ends.
    _home: Option<transport::Home>,
    _lock: File,
}

impl Drop for Primary {
    fn drop(&mut self) {
        if let Some(listener) = &self.listener {
            listener.abort();
        }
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
    acquire_in(data_dir, args, dispatch, &transport::roots()).await
}

/// [`acquire_or_forward`], with the folders where a primary may make its socket, in order.
async fn acquire_in(
    data_dir: &Path,
    args: &[String],
    dispatch: impl Fn(Vec<String>) + Send + Sync + 'static,
    roots: &[PathBuf],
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
            // Without a way in, this is still the one instance: other launches only cannot pass it their links.
            let (listener, home) = match transport::listen(&dir, roots) {
                Ok((listener, home)) => (Some(listener), Some(home)),
                Err(e) => {
                    eprintln!("Warning: other launches cannot reach this window ({e})");
                    (None, None)
                }
            };
            let listener = listener.map(|mut listener| {
                tokio::spawn(async move {
                    loop {
                        match transport::accept(&mut listener).await {
                            Ok(stream) => {
                                let _ = timeout(DEADLINE, receive(stream, &dispatch)).await;
                            }
                            Err(_) => sleep(Duration::from_millis(100)).await,
                        }
                    }
                })
            });
            Ok(Some(Primary {
                listener,
                _home: home,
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

    /// The longest socket path every Unix takes: `sun_path` holds 104 bytes on macOS, with its NUL.
    const MAX_PATH: usize = 103;
    /// Where the primary says which socket it listens on. Read by the others at each try.
    const ADDRESS: &str = "socket";
    /// Where versions before it listened, in the data folder itself.
    const LEGACY: &str = "app.sock";

    /// Folders for the socket, in order: a long data path does not fit in `sun_path`.
    pub fn roots() -> Vec<PathBuf> {
        let mut roots: Vec<PathBuf> = std::env::var_os("XDG_RUNTIME_DIR")
            .filter(|dir| !dir.is_empty())
            .map(PathBuf::from)
            .into_iter()
            .collect();
        roots.push(std::env::temp_dir());
        roots.push(PathBuf::from("/tmp"));
        roots
    }

    /// The private folder of the socket, and the address file that names it. Both go with the primary.
    pub struct Home {
        /// Removed with the socket in it when the primary ends.
        _folder: tempfile::TempDir,
        address: PathBuf,
        socket: PathBuf,
    }

    impl Drop for Home {
        fn drop(&mut self) {
            // Another primary may have written its own address since: leave that one.
            if fs::read(&self.address)
                .is_ok_and(|named| named == self.socket.as_os_str().as_encoded_bytes())
            {
                let _ = fs::remove_file(&self.address);
            }
            // The folder goes after this, with the socket in it.
            let _ = fs::remove_file(&self.socket);
        }
    }

    pub fn listen(dir: &Path, roots: &[PathBuf]) -> io::Result<(UnixListener, Home)> {
        // Only the exclusive lock holder removes what an earlier primary left after a crash.
        for stale in [ADDRESS, LEGACY] {
            if let Err(e) = fs::remove_file(dir.join(stale))
                && e.kind() != io::ErrorKind::NotFound
            {
                return Err(e);
            }
        }
        let mut last = io::Error::new(
            io::ErrorKind::InvalidInput,
            "no folder has room for a socket path",
        );
        for root in roots {
            // `<root>/grimoire-XXXXXX/s`
            if root.as_os_str().len() + "/grimoire-XXXXXX/s".len() > MAX_PATH {
                continue;
            }
            match bind(root) {
                Ok((listener, folder, socket)) => {
                    let address = dir.join(ADDRESS);
                    publish(dir, &address, &socket)?;
                    return Ok((
                        listener,
                        Home {
                            _folder: folder,
                            address,
                            socket,
                        },
                    ));
                }
                Err(e) => last = e,
            }
        }
        Err(last)
    }

    fn bind(root: &Path) -> io::Result<(UnixListener, tempfile::TempDir, PathBuf)> {
        use std::os::unix::fs::PermissionsExt;
        let folder = tempfile::Builder::new()
            .prefix("grimoire-")
            .rand_bytes(6)
            .permissions(fs::Permissions::from_mode(0o700))
            .tempdir_in(root)?;
        let socket = folder.path().join("s");
        if socket.as_os_str().len() > MAX_PATH {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "socket path too long",
            ));
        }
        Ok((UnixListener::bind(&socket)?, folder, socket))
    }

    /// Names the socket in one step: another launch reads either nothing or the whole path.
    fn publish(dir: &Path, address: &Path, socket: &Path) -> io::Result<()> {
        use std::io::Write;
        let mut file = tempfile::NamedTempFile::new_in(dir)?;
        file.write_all(socket.as_os_str().as_encoded_bytes())?;
        file.as_file().sync_all()?;
        file.persist(address).map_err(|e| e.error)?;
        Ok(())
    }

    pub async fn accept(listener: &mut UnixListener) -> io::Result<UnixStream> {
        Ok(listener.accept().await?.0)
    }

    pub async fn connect(dir: &Path) -> io::Result<UnixStream> {
        use std::os::unix::ffi::OsStringExt;
        // Read again at each try: the primary may be writing it now, or an earlier one may have left it.
        if let Ok(named) = fs::read(dir.join(ADDRESS))
            && let Ok(stream) =
                UnixStream::connect(PathBuf::from(std::ffi::OsString::from_vec(named))).await
        {
            return Ok(stream);
        }
        UnixStream::connect(dir.join(LEGACY)).await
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

    pub type Home = ();

    pub fn roots() -> Vec<PathBuf> {
        Vec::new()
    }

    pub fn listen(dir: &Path, _roots: &[PathBuf]) -> io::Result<(Listener, Home)> {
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
        Ok((Listener { name, next }, ()))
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

    /// A folder whose path is at least `len` bytes long.
    #[cfg(unix)]
    fn long_folder(base: &Path, len: usize) -> PathBuf {
        let mut dir = base.to_path_buf();
        while dir.as_os_str().len() < len {
            dir.push("a-rather-long-folder-name");
        }
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    #[cfg(unix)]
    async fn forwards(data: &Path, roots: &[PathBuf]) -> bool {
        let args = ["Grimoire".to_owned(), "grimoire://open".to_owned()];
        acquire_in(data, &args, |_| unreachable!(), roots)
            .await
            .unwrap()
            .is_none()
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn a_long_data_path_still_forwards() {
        let base = tempfile::tempdir().unwrap();
        let data = long_folder(base.path(), 130);
        assert!(data.join(".instance/app.sock").as_os_str().len() > 120);
        let (send, recv) = std::sync::mpsc::channel();
        let primary = acquire_or_forward(&data, &[], move |args| send.send(args).unwrap())
            .await
            .unwrap()
            .unwrap();
        assert!(forwards(&data, &transport::roots()).await);
        assert_eq!(recv.try_recv().unwrap()[1], "grimoire://open");
        drop(primary);
        assert!(!data.join(".instance/socket").exists());
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn a_runtime_folder_too_long_for_a_socket_is_passed_over() {
        let base = tempfile::tempdir().unwrap();
        let data = tempfile::tempdir().unwrap();
        let runtime = long_folder(base.path(), 110);
        let short = tempfile::tempdir().unwrap();
        let roots = [runtime.clone(), short.path().to_path_buf()];
        let (send, recv) = std::sync::mpsc::channel();
        let primary = acquire_in(
            data.path(),
            &[],
            move |args| send.send(args).unwrap(),
            &roots,
        )
        .await
        .unwrap()
        .unwrap();
        let socket =
            PathBuf::from(fs::read_to_string(data.path().join(".instance/socket")).unwrap());
        assert!(socket.starts_with(short.path()) && socket.as_os_str().len() <= 103);
        {
            use std::os::unix::fs::PermissionsExt;
            let folder = fs::metadata(socket.parent().unwrap()).unwrap();
            assert_eq!(folder.permissions().mode() & 0o777, 0o700);
        }
        assert!(fs::read_dir(&runtime).unwrap().next().is_none());
        assert!(forwards(data.path(), &roots).await);
        recv.try_recv().unwrap();
        drop(primary);
        assert!(!socket.exists() && !socket.parent().unwrap().exists());
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn what_an_earlier_primary_left_is_replaced() {
        let data = tempfile::tempdir().unwrap();
        let instance = data.path().join(".instance");
        fs::create_dir_all(&instance).unwrap();
        fs::write(instance.join("socket"), "/nowhere/grimoire-gone/s").unwrap();
        fs::write(instance.join("app.sock"), "").unwrap();
        let (send, recv) = std::sync::mpsc::channel();
        let primary = acquire_or_forward(data.path(), &[], move |args| send.send(args).unwrap())
            .await
            .unwrap()
            .unwrap();
        assert!(!instance.join("app.sock").exists());
        assert_ne!(
            fs::read_to_string(instance.join("socket")).unwrap(),
            "/nowhere/grimoire-gone/s"
        );
        assert!(forwards(data.path(), &transport::roots()).await);
        recv.try_recv().unwrap();
        drop(primary);
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn a_launch_with_other_runtime_and_temp_folders_still_finds_the_primary() {
        let data = tempfile::tempdir().unwrap();
        let first = tempfile::tempdir().unwrap();
        let second = tempfile::tempdir().unwrap();
        let (send, recv) = std::sync::mpsc::channel();
        let primary = acquire_in(
            data.path(),
            &[],
            move |args| send.send(args).unwrap(),
            &[first.path().to_path_buf()],
        )
        .await
        .unwrap()
        .unwrap();
        // The second launch would make its socket elsewhere: it reads where the first one is.
        assert!(forwards(data.path(), &[second.path().to_path_buf()]).await);
        recv.try_recv().unwrap();
        assert!(fs::read_dir(second.path()).unwrap().next().is_none());
        drop(primary);
    }

    #[cfg(unix)]
    #[tokio::test]
    async fn with_no_room_for_a_socket_the_primary_still_starts() {
        let base = tempfile::tempdir().unwrap();
        let data = tempfile::tempdir().unwrap();
        let roots = [long_folder(base.path(), 110)];
        let primary = acquire_in(data.path(), &[], |_| {}, &roots).await.unwrap();
        assert!(primary.is_some());
        assert!(!data.path().join(".instance/socket").exists());
    }

    #[tokio::test]
    async fn bounds_frame_before_allocating() {
        let (mut tx, rx) = tokio::io::duplex(16);
        tx.write_u32(u32::MAX).await.unwrap();
        assert!(receive(rx, &|_| unreachable!()).await.is_err());
    }
}
