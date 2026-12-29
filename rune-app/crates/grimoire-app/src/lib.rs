//! The only owner of window state and the sidecar lifetime.
pub mod views;
use grimoire_core::{
    Command, CoverCache, ReaderState, Route, SettingsTab, SidecarManager, StartupPhase,
    StartupState, ViewName,
};
use grimoire_i18n::I18n;
use grimoire_theme::{TITLEBAR, components::ShellAction};
use rune::{App, AppHandle, AppSpec, TextEdit, Titlebar};
use std::{collections::HashMap, sync::Arc};
use tokio::runtime::Runtime;

struct Engine {
    manager: Arc<SidecarManager>,
    runtime: Runtime,
    handle: AppHandle<State>,
}

pub struct State {
    pub i18n: I18n,
    pub startup: StartupState,
    pub route: Route,
    pub collapsed: bool,
    pub covers: Option<Arc<CoverCache>>,
    pub search: TextEdit,
    pub preview: Vec<grimoire_core::preview::LibraryRow>,
    pub book_detail: views::book_detail::BookDetailUi,
    pub migrate: views::migrate::MigrateUi,
    engine: Option<Engine>,
    error: bool,
    ids: HashMap<(String, String, Option<String>), i64>,
}

impl Default for State {
    fn default() -> Self {
        Self {
            i18n: I18n::new(&std::env::var("LANG").unwrap_or_default()),
            startup: StartupState::default(),
            route: Route::default(),
            collapsed: false,
            covers: None,
            search: TextEdit::new(""),
            preview: Vec::new(),
            book_detail: Default::default(),
            migrate: Default::default(),
            engine: None,
            error: false,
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
            ViewName::Browse | ViewName::NovelUpdates => Route::Browse,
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
    fn receive(&mut self, snapshot: StartupState) {
        if snapshot.generation < self.startup.generation {
            return;
        }
        if snapshot.generation != self.startup.generation
            || snapshot.cover_base_url != self.startup.cover_base_url
        {
            self.covers = snapshot
                .cover_base_url
                .as_deref()
                .and_then(|s| CoverCache::new(s).ok())
                .map(Arc::new);
        }
        if let Some(model) = &snapshot.state {
            self.preview.clear();
            self.route = self.model_route(model);
        }
        self.startup = snapshot;
        if let Some(model) = self.startup.state.clone() {
            views::book_detail::on_state(self, &model);
            views::migrate::on_state(self, &model);
        }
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
        engine.runtime.spawn(async move {
            let result = work.await;
            handle.update(move |s, _| {
                if s.startup.generation == generation {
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
        self.error = false;
        let Some(engine) = &self.engine else {
            return;
        };
        // Capture this generation's writer before spawning the future.
        let Ok(rpc) = engine.manager.rpc() else {
            self.error = true;
            return;
        };
        self.background(async move { rpc.call(command).await }, |s, reply| {
            if reply.is_err() {
                s.error = true;
                if let Some(model) = s.startup.state.clone() {
                    s.route = s.model_route(&model);
                }
            }
        });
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
    pub fn dispatch(&mut self, action: ShellAction) {
        let Some(model) = self.startup.state.as_ref() else {
            return;
        };
        let cmd = match action {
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
                    Route::Settings(_) => Command::ShowSettings,
                    Route::BookDetail(_) | Route::Reader { .. } => return,
                }
            }
        };
        self.send(cmd);
    }

    fn stop(&mut self, _: &mut rune::Tx) {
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
    let mut events = manager.subscribe();
    let initial = events.borrow_and_update().clone();
    let task = runtime.handle().clone();
    let engine = Engine {
        manager,
        runtime,
        handle: handle.clone(),
    };
    handle.update(move |s, _| {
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

pub fn desktop() -> App<State> {
    let app = App::new(AppSpec::<State> {
        min_size: Some((760., 540.)),
        scenes: &[
            ("shell-en", |s| s.scene("en", false)),
            ("shell-ar", |s| s.scene("ar", false)),
            ("recovery", |s| s.scene("en", true)),
            ("book-local-menu", views::book_detail::scene_local_menu),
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
    .on_close(State::stop)
    .on_quit(State::stop);
    let handle = app.handle();
    app.on_ready(move |_| {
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
