use serde::Serialize;
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tauri::{AppHandle, Emitter, Manager};
use tokio::sync::oneshot;

#[cfg(target_os = "windows")]
use std::os::windows::process::CommandExt;

#[cfg(target_os = "windows")]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

const MAX_STDERR_LINES: usize = 24;

/// How long the engine gets to stop by itself. It sends what was read last for four seconds at most
/// (`DesktopSync.finish`), then waits for a sync under way and closes the library.
const SHUTDOWN_WAIT: Duration = Duration::from_secs(7);

/// What points the sidecar at a sync service on this computer (`LocalSyncAccount`). Debug builds only.
const LOCAL_SYNC_ENV: [&str; 3] = [
    "GRIMOIRE_DEV_SYNC_ENDPOINT",
    "GRIMOIRE_DEV_SYNC_TOKEN_FILE",
    "GRIMOIRE_DEV_SYNC_WS_ENDPOINT",
];

#[derive(Clone, Debug, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DaemonSnapshot {
    pub generation: u64,
    pub ready: bool,
    pub cover_base_url: Option<String>,
    pub host_api: Option<String>,
    pub data_dir: Option<String>,
    pub state: Option<Value>,
    pub startup_error: Option<String>,
    pub exited: bool,
    pub exit_error: Option<String>,
    pub error_details: Option<String>,
}

type ReplySender = oneshot::Sender<Result<Value, String>>;

pub struct SidecarManager {
    app: AppHandle,
    stdin: Mutex<Option<ChildStdin>>,
    child: Mutex<Option<Child>>,
    pending: Mutex<HashMap<u64, ReplySender>>,
    next_id: AtomicU64,
    generation: AtomicU64,
    snapshot: Mutex<DaemonSnapshot>,
    shutting_down: AtomicBool,
    stderr_tail: Arc<Mutex<VecDeque<String>>>,
}

impl SidecarManager {
    pub fn spawn(app: AppHandle) -> Arc<Self> {
        let manager = Arc::new(Self {
            app,
            stdin: Mutex::new(None),
            child: Mutex::new(None),
            pending: Mutex::new(HashMap::new()),
            next_id: AtomicU64::new(1),
            generation: AtomicU64::new(0),
            snapshot: Mutex::new(DaemonSnapshot::default()),
            shutting_down: AtomicBool::new(false),
            stderr_tail: Arc::new(Mutex::new(VecDeque::with_capacity(MAX_STDERR_LINES))),
        });

        if let Err(err) = manager.start_process() {
            if let Ok(mut snap) = manager.snapshot.lock() {
                snap.startup_error = Some(err);
            }
        }

        manager
    }

    pub fn restart(self: &Arc<Self>) -> Result<(), String> {
        // Bump generation first so any exiting reader from the previous process becomes stale.
        let next_gen = self.generation.fetch_add(1, Ordering::SeqCst) + 1;
        self.shutdown();
        self.shutting_down.store(false, Ordering::SeqCst);
        if let Ok(mut pending) = self.pending.lock() {
            for (_, tx) in pending.drain() {
                let _ = tx.send(Err("Grimoire engine is restarting".into()));
            }
        }
        if let Ok(mut snap) = self.snapshot.lock() {
            *snap = DaemonSnapshot {
                generation: next_gen,
                ..DaemonSnapshot::default()
            };
        }
        if let Ok(mut tail) = self.stderr_tail.lock() {
            tail.clear();
        }
        match self.start_process() {
            Ok(()) => Ok(()),
            Err(err) => {
                if let Ok(mut snap) = self.snapshot.lock() {
                    snap.startup_error = Some(err.clone());
                }
                Err(err)
            }
        }
    }

