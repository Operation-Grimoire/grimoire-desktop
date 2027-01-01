//! The only owner of window state and the sidecar lifetime.
mod browser;
mod lifecycle;
#[cfg(test)]
mod live;
#[cfg(target_os = "macos")]
mod menu;
pub mod rich_text;
mod verification;

static START: std::sync::OnceLock<std::time::Instant> = std::sync::OnceLock::new();
pub fn start_clock() {
    if std::env::var_os("GRIMOIRE_TIMINGS").is_some() {
        START.get_or_init(std::time::Instant::now);
    }
}
fn report_time(stage: &str) {
    if let Some(start) = START.get() {
        eprintln!(
            "grimoire {stage} {:.3} ms",
            start.elapsed().as_secs_f64() * 1000.
        );
    }
}
pub mod views;
use grimoire_core::{
    Command, CoverCache, ReaderState, Route, SettingsTab, SidecarManager, StartupPhase,
    StartupState, ViewName,
};
use grimoire_i18n::I18n;
use grimoire_theme::TITLEBAR;
use grimoire_theme::components::{ShellAction, ToastTone};
use rune::{App, AppHandle, AppSpec, TextEdit, Titlebar};
use std::{collections::HashMap, sync::Arc};
use tokio::runtime::Runtime;

type ToastAction = (String, Box<dyn Fn(&mut State)>);

pub struct ToastEntry {
    pub id: u64,
    pub message: String,
    pub tone: ToastTone,
    pub action: Option<ToastAction>,
    /// First poll time that saw this toast; `None` until the next poll.
    pub born: Option<f64>,
    pub duration: f64,
}

struct Engine {
    manager: Arc<SidecarManager>,
    runtime: Runtime,
    handle: AppHandle<State>,
}

pub struct State {
    pub install: Arc<std::sync::Mutex<Option<grimoire_platform::updater::VerifiedUpdate>>>,
    pub i18n: I18n,
    pub startup: StartupState,
    pub route: Route,
    pub collapsed: bool,
    pub covers: Option<Arc<CoverCache>>,
    pub search: TextEdit,
    nu_query: TextEdit,
    nu_filter: TextEdit,
    nu_link: TextEdit,
    reader: views::reader::Session,
    browser_active: bool,
    library: views::library::Library,
    pub settings: views::settings::Settings,
    pub modals: views::modals::Modals,
    browse: views::browse::Browse,
    extensions: views::extensions::Extensions,
    pub preview: Vec<grimoire_core::preview::LibraryRow>,
    pub book_detail: views::book_detail::BookDetailUi,
    pub migrate: views::migrate::MigrateUi,
    updates: views::updates::Updates,
    history: views::history::History,
    downloads: views::downloads::Downloads,
    engine: Option<Engine>,
    error: bool,
    failure: Option<String>,
    /// The engine's own words behind [`State::failure`], when the engine reported it.
    failure_source: Option<String>,
    failure_was_offline: bool,
    last_download_finished: i64,
    last_queue_saved: i64,
    pub toasts: Vec<ToastEntry>,
    next_toast: u64,
    alerts: lifecycle::Alerts,
    focused: bool,
    deletion_seq: u64,
    account_revision: u64,
    tray: Option<rune::Tray>,
    tray_locale: Option<&'static str>,
    ids: HashMap<(String, String, Option<String>), i64>,
}

fn system_language() -> I18n {
    preferred_language(rune::system_languages())
}

fn preferred_language(languages: Vec<String>) -> I18n {
    languages
        .iter()
        .find_map(|tag| {
            let language = I18n::new(tag);
            let base = tag.split(['-', '_', '.']).next()?;
            (language.locale() != "en" || base.eq_ignore_ascii_case("en")).then_some(language)
        })
        .unwrap_or_default()
}

impl Default for State {
    fn default() -> Self {
        Self {
            install: Default::default(),
            i18n: system_language(),
            startup: StartupState::default(),
            route: Route::default(),
            collapsed: false,
            covers: None,
            search: TextEdit::new(""),
            nu_query: TextEdit::new(""),
            nu_filter: Default::default(),
            nu_link: Default::default(),
            reader: Default::default(),
            browser_active: false,
            library: Default::default(),
            settings: Default::default(),
            modals: Default::default(),
            browse: Default::default(),
            extensions: Default::default(),
            preview: Vec::new(),
            book_detail: Default::default(),
            migrate: Default::default(),
            updates: Default::default(),
            history: Default::default(),
            downloads: Default::default(),
            engine: None,
            error: false,
            failure: None,
            failure_source: None,
            failure_was_offline: false,
            last_download_finished: 0,
            last_queue_saved: 0,
            toasts: Vec::new(),
            next_toast: 1,
            alerts: Default::default(),
            focused: true,
            deletion_seq: 0,
            account_revision: 0,
            tray: None,
            tray_locale: None,
            ids: HashMap::new(),
        }
    }
}

