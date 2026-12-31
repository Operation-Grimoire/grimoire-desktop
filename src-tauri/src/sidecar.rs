use serde::Serialize;
use serde_json::{json, Value};
use std::collections::{HashMap, VecDeque};
use std::fs::{self, OpenOptions};
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tauri::{AppHandle, Emitter, Manager};
use tokio::sync::oneshot;

#[cfg(target_os = "windows")]
use std::os::windows::process::CommandExt;

#[cfg(target_os = "windows")]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

const MAX_STDERR_LINES: usize = 24;
const MAX_STDERR_LINE_BYTES: usize = 16 * 1024;
const MAX_NON_JSON_STDOUT_LOG_CHARS: usize = 256;
const MAX_LOG_BYTES: u64 = 256 * 1024;
const MAX_LOG_LINE_CHARS: usize = 1024;

/// How long startup waits for the engine to emit `ready` and the first `state` before flagging a timeout.
const STARTUP_TIMEOUT: Duration = Duration::from_secs(30);

/// How long the engine gets to stop by itself. It sends what was read last for four seconds at most
/// (`DesktopSync.finish`), then waits for a sync under way and closes the library.
const SHUTDOWN_WAIT: Duration = Duration::from_secs(7);

/// Shorter kill wait when restarting an engine that never reached a running state.
const HUNG_RESTART_SHUTDOWN_WAIT: Duration = Duration::from_millis(500);

/// What points the sidecar at a sync service on this computer (`LocalSyncAccount`). Debug builds only.
const LOCAL_SYNC_ENV: [&str; 3] = [
    "GRIMOIRE_DEV_SYNC_ENDPOINT",
    "GRIMOIRE_DEV_SYNC_TOKEN_FILE",
    "GRIMOIRE_DEV_SYNC_WS_ENDPOINT",
];

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum StartupPhase {
    #[default]
    Spawning,
    WaitingReady,
    WaitingInitialState,
    Running,
    Exited,
    TimedOut,
}

impl StartupPhase {
    pub fn label(self) -> &'static str {
        match self {
            Self::Spawning => "spawning",
            Self::WaitingReady => "waiting_ready",
            Self::WaitingInitialState => "waiting_initial_state",
            Self::Running => "running",
            Self::Exited => "exited",
            Self::TimedOut => "timed_out",
        }
    }
}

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
    pub startup_phase: StartupPhase,
    pub stderr_tail: Vec<String>,
}

/// Resolves the Grimoire data directory directly in Rust, matching `DaemonMain.kt`, so logging and
/// "Open data folder" work even if the JVM sidecar never reaches `ready`.
pub fn default_data_dir() -> Option<PathBuf> {
    if let Ok(dir) = std::env::var("GRIMOIRE_DATA_DIR") {
        if !dir.trim().is_empty() {
            return Some(PathBuf::from(dir));
        }
    }
    #[cfg(target_os = "windows")]
    let base = std::env::var_os("APPDATA")
        .filter(|v| !v.is_empty())
        .or_else(|| std::env::var_os("USERPROFILE").filter(|v| !v.is_empty()));
    #[cfg(not(target_os = "windows"))]
    let base = std::env::var_os("HOME").filter(|v| !v.is_empty());
    base.map(|dir| PathBuf::from(dir).join("GrimoireDesktop"))
}

struct SidecarLog {
    path: PathBuf,
    max_bytes: u64,
}

impl SidecarLog {
    fn new(path: PathBuf, max_bytes: u64) -> Self {
        Self { path, max_bytes }
    }

    fn rotated_path(&self) -> PathBuf {
        let mut rotated = self.path.as_os_str().to_os_string();
        rotated.push(".1");
        PathBuf::from(rotated)
    }

    fn append(&self, line: &str) {
        if let Some(parent) = self.path.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let clean: String = line
            .chars()
            .map(|c| if c == '\r' || c == '\n' { ' ' } else { c })
            .take(MAX_LOG_LINE_CHARS)
            .collect();
        let entry = format!("{} {clean}\n", format_utc_timestamp(SystemTime::now()));
        let current_len = fs::metadata(&self.path).map(|m| m.len()).unwrap_or(0);
        if current_len > 0 && current_len.saturating_add(entry.len() as u64) > self.max_bytes {
            let backup = self.rotated_path();
            let _ = fs::remove_file(&backup);
            let _ = fs::rename(&self.path, &backup);
        }
        if let Ok(mut file) = OpenOptions::new().create(true).append(true).open(&self.path) {
            let _ = file.write_all(entry.as_bytes());
        }
    }
}

fn format_utc_timestamp(now: SystemTime) -> String {
    let secs = now
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs();
    let days = (secs / 86_400) as i64;
    let rem = secs % 86_400;
    let hour = rem / 3600;
    let minute = (rem % 3600) / 60;
    let second = rem % 60;
    // Civil date from Unix days (Howard Hinnant's algorithm).
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let y = yoe as i64 + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = if month <= 2 { y + 1 } else { y };
    format!("{year:04}-{month:02}-{day:02}T{hour:02}:{minute:02}:{second:02}Z")
}

#[cfg(target_os = "windows")]
mod windows_job {
    use std::ffi::c_void;
    use std::os::windows::io::AsRawHandle;
    use std::process::Child;

