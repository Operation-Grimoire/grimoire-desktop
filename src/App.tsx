import { useCallback, useEffect, useRef, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { open } from "@tauri-apps/plugin-dialog";
import type { RepositoryDraft } from "./utils/repository";
import { getCurrentWindow } from "@tauri-apps/api/window";
import { AlertCircle, BookOpen, RotateCw, X } from "lucide-react";
import type { ReaderState, ViewName } from "./api/types";
import { getInitialState, onRpcError, restartSidecar, rpc, setCloseToTray, subscribeDaemon } from "./api/client";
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
import { flushReaderBeforeNavigate } from "./utils/readerFlush";
import { createUserActivity, watchUserActivity } from "./utils/userActivity";
import { READER_WIDTH_PX, readDesktopPrefs, useDesktopPrefs } from "./utils/desktopPrefs";
import { platform } from "./utils/platform";
import { windowDragProps } from "./utils/windowDrag";
import { resolveVisibleView } from "./utils/novelUpdates";
import { useReadAloudSync } from "./utils/readAloudRuntime";
import { useI18n } from "./i18n";
import { AppUpdateButton } from "./components/AppUpdateButton";
import { ReadAloudBar } from "./components/ReadAloudBar";
import { IncognitoBanner } from "./components/IncognitoBanner";
import { Sidebar } from "./components/Sidebar";
import { MacTitleBar, WindowDragBar, WindowFrame } from "./components/WindowControls";
import { ShortcutsModal } from "./components/ShortcutsModal";
import { SourceSettingsDialog } from "./components/SourceSettingsDialog";
import { GuidedTourHost } from "./components/GuidedTour";
import { WelcomeModal } from "./components/WelcomeModal";
import { ReaderSkeleton, useDelayedLoading } from "./components/Skeletons";
import { LibraryView } from "./views/LibraryView";
import { BrowseView } from "./views/BrowseView";
import { BookDetailView } from "./views/BookDetailView";
import { READER_THEMES, ReaderView, resolveReaderTheme } from "./views/ReaderView";
import { HistoryView } from "./views/HistoryView";
import { UpdatesView } from "./views/UpdatesView";
import { DownloadsView } from "./views/DownloadsView";
import { ExtensionsView } from "./views/ExtensionsView";
import { SettingsView, type SettingsSectionId } from "./views/SettingsView";
import { NovelUpdatesView } from "./views/NovelUpdatesView";
import { SourceBrowserPanel } from "./components/SourceBrowserPanel";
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
  const [state, setState] = useState<ReaderState | null>(null);
  const [repoLink, setRepoLink] = useState<RepositoryDraft | null>(null);
  const [settingsSectionRequest, setSettingsSectionRequest] = useState<{
    section: SettingsSectionId;
    seq: number;
    sawBusy: boolean;
  } | null>(null);
  const [pendingImport, setPendingImport] = useState<PendingBookImport | null>(null);
  const [overlayOpen, setOverlayOpen] = useState(false);
  const settingsSectionSeqRef = useRef(0);
  const ready = state !== null;
  useEffect(() => {
    if (!ready) return;
    let active = true;
    const receive = async () => {
      if (!active) return;
      const draft = await invoke<RepositoryDraft | null>("take_repo_link");
      if (!draft || !active) return;
      await flushReaderBeforeNavigate();
      await rpc("cancelRepository");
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
  const [hostApi, setHostApi] = useState<string | null>(null);
  const [startupError, setStartupError] = useState<string | null>(null);
  const [engineExited, setEngineExited] = useState<string | null>(null);
  const [errorDetails, setErrorDetails] = useState<string | null>(null);
  const [restarting, setRestarting] = useState(false);
  const [rpcError, setRpcError] = useState<string | null>(null);
  const [showBusyBar, setShowBusyBar] = useState(false);
  const [showShortcuts, setShowShortcuts] = useState(false);
  const [switchingChapter, setSwitchingChapter] = useState(false);
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const [systemDark, setSystemDark] = useState(() =>
    window.matchMedia("(prefers-color-scheme: dark)").matches,
  );

  const viewRef = useRef<ViewName | null>(null);
  viewRef.current = state?.view ?? null;
  const hasDownloadsRef = useRef<boolean>(false);
  hasDownloadsRef.current = Boolean(state?.downloadQueue);
  const showShortcutsRef = useRef<boolean>(false);
  showShortcutsRef.current = showShortcuts;
  const sawChapterSwitchBusyRef = useRef<boolean>(false);
  const switchStartChapterUrlRef = useRef<string | null>(null);
  const currentChapterUrlRef = useRef<string | null>(null);
  currentChapterUrlRef.current = state?.chapter?.url ?? null;
  const generationRef = useRef<number>(0);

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
  useReadAloudSync(state, coverBaseUrl, beginChapterSwitch, endChapterSwitch);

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
      // (matching Cmd+1..7) so unsaved modal drafts are never silently discarded.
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
  useEffect(() => {
    let active = true;
    const unsubPromise = subscribeDaemon(
      (info) => {
        if (!active) return;
        const gen = info.generation ?? 0;
        if (gen > 0 && gen < generationRef.current) return;
        if (gen > generationRef.current) generationRef.current = gen;
        setCoverBaseUrl(info.coverBaseUrl);
        setHostApi(info.hostApi ?? null);
        setStartupError(null);
        setEngineExited(null);
        setErrorDetails(null);
        setRestarting(false);
      },
      (nextState) => {
        if (active) setState(nextState);
      },
      (info) => {
        if (!active) return;
        const gen = info.generation ?? 0;
        if (gen > 0 && gen < generationRef.current) return;
        if (gen > generationRef.current) generationRef.current = gen;
        setRestarting(false);
        setErrorDetails(info.details ?? null);
        if (!info.wasReady) {
          setStartupError(info.message);
        } else {
          setEngineExited(info.message);
        }
      },
    );

    getInitialState()
      .then((snap) => {
        if (!active) return;
        const snapGen = typeof snap.generation === "number" ? snap.generation : 0;
        if (snapGen > 0 && snapGen < generationRef.current) return;
        if (snapGen > generationRef.current) generationRef.current = snapGen;
        if (snap.coverBaseUrl) setCoverBaseUrl(snap.coverBaseUrl);
        setHostApi(snap.hostApi ?? null);
        if (snap.state) setState(snap.state);
        if (snap.startupError) setStartupError(snap.startupError);
        if (snap.exited && snap.exitError) setEngineExited(snap.exitError);
        if (snap.errorDetails) setErrorDetails(snap.errorDetails);
      })
      .catch((err) => {
        if (active) setStartupError(String(err));
      });

    return () => {
      active = false;
      unsubPromise.then((fn) => fn()).catch(() => {});
    };
  }, []);

  const resolvedDark =
    state?.appearance.themeMode === "DARK"
      ? true
      : state?.appearance.themeMode === "LIGHT"
        ? false
        : systemDark;

  // Apply theme, palette & optional AMOLED black CSS variables immediately.
  useEffect(() => {
    const root = document.documentElement;
    root.dataset.theme = resolvedDark ? "dark" : "light";
    root.dataset.palette = state?.appearance.colorTheme ?? "DEFAULT";
    if (resolvedDark && desktopPrefs.amoledBlack) {
      root.dataset.amoled = "true";
    } else {
      delete root.dataset.amoled;
    }
  }, [resolvedDark, state?.appearance.colorTheme, desktopPrefs.amoledBlack]);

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
    const navigateByIndex = (digit: number) => {
      const order: ViewName[] = hasDownloadsRef.current
        ? ["LIBRARY", "UPDATES", "DOWNLOADS", "BROWSE", "HISTORY", "EXTENSIONS", "SETTINGS"]
        : ["LIBRARY", "UPDATES", "BROWSE", "HISTORY", "EXTENSIONS", "SETTINGS"];
      const target = order[digit - 1];
      if (!target) return;
      if (viewRef.current === "READER") flushReaderBeforeNavigate();
      const methodMap: Record<string, string> = {
        LIBRARY: "showLibrary",
        UPDATES: "showUpdates",
        DOWNLOADS: "showDownloads",
        BROWSE: "showBrowse",
        HISTORY: "showHistory",
        EXTENSIONS: "showExtensions",
        SETTINGS: "showSettings",
      };
      const method = methodMap[target];
      if (method) void rpc(method).catch(() => {});
    };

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

      // Ctrl/Cmd+1..7 jumps between primary sidebar sections.
      if ((e.ctrlKey || e.metaKey) && !e.altKey && !hasOpenOverlay && /^[1-7]$/.test(e.key)) {
        e.preventDefault();
        navigateByIndex(Number(e.key));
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
        !e.ctrlKey &&
        !e.metaKey &&
        !e.altKey &&
        !hasOpenOverlay &&
        view === "READER"
      ) {
        e.preventDefault();
        flushReaderBeforeNavigate();
        beginChapterSwitch();
        void rpc("readPrevious").catch(endChapterSwitch);
      } else if (
        e.key === "ArrowRight" &&
        !e.ctrlKey &&
        !e.metaKey &&
        !e.altKey &&
        !hasOpenOverlay &&
        view === "READER"
      ) {
        e.preventDefault();
        flushReaderBeforeNavigate();
        beginChapterSwitch();
        void rpc("readNext").catch(endChapterSwitch);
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
    // Keep the recovery banner/screen visible until daemon://ready arrives.
    try {
      await restartSidecar();
    } catch (err) {
      setRestarting(false);
      const message = err instanceof Error ? err.message : String(err);
      if (state) {
        setEngineExited(message);
      } else {
        setStartupError(message);
      }
    }
  };

  const windowBorderClass = platform === "macos" ? "" : "border border-[var(--border-hairline)]";

  const fatalError = startupError || (!state ? engineExited : null);
  if (fatalError) {
    return (
      <div className={`flex h-full flex-col bg-[var(--bg-canvas)] ${windowBorderClass}`}>
        <WindowDragBar />
        <div className="flex flex-1 flex-col items-center justify-center p-8 text-center">
          <AlertCircle className="h-8 w-8 text-[var(--danger)]" />
          <h1 className="mt-3 text-[16px] font-semibold">{t("engine.couldNotStart")}</h1>
          <p className="mt-1.5 max-w-[480px] select-text text-[13px] text-[var(--text-secondary)]">
            {fatalError}
          </p>
          {errorDetails && (
            <details className="mt-3 w-full max-w-[520px] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3.5 py-2 text-start text-[12px] text-[var(--text-secondary)]">
              <summary className="cursor-pointer font-medium text-[var(--text-primary)]">
                {t("engine.technicalDetails")}
              </summary>
              <pre className="mt-2 max-h-40 overflow-auto whitespace-pre-wrap break-all select-text font-mono text-[11px] text-[var(--text-muted)]">
                {errorDetails}
              </pre>
            </details>
          )}
          <button
            type="button"
            disabled={restarting}
            onClick={handleRestartEngine}
            className="mt-5 inline-flex h-9 items-center gap-2 rounded-full bg-[var(--accent)] px-4 text-[13px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-50"
          >
            <RotateCw className={`h-3.5 w-3.5 ${restarting ? "animate-spin" : ""}`} />
            {restarting ? t("engine.restarting") : t("engine.retryStartup")}
          </button>
          {appUpdate.availableVersion && (
            <div className="mt-3 flex flex-col items-center gap-2">
              <AppUpdateButton update={appUpdate} variant="pill" />
              {appUpdate.error && (
                <p role="alert" className="text-[12px] text-[var(--danger)]">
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
      <div className={`flex h-full flex-col bg-[var(--bg-canvas)] ${windowBorderClass}`}>
        <WindowDragBar />
        <div
          {...windowDragProps}
          className="flex flex-1 flex-col items-center justify-center text-[var(--text-secondary)]"
        >
          <div className="flex h-11 w-11 items-center justify-center rounded-2xl bg-[var(--accent-soft)] text-[var(--accent)]">
            <BookOpen className="h-5 w-5" />
          </div>
          <div className="mt-3 text-[13px] font-medium">{t("engine.starting")}</div>
        </div>
      </div>
    );
  }

  const navigate = (view: ViewName) => {
    switch (resolveVisibleView(view, desktopPrefs.showNovelUpdates)) {
      case "LIBRARY":
        void rpc("showLibrary").catch(() => {});
        break;
      case "UPDATES":
        void rpc("showUpdates").catch(() => {});
        break;
      case "DOWNLOADS":
        void rpc("showDownloads").catch(() => {});
        break;
      case "BROWSE":
        void rpc("showBrowse").catch(() => {});
        break;
      case "HISTORY":
        void rpc("showHistory").catch(() => {});
        break;
      case "EXTENSIONS":
        void rpc("showExtensions").catch(() => {});
        break;
      case "SETTINGS":
        void rpc("showSettings").catch(() => {});
        break;
      case "NOVEL_UPDATES":
        void rpc("showNovelUpdates").catch(() => {});
        break;
    }
  };

  const setIncognito = (on: boolean) => void rpc("setHistoryRecording", { enabled: !on }).catch(() => {});

  const visibleView = resolveVisibleView(state.view, desktopPrefs.showNovelUpdates);
  const activeSection: ViewName = resolveVisibleView(
    state.view === "BOOK" || state.view === "READER" ? state.bookOrigin : state.view,
    desktopPrefs.showNovelUpdates,
  );

  // The browser check card already explains the failure it came from.
  const challengeError = Boolean(state.error && state.error === state.browserChallenge?.error);
  const activeError = (challengeError ? null : state.error) || rpcError;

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
    <div className={`relative flex h-full w-full flex-col overflow-hidden bg-[var(--bg-canvas)] ${windowBorderClass}`}>
      {/* Smooth indeterminate debounced loading hairline */}
      {showBusyBar && (
        <div className="pointer-events-none fixed left-0 right-0 top-0 z-50 h-[2px] overflow-hidden bg-[var(--accent-soft)]">
          <div className="h-full w-1/3 rounded-full bg-[var(--accent)] animate-busy-sweep" />
        </div>
      )}

      <MacTitleBar
        surface={readerPalette?.bg}
        borderColor={readerPalette?.border}
      />

      {!state.historyRecording && <IncognitoBanner onTurnOff={() => setIncognito(false)} />}

      <div className="relative flex min-h-0 flex-1">
        {state.view === "READER" ? (
          <main className="h-full w-full">
            <ReaderView
              state={state}
              coverBaseUrl={coverBaseUrl}
              appDark={resolvedDark}
              onChapterSwitchStart={beginChapterSwitch}
              onChapterSwitchFail={endChapterSwitch}
            />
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
              compact={desktopPrefs.sidebarCompact}
              showNovelUpdates={desktopPrefs.showNovelUpdates}
              onToggleCompact={() => updateDesktopPrefs({ sidebarCompact: !desktopPrefs.sidebarCompact })}
              onNavigate={navigate}
              onToggleIncognito={() => setIncognito(state.historyRecording)}
              onSetOffline={(offline) => void rpc("offline", { offline }).catch(() => {})}
            />
            <main className="relative flex min-w-0 flex-1 flex-col overflow-hidden bg-[var(--bg-canvas)]">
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
                <BookDetailView state={state} coverBaseUrl={coverBaseUrl} />
              )}
              {state.view === "HISTORY" && (
                <HistoryView state={state} coverBaseUrl={coverBaseUrl} />
              )}
              {state.view === "EXTENSIONS" && <ExtensionsView state={state} coverBaseUrl={coverBaseUrl} repoLink={repoLink} setRepoLink={setRepoLink} />}
              {state.view === "NOVEL_UPDATES" && desktopPrefs.showNovelUpdates && (
                <NovelUpdatesView state={state} coverBaseUrl={coverBaseUrl} />
              )}
              {state.view === "SETTINGS" && (
                <SettingsView
                  state={state}
                  appUpdate={appUpdate}
                  resolvedDark={resolvedDark}
                  hostApi={hostApi}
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
          hasDownloads={Boolean(state.downloadQueue)}
          onClose={() => setShowShortcuts(false)}
        />
      )}

      {/* First-run welcome / onboarding modal for brand-new empty libraries */}
      {!desktopPrefs.onboardingDismissed &&
        !showShortcuts &&
        state.view === "LIBRARY" &&
        !(state.hasHiddenShelves && !state.hiddenShelvesUnlocked) &&
        state.library.length === 0 &&
        state.history.length === 0 &&
        !state.backupPreview &&
        !state.bookImportPreview && (
          <WelcomeModal
            state={state}
            resolvedDark={resolvedDark}
            onDismiss={() => updateDesktopPrefs({ onboardingDismissed: true })}
          />
        )}

      <GuidedTourHost view={visibleView} onNavigate={navigate} />

      {/* Engine unexpectedly exited mid-session recovery banner (stays visible while restarting) */}
      {(engineExited || restarting) && (
        <div
          role="alert"
          className="fixed bottom-4 left-1/2 z-50 flex max-w-[560px] -translate-x-1/2 flex-col gap-2 rounded-xl border border-[var(--danger)]/45 bg-[var(--bg-elevated)] px-4 py-3 text-[13px] text-[var(--text-primary)] shadow-2xl animate-modal-enter"
        >
          <div className="flex items-center gap-3">
            <AlertCircle className="h-4 w-4 shrink-0 text-[var(--danger)]" />
            <div className="min-w-0 flex-1">
              <div className="font-medium">
                {restarting ? t("engine.restartingEngine") : t("engine.stopped")}
              </div>
              {engineExited && (
                <div className="select-text truncate text-[12px] text-[var(--text-secondary)]">
                  {engineExited}
                </div>
              )}
            </div>
            <button
              type="button"
              disabled={restarting}
              onClick={handleRestartEngine}
              className="inline-flex h-8 shrink-0 items-center gap-1.5 rounded-full bg-[var(--accent)] px-3.5 text-[12px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-50"
            >
              <RotateCw className={`h-3.5 w-3.5 ${restarting ? "animate-spin" : ""}`} />
              {restarting ? t("engine.restarting") : t("engine.restart")}
            </button>
          </div>
          {errorDetails && !restarting && (
            <details className="rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 py-1.5 text-[11.5px] text-[var(--text-secondary)]">
              <summary className="cursor-pointer font-medium text-[var(--text-primary)]">
                {t("engine.technicalDetails")}
              </summary>
              <pre className="mt-1.5 max-h-32 overflow-auto whitespace-pre-wrap break-all select-text font-mono text-[10.5px] text-[var(--text-muted)]">
                {errorDetails}
              </pre>
            </details>
          )}
        </div>
      )}

      {!engineExited && !restarting && <SourceBrowserPanel state={state} />}

      {/* Floating dismissible error toast */}
      {!engineExited && !restarting && activeError && (
        <div
          role="alert"
          className="fixed bottom-4 left-1/2 z-50 flex max-w-[520px] -translate-x-1/2 items-center gap-3 rounded-xl border border-[var(--danger)]/35 bg-[var(--bg-elevated)] px-4 py-2.5 text-[13px] text-[var(--text-primary)] shadow-2xl animate-modal-enter"
        >
          <AlertCircle className="h-4 w-4 shrink-0 text-[var(--danger)]" />
          <span className="flex-1 select-text">{activeError}</span>
          <button
            type="button"
            aria-label={t("engine.dismissError")}

            onClick={() => {
              setRpcError(null);
              if (state.error) void rpc("clearError").catch(() => {});
            }}
            className="flex h-6 w-6 items-center justify-center rounded-full text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}
    </div>
  );
}
