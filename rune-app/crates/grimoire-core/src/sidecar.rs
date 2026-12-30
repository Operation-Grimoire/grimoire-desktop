use crate::{
    ReaderState,
    rpc::{Incoming, Rpc},
};
use serde::Serialize;
#[cfg(test)]
use serde_json::json;
use std::collections::VecDeque;
use std::fs::{self, OpenOptions};
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tokio::sync::watch;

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
pub struct StartupState {
    pub generation: u64,
    pub ready: bool,
    pub cover_base_url: Option<String>,
    pub host_api: Option<String>,
    pub data_dir: Option<String>,
    pub state: Option<Arc<ReaderState>>,
    /// Retain transitions that a coalescing watch receiver might otherwise miss.
    pub last_failure: Option<String>,
    pub failure_seq: u64,
    pub busy_seq: u64,
    pub stale: bool,
    pub slow: bool,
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
    if let Ok(dir) = std::env::var("GRIMOIRE_DATA_DIR")
        && !dir.trim().is_empty()
    {
        return Some(PathBuf::from(dir));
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
        if let Ok(mut file) = OpenOptions::new()
            .create(true)
            .append(true)
            .open(&self.path)
        {
            let _ = file.write_all(entry.as_bytes());
        }
    }
}

fn format_utc_timestamp(now: SystemTime) -> String {
    let secs = now.duration_since(UNIX_EPOCH).unwrap_or_default().as_secs();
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
    unsafe extern "system" {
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

const SLOW_START: Duration = Duration::from_secs(10);

struct Process {
    child: Child,
    rpc: Arc<Rpc>,
    stopping: Arc<AtomicBool>,
    #[cfg(windows)]
    _job: Option<windows_job::ChildJob>,
}

/// Owns exactly one JVM. Reader threads only own the per-generation RPC table and events.
pub struct SidecarManager {
    process: Mutex<Option<Process>>,
    events: watch::Sender<StartupState>,
    log: Arc<Mutex<Option<SidecarLog>>>,
}

impl SidecarManager {
    pub fn spawn() -> Arc<Self> {
        let log =
            default_data_dir().map(|dir| SidecarLog::new(dir.join("sidecar.log"), MAX_LOG_BYTES));
        let manager = Arc::new(Self::new(log));
        let _ = manager.restart();
        manager
    }

    fn new(log: Option<SidecarLog>) -> Self {
        Self {
            process: Mutex::new(None),
            events: watch::channel(StartupState::default()).0,
            log: Arc::new(Mutex::new(log)),
        }
    }

    pub fn subscribe(&self) -> watch::Receiver<StartupState> {
        self.events.subscribe()
    }
    pub fn snapshot(&self) -> StartupState {
        self.events.borrow().clone()
    }

    fn log(&self, line: &str) {
        append_log(&self.log, line)
    }

    pub fn restart(&self) -> Result<(), String> {
        self.launch(|| self.command())
    }

    fn launch(&self, command: impl FnOnce() -> Result<Command, String>) -> Result<(), String> {
        let mut process = self.process.lock().unwrap();
        let previous = self.snapshot();
        let generation = previous.generation + 1;
        self.events.send_replace(StartupState {
            generation,
            data_dir: default_data_dir().map(|p| p.to_string_lossy().into_owned()),
            ..Default::default()
        });
        if let Some(old) = process.take() {
            self.stop(
                old,
                if previous.state.is_some() {
                    SHUTDOWN_WAIT
                } else {
                    HUNG_RESTART_SHUTDOWN_WAIT
                },
            );
        }
        match command().and_then(|cmd| self.start(cmd, generation)) {
            Ok(new) => {
                *process = Some(new);
                Ok(())
            }
            Err(e) => {
                self.log(&format!("[sidecar] startup failed: {e}"));
                self.events.send_modify(|s| {
                    s.startup_phase = StartupPhase::Exited;
                    s.exited = true;
                    s.startup_error = Some(e.clone());
                });
                Err(e)
            }
        }
    }

    fn command(&self) -> Result<Command, String> {
        let resource_dir = std::env::current_exe().ok().and_then(|path| {
            let dir = dunce::simplified(&path).parent()?;
            Some(if cfg!(target_os = "macos") {
                dir.parent()?.join("Resources")
            } else if cfg!(target_os = "linux") {
                dir.parent()?.join("lib/grimoire-desktop")
            } else {
                dir.to_owned()
            })
        });
        let lib_dir = resolve_sidecar_lib_dir(resource_dir.as_deref())?;
        let classpath = format!("{}/*", lib_dir.to_string_lossy());
        let java_bin = resolve_java_bin(resource_dir.as_deref())?;

        // scripts/smoke-app.mjs reads the starting, ready and exited lines.
        self.log(&format!("[sidecar] starting {}", java_bin.display()));
        let mut cmd = java_command(&java_bin, &classpath);
        #[cfg(target_os = "linux")]
        apply_env_updates(
            &mut cmd,
            sanitize_appimage_env(
                std::env::vars_os()
                    .filter_map(|(k, v)| Some((k.into_string().ok()?, v.into_string().ok()?))),
            ),
        );
        cmd.arg("--chapter-protocol").arg("1");
        cmd.arg("--app-version").arg(crate::APP_VERSION);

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

        Ok(cmd)
    }

    fn start(&self, mut cmd: Command, generation: u64) -> Result<Process, String> {
        let mut child = cmd
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .map_err(|e| format!("Failed to start JVM sidecar: {e}"))?;
        #[cfg(windows)]
        let job = windows_job::ChildJob::assign(&child)
            .map_err(|e| self.log(&format!("[sidecar] job object unavailable: {e}")))
            .ok();
        let stdout = child.stdout.take().unwrap();
        let stderr = child.stderr.take().unwrap();
        let rpc = Rpc::connect(child.stdin.take().unwrap());
        let stopping = Arc::new(AtomicBool::new(false));
        let proc = Process {
            child,
            rpc: rpc.clone(),
            stopping: stopping.clone(),
            #[cfg(windows)]
            _job: job,
        };
        self.events
            .send_modify(|s| s.startup_phase = StartupPhase::WaitingReady);

        let tail = Arc::new(Mutex::new(VecDeque::new()));
        let stderr_tail = tail.clone();
        let log = self.log.clone();
        std::thread::spawn(move || {
            let mut input = BufReader::new(stderr);
            let mut buf = Vec::new();
            while let Ok(Some(line)) =
                read_lossy_line(&mut input, &mut buf, Some(MAX_STDERR_LINE_BYTES))
            {
                append_log(&log, &format!("[sidecar] {line}"));
                remember(&stderr_tail, line);
            }
        });
        let events = self.events.clone();
        let watchdog_tail = tail.clone();
        std::thread::spawn(move || {
            for (wait, elapsed) in [
                (SLOW_START, SLOW_START),
                (STARTUP_TIMEOUT - SLOW_START, STARTUP_TIMEOUT),
            ] {
                std::thread::sleep(wait);
                if !events.send_if_modified(|s| s.watchdog(generation, elapsed, &watchdog_tail)) {
                    break;
                }
            }
        });
        let events = self.events.clone();
        let log = self.log.clone();
        std::thread::spawn(move || {
            let mut input = BufReader::new(stdout);
            let mut buf = Vec::new();
            while let Ok(Some(line)) = read_lossy_line(&mut input, &mut buf, None) {
                if stopping.load(Ordering::Acquire) {
                    break;
                }
                if line.trim().is_empty() {
                    continue;
                }
                match serde_json::from_str::<Incoming>(&line) {
                    Ok(Incoming::Ready {
                        cover_base_url,
                        host_api,
                        data_dir,
                    }) => {
                        append_log(&log, "[sidecar] ready");
                        events.send_if_modified(|s| {
                            if s.generation != generation {
                                return false;
                            }
                            s.ready = true;
                            s.cover_base_url = cover_base_url;
                            s.host_api = host_api;
                            if data_dir.is_some() {
                                s.data_dir = data_dir;
                            }
                            if !matches!(
                                s.startup_phase,
                                StartupPhase::TimedOut | StartupPhase::Running
                            ) {
                                s.startup_phase = StartupPhase::WaitingInitialState;
                            }
                            true
                        });
                    }
                    Ok(Incoming::State { state }) => {
                        events.send_if_modified(|s| {
                            if s.generation != generation {
                                return false;
                            }
                            if s.state.is_none() {
                                append_log(&log, "[sidecar] first_state");
                            }
                            s.observe_state(state);
                            s.slow = false;
                            s.startup_phase = StartupPhase::Running;
                            s.error_details = None;
                            true
                        });
                    }
                    Ok(Incoming::Response {
                        id,
                        ok,
                        result,
                        error,
                    }) => rpc.resolve(id, ok, result, error),
                    Err(e) => {
                        if line.trim_start().starts_with('{') {
                            events.send_if_modified(|s| {
                                if s.generation != generation || s.stale {
                                    return false;
                                }
                                s.stale = true;
                                true
                            });
                        }
                        // A malformed snapshot may contain personal data. Log only the codec error.
                        let detail = if line.trim_start().starts_with('{') {
                            format!("Invalid sidecar packet: {e}")
                        } else {
                            line.chars().take(MAX_NON_JSON_STDOUT_LOG_CHARS).collect()
                        };
                        append_log(&log, &format!("[sidecar][stdout] {detail}"));
                        remember(&tail, detail);
                    }
                }
            }
            rpc.close();
            if stopping.load(Ordering::Acquire) {
                return;
            }
            std::thread::sleep(Duration::from_millis(80));
            events.send_if_modified(|s| {
                if s.generation != generation || stopping.load(Ordering::Acquire) {
                    return false;
                }
                s.stderr_tail = tail.lock().unwrap().iter().cloned().collect();
                s.error_details = (!s.stderr_tail.is_empty()).then(|| s.stderr_tail.join("\n"));
                let summary = classify_exit_summary(s.error_details.as_deref(), s.ready);
                append_log(&log, &format!("[sidecar] exited: {summary}"));
                if s.ready {
                    s.exit_error = Some(summary)
                } else {
                    s.startup_error = Some(summary)
                }
                s.ready = false;
                s.exited = true;
                s.startup_phase = StartupPhase::Exited;
                true
            });
        });
        Ok(proc)
    }
    pub fn rpc(&self) -> Result<Arc<Rpc>, String> {
        self.process
            .lock()
            .unwrap()
            .as_ref()
            .map(|p| p.rpc.clone())
            .ok_or_else(|| "Grimoire engine is not running".into())
    }
    pub fn process_id(&self) -> Option<u32> {
        self.process.lock().unwrap().as_ref().map(|p| p.child.id())
    }

    pub fn shutdown(&self) {
        let mut process = self.process.lock().unwrap();
        if let Some(proc) = process.take() {
            self.stop(proc, SHUTDOWN_WAIT);
        }
    }
    fn stop(&self, mut proc: Process, wait: Duration) {
        proc.stopping.store(true, Ordering::Release);
        proc.rpc.close();
        if !exits_within(&mut proc.child, wait) {
            self.log("[sidecar] did not stop in time");
        }
    }
}
impl Drop for SidecarManager {
    fn drop(&mut self) {
        self.shutdown();
    }
}

type Tail = Mutex<VecDeque<String>>;
fn remember(tail: &Tail, line: String) {
    let mut lines = tail.lock().unwrap();
    if lines.len() == MAX_STDERR_LINES {
        lines.pop_front();
    }
    lines.push_back(line);
}
fn append_log(log: &Mutex<Option<SidecarLog>>, line: &str) {
    if let Some(l) = log.lock().unwrap().as_ref() {
        l.append(line);
    }
}
impl StartupState {
    fn observe_state(&mut self, state: Arc<ReaderState>) {
        if state.busy && !self.state.as_ref().is_some_and(|m| m.busy) {
            self.busy_seq += 1;
        }
        if let Some(message) = &state.error
            && self.state.as_ref().and_then(|m| m.error.as_ref()) != Some(message)
        {
            self.last_failure = Some(message.clone());
            self.failure_seq += 1;
        }
        self.stale = false;
        self.state = Some(state);
    }

    fn watchdog(&mut self, generation: u64, elapsed: Duration, tail: &Tail) -> bool {
        if self.generation != generation
            || self.exited
            || self.state.is_some()
            || elapsed < SLOW_START
        {
            return false;
        }
        self.slow = true;
        self.stderr_tail = tail.lock().unwrap().iter().cloned().collect();
        if elapsed >= STARTUP_TIMEOUT {
            self.error_details = Some(format!(
                "Startup stage: {}\n{}",
                self.startup_phase.label(),
                self.stderr_tail.join("\n")
            ));
            self.startup_phase = StartupPhase::TimedOut;
        }
        true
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
        "This library was created by a newer version of Grimoire. Update Grimoire to open it."
            .to_string()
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
const JVM_OPTIONS: [&str; 3] = [
    "-Djava.awt.headless=true",
    "-Djava.net.useSystemProxies=true",
    "-Djava.net.preferIPv6Addresses=system",
];

/// Starts the engine's main class; what follows are its own arguments.
fn java_command(java_bin: &Path, classpath: &str) -> Command {
    let mut cmd = Command::new(java_bin);
    cmd.args(JVM_OPTIONS)
        .arg("-cp")
        .arg(classpath)
        .arg("io.grimoire.desktop.DaemonMainKt");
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
    let vars: std::collections::HashMap<String, String> =
        env.into_iter().map(|(k, v)| (k.into(), v.into())).collect();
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
        let has_appdir = value
            .split(':')
            .any(|entry| is_under_appdir(entry, &appdir_parts));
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

fn bundled_java_candidates(resource_dir: Option<&Path>, exe_name: &str) -> Vec<PathBuf> {
    let mut candidates = Vec::new();
    if let Some(res) = resource_dir {
        candidates.push(res.join("resources").join("jre").join("bin").join(exe_name));
        candidates.push(res.join("jre").join("bin").join(exe_name));
    }
    if let Ok(exe) = std::env::current_exe()
        && let Some(dir) = exe.parent()
    {
        candidates.push(dir.join("resources").join("jre").join("bin").join(exe_name));
        candidates.push(dir.join("jre").join("bin").join(exe_name));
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

fn resolve_java_bin(resource_dir: Option<&Path>) -> Result<PathBuf, String> {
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

fn resolve_sidecar_lib_dir(resource_dir: Option<&Path>) -> Result<PathBuf, String> {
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
    let exe = std::env::current_exe().ok();
    let parent = exe.as_deref().and_then(Path::parent);
    if let Some(dir) = parent {
        candidates.push(dir.join("resources/sidecar/lib"));
        candidates.push(dir.join("sidecar/lib"));
    }
    if cfg!(debug_assertions) {
        let cwd = std::env::current_dir().ok();
        for dir in parent.into_iter().chain(cwd.as_deref()) {
            for ancestor in dir.ancestors().take(5) {
                let install = ancestor.join("sidecar/build/install");
                candidates.push(install.join("grimoire-sidecar/lib"));
                candidates.push(install.join("sidecar/lib"));
            }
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
    use std::collections::HashMap;

    #[test]
    fn coalescing_preserves_async_failure_and_busy_cycle() {
        let mut s = StartupState::default();
        for (busy, error) in [(true, None), (false, Some("failed")), (false, None)] {
            s.observe_state(Arc::new(ReaderState {
                busy,
                error: error.map(String::from),
                ..Default::default()
            }));
        }
        assert_eq!((s.busy_seq, s.failure_seq), (1, 1));
        assert_eq!(s.last_failure.as_deref(), Some("failed"));
        assert!(
            serde_json::from_str::<Incoming>(r#"{"type":"state","state":{"view":"INVALID"}}"#)
                .is_err()
        );
        s.stale = true;
        s.observe_state(Default::default());
        assert!(!s.stale);
    }

    #[test]
    fn the_engine_uses_the_systems_proxy_and_address_order() {
        let cmd = java_command(Path::new("java"), "lib/*");
        let args: Vec<_> = cmd.get_args().map(|arg| arg.to_str().unwrap()).collect();
        let main = args
            .iter()
            .position(|arg| *arg == "io.grimoire.desktop.DaemonMainKt")
            .unwrap();
        // After the main class they would be the engine's arguments, and Java would not see them.
        for option in [
            "-Djava.awt.headless=true",
            "-Djava.net.useSystemProxies=true",
            "-Djava.net.preferIPv6Addresses=system",
        ] {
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
            (
                "GIO_MODULE_DIR",
                "/tmp/.mount_Grimoi123456//usr/lib/gio/modules",
            ),
            (
                "GSETTINGS_SCHEMA_DIR",
                "/tmp/.mount_Grimoi123456/usr/share/glib-2.0/schemas/:/tmp/.mount_Grimoi123456//usr/share/glib-2.0/schemas",
            ),
            (
                "XDG_DATA_DIRS",
                "/tmp/.mount_Grimoi123456/usr/share/:/tmp/.mount_Grimoi123456/usr/share:/usr/share:/usr/local/share/",
            ),
            (
                "PATH",
                "/tmp/.mount_Grimoi123456/usr/bin/:/usr/local/bin:/usr/bin",
            ),
            ("GTK_DATA_PREFIX", "/tmp/.mount_Grimoi123456"),
            ("PYTHONHOME", "/tmp/.mount_Grimoi123456/usr/"),
            ("UNRELATED", "/tmp/.mount_Grimoi123456/keep-me"),
        ];

        let updates = sanitize_appimage_env(env);
        let by_key: HashMap<_, _> = updates.iter().map(|(k, v)| (k.as_str(), v)).collect();

        assert_eq!(by_key.get("LD_LIBRARY_PATH"), Some(&&EnvUpdate::Remove));
        assert_eq!(by_key.get("GIO_MODULE_DIR"), Some(&&EnvUpdate::Remove));
        assert_eq!(
            by_key.get("GSETTINGS_SCHEMA_DIR"),
            Some(&&EnvUpdate::Remove)
        );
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
            .map(|(k, v)| {
                (
                    k.to_str().unwrap().to_string(),
                    v.map(|val| val.to_str().unwrap().to_string()),
                )
            })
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
        assert!(
            sanitize_appimage_env([("APPDIR", ""), ("LD_LIBRARY_PATH", "/usr/lib")]).is_empty()
        );
        assert!(
            sanitize_appimage_env([("APPDIR", "/"), ("LD_LIBRARY_PATH", "/usr/lib")]).is_empty()
        );
        assert!(
            sanitize_appimage_env([
                ("APPDIR", "relative/appdir"),
                ("LD_LIBRARY_PATH", "relative/appdir/lib")
            ])
            .is_empty()
        );
    }

    #[test]
    fn lossy_line_reader_drains_past_invalid_utf8_and_caps_long_lines() {
        let raw: &[u8] =
            b"first \xff\xfe bad\r\nsecond valid\n\x80mid\x81line\nlast without newline";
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
        assert!(
            classify_exit_summary(
                Some("GRIMOIRE_ERR_LIBRARY_CORRUPT\nUncaught JVM failure (java.io.IOException)"),
                false
            )
            .contains("data folder")
        );
        assert_eq!(
            classify_exit_summary(
                Some("Uncaught JVM failure (java.lang.RuntimeException)"),
                false
            ),
            "The Grimoire engine stopped before finishing startup."
        );
        assert_eq!(
            classify_exit_summary(
                Some("Uncaught JVM failure (java.lang.RuntimeException)"),
                true
            ),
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
        assert!(first_contents.contains('T') && first_contents.contains("Z "));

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
            resolve_java_bin_from(
                Some("/custom/java"),
                std::slice::from_ref(&missing),
                false,
                "java"
            )
            .unwrap(),
            PathBuf::from("/custom/java")
        );

        // Bundled runtime wins when present.
        assert_eq!(
            resolve_java_bin_from(None, &[missing.clone(), bundled.clone()], false, "java")
                .unwrap(),
            bundled
        );

        // Debug mode allows PATH fallback when bundled JRE is absent.
        assert_eq!(
            resolve_java_bin_from(None, std::slice::from_ref(&missing), true, "java.exe").unwrap(),
            PathBuf::from("java.exe")
        );

        // Release mode fails fast with an actionable antivirus / reinstall message.
        let err = resolve_java_bin_from(None, std::slice::from_ref(&missing), false, "java.exe")
            .unwrap_err();
        assert!(
            err.contains("bundled Java runtime"),
            "unexpected error: {err}"
        );
        assert!(
            err.contains("antivirus") || err.contains("reinstall"),
            "unexpected error: {err}"
        );

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn startup_phase_serializes_to_expected_wire_names() {
        assert_eq!(
            serde_json::to_value(StartupPhase::Spawning).unwrap(),
            json!("spawning")
        );
        assert_eq!(
            serde_json::to_value(StartupPhase::WaitingReady).unwrap(),
            json!("waiting_ready")
        );
        assert_eq!(
            serde_json::to_value(StartupPhase::WaitingInitialState).unwrap(),
            json!("waiting_initial_state")
        );
        assert_eq!(
            serde_json::to_value(StartupPhase::Running).unwrap(),
            json!("running")
        );
        assert_eq!(
            serde_json::to_value(StartupPhase::Exited).unwrap(),
            json!("exited")
        );
        assert_eq!(
            serde_json::to_value(StartupPhase::TimedOut).unwrap(),
            json!("timed_out")
        );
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

#[cfg(test)]
mod lifecycle {
    use super::*;

    #[test]
    fn watchdog_ignores_stale_attempts_and_finished_startups() {
        let mut s = StartupState::default();
        let tail = Tail::default();
        assert!(!s.watchdog(0, Duration::from_secs(9), &tail));
        assert!(s.watchdog(0, Duration::from_secs(10), &tail));
        assert!(s.slow);
        assert!(!s.watchdog(1, STARTUP_TIMEOUT, &tail));
        remember(&tail, "stalled".into());
        assert!(s.watchdog(0, Duration::from_secs(30), &tail));
        assert_eq!(s.startup_phase, StartupPhase::TimedOut);
        assert_eq!(s.stderr_tail, ["stalled"]);
        s.state = Some(Arc::default());
        assert!(!s.watchdog(0, STARTUP_TIMEOUT, &tail));
    }
    #[cfg(unix)]
    #[tokio::test]
    async fn real_pipes_restart_and_graceful_shutdown() {
        let manager = SidecarManager::new(None);
        let mut events = manager.subscribe();
        assert!(manager.launch(|| Err("missing".into())).is_err());
        assert_eq!(manager.snapshot().startup_phase, StartupPhase::Exited);
        let cmd = || {
            let mut cmd = Command::new("sh");
            let state = json!({"type":"state","state":ReaderState::default()});
            cmd.env("MODEL", state.to_string()).args([
                "-c",
                r#"
echo '{"type":"ready","coverBaseUrl":"http://127.0.0.1:1234"}'
echo "$MODEL"
while read -r line; do
 case "$line" in
 *shutdown*) exit 0 ;;
 *showLibrary*) echo '{"type":"response","ok":true,"id":1}' ;;
 esac
done
"#,
            ]);
            Ok(cmd)
        };
        for _ in 0..2 {
            manager.launch(cmd).unwrap();
            tokio::time::timeout(
                Duration::from_secs(3),
                events.wait_for(|s| s.startup_phase == StartupPhase::Running),
            )
            .await
            .unwrap()
            .unwrap();
            assert!(manager.snapshot().ready);
            manager
                .rpc()
                .unwrap()
                .call(crate::Command::ShowLibrary)
                .await
                .unwrap();
        }
        assert_eq!(manager.snapshot().generation, 3);
        manager.shutdown();
        assert!(manager.rpc().is_err());
    }
}