    fn start_process(self: &Arc<Self>) -> Result<(), String> {
        let my_gen = self.generation.fetch_add(1, Ordering::SeqCst) + 1;
        if let Ok(mut snap) = self.snapshot.lock() {
            snap.generation = my_gen;
        }

        // Installed Windows builds get a `\\?\` path here, and Java cannot expand a class path wildcard in one.
        let resource_dir = self
            .app
            .path()
            .resource_dir()
            .ok()
            .map(|dir| dunce::simplified(&dir).to_path_buf());
        let lib_dir = resolve_sidecar_lib_dir(resource_dir.as_ref())?;
        let classpath = format!("{}/*", lib_dir.to_string_lossy());
        let java_bin = resolve_java_bin(resource_dir.as_ref());

        // scripts/smoke-app.mjs reads the starting, ready and exited lines.
        eprintln!("[sidecar] starting {}", java_bin.display());
        let mut cmd = java_command(&java_bin, &classpath);
        cmd.arg("--app-version")
            .arg(self.app.package_info().version.to_string())
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());

        #[cfg(target_os = "windows")]
        cmd.creation_flags(CREATE_NO_WINDOW);

        if let Ok(data_dir) = std::env::var("GRIMOIRE_DATA_DIR") {
            cmd.arg("--data").arg(data_dir);
        }
        if let Ok(ext_manifest) = std::env::var("GRIMOIRE_EXTENSION") {
            cmd.arg("--extension").arg(ext_manifest);
        }
        // Sync with a service on this computer is for testing debug builds; a release build never passes it on.
        if !cfg!(debug_assertions) {
            for name in LOCAL_SYNC_ENV {
                cmd.env_remove(name);
            }
        }

        let mut child = cmd
            .spawn()
            .map_err(|e| format!("Failed to start JVM sidecar ({}): {e}", java_bin.display()))?;

        let stdin = child.stdin.take().ok_or("Missing sidecar stdin")?;
        let stdout = child.stdout.take().ok_or("Missing sidecar stdout")?;
        let stderr = child.stderr.take();

        {
            let mut guard = self.stdin.lock().map_err(|_| "Sidecar stdin lock poisoned")?;
            *guard = Some(stdin);
        }
        {
            let mut guard = self.child.lock().map_err(|_| "Sidecar child lock poisoned")?;
            *guard = Some(child);
        }

        if let Some(stderr) = stderr {
            let tail = Arc::clone(&self.stderr_tail);
            let mgr_for_stderr = Arc::clone(self);
            let _ = std::thread::Builder::new()
                .name("grimoire-sidecar-stderr".into())
                .spawn(move || {
                    let reader = BufReader::new(stderr);
                    for line in reader.lines() {
                        let Ok(line) = line else { break };
                        eprintln!("[sidecar] {line}");
                        if mgr_for_stderr.generation.load(Ordering::SeqCst) != my_gen {
                            continue;
                        }
                        if let Ok(mut buf) = tail.lock() {
                            if buf.len() >= MAX_STDERR_LINES {
                                buf.pop_front();
                            }
                            buf.push_back(line);
                        }
                    }
                });
        }

