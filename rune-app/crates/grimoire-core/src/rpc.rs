//! Grimoire's line-delimited protocol. Commands generally acknowledge with no result.
//! The authoritative model arrives independently in a state push.
use crate::{ColorTheme, DesktopReaderSettings, ReaderState, ThemeMode};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    io::Write,
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
        mpsc,
    },
    time::Duration,
};
use tokio::sync::oneshot;

#[derive(Deserialize)]
#[serde(
    tag = "type",
    rename_all = "camelCase",
    rename_all_fields = "camelCase"
)]
pub(crate) enum Incoming {
    Ready {
        cover_base_url: Option<String>,
        host_api: Option<String>,
        data_dir: Option<String>,
    },
    State {
        state: Arc<ReaderState>,
    },
    Response {
        id: u64,
        ok: bool,
        #[serde(default)]
        result: Value,
        error: Option<String>,
    },
}

#[derive(Debug, Serialize)]
#[serde(
    tag = "method",
    content = "params",
    rename_all = "camelCase",
    rename_all_fields = "camelCase"
)]
pub enum Command {
    ShowLibrary,
    ShowUpdates,
    ShowHistory,
    ShowDownloads,
    ShowExtensions,
    ShowSettings,
    ShowBrowse {
        home: bool,
    },
    Back,
    Favorite,
    RefreshBook,
    ReadNext,
    ReadPrevious,
    MarkChaptersRead {
        chapter_urls: Vec<String>,
        read: bool,
    },
    DownloadChapters {
        chapter_urls: Vec<String>,
    },
    DeleteDownloads {
        chapter_urls: Vec<String>,
    },
    FlushPosition,
    Position {
        source_id: String,
        novel_url: String,
        chapter_url: String,
        paragraph: i64,
        offset: i64,
        progress: f64,
        recording: bool,
    },
    CreateCategory {
        name: String,
    },
    RenameCategory {
        id: i64,
        name: String,
    },
    DeleteCategory {
        id: i64,
    },
    SetBookCategory {
        source_id: String,
        novel_url: String,
        category_id: Option<i64>,
    },
    UpdateLibrary {
        category_id: Option<i64>,
    },
    CancelLibraryUpdate,
    ReadUpdate {
        id: i64,
    },
    MarkUpdatesRead {
        ids: Vec<i64>,
        read: bool,
    },
    DownloadUpdates {
        ids: Vec<i64>,
    },
    RemoveUpdates {
        ids: Vec<i64>,
    },
    ClearUpdates,
    RetryUpdateIssue {
        source_id: String,
        novel_url: String,
    },
    RetryAllUpdateIssues,
    DismissUpdateIssue {
        source_id: String,
        novel_url: String,
    },
    ClearUpdateIssues,
    #[serde(rename = "openSaved")]
    OpenSavedFromUpdates {
        source_id: String,
        novel_url: String,
        origin: crate::ViewName,
    },
    OpenHistoryBook {
        id: i64,
    },
    OpenBrowsedNovel {
        source_id: String,
        novel_url: String,
        title: String,
    },
    ReadHistory {
        id: i64,
    },
    RemoveHistory {
        id: i64,
    },
    ClearHistory,
    PauseDownloads {
        paused: bool,
    },
    SetDownloadConcurrency {
        count: i64,
    },
    RetryAllFailedDownloads,
    ClearFailedDownloads,
    CancelAllDownloads,
    CancelQueuedDownload {
        id: String,
    },
    RetryQueuedDownload {
        id: String,
    },
    OpenDownloadChapters {
        books: Vec<crate::DownloadTarget>,
    },
    OpenDownloadedBook {
        source_id: String,
        novel_url: String,
    },
    ReadDownload {
        source_id: String,
        novel_url: String,
        chapter_url: String,
    },
    CancelDownloads {
        targets: Vec<crate::DownloadTarget>,
        states: Vec<crate::DownloadChapterState>,
    },
    RetryDownloads {
        targets: Vec<crate::DownloadTarget>,
    },
    MoveDownloadsToTop {
        targets: Vec<crate::DownloadTarget>,
    },
    DeleteDownloaded {
        targets: Vec<crate::DownloadTarget>,
    },
    SetLibraryUpdateSettings(crate::LibraryUpdateSettings),
    SetAutoBackupSettings(crate::AutoBackupSettings),
    SetSyncExtensionsEnabled {
        enabled: bool,
    },
    OpenSourceSettings {
        source_id: String,
    },
    SetBrowseMode {
        mode: crate::BrowseMode,
    },
    Offline {
        offline: bool,
    },
    SetHistoryRecording {
        enabled: bool,
    },
    OpenSaved {
        source_id: String,
        novel_url: String,
    },
    Details {
        novel_url: String,
    },
    Read {
        chapter_url: String,
    },
    ListChapters {
        source_id: String,
        novel_url: String,
        retry: bool,
    },
    SelectSource {
        source_id: String,
        query: String,
    },
    Search {
        query: String,
    },
    Browse,
    LoadMore,
    SetThemeMode {
        theme_mode: ThemeMode,
    },
    SetColorTheme {
        color_theme: ColorTheme,
    },
    SetReaderSettings(DesktopReaderSettings),
    SyncCloudNow,
    StartCloudSignIn,
    CancelCloudSignIn,
    SignOutCloud,
    Download,
    ExportEpub {
        path: String,
    },
    BookLockerDownload {
        source_id: String,
        novel_url: String,
        open: bool,
    },
    BookLockerDelete {
        source_id: String,
        novel_url: String,
        expected_sha256: String,
    },
    BookLockerUploadAgain {
        source_id: String,
        novel_url: String,
    },
    InstallExtension {
        pkg: String,
        repository: String,
    },
    RemoveExtension {
        pkg: String,
    },
    RefreshRepositories,
    UpdateAllExtensions,
}