    const JOB_OBJECT_EXTENDED_LIMIT_INFORMATION: u32 = 9;
    /// Allow child processes spawned by the JVM (such as a browser launched via rundll32 for Cloud sign-in)
    /// to break away automatically so closing/restarting Grimoire only terminates the sidecar JVM itself.
    const JOB_OBJECT_LIMIT_SILENT_BREAKAWAY_OK: u32 = 0x0000_1000;
    const JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE: u32 = 0x0000_2000;

    #[allow(dead_code)]
    #[repr(C)]
    #[derive(Default)]
    struct IoCounters {
        read_operation_count: u64,
        write_operation_count: u64,
        other_operation_count: u64,
        read_transfer_count: u64,
        write_transfer_count: u64,
        other_transfer_count: u64,
    }

    #[allow(dead_code)]
    #[repr(C)]
    #[derive(Default)]
    struct JobObjectBasicLimitInformation {
        per_process_user_time_limit: i64,
        per_job_user_time_limit: i64,
        limit_flags: u32,
        minimum_working_set_size: usize,
        maximum_working_set_size: usize,
        active_process_limit: u32,
        affinity: usize,
        priority_class: u32,
        scheduling_class: u32,
    }

    #[allow(dead_code)]
    #[repr(C)]
    #[derive(Default)]
    pub(super) struct JobObjectExtendedLimitInformation {
        basic_limit_information: JobObjectBasicLimitInformation,
        io_info: IoCounters,
        process_memory_limit: usize,
        job_memory_limit: usize,
        peak_process_memory_used: usize,
        peak_job_memory_used: usize,
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn CreateJobObjectW(lp_job_attributes: *const c_void, lp_name: *const u16) -> *mut c_void;
        fn SetInformationJobObject(
            h_job: *mut c_void,
            job_object_information_class: u32,
            lp_job_object_information: *const c_void,
            cb_job_object_information_length: u32,
        ) -> i32;
        fn AssignProcessToJobObject(h_job: *mut c_void, h_process: *mut c_void) -> i32;
        fn CloseHandle(h_object: *mut c_void) -> i32;
    }

    pub(super) struct ChildJob {
        handle: *mut c_void,
    }

    // SAFETY: Win32 job handles are kernel handles that can be moved between threads and closed safely.
    unsafe impl Send for ChildJob {}

    impl Drop for ChildJob {
        fn drop(&mut self) {
            if !self.handle.is_null() {
                // SAFETY: `self.handle` was returned by `CreateJobObjectW` and is owned exclusively by `ChildJob`.
                unsafe {
                    CloseHandle(self.handle);
                }
            }
        }
    }