        let reader_mgr = Arc::clone(self);
        let app = self.app.clone();
        std::thread::Builder::new()
            .name("grimoire-sidecar-stdout".into())
            .spawn(move || {
                let reader = BufReader::new(stdout);
                for line in reader.lines() {
                    let Ok(line) = line else { break };
                    if reader_mgr.generation.load(Ordering::SeqCst) != my_gen {
                        break;
                    }
                    if line.trim().is_empty() {
                        continue;
                    }
                    let Ok(mut msg) = serde_json::from_str::<Value>(&line) else {
                        continue;
                    };
                    match msg.get("type").and_then(Value::as_str) {
                        Some("ready") => {
                            let cover_base_url = msg
                                .get("coverBaseUrl")
                                .and_then(Value::as_str)
                                .map(str::to_string);
                            let host_api = msg
                                .get("hostApi")
                                .and_then(Value::as_str)
                                .map(str::to_string);
                            let data_dir = msg
                                .get("dataDir")
                                .and_then(Value::as_str)
                                .map(str::to_string);
                            if let Ok(mut snap) = reader_mgr.snapshot.lock() {
                                if snap.generation != my_gen {
                                    continue;
                                }
                                snap.ready = true;
                                snap.exited = false;
                                snap.exit_error = None;
                                snap.startup_error = None;
                                snap.error_details = None;
                                snap.cover_base_url = cover_base_url.clone();
                                snap.host_api = host_api.clone();
                                snap.data_dir = data_dir.clone();
                            }
                            eprintln!("[sidecar] ready");
                            let _ = app.emit(
                                "daemon://ready",
                                json!({
                                    "generation": my_gen,
                                    "coverBaseUrl": cover_base_url,
                                    "hostApi": host_api,
                                    "dataDir": data_dir
                                }),
                            );
                        }
                        Some("state") => {
                            if let Some(state) = msg.get("state").cloned() {
                                if let Ok(mut snap) = reader_mgr.snapshot.lock() {
                                    if snap.generation != my_gen {
                                        continue;
                                    }
                                    snap.state = Some(state.clone());
                                }
                                let _ = app.emit("daemon://state", state);
                            }
                        }
                        Some("response") => {
                            if let Some(id) = msg.get("id").and_then(Value::as_u64) {
                                let ok = msg.get("ok").and_then(Value::as_bool).unwrap_or(false);
                                let result = if ok {
                                    Ok(msg.get_mut("result").map(Value::take).unwrap_or_default())
                                } else {
                                    Err(msg
                                        .get("error")
                                        .and_then(Value::as_str)
                                        .unwrap_or("Unknown sidecar error")
                                        .to_string())
                                };
                                if let Ok(mut pending) = reader_mgr.pending.lock() {
                                    if let Some(tx) = pending.remove(&id) {
                                        let _ = tx.send(result);
                                    }
                                }
                            }
                        }
                        _ => {}
                    }
                }

                // Ignore exits belonging to a superseded process generation.
                if reader_mgr.generation.load(Ordering::SeqCst) != my_gen {
                    return;
                }

                if let Ok(mut pending) = reader_mgr.pending.lock() {
                    for (_, tx) in pending.drain() {
                        let _ = tx.send(Err("Grimoire engine exited unexpectedly".into()));
                    }
                }

                if !reader_mgr.shutting_down.load(Ordering::SeqCst)
                    && reader_mgr.generation.load(Ordering::SeqCst) == my_gen
                {
                    // Give stderr reader a brief moment to capture the final exception line.
                    std::thread::sleep(Duration::from_millis(80));
                    if reader_mgr.generation.load(Ordering::SeqCst) != my_gen {
                        return;
                    }
                    let was_ready = reader_mgr
                        .snapshot
                        .lock()
                        .map(|s| s.ready)
                        .unwrap_or(false);
                    let (summary, details) = reader_mgr.exit_summary(was_ready);
                    eprintln!("[sidecar] exited: {summary}");
                    if let Ok(mut snap) = reader_mgr.snapshot.lock() {
                        if snap.generation != my_gen {
                            return;
                        }
                        snap.ready = false;
                        snap.exited = true;
                        snap.error_details = details.clone();
                        if !was_ready {
                            snap.startup_error = Some(summary.clone());
                        } else {
                            snap.exit_error = Some(summary.clone());
                        }
                    }
                    let _ = app.emit(
                        "daemon://exited",
                        json!({
                            "generation": my_gen,
                            "wasReady": was_ready,
                            "message": summary,
                            "details": details
                        }),
                    );
                }
            })
            .map_err(|e| format!("Failed to spawn sidecar reader thread: {e}"))?;

