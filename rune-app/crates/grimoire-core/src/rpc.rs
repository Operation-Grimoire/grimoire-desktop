//! Grimoire's line-delimited protocol. Commands generally acknowledge with no result.
//! The authoritative model arrives independently in a state push.
use crate::{ColorTheme, ReaderState, ThemeMode};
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
    time::{Duration, SystemTime, UNIX_EPOCH},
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

/// A PIN goes only into the wire payload, never command diagnostics.
#[derive(Serialize)]
#[serde(transparent)]
pub struct HiddenPin(String);

impl From<String> for HiddenPin {
    fn from(value: String) -> Self {
        Self(value)
    }
}

impl std::fmt::Debug for HiddenPin {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("[redacted]")
    }
}

pub type NovelRef = crate::BookRef;

#[derive(Debug, Serialize)]
#[serde(
    tag = "method",
    content = "params",
    rename_all = "camelCase",
    rename_all_fields = "camelCase"
)]
pub enum Command {
    ClearError,
    OpenSavedCopy {
        id: i64,
    },
    DeleteSavedCopy {
        id: i64,
    },
    ExportUpgrade {
        path: String,
    },
    DeleteUpgrade,
    ConfirmPartial,
    CancelPartial,
    AcknowledgeOmissions,
    SaveImage {
        path: String,
        url: String,
    },
    AckChapterAlerts {
        ids: Vec<i64>,
    },
    ResumeSaved {
        source_id: String,
        novel_url: String,
    },
    RestoreToLibrary {
        books: Vec<NovelRef>,
    },
    OpenQuickView {
        source_id: String,
        novel_url: String,
    },
    CloseQuickView,
    SetQuickViewLibrary {
        in_library: bool,
    },
    OpenQuickViewDetails,
    SetBookTextAlign {
        source_id: String,
        novel_url: String,
        text_align: crate::ReaderTextAlign,
    },
    AcceptPlaceOffer,
    DismissPlaceOffer,
    SetDefaultCategory {
        id: Option<i64>,
    },
    SetCategoryHidden {
        id: i64,
        hidden: bool,
    },
    ReorderCategories {
        ids: Vec<i64>,
    },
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
    ShowNovelUpdates,
    #[serde(rename = "showNovelUpdates")]
    NuTab {
        tab: crate::NuTab,
    },
    NuOpenSeries {
        slug: String,
    },
    NuCloseSeries,
    NuSaveBookmark {
        slug: String,
        url: String,
        title: String,
        cover_url: Option<String>,
    },
    NuRemoveBookmark {
        slug: String,
    },
    NuLink {
        source_id: String,
        novel_url: String,
        slug: String,
        title: String,
    },
    NuUnlink {
        source_id: String,
        novel_url: String,
    },
    NuSearchForLink {
        query: String,
    },
    NuSearch {
        query: String,
    },
    RetryBrowserChallenge,
    DismissBrowserChallenge,
    ReadingPaused,
    MarkCurrentChapterRead {
        source_id: String,
        novel_url: String,
        chapter_url: String,
        after_scroll: bool,
    },
    Position {
        source_id: String,
        novel_url: String,
        chapter_url: String,
        paragraph: i64,
        offset: i64,
        progress: f64,
        user_initiated: bool,
        recording: bool,
        top: crate::TopOfPage,
        #[serde(rename = "final")]
        final_save: bool,
    },
    LockHiddenShelves,
    UnlockHiddenShelves {
        pin: HiddenPin,
        #[serde(skip_serializing_if = "Option::is_none")]
        category_id: Option<i64>,
        #[serde(skip_serializing_if = "Option::is_none")]
        category_hidden: Option<bool>,
        create: bool,
    },
    BulkMarkBooksRead {
        books: Vec<crate::BookRef>,
        read: bool,
    },
    BulkSetBookCategory {
        books: Vec<crate::BookRef>,
        category_id: Option<i64>,
    },
    BulkDownloadBooks {
        books: Vec<crate::BookRef>,
    },
    RemoveFromLibrary {
        books: Vec<crate::BookRef>,
    },
    PrepareBookImport {
        path: String,
    },
    ConfirmBookImport,
    CancelBookImport,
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
    SetLibraryUpdateSettings(Value),
    SetNetworkSettings(Value),
    SetAutoBackupSettings(Value),
    CreateBackup {
        path: String,
    },
    PrepareRestore {
        path: String,
    },
    CancelRestore,
    ConfirmRestore,
    BackUpNow,
    ClearCoverCache,
    ClearSourceCookies {
        source_id: String,
    },
    RemoveHiddenShelfPin,
    SetAutoDownloadBookLocker {
        enabled: bool,
    },
    SetAutoUploadSourceBooks {
        enabled: bool,
    },
    ExtensionPromptVisible {
        prompt_id: String,
        visible: bool,
    },
    AnswerExtensionSyncUpgrade {
        prompt_id: String,
        enabled: bool,
    },
    ResolveCloudAccountSwitch {
        id: String,
        choice: &'static str,
    },
    SetSyncExtensionsEnabled {
        enabled: bool,
    },
    OpenSourceSettings {
        source_id: String,
    },
    CloseSourceSettings,
    SetSourcePreference {
        source_id: String,
        key: String,
        value: crate::FilterState,
    },
    ResetSourcePreferences {
        source_id: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        key: Option<String>,
    },
    ValidateSourceSettings {
        source_id: String,
    },
    SearchAllSources {
        query: String,
        languages: Vec<String>,
    },
    ClearGlobalSearch,
    RetryGlobalSearch,
    ShowGlobalSearch,
    OpenSearchResult {
        source_id: String,
        novel_url: String,
    },
    LoadFilterOptions,
    ClearFilters,
    ApplyFilters {
        filters: Vec<crate::FilterInput>,
        query: String,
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
    SetReaderSettings(Value),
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
    /// The continue button names the chapter the engine proposed (`fromContinue`).
    #[serde(rename = "read")]
    ReadFromContinue {
        chapter_url: String,
        from_continue: bool,
    },
    SetBookRating {
        source_id: String,
        novel_url: String,
        rating: Option<i64>,
    },
    SetBookChapterSort {
        source_id: String,
        novel_url: String,
        sort: crate::ChapterSort,
    },
    SetBookOverrides {
        source_id: String,
        novel_url: String,
        overrides: crate::NovelOverrides,
    },
    SetNewChapterAlerts {
        source_id: String,
        novel_url: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        notify: Option<bool>,
        #[serde(skip_serializing_if = "Option::is_none")]
        notify_locked: Option<bool>,
        #[serde(skip_serializing_if = "Option::is_none")]
        auto_download: Option<bool>,
    },
    DeleteSourceDownload {
        source_id: String,
        novel_url: String,
        local_sha256: String,
        local_size: i64,
    },
    SetCustomCoverFromFile {
        source_id: String,
        novel_url: String,
        path: String,
    },
    NuLoadBook {
        source_id: String,
        novel_url: String,
        title: String,
    },
    StartMigration {
        query: String,
        languages: Vec<String>,
        #[serde(skip_serializing_if = "Option::is_none")]
        source_ids: Option<Vec<String>>,
    },
    SearchMigrationSources {
        source_ids: Vec<String>,
    },
    PreviewMigration {
        source_id: String,
        novel_url: String,
    },
    DownloadMigrationTarget,
    ClearMigrationPreview,
    CancelMigration,
    ConfirmMigration {
        migrate_chapters: bool,
        migrate_category: bool,
        migrate_rating: bool,
        delete_old: bool,
        delete_downloads: bool,
    },
    InstallExtension {
        pkg: String,
        repository: String,
    },
    RemoveExtension {
        pkg: String,
    },
    AcceptSyncedOffer {
        token: String,
        pkgs: Vec<String>,
    },
    ReviewSyncedOffer {
        token: String,
    },
    DismissSyncedOffer {
        token: String,
    },
    RestoreSyncedOffers {
        token: String,
    },
    LoadLocalExtension {
        manifest_path: String,
    },
    CheckRepository {
        name: String,
        index_url: String,
        public_key: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        offer_token: Option<String>,
    },
    CancelRepository,
    ConfirmRepository {
        accept_unsigned: bool,
    },
    RemoveRepository {
        repository: String,
    },
    SetRepositoryEnabled {
        repository: String,
        enabled: bool,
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

struct InFlight(Arc<Pending>, u64);
impl Drop for InFlight {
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
        let params = serde_json::to_value(params).map_err(|e| e.to_string())?;
        let result = self.enqueue(method, params)?.await?;
        serde_json::from_value(result).map_err(|e| e.to_string())
    }

    fn enqueue(
        &self,
        method: &str,
        params: Value,
    ) -> Result<impl Future<Output = Reply> + Send + use<>, String> {
        let id = self.next.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = oneshot::channel();
        self.pending.lock().unwrap().insert(id, tx);
        let request = InFlight(self.pending.clone(), id);
        let seconds = if method.starts_with("bookLocker") {
            600
        } else if method == "importBrowserCookies" {
            120
        } else if method.starts_with("elevenLabs") {
            100
        } else {
            30
        };
        let timeout = Duration::from_secs(seconds);
        // Include time in the writer queue when the engine decides whether a deferred
        // source action is still wanted. Both processes use the same system clock.
        let deadline = (SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            + timeout)
            .as_millis() as u64;
        self.send(json!({"id":id,"method":method,"params":params,"deadlineMs":deadline}))?;
        Ok(async move {
            let _request = request;
            tokio::time::timeout(timeout, rx)
                .await
                .map_err(|_| "Request to Grimoire engine timed out")?
                .map_err(|_| "Grimoire engine closed before replying")?
        })
    }

    pub async fn call(&self, command: Command) -> Reply {
        self.queue(command)?.await
    }

    /// Enqueue in UI dispatch order, even if acknowledgement tasks run out of order.
    /// The dedicated writer drains this queue before sending shutdown.
    pub fn queue(
        &self,
        command: Command,
    ) -> Result<impl Future<Output = Reply> + Send + use<>, String> {
        self.queue_for(command, None)
    }

    pub fn queue_for(
        &self,
        command: Command,
        session: Option<&str>,
    ) -> Result<impl Future<Output = Reply> + Send + use<>, String> {
        let mut packet = serde_json::to_value(command).map_err(|e| e.to_string())?;
        let mut params = packet
            .get_mut("params")
            .map(Value::take)
            .unwrap_or_else(|| json!({}));
        if let Some(session) = session
            && params.is_object()
        {
            params["chapterSession"] = json!(session);
        }
        self.enqueue(packet["method"].as_str().unwrap(), params)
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
        assert_eq!(
            serde_json::to_value(Command::ReadFromContinue {
                chapter_url: "c".into(),
                from_continue: true
            })
            .unwrap(),
            json!({"method":"read","params":{"chapterUrl":"c","fromContinue":true}})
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
    #[test]
    fn source_deadlines_start_when_enqueued_and_allow_longer_imports() {
        let (tx, rx) = mpsc::sync_channel(2);
        let rpc = Rpc {
            tx: Mutex::new(Some(tx)),
            next: AtomicU64::new(1),
            pending: Arc::new(Pending::default()),
        };
        let now = || {
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_millis() as u64
        };
        for (method, budget) in [("browse", 30_000), ("importBrowserCookies", 120_000)] {
            let before = now();
            let _pending = rpc.enqueue(method, json!({})).unwrap();
            let sent: Value = serde_json::from_str(&rx.try_recv().unwrap()).unwrap();
            let deadline = sent["deadlineMs"].as_u64().unwrap();
            assert!((before + budget..=now() + budget).contains(&deadline));
        }
    }

    #[tokio::test(start_paused = true)]
    async fn slow_browser_import_accepts_a_late_confirmation() {
        let rpc = Rpc::connect(std::io::sink());
        let reply = async {
            tokio::time::sleep(Duration::from_secs(31)).await;
            rpc.resolve(1, true, json!(2), None);
        };
        let (result, ()) =
            tokio::join!(rpc.query::<usize>("importBrowserCookies", json!({})), reply);
        assert_eq!(result, Ok(2));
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