    impl ChildJob {
        pub(super) fn assign(child: &Child) -> Result<Self, String> {
            // SAFETY: Null attributes and null name create an anonymous Job Object.
            let handle = unsafe { CreateJobObjectW(std::ptr::null(), std::ptr::null()) };
            if handle.is_null() {
                return Err(format!(
                    "CreateJobObjectW failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
            let job = Self { handle };
            let info = JobObjectExtendedLimitInformation {
                basic_limit_information: JobObjectBasicLimitInformation {
                    limit_flags: JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
                        | JOB_OBJECT_LIMIT_SILENT_BREAKAWAY_OK,
                    ..JobObjectBasicLimitInformation::default()
                },
                ..JobObjectExtendedLimitInformation::default()
            };
            let info_size = u32::try_from(std::mem::size_of::<JobObjectExtendedLimitInformation>())
                .unwrap_or(u32::MAX);
            // SAFETY: `job.handle` is a live job object and `info` has the exact `JOBOBJECT_EXTENDED_LIMIT_INFORMATION` layout.
            let set_ok = unsafe {
                SetInformationJobObject(
                    job.handle,
                    JOB_OBJECT_EXTENDED_LIMIT_INFORMATION,
                    std::ptr::from_ref(&info).cast(),
                    info_size,
                )
            };
            if set_ok == 0 {
                return Err(format!(
                    "SetInformationJobObject failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
            let process_handle = child.as_raw_handle();
            // SAFETY: Both `job.handle` and `process_handle` are valid kernel handles during this call.
            let assign_ok = unsafe { AssignProcessToJobObject(job.handle, process_handle) };
            if assign_ok == 0 {
                return Err(format!(
                    "AssignProcessToJobObject failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
            Ok(job)
        }
    }
}

type ReplySender = oneshot::Sender<Result<Value, String>>;

pub struct SidecarManager {
    app: AppHandle,
    stdin: Mutex<Option<ChildStdin>>,
    child: Mutex<Option<Child>>,
    #[cfg(target_os = "windows")]
    job: Mutex<Option<windows_job::ChildJob>>,
    pending: Mutex<HashMap<u64, ReplySender>>,
    next_id: AtomicU64,
    generation: AtomicU64,
    snapshot: Mutex<DaemonSnapshot>,
    shutting_down: AtomicBool,
    stderr_tail: Arc<Mutex<VecDeque<String>>>,
    log: Mutex<Option<SidecarLog>>,
}

impl SidecarManager {
    pub fn spawn(app: AppHandle) -> Arc<Self> {
        let data_dir = default_data_dir();
        let log = data_dir
            .as_ref()
            .map(|dir| SidecarLog::new(dir.join("sidecar.log"), MAX_LOG_BYTES));
        let initial_snapshot = DaemonSnapshot {
            data_dir: data_dir.map(|d| d.to_string_lossy().to_string()),
            startup_phase: StartupPhase::Spawning,
            ..DaemonSnapshot::default()
        };
        let manager = Arc::new(Self {
            app,
            stdin: Mutex::new(None),
            child: Mutex::new(None),
            #[cfg(target_os = "windows")]
            job: Mutex::new(None),
            pending: Mutex::new(HashMap::new()),
            next_id: AtomicU64::new(1),
            generation: AtomicU64::new(0),
            snapshot: Mutex::new(initial_snapshot),
            shutting_down: AtomicBool::new(false),
            stderr_tail: Arc::new(Mutex::new(VecDeque::with_capacity(MAX_STDERR_LINES))),
            log: Mutex::new(log),
        });

        if let Err(err) = manager.start_process() {
            manager.log_event(&format!("[sidecar] startup failed: {err}"));
            if let Ok(mut snap) = manager.snapshot.lock() {
                snap.startup_phase = StartupPhase::Exited;
                snap.exited = true;
                snap.startup_error = Some(err);
            }
        }

        manager
    }

    fn log_event(&self, line: &str) {
        eprintln!("{line}");
        if let Ok(guard) = self.log.lock() {
            if let Some(log) = guard.as_ref() {
                log.append(line);
            }
        }
    }

    fn push_stderr_line(&self, expected_gen: u64, line: String) {
        if self.generation.load(Ordering::SeqCst) != expected_gen {
            return;
        }
        if let Ok(mut buf) = self.stderr_tail.lock() {
            if buf.len() >= MAX_STDERR_LINES {
                buf.pop_front();
            }
            buf.push_back(line);
        }
    }

    fn stderr_tail_lines(&self) -> Vec<String> {
        self.stderr_tail
            .lock()
            .map(|buf| {
                buf.iter()
                    .map(|l| l.trim_end().to_string())
                    .filter(|l| !l.trim().is_empty())
                    .collect()
            })
            .unwrap_or_default()
    }

    pub fn restart(self: &Arc<Self>) -> Result<(), String> {
        self.log_event("[sidecar] restarting");
        let was_running = self
            .snapshot
            .lock()
            .map(|s| s.state.is_some())
            .unwrap_or(false);
        // Bump generation first so any exiting reader from the previous process becomes stale.
        let next_gen = self.generation.fetch_add(1, Ordering::SeqCst) + 1;
        self.shutdown_with_wait(if was_running {
            SHUTDOWN_WAIT
        } else {
            HUNG_RESTART_SHUTDOWN_WAIT
        });
        self.shutting_down.store(false, Ordering::SeqCst);
        if let Ok(mut pending) = self.pending.lock() {
            for (_, tx) in pending.drain() {
                let _ = tx.send(Err("Grimoire engine is restarting".into()));
            }
        }
        let default_dir = default_data_dir().map(|d| d.to_string_lossy().to_string());
        if let Ok(mut snap) = self.snapshot.lock() {
            *snap = DaemonSnapshot {
                generation: next_gen,
                data_dir: default_dir,
                startup_phase: StartupPhase::Spawning,
                ..DaemonSnapshot::default()
            };
        }
        if let Ok(mut tail) = self.stderr_tail.lock() {
            tail.clear();
        }
        match self.start_process() {
            Ok(()) => Ok(()),
            Err(err) => {
                self.log_event(&format!("[sidecar] restart failed: {err}"));
                if let Ok(mut snap) = self.snapshot.lock() {
                    snap.startup_phase = StartupPhase::Exited;
                    snap.exited = true;
                    snap.startup_error = Some(err.clone());
                }
                Err(err)
            }
        }
    }

    fn handle_startup_timeout(&self, my_gen: u64, app: &AppHandle) {
        if self.generation.load(Ordering::SeqCst) != my_gen
            || self.shutting_down.load(Ordering::SeqCst)
        {
            return;
        }
        let stalled_phase = {
            let Ok(snap) = self.snapshot.lock() else {
                return;
            };
            if snap.generation != my_gen
                || snap.state.is_some()
                || snap.exited
                || snap.startup_error.is_some()
            {
                return;
            }
            snap.startup_phase
        };

        let tail = self.stderr_tail_lines();
        let mut detail_lines = vec![format!("Startup stage: {}", stalled_phase.label())];
        detail_lines.extend(tail.iter().cloned());
        let details = detail_lines.join("\n");

        self.log_event(&format!(
            "[sidecar] startup timed out while {}",
            stalled_phase.label()
        ));
        {
            let Ok(mut snap) = self.snapshot.lock() else {
                return;
            };
            if snap.generation != my_gen
                || snap.state.is_some()
                || snap.exited
                || snap.startup_error.is_some()
            {
                return;
            }
            snap.startup_phase = StartupPhase::TimedOut;
            snap.error_details = Some(details.clone());
        }
        let _ = app.emit(
            "daemon://timeout",
            json!({
                "generation": my_gen,
                "phase": stalled_phase,
                "details": details,
                "stderrTail": tail,
            }),
        );
    }

    fn start_process(self: &Arc<Self>) -> Result<(), String> {
        let my_gen = self.generation.fetch_add(1, Ordering::SeqCst) + 1;
        if let Ok(mut snap) = self.snapshot.lock() {
            snap.generation = my_gen;
            snap.startup_phase = StartupPhase::Spawning;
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
        let java_bin = resolve_java_bin(resource_dir.as_ref())?;

        // scripts/smoke-app.mjs reads the starting, ready and exited lines.
        self.log_event(&format!("[sidecar] starting {}", java_bin.display()));
        let mut cmd = java_command(&java_bin, &classpath);
        #[cfg(target_os = "linux")]
        apply_env_updates(
            &mut cmd,
            sanitize_appimage_env(
                std::env::vars_os().filter_map(|(k, v)| Some((k.into_string().ok()?, v.into_string().ok()?))),
            ),
        );
        cmd.arg("--chapter-protocol").arg("1");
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

        #[cfg(target_os = "windows")]
        {
            match windows_job::ChildJob::assign(&child) {
                Ok(job) => {
                    if let Ok(mut guard) = self.job.lock() {
                        *guard = Some(job);
                    }
                }
                Err(err) => {
                    self.log_event(&format!("[sidecar] job object unavailable: {err}"));
                }
            }
        }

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
        if let Ok(mut snap) = self.snapshot.lock() {
            if snap.generation == my_gen {
                snap.startup_phase = StartupPhase::WaitingReady;
            }
        }

        if let Some(stderr) = stderr {
            let mgr_for_stderr = Arc::clone(self);
            let _ = std::thread::Builder::new()
                .name("grimoire-sidecar-stderr".into())
                .spawn(move || {
                    let mut reader = BufReader::new(stderr);
                    let mut buf = Vec::new();
                    while let Ok(Some(line)) =
                        read_lossy_line(&mut reader, &mut buf, Some(MAX_STDERR_LINE_BYTES))
                    {
                        mgr_for_stderr.log_event(&format!("[sidecar] {line}"));
                        mgr_for_stderr.push_stderr_line(my_gen, line);
                    }
                });
        }

        let reader_mgr = Arc::clone(self);
        let app = self.app.clone();
        std::thread::Builder::new()
            .name("grimoire-sidecar-stdout".into())
            .spawn(move || {
                let mut reader = BufReader::new(stdout);
                let mut buf = Vec::new();
                let mut saw_first_state = false;
                while let Ok(Some(line)) = read_lossy_line(&mut reader, &mut buf, None) {
                    if reader_mgr.generation.load(Ordering::SeqCst) != my_gen {
                        break;
                    }
                    if line.trim().is_empty() {
                        continue;
                    }
                    let Ok(mut msg) = serde_json::from_str::<Value>(&line) else {
                        let snippet: String =
                            line.chars().take(MAX_NON_JSON_STDOUT_LOG_CHARS).collect();
                        reader_mgr.log_event(&format!("[sidecar][stdout] {snippet}"));
                        reader_mgr.push_stderr_line(my_gen, format!("[stdout] {snippet}"));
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
                                if snap.state.is_none() {
                                    snap.startup_phase = StartupPhase::WaitingInitialState;
                                }
                            }
                            reader_mgr.log_event("[sidecar] ready");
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
                                    snap.startup_phase = StartupPhase::Running;
                                    snap.error_details = None;
                                }
                                if !saw_first_state {
                                    saw_first_state = true;
                                    reader_mgr.log_event("[sidecar] first_state");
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
                    reader_mgr.log_event(&format!("[sidecar] exited: {summary}"));
                    if let Ok(mut snap) = reader_mgr.snapshot.lock() {
                        if snap.generation != my_gen {
                            return;
                        }
                        snap.ready = false;
                        snap.exited = true;
                        snap.startup_phase = StartupPhase::Exited;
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

        let watchdog_mgr = Arc::clone(self);
        let watchdog_app = self.app.clone();
        tauri::async_runtime::spawn(async move {
            tokio::time::sleep(STARTUP_TIMEOUT).await;
            watchdog_mgr.handle_startup_timeout(my_gen, &watchdog_app);
        });

        Ok(())
    }

    fn exit_summary(&self, was_ready: bool) -> (String, Option<String>) {
        let lines = self.stderr_tail_lines();
        let details = if lines.is_empty() {
            None
        } else {
            Some(lines.join("\n"))
        };
        let message = classify_exit_summary(details.as_deref(), was_ready);
        (message, details)
    }

    pub fn snapshot(&self) -> DaemonSnapshot {
        let mut snap = self
            .snapshot
            .lock()
            .map(|s| s.clone())
            .unwrap_or_default();
        snap.stderr_tail = self.stderr_tail_lines();
        snap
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
        self.shutdown_with_wait(SHUTDOWN_WAIT);
    }

    fn shutdown_with_wait(&self, wait: Duration) {
        self.shutting_down.store(true, Ordering::SeqCst);
        if let Ok(mut guard) = self.stdin.lock() {
            if let Some(mut stdin) = guard.take() {
                let _ = writeln!(stdin, r#"{{"method":"shutdown"}}"#);
                let _ = stdin.flush();
            }
        }
        if let Ok(mut guard) = self.child.lock() {
            if let Some(mut child) = guard.take() {
                if !exits_within(&mut child, wait) {
                    self.log_event("[sidecar] did not stop in time");
                }
            }
        }
        #[cfg(target_os = "windows")]
        if let Ok(mut guard) = self.job.lock() {
            guard.take();
        }
    }
}

/// Reads one line terminated by `\n` (or EOF), decoding invalid UTF-8 lossily so a non-UTF-8 byte
/// from a native DLL or Windows locale can never exit the pipe drainer and deadlock the 4 KB pipe.
/// When `max_keep_bytes` is set, bytes beyond the cap on a single line are drained until `\n` or EOF.
fn read_lossy_line<R: BufRead>(
    reader: &mut R,
    buf: &mut Vec<u8>,
    max_keep_bytes: Option<usize>,
) -> std::io::Result<Option<String>> {
    buf.clear();
    let mut read_any = false;
    loop {
        let available = match reader.fill_buf() {
            Ok(chunk) => chunk,
            Err(err) if err.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(err) => return Err(err),
        };
        if available.is_empty() {
            break;
        }
        read_any = true;
        let (consume_len, found_newline) = match available.iter().position(|&b| b == b'\n') {
            Some(idx) => (idx + 1, true),
            None => (available.len(), false),
        };
        let slice = &available[..consume_len];
        match max_keep_bytes {
            Some(cap) => {
                let remaining = cap.saturating_sub(buf.len());
                if remaining > 0 {
                    buf.extend_from_slice(&slice[..slice.len().min(remaining)]);
                }
            }
            None => buf.extend_from_slice(slice),
        }
        reader.consume(consume_len);
        if found_newline {
            break;
        }
    }
    if !read_any {
        return Ok(None);
    }
    while matches!(buf.last(), Some(b'\n' | b'\r')) {
        buf.pop();
    }
    Ok(Some(String::from_utf8_lossy(buf).into_owned()))
}

fn classify_exit_summary(details: Option<&str>, was_ready: bool) -> String {
    let raw = details.unwrap_or("");
    let lower = raw.to_ascii_lowercase();
    if raw.contains("GRIMOIRE_ERR_LIBRARY_LOCKED")
        || lower.contains(".library.lock")
        || lower.contains("already open")
        || lower.contains("another instance")
    {
        "Another Grimoire window is already using this library.".to_string()
    } else if raw.contains("GRIMOIRE_ERR_UNSUPPORTED_DB_VERSION") {
        "This library was created by a newer version of Grimoire. Update Grimoire to open it.".to_string()
    } else if raw.contains("GRIMOIRE_ERR_LIBRARY_CORRUPT") {
        "Your Grimoire library files could not be opened. Open the data folder to inspect them or restore a backup.".to_string()
    } else if !was_ready {
        "The Grimoire engine stopped before finishing startup.".to_string()
    } else {
        "Grimoire engine stopped unexpectedly.".to_string()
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

/// Colon-separated environment variables that AppImage's `AppRun` / `linuxdeploy-plugin-gtk.sh`
/// prepend `$APPDIR` paths to for the GTK/WebKit shell. Inheriting them in the bundled JRE causes
/// glibc (`LD_LIBRARY_PATH` > `DT_RUNPATH`) and host GLib/GIO (`-Djava.net.useSystemProxies=true`)
/// to load mismatched or duplicate shared libraries from `$APPDIR/usr/lib`.
#[cfg(any(target_os = "linux", test))]
const APPIMAGE_PATH_LIST_ENV: [&str; 10] = [
    "LD_LIBRARY_PATH",
    "PATH",
    "GSETTINGS_SCHEMA_DIR",
    "GI_TYPELIB_PATH",
    "XDG_DATA_DIRS",
    "QT_PLUGIN_PATH",
    "GST_PLUGIN_SYSTEM_PATH",
    "GST_PLUGIN_SYSTEM_PATH_1_0",
    "PERLLIB",
    "PYTHONPATH",
];

/// Single-path environment variables that AppImage's `AppRun` hooks point inside `$APPDIR`.
#[cfg(any(target_os = "linux", test))]
const APPIMAGE_SINGLE_PATH_ENV: [&str; 7] = [
    "GIO_MODULE_DIR",
    "GTK_DATA_PREFIX",
    "GTK_EXE_PREFIX",
    "GTK_PATH",
    "GTK_IM_MODULE_FILE",
    "GDK_PIXBUF_MODULE_FILE",
    "PYTHONHOME",
];

#[cfg(any(target_os = "linux", test))]
#[derive(Debug, PartialEq, Eq)]
enum EnvUpdate {
    Set(String),
    Remove,
}

#[cfg(any(target_os = "linux", test))]
fn normalize_posix_path(path: &str) -> Option<Vec<&str>> {
    if !path.starts_with('/') {
        return None;
    }
    let mut parts = Vec::new();
    for segment in path.split('/') {
        match segment {
            "" | "." => {}
            ".." => {
                parts.pop();
            }
            other => parts.push(other),
        }
    }
    Some(parts)
}

#[cfg(any(target_os = "linux", test))]
fn is_under_appdir(candidate: &str, appdir_parts: &[&str]) -> bool {
    let Some(parts) = normalize_posix_path(candidate) else {
        return false;
    };
    parts.len() >= appdir_parts.len() && parts[..appdir_parts.len()] == *appdir_parts
}

/// Computes environment updates that strip `$APPDIR`-rooted AppImage overrides before launching
/// the bundled JRE subprocess, while leaving non-AppImage entries untouched.
#[cfg(any(target_os = "linux", test))]
fn sanitize_appimage_env<I, K, V>(env: I) -> Vec<(String, EnvUpdate)>
where
    I: IntoIterator<Item = (K, V)>,
    K: Into<String>,
    V: Into<String>,
{
    let vars: HashMap<String, String> = env
        .into_iter()
        .map(|(k, v)| (k.into(), v.into()))
        .collect();
    let Some(appdir) = vars.get("APPDIR") else {
        return Vec::new();
    };
    let Some(appdir_parts) = normalize_posix_path(appdir) else {
        return Vec::new();
    };
    // Never treat filesystem root "/" as an AppImage prefix.
    if appdir_parts.is_empty() {
        return Vec::new();
    }

    let mut updates = Vec::new();
    for &name in &APPIMAGE_PATH_LIST_ENV {
        let Some(value) = vars.get(name) else {
            continue;
        };
        let has_appdir = value.split(':').any(|entry| is_under_appdir(entry, &appdir_parts));
        if !has_appdir {
            continue;
        }
        // AppRun appends a trailing ':' when the original variable was empty; drop empty entries
        // too so glibc ld.so never searches cwd ($APPDIR/usr) via an empty LD_LIBRARY_PATH slot.
        let kept: Vec<&str> = value
            .split(':')
            .filter(|entry| !entry.is_empty() && !is_under_appdir(entry, &appdir_parts))
            .collect();
        if kept.is_empty() {
            updates.push((name.to_string(), EnvUpdate::Remove));
        } else {
            updates.push((name.to_string(), EnvUpdate::Set(kept.join(":"))));
        }
    }
    for &name in &APPIMAGE_SINGLE_PATH_ENV {
        let Some(value) = vars.get(name) else {
            continue;
        };
        if is_under_appdir(value, &appdir_parts) {
            updates.push((name.to_string(), EnvUpdate::Remove));
        }
    }
    updates
}

#[cfg(any(target_os = "linux", test))]
fn apply_env_updates(cmd: &mut Command, updates: Vec<(String, EnvUpdate)>) {
    for (name, update) in updates {
        match update {
            EnvUpdate::Set(value) => {
                cmd.env(name, value);
            }
            EnvUpdate::Remove => {
                cmd.env_remove(name);
            }
        }
    }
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

fn bundled_java_candidates(resource_dir: Option<&PathBuf>, exe_name: &str) -> Vec<PathBuf> {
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
    candidates
}

fn resolve_java_bin_from(
    custom_bin: Option<&str>,
    candidates: &[PathBuf],
    allow_path_fallback: bool,
    exe_name: &str,
) -> Result<PathBuf, String> {
    if let Some(custom) = custom_bin.map(str::trim).filter(|s| !s.is_empty()) {
        return Ok(PathBuf::from(custom));
    }
    for candidate in candidates {
        if candidate.is_file() {
            return Ok(candidate.clone());
        }
    }
    if allow_path_fallback {
        Ok(PathBuf::from(exe_name))
    } else {
        Err(
            "The bundled Java runtime is missing. Your antivirus software may have quarantined it — reinstall Grimoire to restore it."
                .into(),
        )
    }
}

fn resolve_java_bin(resource_dir: Option<&PathBuf>) -> Result<PathBuf, String> {
    let custom = std::env::var("GRIMOIRE_JAVA_BIN").ok();
    let exe_name = if cfg!(target_os = "windows") {
        "java.exe"
    } else {
        "java"
    };
    let candidates = bundled_java_candidates(resource_dir, exe_name);
    resolve_java_bin_from(
        custom.as_deref(),
        &candidates,
        cfg!(debug_assertions),
        exe_name,
    )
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

    #[test]
    fn appimage_env_sanitization_strips_appdir_and_preserves_host_entries() {
        let appdir = "/tmp/.mount_Grimoi123456";
        let env = [
            ("APPDIR", appdir),
            (
                "LD_LIBRARY_PATH",
                "/tmp/.mount_Grimoi123456/usr/lib/:/tmp/.mount_Grimoi123456/usr/lib/x86_64-linux-gnu/:",
            ),
            ("GIO_MODULE_DIR", "/tmp/.mount_Grimoi123456//usr/lib/gio/modules"),
            (
                "GSETTINGS_SCHEMA_DIR",
                "/tmp/.mount_Grimoi123456/usr/share/glib-2.0/schemas/:/tmp/.mount_Grimoi123456//usr/share/glib-2.0/schemas",
            ),
            (
                "XDG_DATA_DIRS",
                "/tmp/.mount_Grimoi123456/usr/share/:/tmp/.mount_Grimoi123456/usr/share:/usr/share:/usr/local/share/",
            ),
            ("PATH", "/tmp/.mount_Grimoi123456/usr/bin/:/usr/local/bin:/usr/bin"),
            ("GTK_DATA_PREFIX", "/tmp/.mount_Grimoi123456"),
            ("PYTHONHOME", "/tmp/.mount_Grimoi123456/usr/"),
            ("UNRELATED", "/tmp/.mount_Grimoi123456/keep-me"),
        ];

        let updates = sanitize_appimage_env(env);
        let by_key: HashMap<_, _> = updates.iter().map(|(k, v)| (k.as_str(), v)).collect();

        assert_eq!(by_key.get("LD_LIBRARY_PATH"), Some(&&EnvUpdate::Remove));
        assert_eq!(by_key.get("GIO_MODULE_DIR"), Some(&&EnvUpdate::Remove));
        assert_eq!(by_key.get("GSETTINGS_SCHEMA_DIR"), Some(&&EnvUpdate::Remove));
        assert_eq!(by_key.get("GTK_DATA_PREFIX"), Some(&&EnvUpdate::Remove));
        assert_eq!(by_key.get("PYTHONHOME"), Some(&&EnvUpdate::Remove));
        assert_eq!(
            by_key.get("XDG_DATA_DIRS"),
            Some(&&EnvUpdate::Set("/usr/share:/usr/local/share/".into()))
        );
        assert_eq!(
            by_key.get("PATH"),
            Some(&&EnvUpdate::Set("/usr/local/bin:/usr/bin".into()))
        );
        assert!(!by_key.contains_key("UNRELATED"));

        let mut cmd = java_command(Path::new("java"), "lib/*");
        apply_env_updates(&mut cmd, updates);
        let cmd_envs: HashMap<_, _> = cmd
            .get_envs()
            .map(|(k, v)| (k.to_str().unwrap().to_string(), v.map(|val| val.to_str().unwrap().to_string())))
            .collect();
        assert_eq!(cmd_envs.get("LD_LIBRARY_PATH"), Some(&None));
        assert_eq!(cmd_envs.get("GIO_MODULE_DIR"), Some(&None));
        assert_eq!(
            cmd_envs.get("XDG_DATA_DIRS"),
            Some(&Some("/usr/share:/usr/local/share/".to_string()))
        );
    }

    #[test]
    fn appimage_env_sanitization_keeps_custom_ld_library_path_and_sibling_prefixes() {
        let env = [
            ("APPDIR", "/tmp/appdir/"),
            (
                "LD_LIBRARY_PATH",
                "/tmp/appdir/usr/lib/:/tmp/appdir/sub/../lib:/opt/custom/lib:/tmp/appdir-other/lib",
            ),
            ("GIO_MODULE_DIR", "/tmp/appdir-other/gio/modules"),
            ("QT_PLUGIN_PATH", "/usr/lib/qt5/plugins"),
        ];

        let updates = sanitize_appimage_env(env);
        assert_eq!(
            updates,
            vec![(
                "LD_LIBRARY_PATH".to_string(),
                EnvUpdate::Set("/opt/custom/lib:/tmp/appdir-other/lib".to_string())
            )]
        );
    }

    #[test]
    fn appimage_env_sanitization_is_noop_without_valid_appdir() {
        assert!(sanitize_appimage_env([("LD_LIBRARY_PATH", "/usr/lib")]).is_empty());
        assert!(sanitize_appimage_env([("APPDIR", ""), ("LD_LIBRARY_PATH", "/usr/lib")]).is_empty());
        assert!(sanitize_appimage_env([("APPDIR", "/"), ("LD_LIBRARY_PATH", "/usr/lib")]).is_empty());
        assert!(sanitize_appimage_env([("APPDIR", "relative/appdir"), ("LD_LIBRARY_PATH", "relative/appdir/lib")]).is_empty());
    }

    #[test]
    fn lossy_line_reader_drains_past_invalid_utf8_and_caps_long_lines() {
        let raw: &[u8] = b"first \xff\xfe bad\r\nsecond valid\n\x80mid\x81line\nlast without newline";
        let mut reader = BufReader::new(raw);
        let mut buf = Vec::new();
        let mut lines = Vec::new();
        while let Ok(Some(line)) = read_lossy_line(&mut reader, &mut buf, None) {
            lines.push(line);
        }
        assert_eq!(lines.len(), 4);
        assert!(lines[0].starts_with("first "));
        assert!(lines[0].ends_with(" bad"));
        assert!(lines[0].contains('\u{FFFD}'));
        assert_eq!(lines[1], "second valid");
        assert!(lines[2].contains("mid"));
        assert!(lines[2].contains("line"));
        assert_eq!(lines[3], "last without newline");

        // Line capping drains the excess bytes on a huge line and still yields the next line cleanly.
        let mut long_input = vec![b'a'; 128];
        long_input.extend_from_slice(b"\nafter-long\n");
        let mut capped_reader = BufReader::new(long_input.as_slice());
        let first = read_lossy_line(&mut capped_reader, &mut buf, Some(16))
            .unwrap()
            .unwrap();
        let second = read_lossy_line(&mut capped_reader, &mut buf, Some(16))
            .unwrap()
            .unwrap();
        assert_eq!(first.len(), 16);
        assert_eq!(second, "after-long");
        assert_eq!(
            read_lossy_line(&mut capped_reader, &mut buf, Some(16)).unwrap(),
            None
        );
    }

    #[test]
    fn exit_summary_matches_structured_startup_markers() {
        assert_eq!(
            classify_exit_summary(
                Some("GRIMOIRE_ERR_LIBRARY_LOCKED\nUncaught JVM failure (java.io.IOException)"),
                false
            ),
            "Another Grimoire window is already using this library."
        );
        assert!(classify_exit_summary(
            Some("GRIMOIRE_ERR_UNSUPPORTED_DB_VERSION\nUncaught JVM failure (java.lang.IllegalArgumentException)"),
            false
        )
        .contains("newer version"));
        assert!(classify_exit_summary(
            Some("GRIMOIRE_ERR_LIBRARY_CORRUPT\nUncaught JVM failure (java.io.IOException)"),
            false
        )
        .contains("data folder"));
        assert_eq!(
            classify_exit_summary(Some("Uncaught JVM failure (java.lang.RuntimeException)"), false),
            "The Grimoire engine stopped before finishing startup."
        );
        assert_eq!(
            classify_exit_summary(Some("Uncaught JVM failure (java.lang.RuntimeException)"), true),
            "Grimoire engine stopped unexpectedly."
        );
    }

    #[test]
    fn rolling_sidecar_log_writes_timestamps_and_rotates_on_size_cap() {
        let unique = format!(
            "grimoire-sidecar-log-test-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap_or_default()
                .as_nanos()
        );
        let dir = std::env::temp_dir().join(unique);
        let log_path = dir.join("sidecar.log");
        let log = SidecarLog::new(log_path.clone(), 120);

        log.append("[sidecar] starting java");
        log.append("[sidecar] ready");
        let first_contents = fs::read_to_string(&log_path).unwrap();
        assert!(first_contents.contains("[sidecar] starting java"));
        assert!(first_contents.contains("[sidecar] ready"));
        assert!(first_contents.contains("T") && first_contents.contains("Z "));

        // Exceed the 120-byte cap to trigger rotation to sidecar.log.1.
        log.append("[sidecar] third line long enough to force rotation cleanly");
        log.append("[sidecar] fourth line after rotation");
        let rotated_path = log.rotated_path();
        assert!(rotated_path.is_file(), "expected rotated log file");
        let current_contents = fs::read_to_string(&log_path).unwrap();
        assert!(current_contents.contains("fourth line after rotation"));
        assert!(fs::metadata(&log_path).unwrap().len() <= 120);

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn java_bin_resolution_fails_fast_in_release_and_falls_back_in_debug() {
        let unique = format!(
            "grimoire-java-bin-test-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap_or_default()
                .as_nanos()
        );
        let dir = std::env::temp_dir().join(unique);
        fs::create_dir_all(&dir).unwrap();
        let bundled = dir.join("java");
        fs::write(&bundled, b"fake").unwrap();
        let missing = dir.join("missing-java");

        // Explicit override wins in both debug and release modes.
        assert_eq!(
            resolve_java_bin_from(Some("/custom/java"), std::slice::from_ref(&missing), false, "java").unwrap(),
            PathBuf::from("/custom/java")
        );

        // Bundled runtime wins when present.
        assert_eq!(
            resolve_java_bin_from(None, &[missing.clone(), bundled.clone()], false, "java").unwrap(),
            bundled
        );

        // Debug mode allows PATH fallback when bundled JRE is absent.
        assert_eq!(
            resolve_java_bin_from(None, std::slice::from_ref(&missing), true, "java.exe").unwrap(),
            PathBuf::from("java.exe")
        );

        // Release mode fails fast with an actionable antivirus / reinstall message.
        let err = resolve_java_bin_from(None, std::slice::from_ref(&missing), false, "java.exe").unwrap_err();
        assert!(err.contains("bundled Java runtime"), "unexpected error: {err}");
        assert!(err.contains("antivirus") || err.contains("reinstall"), "unexpected error: {err}");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn startup_phase_serializes_to_expected_wire_names() {
        assert_eq!(serde_json::to_value(StartupPhase::Spawning).unwrap(), json!("spawning"));
        assert_eq!(serde_json::to_value(StartupPhase::WaitingReady).unwrap(), json!("waiting_ready"));
        assert_eq!(
            serde_json::to_value(StartupPhase::WaitingInitialState).unwrap(),
            json!("waiting_initial_state")
        );
        assert_eq!(serde_json::to_value(StartupPhase::Running).unwrap(), json!("running"));
        assert_eq!(serde_json::to_value(StartupPhase::Exited).unwrap(), json!("exited"));
        assert_eq!(serde_json::to_value(StartupPhase::TimedOut).unwrap(), json!("timed_out"));
    }

    #[cfg(target_os = "windows")]
    #[test]
    fn windows_job_object_assigns_child_process_cleanly() {
        #[cfg(target_pointer_width = "64")]
        assert_eq!(
            std::mem::size_of::<windows_job::JobObjectExtendedLimitInformation>(),
            144
        );
        let mut child = Command::new("cmd")
            .args(["/C", "exit", "0"])
            .creation_flags(CREATE_NO_WINDOW)
            .spawn()
            .unwrap();
        let job = windows_job::ChildJob::assign(&child).unwrap();
        let _ = child.wait();
        drop(job);
    }
}
