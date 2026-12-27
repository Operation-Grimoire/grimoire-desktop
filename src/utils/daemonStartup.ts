import type { DaemonExitedPayload, DaemonReadyPayload, DaemonTimeoutPayload } from "../api/client";
import type { DaemonSnapshot, ReaderState, StartupPhase } from "../api/types";

/** Delay before a one-shot self-healing `getInitialState()` re-sync if startup is still pending. */
export const STARTUP_RESYNC_MS = 2_000;
/** Delay before showing calm slow-start recovery actions beneath the startup logo. */
export const STARTUP_SLOW_MS = 10_000;
/** Delay before transitioning a stalled startup into the recoverable timeout screen. */
export const STARTUP_TIMEOUT_MS = 30_000;

export type TimerHandle = ReturnType<typeof setTimeout>;

export interface DaemonStartupConnector {
  subscribeDaemon: (
    onReady: (info: DaemonReadyPayload) => void,
    onState: (state: ReaderState) => void,
    onExited: (info: DaemonExitedPayload) => void,
    onTimeout: (info: DaemonTimeoutPayload) => void,
  ) => Promise<() => void>;
  getInitialState: () => Promise<DaemonSnapshot>;
  onReady: (info: DaemonReadyPayload) => void;
  onState: (state: ReaderState) => void;
  onExited: (info: DaemonExitedPayload) => void;
  onTimeout: (info: DaemonTimeoutPayload) => void;
  onSnapshot: (snap: DaemonSnapshot) => void;
  onError: (err: unknown) => void;
  resyncDelayMs?: number;
  setTimer?: (fn: () => void, ms: number) => TimerHandle;
  clearTimer?: (id: TimerHandle) => void;
}

/**
 * Connects the frontend to the Tauri daemon lifecycle without racing listener registration:
 * 1. Awaits `subscribeDaemon(...)` BEFORE invoking `getInitialState()`.
 * 2. Always unsubscribes once `subscribeDaemon(...)` resolves if torn down early.
 * 3. Self-heals missed startup snapshots by re-querying `getInitialState()` if `daemon://ready`
 *    arrives while state is still absent, or once after `resyncDelayMs` if still waiting.
 */
export function connectDaemonStartup({
  subscribeDaemon,
  getInitialState,
  onReady,
  onState,
  onExited,
  onTimeout,
  onSnapshot,
  onError,
  resyncDelayMs = STARTUP_RESYNC_MS,
  setTimer = (fn, ms) => setTimeout(fn, ms),
  clearTimer = (id) => clearTimeout(id),
}: DaemonStartupConnector): () => void {
  let active = true;
  let hasState = false;
  let hasTerminal = false;
  let resyncTimer: TimerHandle | null = null;
  let resyncInFlight = false;

  const stopResyncTimer = () => {
    if (resyncTimer !== null) {
      clearTimer(resyncTimer);
      resyncTimer = null;
    }
  };

  const applySnapshot = (snap: DaemonSnapshot) => {
    if (!active) return;
    if (snap.state) {
      hasState = true;
      stopResyncTimer();
    }
    if (snap.startupError || (snap.exited && snap.exitError) || snap.startupPhase === "timed_out") {
      hasTerminal = true;
      stopResyncTimer();
    }
    onSnapshot(snap);
  };

  const fetchSnapshot = (reportError: boolean) => {
    if (!active || resyncInFlight) return Promise.resolve();
    resyncInFlight = true;
    return getInitialState()
      .then((snap) => {
        applySnapshot(snap);
      })
      .catch((err) => {
        if (active && reportError) {
          hasTerminal = true;
          stopResyncTimer();
          onError(err);
        }
      })
      .finally(() => {
        resyncInFlight = false;
      });
  };

  const unsubPromise = subscribeDaemon(
    (info) => {
      if (!active) return;
      hasTerminal = false;
      onReady(info);
      if (!hasState) {
        void fetchSnapshot(false);
      }
    },
    (nextState) => {
      if (!active) return;
      hasState = true;
      hasTerminal = false;
      stopResyncTimer();
      onState(nextState);
    },
    (info) => {
      if (!active) return;
      hasTerminal = true;
      stopResyncTimer();
      onExited(info);
    },
    (info) => {
      if (!active) return;
      hasTerminal = true;
      stopResyncTimer();
      onTimeout(info);
    },
  );

  void unsubPromise
    .then(() => {
      if (!active) return;
      return fetchSnapshot(true).then(() => {
        if (!active || hasState || hasTerminal) return;
        resyncTimer = setTimer(() => {
          resyncTimer = null;
          if (!active || hasState || hasTerminal) return;
          void fetchSnapshot(false);
        }, resyncDelayMs);
      });
    })
    .catch((err) => {
      if (active) {
        hasTerminal = true;
        onError(err);
      }
    });

  return () => {
    active = false;
    stopResyncTimer();
    void unsubPromise.then((unsub) => unsub()).catch(() => {});
  };
}

/** Formats startup stage and recent engine stderr output for the collapsible Technical Details block. */
export function formatStartupTechnicalDetails(
  phase: StartupPhase | null | undefined,
  errorDetails: string | null | undefined,
  stderrTail: readonly string[] | null | undefined,
): string {
  const stageLine = `Startup stage: ${phase ?? "waiting_ready"}`;
  const trimmedDetails = errorDetails?.trim();
  if (trimmedDetails) {
    return trimmedDetails.startsWith("Startup stage:")
      ? trimmedDetails
      : `${stageLine}\n${trimmedDetails}`;
  }
  const lines = (stderrTail ?? []).map((line) => line.trimEnd()).filter((line) => line.trim().length > 0);
  if (lines.length > 0) {
    return [stageLine, ...lines].join("\n");
  }
  return `${stageLine}\nNo engine output was recorded.`;
}