impl State {
    /// Session IDs are UI keys only. Commands must use the original source ID and URLs.
    fn model_route(&mut self, m: &ReaderState) -> Route {
        match m.view {
            ViewName::Library => Route::Library,
            ViewName::Updates => Route::Updates,
            ViewName::History => Route::History,
            ViewName::Browse => Route::Browse,
            ViewName::NovelUpdates => Route::NovelUpdates,
            ViewName::Extensions => Route::Extensions,
            ViewName::Downloads => Route::Downloads,
            ViewName::Settings => match self.route {
                Route::Settings(tab) => Route::Settings(tab),
                _ => Route::Settings(SettingsTab::default()),
            },
            ViewName::Book | ViewName::Reader => {
                let Some(book) = &m.book else {
                    return self.route;
                };
                let mut id = |chapter| {
                    let next = self.ids.len() as i64 + 1;
                    *self
                        .ids
                        .entry((book.source_id.clone(), book.novel_url.clone(), chapter))
                        .or_insert(next)
                };
                let novel_id = id(None);
                if m.view == ViewName::Reader
                    && let Some(ch) = &m.chapter
                {
                    return Route::Reader {
                        novel_id,
                        chapter_id: id(Some(ch.url.clone())),
                    };
                }
                Route::BookDetail(novel_id)
            }
        }
    }
    fn action_failure(&self, message: &str) -> String {
        self.i18n.t(match message {
            "repo_added" => "extensions.alreadyAdded",
            "repo_used" => "extensions.indexUsed",
            "repo_url" => "extensions.invalidIndex",
            "repo_official" => "extensions.useOfficial",
            "repo_unsigned" => "extensions.unsignedWarning",
            "repo_key" => "extensions.invalidKey",
            "repo_signature" => "extensions.invalidSignature",
            "invalid_epub" => "errors.invalidEpub",
            "epub_save" => "errors.saveEpub",
            "source_missing" => "chapterList.sourceMissingUnnamed",
            "offline" => "errors.offline",
            "timeout" => "errors.timeout",
            "connection" => "errors.connection",
            "source_unavailable" => "errors.sourceUnavailable",
            "Incorrect hidden categories PIN" => "hidden.incorrectPin",
            "The hidden categories PIN changed on another device. Enter the new PIN" => {
                "hidden.pinChangedElsewhere"
            }
            _ => "errors.actionFailed",
        })
    }