        Ok(())
    }

    fn exit_summary(&self, was_ready: bool) -> (String, Option<String>) {
        let details = self
            .stderr_tail
            .lock()
            .ok()
            .map(|buf| {
                buf.iter()
                    .map(|l| l.trim_end())
                    .filter(|l| !l.trim().is_empty())
                    .collect::<Vec<_>>()
                    .join("\n")
            })
            .filter(|s| !s.is_empty());

        let lower = details.as_deref().unwrap_or("").to_ascii_lowercase();
        let message = if lower.contains(".library.lock") || lower.contains("already open") || lower.contains("another instance") {
            "Another Grimoire window is already using this library.".to_string()
        } else if !was_ready {
            "The Grimoire engine stopped before finishing startup.".to_string()
        } else {
            "Grimoire engine stopped unexpectedly.".to_string()
        };

        (message, details)
    }

    pub fn snapshot(&self) -> DaemonSnapshot {
        self.snapshot
            .lock()
            .map(|s| s.clone())
            .unwrap_or_default()
    }

    pub async fn call(&self, method: &str, params: Value) -> Result<(), String> {
        self.query(method, params).await.map(|_| ())
    }

    pub async fn query(&self, method: &str, params: Value) -> Result<Value, String> {
        let id = self.next_id.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = oneshot::channel();
        {
            let mut pending = self.pending.lock().map_err(|_| "Sidecar lock poisoned")?;
            pending.insert(id, tx);
        }
        let payload = json!({ "id": id, "method": method, "params": params }).to_string();
        {
            let mut guard = self.stdin.lock().map_err(|_| "Sidecar stdin lock poisoned")?;
            let stdin = guard.as_mut().ok_or("Grimoire engine is not running")?;
            if let Err(err) = writeln!(stdin, "{payload}").and_then(|_| stdin.flush()) {
                if let Ok(mut pending) = self.pending.lock() {
                    pending.remove(&id);
                }
                return Err(format!("Failed to write to sidecar: {err}"));
            }
        }
        let seconds = if method.starts_with("elevenLabs") { 100 } else { 30 };
        match tokio::time::timeout(Duration::from_secs(seconds), rx).await {
            Ok(Ok(res)) => res,
            Ok(Err(_)) => Err("Grimoire engine closed before replying".into()),
            Err(_) => {
                if let Ok(mut pending) = self.pending.lock() {
                    pending.remove(&id);
                }
                Err("Request to Grimoire engine timed out".into())
            }
        }
    }

    /// Tells the engine something it does not answer. Before it runs there is nobody to tell.
    pub fn notify(&self, method: &str) {
        if let Ok(mut guard) = self.stdin.lock() {
            if let Some(stdin) = guard.as_mut() {
                let _ = writeln!(stdin, "{}", json!({ "method": method })).and_then(|_| stdin.flush());
            }
        }
    }

    /// Stops the engine and waits for it. Without one running it returns at once.
    pub fn shutdown(&self) {
        self.shutting_down.store(true, Ordering::SeqCst);
        if let Ok(mut guard) = self.stdin.lock() {
            if let Some(mut stdin) = guard.take() {
                let _ = writeln!(stdin, r#"{{"method":"shutdown"}}"#);
                let _ = stdin.flush();
            }
        }
        if let Ok(mut guard) = self.child.lock() {
            if let Some(mut child) = guard.take() {
                if !exits_within(&mut child, SHUTDOWN_WAIT) {
                    eprintln!("[sidecar] did not stop in time");
                }
            }
        }
    }
}

/// The engine reaches sites the way the source browser's window does: through the system's proxy, and over IPv4 or IPv6
/// in the system's order. Java's own default skips the proxy and puts IPv4 first, so a site could see another address
/// than the one that passed its browser check. `SystemProxies` in the sidecar says what still goes direct.
const JVM_OPTIONS: [&str; 3] =
    ["-Djava.awt.headless=true", "-Djava.net.useSystemProxies=true", "-Djava.net.preferIPv6Addresses=system"];

/// Starts the engine's main class; what follows are its own arguments.
fn java_command(java_bin: &Path, classpath: &str) -> Command {
    let mut cmd = Command::new(java_bin);
    cmd.args(JVM_OPTIONS).arg("-cp").arg(classpath).arg("io.grimoire.desktop.DaemonMainKt");
    cmd
}

