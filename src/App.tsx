import { useCallback, useEffect, useRef, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { open } from "@tauri-apps/plugin-dialog";
import type { RepositoryDraft } from "./utils/repository";
import { getCurrentWindow } from "@tauri-apps/api/window";
import { AlertCircle, X } from "lucide-react";
import type { ReaderState, StartupPhase, ViewName } from "./api/types";
import {
  getInitialState,
  onRpcError,
  openDataFolder,
  restartSidecar,
  rpc,
  setCloseToTray,
  subscribeDaemon,
} from "./api/client";
import {
  connectDaemonStartup,
  formatStartupTechnicalDetails,
  STARTUP_SLOW_MS,
  STARTUP_TIMEOUT_MS,
} from "./utils/daemonStartup";
import { useAppUpdate } from "./api/appUpdate";
import { useChapterAlerts } from "./api/chapterAlerts";
import {
  APP_MENU_ACTION_EVENT,
  advancePendingBookImport,
  computeMenuItemStates,
  isAppMenuAction,
  navViewForMenuAction,
  type PendingBookImport,
} from "./utils/appMenu";
import { useBrowsingRecorder } from "./utils/browsingHistory";
import { useTaskLogRecorder } from "./utils/taskLog";
import { answerFlush, FLUSH_EVENT, type FlushRequest } from "./utils/closing";
import { flushReaderBeforeNavigate } from "./utils/readerFlush";
import { createUserActivity, watchUserActivity } from "./utils/userActivity";
import { handleGlobalContextMenu } from "./utils/contextMenu";
import { READER_WIDTH_PX, readDesktopPrefs, useDesktopPrefs } from "./utils/desktopPrefs";
import { platform } from "./utils/platform";
import { windowDragProps } from "./utils/windowDrag";
import { NAV_VIEWS, navViewForDigit } from "./utils/navOrder";
import { applyTheme, isDark, readStartupTheme, saveStartupTheme } from "./utils/startupTheme";
import { resolveVisibleView } from "./utils/novelUpdates";
import { readAloud, useReadAloud, useReadAloudSync } from "./utils/readAloudRuntime";
import { cloudError } from "./utils/cloudAccount";
import {
  CLOUD_INTRO_SETTLE_MS,
  cloudAccountGate,
  hasBlockingOverlay,
  isReadAloudBlocking,
  shouldDeferCloudIntroSession,
  shouldShowCloudIntro,
} from "./utils/cloudIntroPolicy";
import { useI18n } from "./i18n";
import { AppLogo } from "./components/AppLogo";
import { AppUpdateButton } from "./components/AppUpdateButton";
import { CloudIntroDialog } from "./components/CloudIntroDialog";
import { ExtensionSyncUpgradeDialog } from "./components/ExtensionSyncUpgradeDialog";
import { CoverRetryProvider } from "./components/CoverImage";
import { ReadAloudBar } from "./components/ReadAloudBar";
import { IncognitoBanner } from "./components/IncognitoBanner";
import { Sidebar } from "./components/Sidebar";
import { Disclosure } from "./components/Disclosure";
import { ToastSlot, toastCard, useToast } from "./components/Toast";
import { useUntakenError } from "./utils/inlineError";
import { MacTitleBar, WindowDragBar, WindowFrame } from "./components/WindowControls";
import { ShortcutsModal } from "./components/ShortcutsModal";
import { SourceSettingsDialog } from "./components/SourceSettingsDialog";
import { GuidedTourHost } from "./components/GuidedTour";
import { WelcomeModal } from "./components/WelcomeModal";
import { ReaderSkeleton, useDelayedLoading } from "./components/Skeletons";
import { LibraryView } from "./views/LibraryView";
import { BrowseView } from "./views/BrowseView";
import { BookDetailView } from "./views/BookDetailView";
import { READER_THEMES, ReaderView, SavedCopyReader, resolveReaderTheme } from "./views/ReaderView";
import { HistoryView } from "./views/HistoryView";
import { UpdatesView } from "./views/UpdatesView";
import { DownloadsView } from "./views/DownloadsView";
import { ExtensionsView } from "./views/ExtensionsView";
import { SettingsView, type SettingsSectionId } from "./views/SettingsView";
import { NovelUpdatesView } from "./views/NovelUpdatesView";
import { SourceBrowserPanel } from "./components/SourceBrowserPanel";
import { Button } from "./components/ui/button";
import { UiProviders } from "./components/ui/providers";

/** Open layers that own Escape and the keyboard: dialogs, menus and select popups. */
const OVERLAY_SELECTOR = '[role="dialog"], [role="alertdialog"], [role="menu"], [role="listbox"], dialog[open]';

export default function App() {
  return (
    <WindowFrame>
      <UiProviders>
        <AppShell />
      </UiProviders>
    </WindowFrame>
  );
}

function AppShell() {
  const { t } = useI18n();
  const { showToast } = useToast();
  const [state, setState] = useState<ReaderState | null>(null);
  const [repoLink, setRepoLink] = useState<RepositoryDraft | null>(null);
  const [quietLaunch, setQuietLaunch] = useState<boolean | null>(null);
  const [navigatorOnline, setNavigatorOnline] = useState(() =>
    typeof navigator === "undefined" ? true : navigator.onLine,
  );
  const [tourActive, setTourActive] = useState(false);
  const [welcomeShownThisSession, setWelcomeShownThisSession] = useState(false);
  const [leftLandingBeforeShow, setLeftLandingBeforeShow] = useState(false);
  const [cloudIntroDeferred, setCloudIntroDeferred] = useState(false);
  const [blockingOverlayOpen, setBlockingOverlayOpen] = useState(false);
  const [cloudIntroVisible, setCloudIntroVisible] = useState(false);
  const [cloudIntroSignIn, setCloudIntroSignIn] = useState<
    { phase: "starting"; priorError: string | undefined } | { phase: "signingIn" } | null
  >(null);
  const cloudIntroDecidedRef = useRef(false);
  const readAloudSnap = useReadAloud();
  const [extensionsSearch, setExtensionsSearch] = useState<{ query: string; seq: number } | null>(null);
  const [settingsSectionRequest, setSettingsSectionRequest] = useState<{
    section: SettingsSectionId;
    seq: number;
    sawBusy: boolean;
  } | null>(null);
  const [pendingImport, setPendingImport] = useState<PendingBookImport | null>(null);
  const [overlayOpen, setOverlayOpen] = useState(false);
  const settingsSectionSeqRef = useRef(0);
  const extensionsSearchSeqRef = useRef(0);
  const ready = state !== null;
  // The window closes or hides: what was read last is saved first.
  useEffect(() => {
    const subscription = listen<FlushRequest>(FLUSH_EVENT, (event) =>
      answerFlush(event.payload, {
        stopAudio: () => readAloud?.stop(),
        flush: flushReaderBeforeNavigate,
        answer: (id) => invoke("reader_flushed", { id }),
      }),
    );
    return () => void subscription.then((stop) => stop()).catch(() => {});
  }, []);
  useEffect(() => {
    if (!ready) return;
    let active = true;
    const receive = async () => {
      if (!active) return;
      const draft = await invoke<RepositoryDraft | null>("take_repo_link");
      if (!draft || !active) return;
      await flushReaderBeforeNavigate();
      await rpc("cancelRepository");
      setExtensionsSearch(null);
      setRepoLink(draft);
      await rpc("showExtensions");
    };
    const check = () => void receive().catch(() => {});
    // Subscribe before draining the launch request so a second instance can't race startup.
    const subscription = listen("repo-link-ready", check);
    void subscription.then(check).catch(() => {});
    return () => {
      active = false;
      void subscription.then((stop) => stop()).catch(() => {});
    };
  }, [ready]);
  const [coverBaseUrl, setCoverBaseUrl] = useState<string | null>(null);
  const [startupError, setStartupError] = useState<string | null>(null);
  const [engineExited, setEngineExited] = useState<string | null>(null);
  const [errorDetails, setErrorDetails] = useState<string | null>(null);
  const [startupPhase, setStartupPhase] = useState<StartupPhase>("spawning");
  const [stderrTail, setStderrTail] = useState<string[]>([]);
  const [startupSlow, setStartupSlow] = useState(false);
  const [startupTimedOut, setStartupTimedOut] = useState(false);
  const [startupAttempt, setStartupAttempt] = useState(0);
  const [restarting, setRestarting] = useState(false);
  const [rpcError, setRpcError] = useState<string | null>(null);
  const untakenError = useUntakenError(state?.error ?? null);
  const [showBusyBar, setShowBusyBar] = useState(false);
  const [showShortcuts, setShowShortcuts] = useState(false);
  const [switchingChapter, setSwitchingChapter] = useState(false);
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const [systemDark, setSystemDark] = useState(() =>
    window.matchMedia("(prefers-color-scheme: dark)").matches,
  );

  const viewRef = useRef<ViewName | null>(null);
  viewRef.current = state?.view ?? null;
  const navOptions = {
    hasDownloads: Boolean(state?.downloadQueue),
    showNovelUpdates: desktopPrefs.showNovelUpdates,
  };
  const navOptionsRef = useRef(navOptions);
  navOptionsRef.current = navOptions;
  const showShortcutsRef = useRef<boolean>(false);
  showShortcutsRef.current = showShortcuts;
  const sawChapterSwitchBusyRef = useRef<boolean>(false);
  const switchStartChapterUrlRef = useRef<string | null>(null);
  const currentChapterUrlRef = useRef<string | null>(null);
  currentChapterUrlRef.current = state?.chapter?.url ?? null;
  const generationRef = useRef<number>(0);
  const mountedRef = useRef<boolean>(true);
  const startupAttemptRef = useRef<number>(0);
  startupAttemptRef.current = startupAttempt;

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  const beginChapterSwitch = useCallback(() => {
    sawChapterSwitchBusyRef.current = false;
    switchStartChapterUrlRef.current = currentChapterUrlRef.current;
    setSwitchingChapter(true);
  }, []);

  const endChapterSwitch = useCallback(() => {
    sawChapterSwitchBusyRef.current = false;
    switchStartChapterUrlRef.current = null;
    setSwitchingChapter(false);
  }, []);

  // New-chapter notifications from library updates.
  useChapterAlerts(state?.chapterAlerts);
  useBrowsingRecorder(state);
  useTaskLogRecorder(state);
  useReadAloudSync(state?.recoveryOpen ? null : state, coverBaseUrl, beginChapterSwitch, endChapterSwitch);

  // Runs without engine state too, so an update can still rescue a build whose engine won't start.
  const appUpdate = useAppUpdate({
    autoCheck: desktopPrefs.autoCheckAppUpdates && !state?.offline,
    channel: desktopPrefs.updateChannel,
  });

  const stateRef = useRef<ReaderState | null>(null);
  stateRef.current = state;
  const desktopPrefsRef = useRef(desktopPrefs);
  desktopPrefsRef.current = desktopPrefs;
  const appUpdateRef = useRef(appUpdate);
  appUpdateRef.current = appUpdate;
  const tRef = useRef(t);
  tRef.current = t;

  const openSettingsSection = useCallback(async (section: SettingsSectionId) => {
    const current = stateRef.current;
    if (!current) return;
    if (current.view === "SETTINGS") {
      setSettingsSectionRequest({
        section,
        seq: ++settingsSectionSeqRef.current,
        sawBusy: false,
      });
      return;
    }
    if (current.busy) return;
    const seq = ++settingsSectionSeqRef.current;
    setSettingsSectionRequest({ section, seq, sawBusy: false });
    try {
      await rpc("showSettings");
    } catch {
      setSettingsSectionRequest((prev) => (prev?.seq === seq ? null : prev));
    }
  }, []);

  const shownSwitch = useRef<string | undefined>(undefined);
  useEffect(() => {
    const id = state?.cloud?.accountMismatch?.id;
    if (!id || shownSwitch.current === id || state?.busy || state?.view === "READER") return;
    shownSwitch.current = id;
    void openSettingsSection("account");
  }, [state?.cloud?.accountMismatch?.id, state?.busy, state?.view, openSettingsSection]);

  // Only discard an unconsumed Settings section request if an engine busy cycle completed without
  // reaching Settings (meaning `showSettings` was declined). Unrelated idle snapshots in the old
  // view while `showSettings` is still in transit leave the pending request intact.
  useEffect(() => {
    if (!settingsSectionRequest || !state || state.view === "SETTINGS") return;
    if (state.busy && !settingsSectionRequest.sawBusy) {
      setSettingsSectionRequest((prev) => (prev ? { ...prev, sawBusy: true } : null));
    } else if (!state.busy && settingsSectionRequest.sawBusy) {
      setSettingsSectionRequest(null);
    }
  }, [settingsSectionRequest, state]);

  // Track open dialogs/menus on macOS so native menu items gray out whenever an overlay owns UI.
  useEffect(() => {
    if (platform !== "macos" || typeof MutationObserver === "undefined") return;
    const syncOverlay = () => {
      setOverlayOpen(Boolean(document.querySelector(OVERLAY_SELECTOR)));
    };
    syncOverlay();
    const observer = new MutationObserver(syncOverlay);
    observer.observe(document.body, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ["open", "role"],
    });
    return () => observer.disconnect();
  }, []);

  const menuItemStates = computeMenuItemStates(state, appUpdate.canUpdate, overlayOpen);

  // Keep native macOS menu items enabled only when their actions can actually run.
  useEffect(() => {
    if (platform !== "macos") return;
    void invoke("set_menu_item_states", {
      syncEnabled: menuItemStates.syncEnabled,
      importEnabled: menuItemStates.importEnabled,
      checkUpdatesEnabled: menuItemStates.checkUpdatesEnabled,
      navEnabled: menuItemStates.navEnabled,
    }).catch(() => {});
  }, [
    menuItemStates.syncEnabled,
    menuItemStates.importEnabled,
    menuItemStates.checkUpdatesEnabled,
    menuItemStates.navEnabled,
  ]);

  // Complete a File -> Import EPUB / TXT request: run prepareBookImport once idle, then open
  // Library if needed once the preview is ready (avoiding showLibrary's pre-busy snapshot race).
  useEffect(() => {
    const step = advancePendingBookImport(pendingImport, state);
    if (step.kind === "wait") {
      if (step.next) setPendingImport(step.next);
      return;
    }
    if (step.kind === "clear") {
      setPendingImport(null);
      return;
    }
    if (step.kind === "prepareImport") {
      setPendingImport(step.next);
      void rpc("prepareBookImport", { path: step.path })
        .then(() => {
          if (!step.next) return;
          setPendingImport((cur) =>
            cur && cur.phase === "openLibrary" && cur.path === step.path && !cur.sawBusy
              ? { ...cur, sawBusy: true }
              : cur,
          );
        })
        .catch(() => setPendingImport(null));
      return;
    }
    setPendingImport(step.next);
    void (async () => {
      if (stateRef.current?.view === "READER") {
        await flushReaderBeforeNavigate();
      }
      await rpc("showLibrary");
    })().catch(() => setPendingImport(null));
  }, [pendingImport, state?.view, state?.busy, state?.bookImportPreview, state?.error]);

  // Native macOS application menu actions.
  useEffect(() => {
    let active = true;
    const flushIfReading = async () => {
      if (stateRef.current?.view === "READER") {
        await flushReaderBeforeNavigate();
      }
    };

    const subscription = listen<string>(APP_MENU_ACTION_EVENT, (event) => {
      if (!active || !isAppMenuAction(event.payload)) return;
      const action = event.payload;
      const currentState = stateRef.current;

      if (action === "toggle-sidebar") {
        updateDesktopPrefs({ sidebarCompact: !desktopPrefsRef.current.sidebarCompact });
        return;
      }

      const hasOpenOverlay = Boolean(document.querySelector(OVERLAY_SELECTOR));

      if (action === "check-updates") {
        const states = computeMenuItemStates(currentState, appUpdateRef.current.canUpdate);
        if (!states.checkUpdatesEnabled) return;
        void (async () => {
          if (currentState && !hasOpenOverlay && !currentState.busy) {
            await flushIfReading();
            await openSettingsSection("about");
          }
          if (appUpdateRef.current.canUpdate && !stateRef.current?.offline) {
            await appUpdateRef.current.check();
          }
        })().catch(() => {});
        return;
      }

      if (!currentState) return;

      if (action === "sync-now") {
        if (computeMenuItemStates(currentState, appUpdateRef.current.canUpdate).syncEnabled) {
          void rpc("syncCloudNow").catch(() => {});
        }
        return;
      }

      // Decline view-changing native menu actions while a webview modal/menu owns the UI
      // (matching Cmd+1..9) so unsaved modal drafts are never silently discarded.
      if (hasOpenOverlay) return;

      const navTarget = navViewForMenuAction(action);
      if (navTarget) {
        if (currentState.busy) return;
        const methodMap: Partial<Record<ViewName, string>> = {
          LIBRARY: "showLibrary",
          UPDATES: "showUpdates",
          BROWSE: "showBrowse",
          DOWNLOADS: "showDownloads",
          EXTENSIONS: "showExtensions",
        };
        const method = methodMap[navTarget];
        if (method) {
          setExtensionsSearch(null);
          void (async () => {
            await flushIfReading();
            await rpc(method);
          })().catch(() => {});
        }
        return;
      }

      switch (action) {
        case "about":
          void (async () => {
            await flushIfReading();
            await openSettingsSection("about");
          })().catch(() => {});
          break;
        case "settings":
          if (currentState.busy && currentState.view !== "SETTINGS") break;
          void (async () => {
            await flushIfReading();
            await rpc("showSettings");
          })().catch(() => {});
          break;
        case "guided-tour":
          void (async () => {
            await flushIfReading();
            await openSettingsSection("tours");
          })().catch(() => {});
          break;
        case "import-book": {
          if (currentState.busy) break;
          void (async () => {
            await flushIfReading();
            const path = await open({
              multiple: false,
              directory: false,
              filters: [{ name: tRef.current("library.books"), extensions: ["epub", "txt"] }],
            });
            if (typeof path === "string" && path) {
              setPendingImport({ path, phase: "prepare" });
            }
          })().catch(() => {});
          break;
        }
      }
    });
    return () => {
      active = false;
      void subscription.then((stop) => stop()).catch(() => {});
    };
  }, [openSettingsSection, updateDesktopPrefs]);

  // The shell handles the close, so it needs the stored choice at launch. Settings tells it about changes.
  useEffect(() => {
    // Without a tray, closing quits the app as usual; the setting says so when it is turned on.
    if (readDesktopPrefs().closeToTray) void setCloseToTray(true).catch(() => {});
  }, []);

  // Someone using the window keeps sync's nudge socket open; half an hour without closes it.
  useEffect(() => {
    const activity = createUserActivity({ send: () => void rpc("userActive").catch(() => {}) });
    return watchUserActivity(window, activity);
  }, []);

  // Suppress WebKit's native Back/Reload menu on non-editable UI chrome and dialog backdrops while
  // preserving custom app menus, text inputs, and active text selections.
  useEffect(() => {
    const onContextMenu = (e: MouseEvent) => handleGlobalContextMenu(e);
    document.addEventListener("contextmenu", onContextMenu);
    return () => document.removeEventListener("contextmenu", onContextMenu);
  }, []);

  // Track OS dark mode changes.
  useEffect(() => {
    const mq = window.matchMedia("(prefers-color-scheme: dark)");
    const onChange = (e: MediaQueryListEvent) => setSystemDark(e.matches);
    mq.addEventListener("change", onChange);
    return () => mq.removeEventListener("change", onChange);
  }, []);

  // Surface failed RPC transport calls instead of dropping them silently.
  useEffect(() => {
    return onRpcError((message) => {
      setRpcError(message);
    });
  }, []);

  const currentView = state?.view ?? null;
  const engineBusy = state?.busy ?? false;
  // Keep readers out of NovelUpdates when it is turned off in Settings.
  // Wait for an idle snapshot so the sidecar does not drop showLibrary during a busy transition.
  useEffect(() => {
    if (currentView && !engineBusy && resolveVisibleView(currentView, desktopPrefs.showNovelUpdates) !== currentView) {
      void rpc("showLibrary").catch(() => {});
    }
  }, [currentView, engineBusy, desktopPrefs.showNovelUpdates]);

  // Connect to the JVM sidecar through Tauri IPC.
  // Listener registration completes before `getInitialState()` so early state/exit events cannot be dropped.
  useEffect(() => {
    return connectDaemonStartup({
      subscribeDaemon,
      getInitialState,
      onReady: (info) => {
        const gen = info.generation ?? 0;
        if (gen > 0 && gen < generationRef.current) return;
        if (gen > generationRef.current) generationRef.current = gen;
        setCoverBaseUrl(info.coverBaseUrl);
        setStartupPhase("waiting_initial_state");
        setStartupError(null);
        setEngineExited(null);
        setErrorDetails(null);
        setStartupTimedOut(false);
        setRestarting(false);
      },
      onState: (nextState) => {
        setState(nextState);
        setStartupPhase("running");
        setStartupSlow(false);
        setStartupTimedOut(false);
        setRestarting(false);
      },
      onExited: (info) => {
        const gen = info.generation ?? 0;
        if (gen > 0 && gen < generationRef.current) return;
        if (gen > generationRef.current) generationRef.current = gen;
        setStartupPhase("exited");
        setStartupTimedOut(false);
        setRestarting(false);
        setErrorDetails(info.details ?? null);
        if (!info.wasReady) {
          setStartupError(info.message);
        } else {
          setEngineExited(info.message);
        }
      },
      onTimeout: (info) => {
        const gen = info.generation ?? 0;
        if (gen > 0 && gen < generationRef.current) return;
        if (gen > generationRef.current) generationRef.current = gen;
        setStartupPhase(info.phase ?? "timed_out");
        if (info.stderrTail) setStderrTail(info.stderrTail);
        if (info.details) setErrorDetails(info.details);
        setRestarting(false);
        if (stateRef.current) {
          setEngineExited(tRef.current("engine.startTimedOut"));
          return;
        }
        setStartupSlow(true);
        setStartupTimedOut(true);
      },
      onSnapshot: (snap) => {
        const snapGen = typeof snap.generation === "number" ? snap.generation : 0;
        if (snapGen > 0 && snapGen < generationRef.current) return;
        if (snapGen > generationRef.current) generationRef.current = snapGen;
        if (snap.coverBaseUrl) setCoverBaseUrl(snap.coverBaseUrl);
        if (snap.startupPhase) setStartupPhase(snap.startupPhase);
        if (snap.stderrTail) setStderrTail(snap.stderrTail);
        if (snap.state) {
          setState(snap.state);
          setStartupSlow(false);
          setStartupTimedOut(false);
          setRestarting(false);
        }
        if (snap.startupError) setStartupError(snap.startupError);
        if (snap.exited && snap.exitError) setEngineExited(snap.exitError);
        if (snap.errorDetails) setErrorDetails(snap.errorDetails);
        if (snap.startupPhase === "timed_out" && !snap.state && !snap.startupError) {
          setStartupSlow(true);
          setStartupTimedOut(true);
          setRestarting(false);
        }
      },
      onError: (err) => {
        setStartupError(String(err));
      },
    });
  }, []);

  // Watchdog while waiting for the first engine state:
  // 0-10s stays on the clean splash, 10s reveals recovery actions, 30s moves to the timeout screen.
  useEffect(() => {
    if (state || startupError || engineExited || startupTimedOut) return;
    const attempt = startupAttempt;
    const slowTimer = window.setTimeout(() => {
      if (!mountedRef.current || startupAttemptRef.current !== attempt) return;
      setStartupSlow(true);
    }, STARTUP_SLOW_MS);
    const timeoutTimer = window.setTimeout(() => {
      if (!mountedRef.current || startupAttemptRef.current !== attempt) return;
      setStartupSlow(true);
      setStartupTimedOut(true);
      setRestarting(false);
      // Do not gate this async fallback on a flag scoped to this effect: calling `setStartupTimedOut(true)`
      // triggers effect cleanup before the IPC reply resolves.
      void getInitialState()
        .then((snap) => {
          if (!mountedRef.current || startupAttemptRef.current !== attempt) return;
          if (snap.state) {
            setState(snap.state);
            setStartupPhase("running");
            setStartupSlow(false);
            setStartupTimedOut(false);
            return;
          }
          if (snap.startupPhase) setStartupPhase(snap.startupPhase);
          if (snap.stderrTail) setStderrTail(snap.stderrTail);
          if (snap.errorDetails) setErrorDetails(snap.errorDetails);
          if (snap.startupError) setStartupError(snap.startupError);
          if (snap.exited && snap.exitError) setEngineExited(snap.exitError);
        })
        .catch(() => {});
    }, STARTUP_TIMEOUT_MS);
    return () => {
      window.clearTimeout(slowTimer);
      window.clearTimeout(timeoutTimer);
    };
  }, [state, startupError, engineExited, startupTimedOut, startupAttempt]);

  // Until the engine answers, the window keeps the theme it had last time.
  const [startupTheme] = useState(readStartupTheme);
  const { themeMode, colorTheme } = state?.appearance ?? startupTheme;
  const resolvedDark = isDark(themeMode, systemDark);

  // Apply theme, palette & optional AMOLED black CSS variables immediately.
  useEffect(() => {
    applyTheme(resolvedDark, colorTheme, desktopPrefs.amoledBlack);
  }, [resolvedDark, colorTheme, desktopPrefs.amoledBlack]);
  useEffect(() => {
    if (ready) saveStartupTheme({ themeMode, colorTheme });
  }, [ready, themeMode, colorTheme]);

  // Debounce top loading bar so sub-180ms actions never flicker.
  useEffect(() => {
    if (!state?.busy) {
      setShowBusyBar(false);
      return;
    }
    const id = window.setTimeout(() => setShowBusyBar(true), 180);
    return () => window.clearTimeout(id);
  }, [state?.busy]);

  // Clear chapter-switch transition once the load settles, chapter changes, view leaves READER,
  // or no busy transition arrives (e.g. no-op at first/last chapter or conflated instant switch).
  useEffect(() => {
    if (!switchingChapter) return;
    if (state?.busy) {
      sawChapterSwitchBusyRef.current = true;
      return;
    }
    const chapterChanged =
      state?.view === "READER" &&
      state.chapter?.url != null &&
      state.chapter.url !== switchStartChapterUrlRef.current;
    if (sawChapterSwitchBusyRef.current || chapterChanged || state?.view !== "READER") {
      sawChapterSwitchBusyRef.current = false;
      switchStartChapterUrlRef.current = null;
      setSwitchingChapter(false);
      return;
    }
    // Safety fallback if the RPC was a no-op (first/last chapter) and never transitioned to busy.
    const id = window.setTimeout(() => {
      if (!sawChapterSwitchBusyRef.current) {
        switchStartChapterUrlRef.current = null;
        setSwitchingChapter(false);
      }
    }, 350);
    return () => window.clearTimeout(id);
  }, [switchingChapter, state?.busy, state?.view, state?.chapter?.url]);

  const showChapterSwitchShell = Boolean(
    switchingChapter && state?.view === "BOOK" && state?.busy,
  );
  const showChapterSwitchSkeleton = useDelayedLoading(showChapterSwitchShell, 200);

  // Desktop keyboard & mouse-back shortcuts.
  useEffect(() => {
    const toggleFullscreen = async () => {
      try {
        const win = getCurrentWindow();
        const isFs = await win.isFullscreen();
        await win.setFullscreen(!isFs);
      } catch {
        // Ignore on platforms where fullscreen API is unavailable.
      }
    };

    const onKeyDown = (e: KeyboardEvent) => {
      if (e.defaultPrevented) return;
      const view = viewRef.current;

      if (e.key === "F11") {
        e.preventDefault();
        void toggleFullscreen();
        return;
      }

      const target = e.target as HTMLElement | null;
      const typing =
        target?.tagName === "INPUT" ||
        target?.tagName === "TEXTAREA" ||
        target?.tagName === "SELECT" ||
        target?.isContentEditable;

      const hasOpenOverlay = Boolean(
        document.querySelector(OVERLAY_SELECTOR),
      );

      // Ctrl/Cmd+F focuses the active view's search input if no dialog is open (Reader handles its own find bar).
      if ((e.ctrlKey || e.metaKey) && !e.altKey && !hasOpenOverlay && view !== "READER" && e.key.toLowerCase() === "f") {
        const input = document.querySelector<HTMLInputElement>('[data-search-input="true"]');
        if (input) {
          e.preventDefault();
          input.focus();
          input.select();
        }
        return;
      }

      if (typing || !view) return;

      // Ctrl/Cmd+1..9 opens the sidebar entry in that position.
      const numbered = navViewForDigit(e.key, navOptionsRef.current);
      if (numbered && (e.ctrlKey || e.metaKey) && !e.altKey && !hasOpenOverlay) {
        e.preventDefault();
        setExtensionsSearch(null);
        if (view === "READER") flushReaderBeforeNavigate();
        void rpc(NAV_VIEWS[numbered].method).catch(() => {});
        return;
      }

      // Quick search focus with `/`.
      if (e.key === "/" && !e.ctrlKey && !e.metaKey && !e.altKey && !hasOpenOverlay && view !== "READER") {
        const input = document.querySelector<HTMLInputElement>('[data-search-input="true"]');
        if (input) {
          e.preventDefault();
          input.focus();
          input.select();
        }
        return;
      }

      // Keyboard shortcuts cheat sheet toggle with `?`.
      if (e.key === "?" && !e.ctrlKey && !e.metaKey && !e.altKey) {
        if (showShortcutsRef.current) {
          e.preventDefault();
          setShowShortcuts(false);
          return;
        }
        if (!hasOpenOverlay) {
          e.preventDefault();
          setShowShortcuts(true);
          return;
        }
      }

      // Alt+ArrowLeft or Cmd+[ navigates back.
      const isBackCombo =
        (e.altKey && e.key === "ArrowLeft") || (e.metaKey && !e.ctrlKey && e.key === "[");
      if ((isBackCombo || e.key === "Escape") && !hasOpenOverlay && (view === "BOOK" || view === "READER")) {
        e.preventDefault();
        if (view === "READER") flushReaderBeforeNavigate();
        void rpc("back").catch(() => {});
        return;
      }

      if (
        e.key === "ArrowLeft" &&
        !stateRef.current?.recoveryOpen &&
        !e.ctrlKey &&
        !e.metaKey &&
        !e.altKey &&
        !hasOpenOverlay &&
        view === "READER"
      ) {
        e.preventDefault();
        flushReaderBeforeNavigate();
        beginChapterSwitch();
        void rpc("readPrevious", { chapterSession: stateRef.current?.chapterSession }).catch(endChapterSwitch);
      } else if (
        e.key === "ArrowRight" &&
        !stateRef.current?.recoveryOpen &&
        !e.ctrlKey &&
        !e.metaKey &&
        !e.altKey &&
        !hasOpenOverlay &&
        view === "READER"
      ) {
        e.preventDefault();
        flushReaderBeforeNavigate();
        beginChapterSwitch();
        void rpc("readNext", { chapterSession: stateRef.current?.chapterSession }).catch(endChapterSwitch);
      }
    };

    const onMouseUp = (e: MouseEvent) => {
      // Standard mouse Back side-button (button 3).
      if (e.button !== 3) return;
      const view = viewRef.current;
      if (view !== "BOOK" && view !== "READER") return;
      const hasOpenOverlay = Boolean(
        document.querySelector(OVERLAY_SELECTOR),
      );
      if (hasOpenOverlay) return;
      e.preventDefault();
      if (view === "READER") flushReaderBeforeNavigate();
      void rpc("back").catch(() => {});
    };

    window.addEventListener("keydown", onKeyDown);
    window.addEventListener("mouseup", onMouseUp);
    return () => {
      window.removeEventListener("keydown", onKeyDown);
      window.removeEventListener("mouseup", onMouseUp);
    };
  }, [beginChapterSwitch, endChapterSwitch]);

  const handleRestartEngine = async () => {
    if (restarting) return;
    setRestarting(true);
    setRpcError(null);
    // Keep the mid-session recovery banner visible until daemon://ready arrives.
    try {
      await restartSidecar();
      if (!stateRef.current) {
        setRestarting(false);
        setStartupError(null);
        setEngineExited(null);
        setErrorDetails(null);
        setStderrTail([]);
        setStartupPhase("spawning");
        setStartupSlow(false);
        setStartupTimedOut(false);
        setStartupAttempt((n) => n + 1);
      }
    } catch (err) {
      setRestarting(false);
      const message = err instanceof Error ? err.message : String(err);
      if (stateRef.current) {
        setEngineExited(message);
      } else {
        setStartupError(message);
      }
    }
  };

  const handleOpenDataFolder = () => {
    void openDataFolder().catch(() => {});
  };

  // Track browser online/offline changes for one-time Cloud intro gating and sync reconnect wakeup.
  useEffect(() => {
    const onOnline = () => {
      setNavigatorOnline(true);
      void rpc("networkReturned").catch(() => {});
    };
    const onOffline = () => setNavigatorOnline(false);
    window.addEventListener("online", onOnline);
    window.addEventListener("offline", onOffline);
    return () => {
      window.removeEventListener("online", onOnline);
      window.removeEventListener("offline", onOffline);
    };
  }, []);

  // Determine whether this session started quietly (no deep link or file argument).
  useEffect(() => {
    if (!ready) return;
    let active = true;
    const interrupt = () => {
      if (active) setQuietLaunch(false);
    };
    const subInterrupted = listen("launch-interrupted", interrupt);
    const subRepoLink = listen("repo-link-ready", interrupt);
    void Promise.all([subInterrupted, subRepoLink])
      .then(() => invoke<boolean>("is_quiet_launch"))
      .then((quiet) => {
        if (active) setQuietLaunch((prev) => (prev === false ? false : Boolean(quiet)));
      })
      .catch(() => {
        if (active) setQuietLaunch(false);
      });
    return () => {
      active = false;
      void subInterrupted.then((stop) => stop()).catch(() => {});
      void subRepoLink.then((stop) => stop()).catch(() => {});
    };
  }, [ready]);

  const fatalError = startupError || (!state ? engineExited : null);
  // The browser check card already explains the failure it came from.
  const challengeError = Boolean(state?.error && state.error === state.browserChallenge?.error);
  const activeError = (challengeError ? null : untakenError) || rpcError;

  const welcomeModalOpen = Boolean(
    state &&
      !desktopPrefs.onboardingDismissed &&
      !showShortcuts &&
      state.view === "LIBRARY" &&
      (welcomeShownThisSession || !(state.hasHiddenShelves && !state.hiddenShelvesUnlocked)) &&
      // The first pull can populate both lists while the user is still in setup.
      (welcomeShownThisSession || (state.library.length === 0 && state.history.length === 0)) &&
      !state.backupPreview &&
      !state.bookImportPreview,
  );

  // Never stack the Cloud intro popup on top of or immediately after first-run Welcome setup.
  useEffect(() => {
    if (welcomeModalOpen && !welcomeShownThisSession) {
      setWelcomeShownThisSession(true);
    }
  }, [welcomeModalOpen, welcomeShownThisSession]);

  // Only show during a quiet start on Library; leaving Library defers to the next quiet start.
  useEffect(() => {
    if (!state || cloudIntroVisible || cloudIntroDecidedRef.current) return;
    if (state.view !== "LIBRARY") {
      setLeftLandingBeforeShow(true);
    }
  }, [state?.view, cloudIntroVisible]);

  // Watch DOM overlays across all platforms while the one-time Cloud intro is still pending.
  const watchCloudIntroOverlays =
    ready &&
    !cloudIntroVisible &&
    !cloudIntroDeferred &&
    !desktopPrefs.cloudIntroSeen &&
    !cloudIntroDecidedRef.current;
  useEffect(() => {
    if (!watchCloudIntroOverlays || typeof MutationObserver === "undefined") {
      setBlockingOverlayOpen(false);
      return;
    }
    const sync = () => setBlockingOverlayOpen(hasBlockingOverlay(document));
    sync();
    const observer = new MutationObserver(sync);
    observer.observe(document.body, {
      childList: true,
      subtree: true,
      attributes: true,
      attributeFilter: ["open", "role", "data-slot", "data-guided-tour"],
    });
    return () => observer.disconnect();
  }, [watchCloudIntroOverlays]);

  const otherModalOpen = Boolean(
    blockingOverlayOpen ||
      showShortcuts ||
      state?.sourceSettings ||
      state?.backupPreview ||
      state?.bookImportPreview ||
      state?.pendingRepository ||
      state?.migration ||
      state?.quickView ||
      state?.cloud?.accountMismatch ||
      repoLink ||
      pendingImport,
  );
  const cloudIntroErrorVisible = Boolean(
    fatalError || engineExited || restarting || activeError || state?.browserChallenge,
  );
  const cloudIntroInput = state
    ? {
        ...cloudAccountGate(state.cloud),
        alreadySeen: desktopPrefs.cloudIntroSeen,
        welcomeActiveOrShown: welcomeModalOpen || welcomeShownThisSession,
        isOnLandingScreen: state.view === "LIBRARY",
        leftLandingBeforeShow,
        deferredThisSession: cloudIntroDeferred,
        launchedQuietly: quietLaunch === true && settingsSectionRequest === null,
        online: !state.offline && navigatorOnline,
        tourActive,
        otherModalOpen,
        errorVisible: cloudIntroErrorVisible,
        readAloudActive: isReadAloudBlocking(readAloudSnap?.phase),
      }
    : null;
  const cloudIntroSettled = Boolean(
    state && quietLaunch !== null && state.cloud !== undefined && !state.cloud.loading,
  );
  const cloudIntroEligible = Boolean(cloudIntroInput && shouldShowCloudIntro(cloudIntroInput));
  const cloudIntroShouldDefer = Boolean(
    cloudIntroInput && shouldDeferCloudIntroSession(cloudIntroInput, cloudIntroSettled),
  );

  // Once startup launch/auth has settled, any exclusion latches deferral for the rest of this
  // session (without consuming `cloudIntroSeen`) so the dialog waits for a future quiet start.
  useEffect(() => {
    if (cloudIntroVisible || cloudIntroDeferred || cloudIntroDecidedRef.current) return;
    if (cloudIntroShouldDefer) {
      cloudIntroDecidedRef.current = true;
      setCloudIntroDeferred(true);
    }
  }, [cloudIntroShouldDefer, cloudIntroDeferred, cloudIntroVisible]);

  // Settle quietly on Library before presenting the one-time Cloud intro dialog.
  useEffect(() => {
    if (cloudIntroVisible || cloudIntroDeferred || cloudIntroDecidedRef.current || !cloudIntroEligible) return;
    const timer = window.setTimeout(() => {
      if (cloudIntroDecidedRef.current) return;
      if (hasBlockingOverlay(document)) {
        cloudIntroDecidedRef.current = true;
        setCloudIntroDeferred(true);
        return;
      }
      cloudIntroDecidedRef.current = true;
      setCloudIntroVisible(true);
    }, CLOUD_INTRO_SETTLE_MS);
    return () => window.clearTimeout(timer);
  }, [cloudIntroEligible, cloudIntroDeferred, cloudIntroVisible]);

  // If the account becomes signed in while the dialog is still open, close it immediately.
  useEffect(() => {
    if (cloudIntroVisible && state?.cloud?.email) {
      setCloudIntroVisible(false);
    }
  }, [cloudIntroVisible, state?.cloud?.email]);

  // Surface one feedback toast if a sign-in launched from the intro popup fails or is cancelled,
  // without ever reopening the one-time dialog.
  useEffect(() => {
    if (!cloudIntroSignIn) return;
    const cloud = state?.cloud;
    if (!cloud || cloud.loading) return;
    if (cloud.email) {
      setCloudIntroSignIn(null);
      return;
    }
    if (cloud.signingIn) {
      if (cloudIntroSignIn.phase === "starting") setCloudIntroSignIn({ phase: "signingIn" });
      return;
    }
    if (cloudIntroSignIn.phase === "signingIn") {
      setCloudIntroSignIn(null);
      if (cloud.error && state?.view !== "SETTINGS") {
        showToast(tRef.current(cloudError(cloud.error)), "error", 5000);
      }
      return;
    }
    if (cloud.error && cloud.error !== cloudIntroSignIn.priorError) {
      setCloudIntroSignIn(null);
      if (state?.view !== "SETTINGS") {
        showToast(tRef.current(cloudError(cloud.error)), "error", 5000);
      }
    }
  }, [
    cloudIntroSignIn,
    state?.cloud?.loading,
    state?.cloud?.signingIn,
    state?.cloud?.email,
    state?.cloud?.error,
    state?.view,
    showToast,
  ]);

  const handleCloudIntroShown = useCallback(() => {
    updateDesktopPrefs({ cloudIntroSeen: true });
  }, [updateDesktopPrefs]);

  const handleCloudIntroDismiss = useCallback(() => {
    cloudIntroDecidedRef.current = true;
    setCloudIntroVisible(false);
  }, []);

  const handleCloudIntroSignIn = useCallback(() => {
    cloudIntroDecidedRef.current = true;
    setCloudIntroVisible(false);
    if (stateRef.current?.offline || (typeof navigator !== "undefined" && !navigator.onLine)) {
      showToast(tRef.current("nav.offline"), "error");
      return;
    }
    setCloudIntroSignIn({ phase: "starting", priorError: stateRef.current?.cloud?.error });
    void rpc("startCloudSignIn").catch(() => {
      setCloudIntroSignIn(null);
    });
  }, [showToast]);

  const windowBorderClass = platform === "macos" ? "" : "border border-border";

  const startupFailureMessage = fatalError || (!state && startupTimedOut ? t("engine.startTimedOut") : null);
  const startupFailureDetails =
    !fatalError && startupTimedOut
      ? formatStartupTechnicalDetails(startupPhase, errorDetails, stderrTail)
      : errorDetails;

  if (startupFailureMessage) {
    return (
      <div className={`flex h-full flex-col bg-background ${windowBorderClass}`}>
        <WindowDragBar />
        <div className="flex flex-1 flex-col items-center justify-center p-8 text-center">
          <AppLogo size="lg" className="mb-4" />
          <h1 className="text-title font-semibold text-foreground">{t("engine.couldNotStart")}</h1>
          <p className="mt-1 max-w-[480px] text-body text-muted-foreground select-text">{startupFailureMessage}</p>
          {startupFailureDetails && <TechnicalDetails text={startupFailureDetails} />}
          <div className="mt-4 flex flex-wrap items-center justify-center gap-2">
            <Button variant="primary" disabled={restarting} onClick={handleRestartEngine}>
              {restarting ? t("engine.restarting") : t("common.tryAgain")}
            </Button>
            <Button variant="secondary" onClick={handleOpenDataFolder}>
              {t("engine.openDataFolder")}
            </Button>
          </div>
          {appUpdate.availableVersion && (
            <div className="mt-3 flex flex-col items-center gap-2">
              <AppUpdateButton update={appUpdate} variant="pill" />
              {appUpdate.error && (
                <p role="alert" className="text-meta text-destructive">
                  {appUpdate.error}
                </p>
              )}
            </div>
          )}
        </div>
      </div>
    );
  }

  if (!state) {
    return (
      <div className={`flex h-full flex-col bg-background ${windowBorderClass}`}>
        <WindowDragBar />
        <div
          {...windowDragProps}
          className="flex flex-1 flex-col items-center justify-center p-8 text-center text-muted-foreground"
        >
          <AppLogo size="lg" className="mb-4" />
          <div className="text-body">{startupSlow ? t("engine.startingSlow") : t("engine.starting")}</div>
          {startupSlow && (
            <div className="mt-4 flex flex-wrap items-center justify-center gap-2">
              <Button variant="primary" disabled={restarting} onClick={handleRestartEngine}>
                {restarting ? t("engine.restarting") : t("common.tryAgain")}
              </Button>
              <Button variant="secondary" onClick={handleOpenDataFolder}>
                {t("engine.openDataFolder")}
              </Button>
            </div>
          )}
        </div>
      </div>
    );
  }

  const navigate = (view: ViewName) => {
    const target = resolveVisibleView(view, desktopPrefs.showNovelUpdates);
    if (target === "BOOK" || target === "READER") return;
    setExtensionsSearch(null);
    void rpc(NAV_VIEWS[target].method).catch(() => {});
  };

  const openExtensions = (query?: string) => {
    const trimmed = query?.trim() ?? "";
    setExtensionsSearch(trimmed ? { query: trimmed, seq: ++extensionsSearchSeqRef.current } : null);
    void rpc("showExtensions").catch(() => {});
  };

  const setIncognito = async (on: boolean) => {
    // Submit the debounced public scroll before the sidecar closes the recording gate.
    if (on) await flushReaderBeforeNavigate().catch(() => {});
    await rpc("setHistoryRecording", { enabled: !on }).catch(() => {});
  };

  const visibleView = resolveVisibleView(state.view, desktopPrefs.showNovelUpdates);
  const activeSection: ViewName = resolveVisibleView(
    state.view === "BOOK" || state.view === "READER" ? state.bookOrigin : state.view,
    desktopPrefs.showNovelUpdates,
  );
  const inSubView =
    state.view === "BOOK" ||
    (state.view === "BROWSE" && Boolean(state.browseSource)) ||
    (state.view === "NOVEL_UPDATES" && Boolean(state.novelUpdates?.series));

  const inReaderSurface = state.view === "READER" || showChapterSwitchShell;
  const readerPalette = inReaderSurface
    ? READER_THEMES[
        resolveReaderTheme(
          state.readerSettings.colorTheme,
          resolvedDark,
          desktopPrefs.amoledBlack,
        )
      ]
    : null;

  return (
    <CoverRetryProvider offline={state.offline}>
    <div className={`relative flex h-full w-full flex-col overflow-hidden bg-background ${windowBorderClass}`}>
      {/* Smooth indeterminate debounced loading hairline */}
      {showBusyBar && (
        <div className="pointer-events-none fixed left-0 right-0 top-0 z-50 h-[2px] overflow-hidden bg-accent-soft">
          <div className="h-full w-1/3 rounded-full bg-accent animate-busy-sweep" />
        </div>
      )}

      <MacTitleBar
        surface={readerPalette?.bg}
        borderColor={readerPalette?.border}
      />

      {!state.recoveryOpen && !state.historyRecording && <IncognitoBanner onTurnOff={() => setIncognito(false)} />}

      <div className="relative flex min-h-0 flex-1">
        {state.view === "READER" ? (
          <main className="h-full w-full">
            {state.recoveryOpen ? <SavedCopyReader state={state} /> : <ReaderView key={state.chapterSession}
              state={state}
              coverBaseUrl={coverBaseUrl}
              appDark={resolvedDark}
              onChapterSwitchStart={beginChapterSwitch}
              onChapterSwitchFail={endChapterSwitch}
            />}
          </main>
        ) : showChapterSwitchShell ? (
          (() => {
            const palette = readerPalette!;
            return (
              <main
                className="h-full w-full px-6 pb-12 pt-[88px]"
                style={{ backgroundColor: palette.bg, color: palette.fg }}
              >
                {showChapterSwitchSkeleton && (
                  <ReaderSkeleton maxWidth={READER_WIDTH_PX[desktopPrefs.readerWidth].px} />
                )}
              </main>
            );
          })()
        ) : (
          <>
            <Sidebar
              state={state}
              appUpdate={appUpdate}
              activeSection={activeSection}
              inSubView={inSubView}
              compact={desktopPrefs.sidebarCompact}
              showNovelUpdates={desktopPrefs.showNovelUpdates}
              onToggleCompact={() => updateDesktopPrefs({ sidebarCompact: !desktopPrefs.sidebarCompact })}
              onNavigate={navigate}
              onToggleIncognito={() => setIncognito(state.historyRecording)}
              onSetOffline={(offline) => void rpc("offline", { offline }).catch(() => {})}
            />
            <main className="relative flex min-w-0 flex-1 flex-col overflow-hidden bg-background">
              {state.view === "LIBRARY" && (
                <LibraryView state={state} coverBaseUrl={coverBaseUrl} />
              )}
              {state.view === "UPDATES" && (
                <UpdatesView state={state} coverBaseUrl={coverBaseUrl} />
              )}
              {state.view === "DOWNLOADS" && (
                <DownloadsView state={state} coverBaseUrl={coverBaseUrl} />
              )}
              {state.view === "BROWSE" && (
                <BrowseView state={state} coverBaseUrl={coverBaseUrl} />
              )}
              {state.view === "BOOK" && (
                <BookDetailView key={state.chapterSession} state={state} coverBaseUrl={coverBaseUrl} onOpenExtensions={openExtensions} />
              )}
              {state.view === "HISTORY" && (
                <HistoryView state={state} coverBaseUrl={coverBaseUrl} />
              )}
              {state.view === "EXTENSIONS" && (
                <ExtensionsView
                  state={state}
                  coverBaseUrl={coverBaseUrl}
                  repoLink={repoLink}
                  setRepoLink={setRepoLink}
                  initialSearch={extensionsSearch}
                  onConsumeInitialSearch={() => setExtensionsSearch(null)}
                />
              )}
              {state.view === "NOVEL_UPDATES" && desktopPrefs.showNovelUpdates && (
                <NovelUpdatesView state={state} coverBaseUrl={coverBaseUrl} />
              )}
              {state.view === "SETTINGS" && (
                <SettingsView
                  state={state}
                  appUpdate={appUpdate}
                  resolvedDark={resolvedDark}
                  onOpenShortcuts={() => setShowShortcuts(true)}
                  requestedSection={settingsSectionRequest}
                  onConsumeRequestedSection={() => setSettingsSectionRequest(null)}
                />
              )}
            </main>
          </>
        )}
      </div>

      <ReadAloudBar lang={state.book?.novel.lang ?? ""} />

      {state.sourceSettings && (
        <SourceSettingsDialog key={state.sourceSettings.sourceId} panel={state.sourceSettings} offline={state.offline} />
      )}

      {showShortcuts && (
        <ShortcutsModal
          nav={navOptions}
          onClose={() => setShowShortcuts(false)}
        />
      )}

      {/* First-run welcome / onboarding modal for brand-new empty libraries */}
      {welcomeModalOpen && (
        <WelcomeModal
          state={state}
          resolvedDark={resolvedDark}
          online={!state.offline && navigatorOnline}
          onOfferShown={handleCloudIntroShown}
          onAccount={() => {
            updateDesktopPrefs({ onboardingDismissed: true, cloudIntroSeen: true });
            void openSettingsSection("account");
          }}
          onDismiss={(offered) => updateDesktopPrefs({
            onboardingDismissed: true,
            ...(offered && { cloudIntroSeen: true }),
          })}
        />
      )}

      {/* One-time Grimoire Cloud sign-in intro dialog on a quiet Library start */}
      {cloudIntroVisible && (
        <CloudIntroDialog
          onSignIn={handleCloudIntroSignIn}
          onDismiss={handleCloudIntroDismiss}
          onShown={handleCloudIntroShown}
        />
      )}

      {/* One-time extension-sync prompt for existing signed-in devices */}
      {state.cloud?.email && state.cloud.extensionSyncAvailable && state.cloud.extensionPromptId && state.cloud.extensionSyncUpgradePrompt && visibleView !== "READER" && !welcomeModalOpen && (
        <ExtensionSyncUpgradeDialog
          promptId={state.cloud.extensionPromptId}
          onTurnOn={() => void rpc("answerExtensionSyncUpgrade", { promptId: state.cloud?.extensionPromptId, enabled: true }).catch(() => {})}
          onKeepOff={() => void rpc("answerExtensionSyncUpgrade", { promptId: state.cloud?.extensionPromptId, enabled: false }).catch(() => {})}
        />
      )}

      <GuidedTourHost
        view={visibleView}
        onActiveChange={setTourActive}
        // The Browse tour points at its start page, not at a source left open there.
        onNavigate={(view) => (view === "BROWSE" ? void rpc("showBrowse", { home: true }).catch(() => {}) : navigate(view))}
      />

      {/* Every message that stays up shares one corner with the passing ones. */}
      <ToastSlot>
        {/* Engine unexpectedly exited mid-session recovery banner (stays visible while restarting) */}
        {(engineExited || restarting) && (
          <div role="alert" className={`${toastCard} flex w-full flex-col gap-2 px-4 py-3`}>
            <div className="flex items-center gap-4">
              <div className="min-w-0 flex-1">
                <div className="font-medium text-destructive">
                  {restarting ? t("engine.restarting") : t("engine.stopped")}
                </div>
                {engineExited && <div className="text-meta wrap-anywhere text-muted-foreground select-text">{engineExited}</div>}
              </div>
              <Button variant="primary" disabled={restarting} onClick={handleRestartEngine}>
                {t("engine.restart")}
              </Button>
            </div>
            {errorDetails && !restarting && <TechnicalDetails text={errorDetails} />}
          </div>
        )}

        {!engineExited && !restarting && <SourceBrowserPanel state={state} />}

        {/* Floating dismissible error toast */}
        {!engineExited && !restarting && activeError && (
          <div role="alert" className={`${toastCard} flex items-center gap-2.5 py-2 ps-3 pe-1.5`}>
            <AlertCircle className="size-4 shrink-0 text-destructive" />
            <span className="min-w-0 flex-1 wrap-anywhere select-text">{activeError}</span>
            <Button
              variant="ghost"
              size="icon-sm"
              aria-label={t("engine.dismissError")}
              onClick={() => {
                setRpcError(null);
                if (state.error) void rpc("clearError").catch(() => {});
              }}
            >
              <X />
            </Button>
          </div>
        )}
      </ToastSlot>
    </div>
    </CoverRetryProvider>
  );
}

function TechnicalDetails({ text }: { text: string }) {
  const { t } = useI18n();
  return (
    <Disclosure summary={t("engine.technicalDetails")} className="mt-3 w-full max-w-[520px] text-start text-meta text-muted-foreground">
      <pre dir="ltr" className="mt-2 max-h-40 overflow-auto rounded-control bg-surface p-3 text-left font-mono text-caption break-all whitespace-pre-wrap select-text">
        {text}
      </pre>
    </Disclosure>
  );
}