    fn receive(&mut self, snapshot: StartupState) {
        let was_offline = self.startup.state.as_ref().is_some_and(|m| m.offline);
        if snapshot.ready && !self.startup.ready {
            report_time("sidecar-ready");
        }
        if snapshot.generation < self.startup.generation {
            return;
        }
        if let (Some(old), Some(new)) = (&self.startup.state, &snapshot.state)
            && (old.account_epoch != new.account_epoch
                || old.cloud.as_ref().and_then(|c| c.email.as_ref())
                    != new.cloud.as_ref().and_then(|c| c.email.as_ref()))
        {
            self.account_revision += 1;
            self.deletion_seq += 1;
            self.reader.stop();
            self.reader = Default::default();
            self.search = Default::default();
            self.nu_query = Default::default();
            self.nu_filter = Default::default();
            self.nu_link = Default::default();
            self.library.reset_account();
            self.browse.reset_account();
            self.history = Default::default();
            self.extensions = Default::default();
            self.updates = Default::default();
            self.downloads = Default::default();
            self.migrate = Default::default();
            self.book_detail = Default::default();
            self.modals = Default::default();
            self.settings.reset_requests();
            self.settings.search = Default::default();
            self.failure = None;
            self.failure_source = None;
            self.failure_was_offline = false;
            self.error = false;
            self.alerts = Default::default();
            self.last_download_finished = 0;
            self.last_queue_saved = 0;
            self.ids.clear();
            if self.browser_active {
                grimoire_platform::source_browser::cancel_visit();
            }
            self.browser_active = false;
        }
        if snapshot.generation != self.startup.generation
            || snapshot.cover_base_url != self.startup.cover_base_url
        {
            self.alerts = Default::default();
            self.failure = None;
            self.failure_source = None;
            self.failure_was_offline = false;
            self.last_download_finished = 0;
            self.last_queue_saved = 0;
            self.deletion_seq += 1;
            self.migrate = Default::default();
            self.reader = Default::default();
            self.browser_active = false;
            self.library.reset_session();
            self.modals.interrupt_update();
            self.updates.reset_covers();
            self.book_detail.covers = Default::default();
            self.settings.reset_requests();
            self.covers = snapshot
                .cover_base_url
                .as_deref()
                .and_then(|s| CoverCache::new(s).ok())
                .map(Arc::new);
        }
        if let Some(model) = &snapshot.state {
            // A source that asks for verification says so in its own banner, with Verify and Cancel. Its error is not
            // a failure of the app as well.
            let challenge = model
                .browser_challenge
                .as_ref()
                .and_then(|c| c.error.as_ref());
            let challenged = |message: &String| challenge == Some(message);
            if snapshot.failure_seq != self.startup.failure_seq
                || self.startup.generation != snapshot.generation
            {
                if !snapshot.last_failure.as_ref().is_some_and(challenged) {
                    // The engine can supply exception text or a class name.
                    self.failure_was_offline = snapshot
                        .last_failure
                        .as_deref()
                        .is_some_and(|message| message == "offline");
                    self.failure = snapshot
                        .last_failure
                        .as_ref()
                        .map(|message| self.action_failure(message));
                    self.failure_source = snapshot.last_failure.clone();
                }
            } else if model.error.as_ref().is_some_and(|e| !challenged(e))
                && self.startup.state.as_ref().and_then(|m| m.error.as_ref())
                    != model.error.as_ref()
            {
                self.failure_was_offline = model.error.as_deref() == Some("offline");
                self.failure = model
                    .error
                    .as_deref()
                    .map(|message| self.action_failure(message));
                self.failure_source = model.error.clone();
            }
            // A failure the engine reported for the challenge goes with it: when the banner shows it, or when the
            // challenge is over. Any other failure stays until it is dismissed.
            let before = self
                .startup
                .state
                .as_ref()
                .and_then(|m| m.browser_challenge.as_ref())
                .and_then(|c| c.error.as_ref());
            if self.failure_source.is_some()
                && (self.failure_source.as_ref() == challenge
                    || (before != challenge && self.failure_source.as_ref() == before))
            {
                self.failure = None;
                self.failure_source = None;
                self.failure_was_offline = false;
            }
            if was_offline && !model.offline {
                self.clear_stale_offline_failure();
            }
            if let Some(run) = &model.last_download_run
                && run.finished_at != self.last_download_finished
            {
                self.last_download_finished = run.finished_at;
                if run.saved > 0 {
                    self.clear_stale_offline_failure();
                }
            }
            if let Some(queue) = &model.download_queue {
                if queue.saved > self.last_queue_saved {
                    self.clear_stale_offline_failure();
                }
                self.last_queue_saved = queue.saved;
            }
            self.preview.clear();
            self.route = self.model_route(model);
            self.library.receive(model, self.route);
            self.history.receive(model);
            self.updates.receive(model);
            self.downloads.receive(model);
        }
        self.startup = snapshot;
        if let Some(model) = self.startup.state.clone() {
            self.deliver_alerts(&model.chapter_alerts);
            views::book_detail::on_state(self, &model);
            views::migrate::on_state(self, &model);
        }
        if self.startup.startup_phase == StartupPhase::Running && self.startup.state.is_some() {
            views::settings::receive(self);
            if let Some(model) = self.startup.state.clone() {
                self.book_detail.show_novel_updates = self.settings.prefs.show_novel_updates;
                views::reader::receive(self, &model);
            }
            views::modals::receive(self);
        }
        views::browse::receive(self);
        views::extensions::receive(self);
    }
    /// Spawn asynchronous feature work and commit the result on the Rune thread.
    /// A stale result can never cross a sidecar restart.
    pub fn background<T: Send + 'static>(
        &self,
        work: impl Future<Output = T> + Send + 'static,
        apply: impl FnOnce(&mut State, T) + Send + 'static,
    ) {
        let Some(engine) = &self.engine else {
            return;
        };
        let handle = engine.handle.clone();
        let generation = self.startup.generation;
        let account = self.account_revision;
        engine.runtime.spawn(async move {
            let result = work.await;
            handle.update(move |s, _| {
                if s.startup.generation == generation && s.account_revision == account {
                    apply(s, result);
                }
            });
        });
    }

    /// Capture this generation's client for queries that return a value.
    pub fn rpc(&self) -> Option<Arc<grimoire_core::Rpc>> {
        self.engine.as_ref()?.manager.rpc().ok()
    }

    pub fn send(&mut self, command: Command) {
        if matches!(
            command,
            Command::Read { .. }
                | Command::AcceptPlaceOffer
                | Command::ReadNext
                | Command::ReadPrevious
                | Command::Back
                | Command::ShowLibrary
                | Command::ShowSettings
                | Command::ShowExtensions
                | Command::ShowUpdates
                | Command::ShowNovelUpdates
                | Command::ShowDownloads
                | Command::ShowHistory
                | Command::ShowBrowse { .. }
                | Command::SetHistoryRecording { .. }
        ) {
            if !matches!(command, Command::SetHistoryRecording { .. }) {
                views::book_detail::cancel_deletion(self);
            }
            views::reader::flush(self);
        }
        let confirmation =
            matches!(command, Command::ConfirmMigration { .. }).then_some(self.migrate.request);
        let Some(engine) = &self.engine else {
            return;
        };
        // Capture this generation's writer before spawning the future.
        let Ok(rpc) = engine.manager.rpc() else {
            self.rejected(confirmation, "errors.engineUnavailable");
            return;
        };
        let session = self
            .startup
            .state
            .as_ref()
            .map(|m| m.chapter_session.as_str());
        let reply = match rpc.queue_for(command, session) {
            Ok(reply) => reply,
            Err(_) => {
                self.rejected(confirmation, "errors.engineUnavailable");
                return;
            }
        };
        self.background(reply, move |s, reply| {
            if let Err(error) = reply {
                let key = if error == "Source request expired" {
                    "errors.timeout"
                } else {
                    "errors.actionFailed"
                };
                s.rejected(confirmation, key);
                if let Some(model) = s.startup.state.clone() {
                    s.route = s.model_route(&model);
                }
            } else {
                s.clear_stale_offline_failure();
            }
        });
    }

    fn rejected(&mut self, confirmation: Option<u64>, key: &'static str) {
        if let Some(id) = confirmation
            && !self.migrate.reject(id)
        {
            return;
        }
        self.error = true;
        // Raw RPC errors can include request data. Keep diagnostics categorical.
        eprintln!("RPC failed ({key})");
        self.failure = Some(self.i18n.t(key));
        self.failure_source = None;
        self.failure_was_offline = key == "errors.offline";
    }

    fn dismiss_error(&mut self) {
        self.failure = None;
        self.failure_source = None;
        self.failure_was_offline = false;
        self.error = false;
        if self
            .startup
            .state
            .as_ref()
            .is_some_and(|m| m.error.is_some())
        {
            self.send(Command::ClearError);
        }
    }

    fn clear_stale_offline_failure(&mut self) {
        let localized = self.i18n.t("errors.offline");
        let is_offline = self.failure_was_offline
            || self.failure.as_deref() == Some(localized.as_str());
        if is_offline {
            self.failure = None;
            self.failure_source = None;
            self.failure_was_offline = false;
            self.error = false;
        }
    }

    /// Show a transient info toast at the bottom-end of the window.
    pub fn toast(&mut self, message: impl Into<String>, tone: ToastTone) {
        self.push_toast(message.into(), tone, None);
    }
    pub fn toast_info(&mut self, message: impl Into<String>) {
        self.toast(message, ToastTone::Info);
    }
    pub fn toast_success(&mut self, message: impl Into<String>) {
        self.toast(message, ToastTone::Success);
    }
    pub fn toast_error(&mut self, message: impl Into<String>) {
        self.toast(message, ToastTone::Error);
    }
    /// Show a toast with an action (for example Undo); activating it dismisses the toast first.
    pub fn toast_action(
        &mut self,
        message: impl Into<String>,
        tone: ToastTone,
        action_label: impl Into<String>,
        action: impl Fn(&mut State) + 'static,
    ) {
        self.push_toast(
            message.into(),
            tone,
            Some((action_label.into(), Box::new(action))),
        );
    }
    fn push_toast(
        &mut self,
        message: String,
        tone: ToastTone,
        action: Option<ToastAction>,
    ) {
        let message = message.trim().to_owned();
        if message.is_empty() {
            return;
        }
        if self.toasts.len() >= 3 {
            self.toasts.remove(0);
        }
        let id = self.next_toast;
        self.next_toast += 1;
        let duration = if action.is_some() { 5.0 } else { 3.4 };
        self.toasts.push(ToastEntry {
            id,
            message,
            tone,
            action,
            born: None,
            duration,
        });
    }
    pub fn dismiss_toast(&mut self, id: u64) {
        self.toasts.retain(|toast| toast.id != id);
    }
    pub fn activate_toast(&mut self, id: u64) {
        let Some(index) = self.toasts.iter().position(|toast| toast.id == id) else {
            return;
        };
        let entry = self.toasts.remove(index);
        if let Some((_, action)) = entry.action {
            action(self);
        }
    }
    fn poll_toasts(&mut self, now: f64, tx: &mut rune::Tx) -> bool {
        let before = self.toasts.len();
        for toast in &mut self.toasts {
            if toast.born.is_none() {
                toast.born = Some(now);
            }
        }
        self.toasts
            .retain(|toast| toast.born.is_some_and(|born| now - born < toast.duration));
        let changed = before != self.toasts.len();
        if let Some(next) = self
            .toasts
            .iter()
            .filter_map(|toast| toast.born.map(|born| born + toast.duration))
            .min_by(|a, b| a.partial_cmp(b).unwrap_or(std::cmp::Ordering::Equal))
        {
            tx.wake_at(next);
        }
        changed
    }

    fn restart(&mut self) {
        if let Some(engine) = &self.engine {
            self.startup.startup_phase = StartupPhase::Spawning;
            self.startup.slow = false;
            self.error = false;
            let manager = engine.manager.clone();
            engine.runtime.spawn_blocking(move || manager.restart());
        }
    }
    fn blocking_layer(&self) -> bool {
        self.browser_active
            || self.migrate.open
            || self.modals.dialog.is_some()
            || match self.route {
                Route::BookDetail(_) => self.book_detail.blocking(),
                Route::Library => self.library.modal_open(),
                Route::Reader { .. } => self.reader.blocking(),
                Route::Extensions => self.extensions.blocking(),
                Route::Browse => self.browse.blocking(),
                Route::History => self.history.confirm,
                Route::Updates => self.updates.clear,
                Route::Downloads => self.downloads.confirming(),
                _ => false,
            }
            || self.startup.state.as_ref().is_some_and(|m| {
                m.quick_view.is_some()
                    || m.source_settings.is_some()
                    || m.pending_repository.is_some()
                    || m.book_import_preview.is_some()
                    || m.backup_preview.is_some()
            })
    }

    #[cfg(any(target_os = "macos", test))]
    fn menu_enabled(&self, id: &str) -> bool {
        if id == "app.quit" {
            return true;
        }
        if !self.focused || self.blocking_layer() {
            return false;
        }
        let Some(model) = &self.startup.state else {
            return false;
        };
        if self.startup.startup_phase != StartupPhase::Running || model.busy {
            return false;
        }
        match id {
            "file.sync_now" => {
                !model.offline
                    && model.cloud.as_ref().is_some_and(|c| {
                        c.email.is_some()
                            && !c.loading
                            && c.sync_status != grimoire_core::SyncStatus::Syncing
                    })
            }
            "app.check_updates" | "help.check_updates" => !model.offline,
            _ => true,
        }
    }
    pub fn dispatch(&mut self, action: ShellAction) {
        let Some(model) = self.startup.state.as_ref() else {
            return;
        };
        let cmd = match action {
            ShellAction::Update => {
                views::settings::show_offer(self);
                return;
            }
            ShellAction::Collapse => {
                self.collapsed = !self.collapsed;
                return;
            }
            ShellAction::Incognito => Command::SetHistoryRecording {
                enabled: !model.history_recording,
            },
            ShellAction::Offline => Command::Offline {
                offline: !model.offline,
            },
            ShellAction::Navigate(route) => {
                self.route = route;
                match route {
                    Route::Library => Command::ShowLibrary,
                    Route::Updates => Command::ShowUpdates,
                    Route::History => Command::ShowHistory,
                    Route::Downloads => Command::ShowDownloads,
                    Route::Browse => Command::ShowBrowse { home: true },
                    Route::Extensions => Command::ShowExtensions,
                    Route::NovelUpdates => Command::ShowNovelUpdates,
                    Route::Settings(_) => Command::ShowSettings,
                    Route::BookDetail(_) | Route::Reader { .. } => return,
                }
            }
        };
        self.send(cmd);
    }

    fn sync_tray(&mut self) {
        use rune::{Tray, TrayEvent, TrayIcon, TrayItem, TraySpec};
        let Some(engine) = &self.engine else { return };
        let locale = self
            .settings
            .prefs
            .close_to_tray
            .then_some(self.i18n.locale());
        if self.tray_locale == locale {
            return;
        }
        self.tray = None;
        self.tray_locale = locale;
        if locale.is_none() {
            return;
        }
        let Ok((w, h, rgba)) = rune::raster_rgba_contain(
            include_bytes!("../../../../src-tauri/icons/32x32.png"),
            32,
            32,
            rune::ImageLimits::new(),
        ) else {
            return;
        };
        let action = |id: &str, key: &str| TrayItem::Action {
            id: id.into(),
            label: self.i18n.t(key),
            enabled: true,
        };
        let spec = TraySpec::new("grimoire", "Grimoire", TrayIcon::rgba(w, h, rgba)).menu(vec![
            action("open", "common.appName"),
            action("update", "libraryUpdate.checkSources"),
            action("quit", "tray.quit"),
        ]);
        let handle = engine.handle.clone();
        self.tray = Tray::new(spec, move |event| match event {
            TrayEvent::Menu(id) if id == "quit" => handle.quit(),
            TrayEvent::Menu(id) if id == "update" => handle.update(|s, _| {
                if s.startup
                    .state
                    .as_ref()
                    .is_some_and(|m| !m.offline && !m.busy && m.library_update.is_none())
                {
                    s.send(Command::UpdateLibrary { category_id: None });
                }
            }),
            TrayEvent::Activate { .. } | TrayEvent::Menu(_) | TrayEvent::HostChanged(false) => {
                handle.open()
            }
            _ => {}
        })
        .ok();
    }

    fn close_request(&mut self, _: &mut rune::Tx) -> rune::CloseResponse {
        if self.settings.prefs.close_to_tray
            && self.tray.as_ref().and_then(|t| t.host_shown()) == Some(true)
            && self.install.lock().is_ok_and(|i| i.is_none())
        {
            views::reader::flush(self);
            if let Some(engine) = &self.engine {
                if let Ok(rpc) = engine.manager.rpc() {
                    let _ = rpc.notify("windowClosing");
                    let _ = rpc.notify("windowHidden");
                }
                engine.handle.hide();
                return rune::CloseResponse::Defer;
            }
        }
        rune::CloseResponse::Close
    }

    fn stop(&mut self, _: &mut rune::Tx) {
        self.tray = None;
        views::reader::flush(self);
        self.reader.stop();
        if self.browser_active {
            grimoire_platform::source_browser::cancel_visit();
        }
        if let Some(engine) = self.engine.take() {
            if let Ok(rpc) = engine.manager.rpc() {
                let _ = rpc.notify("windowClosing");
            }
            engine.manager.shutdown();
        }
    }
}