type Reply = Result<Value, String>;
type Pending = Mutex<HashMap<u64, oneshot::Sender<Reply>>>;

/// One per JVM generation. No writes on the caller's executor or window thread.
pub struct Rpc {
    tx: Mutex<Option<mpsc::SyncSender<String>>>,
    next: AtomicU64,
    pending: Arc<Pending>,
}

struct InFlight<'a>(&'a Pending, u64);
impl Drop for InFlight<'_> {
    fn drop(&mut self) {
        self.0.lock().unwrap().remove(&self.1);
    }
}

impl Rpc {
    pub(crate) fn connect(mut stdin: impl Write + Send + 'static) -> Arc<Self> {
        let (tx, rx) = mpsc::sync_channel::<String>(256);
        let pending = Arc::new(Pending::default());
        let replies = pending.clone();
        std::thread::spawn(move || {
            for line in rx {
                if writeln!(stdin, "{line}")
                    .and_then(|_| stdin.flush())
                    .is_err()
                {
                    break;
                }
            }
            let _ = writeln!(stdin, r#"{{"method":"shutdown"}}"#).and_then(|_| stdin.flush());
            replies.lock().unwrap().clear();
        });
        Arc::new(Self {
            tx: Mutex::new(Some(tx)),
            next: AtomicU64::new(1),
            pending,
        })
    }

    pub(crate) fn resolve(&self, id: u64, ok: bool, result: Value, error: Option<String>) {
        if let Some(tx) = self.pending.lock().unwrap().remove(&id) {
            let _ = tx.send(if ok {
                Ok(result)
            } else {
                Err(error.unwrap_or_else(|| "Unknown sidecar error".into()))
            });
        }
    }
    pub(crate) fn close(&self) {
        self.tx.lock().unwrap().take();
        self.pending.lock().unwrap().clear();
    }

    fn send(&self, packet: Value) -> Result<(), String> {
        self.tx
            .lock()
            .unwrap()
            .as_ref()
            .ok_or("Grimoire engine is not running")?
            .try_send(packet.to_string())
            .map_err(|e| format!("Cannot queue sidecar request: {e}"))
    }
    pub fn notify(&self, method: &str) -> Result<(), String> {
        self.send(json!({"method":method}))
    }

    /// Escape hatch for new JVM methods. Result type is the payload, not the response envelope.
    pub async fn query<T: DeserializeOwned>(
        &self,
        method: &str,
        params: impl Serialize,
    ) -> Result<T, String> {
        let id = self.next.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = oneshot::channel();
        self.pending.lock().unwrap().insert(id, tx);
        let _request = InFlight(&self.pending, id);
        let params = serde_json::to_value(params).map_err(|e| e.to_string())?;
        self.send(json!({"id":id,"method":method,"params":params}))?;
        let seconds = if method.starts_with("bookLocker") {
            600
        } else if method.starts_with("elevenLabs") {
            100
        } else {
            30
        };
        let result = tokio::time::timeout(Duration::from_secs(seconds), rx)
            .await
            .map_err(|_| "Request to Grimoire engine timed out")?
            .map_err(|_| "Grimoire engine closed before replying")??;
        serde_json::from_value(result).map_err(|e| e.to_string())
    }

    pub async fn call(&self, command: Command) -> Reply {
        let mut packet = serde_json::to_value(command).map_err(|e| e.to_string())?;
        let params = packet
            .get_mut("params")
            .map(Value::take)
            .unwrap_or_else(|| json!({}));
        self.query(packet["method"].as_str().unwrap(), params).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn wire_contract() {
        let command = Command::OpenSaved {
            source_id: "-9123456789012345678".into(),
            novel_url: "a".into(),
        };
        assert_eq!(
            serde_json::to_value(command).unwrap(),
            json!({"method":"openSaved","params":{"sourceId":"-9123456789012345678","novelUrl":"a"}})
        );
        assert!(matches!(
            serde_json::from_str::<Incoming>(r#"{"type":"response","id":3,"ok":true}"#).unwrap(),
            Incoming::Response {
                id: 3,
                result: Value::Null,
                ..
            }
        ));
        let v = json!({"type":"state","state":ReaderState::default()});
        assert!(matches!(
            serde_json::from_value::<Incoming>(v).unwrap(),
            Incoming::State { .. }
        ));
    }
    #[tokio::test]
    async fn multiplexes_out_of_order_errors_and_drains_on_exit() {
        let rpc = Rpc::connect(std::io::sink());
        let answer = async {
            rpc.resolve(2, false, Value::Null, Some("rejected".into()));
            rpc.resolve(1, true, json!(42), None);
            rpc.close();
        };
        let (first, second, third, ()) = tokio::join!(biased;
            rpc.query::<i32>("first",json!({})),
            rpc.call(Command::ShowLibrary),rpc.call(Command::ShowSettings),answer);
        assert_eq!(first, Ok(42));
        assert_eq!(second.unwrap_err(), "rejected");
        assert!(third.is_err());
        assert!(rpc.call(Command::Back).await.is_err());
        assert!(rpc.pending.lock().unwrap().is_empty());
    }
}