/// Waits for `child` to exit and returns true, or kills it after `limit`.
fn exits_within(child: &mut Child, limit: Duration) -> bool {
    let until = Instant::now() + limit;
    while Instant::now() < until {
        if let Ok(Some(_)) = child.try_wait() {
            return true;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
    let _ = child.kill();
    let _ = child.wait();
    false
}

fn resolve_java_bin(resource_dir: Option<&PathBuf>) -> PathBuf {
    if let Ok(custom) = std::env::var("GRIMOIRE_JAVA_BIN") {
        if !custom.trim().is_empty() {
            return PathBuf::from(custom);
        }
    }
    let exe_name = if cfg!(target_os = "windows") {
        "java.exe"
    } else {
        "java"
    };
    let mut candidates = Vec::new();
    if let Some(res) = resource_dir {
        candidates.push(res.join("resources").join("jre").join("bin").join(exe_name));
        candidates.push(res.join("jre").join("bin").join(exe_name));
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            candidates.push(dir.join("resources").join("jre").join("bin").join(exe_name));
            candidates.push(dir.join("jre").join("bin").join(exe_name));
        }
    }
    for candidate in candidates {
        if candidate.is_file() {
            return candidate;
        }
    }
    PathBuf::from(exe_name)
}

fn resolve_sidecar_lib_dir(resource_dir: Option<&PathBuf>) -> Result<PathBuf, String> {
    if let Ok(custom) = std::env::var("GRIMOIRE_SIDECAR_LIB") {
        let p = PathBuf::from(custom);
        if p.is_dir() {
            return Ok(p);
        }
    }
    let mut candidates = Vec::new();
    if let Some(res) = resource_dir {
        candidates.push(res.join("resources").join("sidecar").join("lib"));
        candidates.push(res.join("sidecar").join("lib"));
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            candidates.push(dir.join("resources").join("sidecar").join("lib"));
            candidates.push(dir.join("sidecar").join("lib"));
            for ancestor in dir.ancestors().take(5) {
                candidates.push(
                    ancestor
                        .join("sidecar")
                        .join("build")
                        .join("install")
                        .join("grimoire-sidecar")
                        .join("lib"),
                );
            }
        }
    }
    if let Ok(cwd) = std::env::current_dir() {
        for ancestor in cwd.ancestors().take(4) {
            candidates.push(
                ancestor
                    .join("sidecar")
                    .join("build")
                    .join("install")
                    .join("grimoire-sidecar")
                    .join("lib"),
            );
        }
    }
    for candidate in candidates {
        if candidate.is_dir() {
            return Ok(candidate);
        }
    }
    Err("Could not locate grimoire-sidecar lib directory. Run `npm run sidecar` first.".into())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_engine_uses_the_systems_proxy_and_address_order() {
        let cmd = java_command(Path::new("java"), "lib/*");
        let args: Vec<_> = cmd.get_args().map(|arg| arg.to_str().unwrap()).collect();
        let main = args.iter().position(|arg| *arg == "io.grimoire.desktop.DaemonMainKt").unwrap();
        // After the main class they would be the engine's arguments, and Java would not see them.
        for option in ["-Djava.awt.headless=true", "-Djava.net.useSystemProxies=true", "-Djava.net.preferIPv6Addresses=system"] {
            assert!(args[..main].contains(&option), "{option}");
        }
        assert_eq!(args[main - 2..main], ["-cp", "lib/*"]);
        assert_eq!(args.len(), main + 1);
    }

    #[cfg(unix)]
    fn sleeping(seconds: &str) -> Child {
        Command::new("sleep").arg(seconds).spawn().unwrap()
    }

    #[cfg(unix)]
    #[test]
    fn an_engine_that_is_still_sending_is_waited_for() {
        let mut child = sleeping("0.3");
        let began = Instant::now();
        assert!(exits_within(&mut child, SHUTDOWN_WAIT));
        assert!(began.elapsed() < Duration::from_secs(5));
    }

    #[cfg(unix)]
    #[test]
    fn an_engine_that_hangs_is_stopped() {
        let mut child = sleeping("60");
        assert!(!exits_within(&mut child, Duration::from_millis(200)));
        assert!(matches!(child.try_wait(), Ok(Some(_))));
    }
}