fn start(handle: AppHandle<State>) {
    let runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .expect("desktop runtime");
    let manager = SidecarManager::spawn();
    lifecycle::watch(&runtime, &manager);
    let mut events = manager.subscribe();
    let initial = events.borrow_and_update().clone();
    let task = runtime.handle().clone();
    let engine = Engine {
        manager,
        runtime,
        handle: handle.clone(),
    };
    handle.update(move |s, _| {
        let ui = engine.handle.clone();
        s.set_source_browser(move |src, _| {
            let src = src.clone();
            ui.update(move |s, _| s.open_source(&src, None, false));
        });
        s.engine = Some(engine);
        s.receive(initial);
    });
    task.spawn(async move {
        while events.changed().await.is_ok() {
            let latest = events.borrow_and_update().clone();
            handle.update(move |s, _| s.receive(latest));
        }
    });
}

fn poll(s: &mut State, t: f64, tx: &mut rune::Tx) -> bool {
    let mut changed = views::reader::poll(s, t, tx);
    if s.poll_toasts(t, tx) {
        changed = true;
    }
    changed
}

pub fn desktop() -> App<State> {
    let app = App::new(AppSpec::<State> {
        min_size: Some((760., 540.)),
        setup: Some(|s, w| s.library.images = Some(rune::ImageCache::new(w))),
        on_key: Some(views::reader::key),
        poll: Some(poll),
        scenes: &[
            ("reader-speech", |s| views::reader::scene(s, false)),
            ("reader-ar", |s| views::reader::scene(s, true)),
            ("settings-account-paused", views::settings::paused_scene),
            ("settings-account-locker-on", views::settings::locker_scene),
            (
                "settings-appearance-palettes",
                views::settings::palettes_scene,
            ),
            ("settings-ar-rtl", views::settings::arabic_scene),
            ("modal-cloud-intro", views::modals::cloud_scene),
            #[cfg(debug_assertions)]
            ("browse-en", |s| views::browse::scene(s, "en")),
            #[cfg(debug_assertions)]
            ("browse-ar", |s| views::browse::scene(s, "ar")),
            #[cfg(debug_assertions)]
            ("extensions-offers", |s| views::extensions::scene(s, true)),
            #[cfg(debug_assertions)]
            ("extensions-unavailable", |s| {
                views::extensions::scene(s, false)
            }),
            ("shell-en", |s| s.scene("en", false)),
            ("shell-ar", |s| s.scene("ar", false)),
            ("library-grid", views::library::grid_scene),
            ("library-list", views::library::list_scene),
            ("library-1500-scroll", views::library::scroll_scene),
            ("library-ar", views::library::arabic_scene),
            ("recovery", |s| s.scene("en", true)),
            ("book-import-menu", views::book_detail::scene_local_menu),
            ("book-remote", views::book_detail::scene_remote),
            (
                "book-delete-warning",
                views::book_detail::scene_delete_warning,
            ),
            (
                "book-migrate-recovery",
                views::book_detail::scene_migrate_recovery,
            ),
            ("book-ar", views::book_detail::scene_arabic),
        ],
        ..AppSpec::new("Grimoire", (1280., 800.), State::default, views::view)
    })
    .titlebar(Titlebar::new(TITLEBAR).own_frame(true))
    .on_open_url(views::extensions::open_url)
    .on_close_request(State::close_request)
    .on_close(State::stop)
    .on_quit(State::stop);
    let app = lifecycle::observe(app);
    let handle = app.handle();
    #[cfg(target_os = "macos")]
    let mut menu = None;
    app.on_ready(move |_| {
        report_time("first-frame");
        #[cfg(target_os = "macos")]
        menu.get_or_insert_with(|| menu::install(handle.clone()));
        let handle = handle.clone();
        std::thread::spawn(move || start(handle));
    })
}

impl State {
    fn scene(&mut self, locale: &str, recovery: bool) {
        self.i18n.set_locale(locale);
        self.startup = if recovery {
            StartupState {
                startup_phase: StartupPhase::TimedOut,
                ..Default::default()
            }
        } else {
            StartupState {
                ready: true,
                startup_phase: StartupPhase::Running,
                state: Some(Arc::new(ReaderState {
                    history_recording: true,
                    ..Default::default()
                })),
                ..Default::default()
            }
        };
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rune::Env;

    #[test]
    fn unavailable_tray_allows_close_and_system_locale_uses_first_supported_language() {
        let mut rt = desktop().headless_runtime((960., 720.), rune::Env::new(false, 1.));
        rt.update(|s, tx| {
            s.settings.prefs.close_to_tray = true;
            assert!(matches!(s.close_request(tx), rune::CloseResponse::Close));
        });
        assert!(preferred_language(vec!["zz".into(), "ar-SA".into(), "de".into()]).is_rtl());
    }

    #[test]
    fn wrong_pin_is_localized_for_direct_and_coalesced_failures() {
        for tag in ["en", "ar"] {
            let mut s = State::default();
            s.scene(tag, false);
            let mut snap = s.startup.clone();
            let reason = "Incorrect hidden categories PIN";
            Arc::make_mut(snap.state.as_mut().unwrap()).error = Some(reason.into());
            s.receive(snap.clone());
            assert_eq!(s.failure, Some(s.i18n.t("hidden.incorrectPin")));
            snap.failure_seq += 1;
            snap.last_failure = Some(reason.into());
            s.receive(snap);
            assert_eq!(s.failure, Some(s.i18n.t("hidden.incorrectPin")));
            assert_eq!(
                s.action_failure("Incorrect hidden categories PIN: internal"),
                s.i18n.t("errors.actionFailed")
            );
        }
    }

    #[test]
    fn action_failure_survives_idle_and_unrelated_commands_until_dismissed() {
        let mut s = State::default();
        s.scene("en", false);
        let mut snap = s.startup.clone();
        for (busy, error) in [(true, None), (false, Some("import failed")), (false, None)] {
            let m = Arc::make_mut(snap.state.as_mut().unwrap());
            m.busy = busy;
            m.error = error.map(String::from);
            s.receive(snap.clone());
        }
        s.send(Command::ShowLibrary);
        assert_eq!(s.failure, Some(s.i18n.t("errors.actionFailed")));
        s.dismiss_error();
        snap.failure_seq += 1;
        snap.last_failure = Some("InternalException".into());
        s.receive(snap);
        assert_eq!(s.failure, Some(s.i18n.t("errors.actionFailed")));
        s.dismiss_error();
        assert!(s.failure.is_none());
        s.i18n.set_locale("ar");
        s.rejected(None, "errors.actionFailed");
        assert_eq!(s.failure, Some(s.i18n.t("errors.actionFailed")));
        assert_ne!(s.failure, Some(I18n::new("en").t("errors.actionFailed")));
        assert!(s.error);
        s.dismiss_error();
        assert!(!s.error);
    }

    #[test]
    fn source_errors_explain_how_to_recover() {
        let s = State::default();
        for (code, key) in [
            ("repo_added", "extensions.alreadyAdded"),
            ("repo_used", "extensions.indexUsed"),
            ("repo_url", "extensions.invalidIndex"),
            ("repo_official", "extensions.useOfficial"),
            ("repo_unsigned", "extensions.unsignedWarning"),
            ("repo_key", "extensions.invalidKey"),
            ("repo_signature", "extensions.invalidSignature"),
            ("timeout", "errors.timeout"),
            ("connection", "errors.connection"),
            ("offline", "errors.offline"),
            ("source_unavailable", "errors.sourceUnavailable"),
        ] {
            assert_eq!(s.action_failure(code), s.i18n.t(key));
            assert_ne!(s.action_failure(code), s.i18n.t("errors.actionFailed"));
        }
    }

    #[test]
    fn a_verification_error_shows_only_its_banner_and_goes_with_the_challenge() {
        let mut s = State::default();
        s.scene("en", false);
        let mut snap = s.startup.clone();
        let words = "Verify in the browser: example.org";
        let challenge = |error: Option<&str>| grimoire_core::BrowserChallenge {
            url: "https://example.org/".into(),
            site: "example.org".into(),
            retryable: true,
            error: error.map(String::from),
        };
        // The challenge and its error arrive together, and as the last failure: only the banner speaks.
        let m = Arc::make_mut(snap.state.as_mut().unwrap());
        m.browser_challenge = Some(challenge(Some(words)));
        m.error = Some(words.into());
        snap.failure_seq += 1;
        snap.last_failure = Some(words.into());
        s.receive(snap.clone());
        assert!(s.failure.is_none());
        // The error came first, the challenge after it: the banner takes it over.
        let mut s2 = State::default();
        s2.scene("en", false);
        let mut early = s2.startup.clone();
        Arc::make_mut(early.state.as_mut().unwrap()).error = Some(words.into());
        s2.receive(early.clone());
        assert_eq!(s2.failure, Some(s2.i18n.t("errors.actionFailed")));
        Arc::make_mut(early.state.as_mut().unwrap()).browser_challenge =
            Some(challenge(Some(words)));
        s2.receive(early);
        assert!(s2.failure.is_none());
        // A retry that goes through clears the challenge, and nothing is left behind.
        let m = Arc::make_mut(snap.state.as_mut().unwrap());
        m.browser_challenge = None;
        m.error = None;
        s.receive(snap.clone());
        assert!(s.failure.is_none());
        // A later failure of something else still shows, and the end of another challenge leaves it.
        let m = Arc::make_mut(snap.state.as_mut().unwrap());
        m.browser_challenge = Some(challenge(Some(words)));
        s.receive(snap.clone());
        snap.failure_seq += 1;
        snap.last_failure = Some("import failed".into());
        s.receive(snap.clone());
        assert_eq!(s.failure, Some(s.i18n.t("errors.actionFailed")));
        Arc::make_mut(snap.state.as_mut().unwrap()).browser_challenge = None;
        s.receive(snap);
        assert_eq!(s.failure, Some(s.i18n.t("errors.actionFailed")));
    }

    #[test]
    fn menu_requires_available_window_and_online_engine_for_sync() {
        let mut s = State::default();
        assert!(!s.menu_enabled("file.import_book"));
        assert!(s.menu_enabled("app.quit"));
        s.scene("en", false);
        assert!(s.menu_enabled("file.import_book"));
        assert!(!s.menu_enabled("file.sync_now"));
        Arc::make_mut(s.startup.state.as_mut().unwrap()).offline = true;
        assert!(!s.menu_enabled("app.check_updates"));
        Arc::make_mut(s.startup.state.as_mut().unwrap()).busy = true;
        assert!(!s.menu_enabled("file.import_book"));
        Arc::make_mut(s.startup.state.as_mut().unwrap()).busy = false;
        assert!(s.menu_enabled("view.library"));
        s.focused = false;
        assert!(!s.menu_enabled("view.library"));
    }

    #[test]
    fn sidebar_mirrors_and_navigates() {
        for rtl in [false, true] {
            let mut rt = desktop().headless_runtime((960., 720.), Env::new(true, 1.));
            rt.update(move |s, _| s.scene(if rtl { "ar" } else { "en" }, false));
            rt.frame(0.);
            let (sidebar, _) = rt.find("sidebar").unwrap();
            let (content, _) = rt.find("content").unwrap();
            assert_eq!(sidebar > content, rtl);
            rt.click("sidebar-toggle");
            assert!(rt.state.collapsed);
            rt.click("nav.downloads");
            assert_eq!(rt.state.route, Route::Downloads);
            rt.click("nav.library");
            rt.click("browse-sources");
            assert_eq!(rt.state.route, Route::Browse);
        }
    }

    #[test]
    fn stale_offline_failure_clears_on_reconnect_and_download_success() {
        let mut s = State::default();
        s.scene("en", false);
        let mut snap = s.startup.clone();
        Arc::make_mut(snap.state.as_mut().unwrap()).offline = true;
        snap.failure_seq += 1;
        snap.last_failure = Some("offline".into());
        s.receive(snap.clone());
        assert_eq!(s.failure, Some(s.i18n.t("errors.offline")));
        Arc::make_mut(snap.state.as_mut().unwrap()).offline = false;
        s.receive(snap.clone());
        assert!(s.failure.is_none());

        let m = Arc::make_mut(snap.state.as_mut().unwrap());
        m.offline = true;
        m.error = Some("offline".into());
        snap.failure_seq += 1;
        snap.last_failure = Some("offline".into());
        s.receive(snap.clone());
        assert_eq!(s.failure, Some(s.i18n.t("errors.offline")));
        Arc::make_mut(snap.state.as_mut().unwrap()).last_download_run =
            Some(grimoire_core::DownloadRunSummary {
                finished_at: 42,
                saved: 1,
                failed: 0,
            });
        s.receive(snap.clone());
        assert!(s.failure.is_none());

        let m = Arc::make_mut(snap.state.as_mut().unwrap());
        m.error = Some("offline".into());
        snap.failure_seq += 1;
        snap.last_failure = Some("offline".into());
        s.receive(snap.clone());
        assert!(s.failure.is_some());
        Arc::make_mut(snap.state.as_mut().unwrap())
            .download_queue
            .get_or_insert_with(Default::default)
            .saved = 2;
        s.receive(snap);
        assert!(s.failure.is_none());
    }

    #[test]
    fn toast_stack_renders_actions_and_closes() {
        let mut rt = desktop().headless_runtime((960., 720.), Env::new(false, 1.));
        rt.update(|s, _| {
            s.scene("en", false);
            s.toast_action("Book removed", ToastTone::Info, "Undo", |s: &mut State| {
                s.route = Route::Downloads;
            });
        });
        rt.frame(0.);
        assert!(rt.find("toast-1").is_some());
        rt.click("toast-action-1");
        rt.frame(0.);
        assert_eq!(rt.state.route, Route::Downloads);
        assert!(rt.find("toast-1").is_none());
        rt.update(|s, _| s.toast_error("Failed to save"));
        rt.frame(0.);
        assert!(rt.find("toast-2").is_some());
        rt.click("toast-close-2");
        rt.frame(0.);
        assert!(rt.state.toasts.is_empty());
    }

    #[test]
    fn reader_identity_is_scoped_by_source_and_url() {
        let mut state = State::default();
        let mut m = ReaderState {
            view: ViewName::Book,
            book: Some(Default::default()),
            ..Default::default()
        };
        let book = state.model_route(&m);
        m.view = ViewName::Reader;
        m.chapter = Some(Default::default());
        let Route::Reader {
            novel_id,
            chapter_id,
        } = state.model_route(&m)
        else {
            panic!()
        };
        assert_eq!(book, Route::BookDetail(novel_id));
        assert_ne!(novel_id, chapter_id);
        m.view = ViewName::Book;
        m.book.as_mut().unwrap().source_id = "2".into();
        assert_ne!(book, state.model_route(&m));
    }
}
