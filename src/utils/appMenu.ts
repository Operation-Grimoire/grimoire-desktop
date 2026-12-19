import type { ReaderState, ViewName } from "../api/types";

export const APP_MENU_ACTION_EVENT = "app-menu-action";

export const APP_MENU_ACTIONS = [
  "about",
  "check-updates",
  "settings",
  "import-book",
  "sync-now",
  "toggle-sidebar",
  "nav-library",
  "nav-updates",
  "nav-browse",
  "nav-downloads",
  "nav-extensions",
  "guided-tour",
] as const;

export type AppMenuAction = (typeof APP_MENU_ACTIONS)[number];

const ACTION_SET = new Set<string>(APP_MENU_ACTIONS);

export function isAppMenuAction(value: unknown): value is AppMenuAction {
  return typeof value === "string" && ACTION_SET.has(value);
}

export function navViewForMenuAction(action: AppMenuAction): ViewName | null {
  switch (action) {
    case "nav-library":
      return "LIBRARY";
    case "nav-updates":
      return "UPDATES";
    case "nav-browse":
      return "BROWSE";
    case "nav-downloads":
      return "DOWNLOADS";
    case "nav-extensions":
      return "EXTENSIONS";
    default:
      return null;
  }
}

export interface DynamicMenuItemStates {
  syncEnabled: boolean;
  importEnabled: boolean;
  checkUpdatesEnabled: boolean;
  navEnabled: boolean;
}

/** Computes which native macOS menu items can legitimately run in the current app state. */
export function computeMenuItemStates(
  state: Pick<ReaderState, "busy" | "offline" | "cloud"> | null,
  canUpdate: boolean,
  hasOpenOverlay = false,
): DynamicMenuItemStates {
  const cloud = state?.cloud;
  const syncEnabled = Boolean(
    cloud?.email &&
      !state?.offline &&
      !cloud.accountMismatch &&
      cloud.syncStatus !== "syncing" &&
      cloud.syncStatus !== "off" &&
      cloud.syncStatus !== "paused",
  );
  const canNavigate = Boolean(state && !state.busy && !hasOpenOverlay);
  const importEnabled = canNavigate;
  const navEnabled = canNavigate;
  const checkUpdatesEnabled = Boolean(canUpdate && !state?.offline);
  return { syncEnabled, importEnabled, checkUpdatesEnabled, navEnabled };
}

export interface PendingBookImport {
  path: string;
  libraryRequested: boolean;
  sawBusyAfterRequest?: boolean;
}

export type PendingImportStep =
  | { kind: "wait"; next?: PendingBookImport }
  | { kind: "showLibrary"; next: PendingBookImport }
  | { kind: "prepareImport"; path: string }
  | { kind: "clear" };

/**
 * Advances a deferred `File → Import EPUB / TXT…` request once the engine reaches the right
 * view and idle state.
 *
 * - If the engine became busy while the file picker was open, waits until idle before requesting
 *   `showLibrary`.
 * - Once on Library and idle, runs `prepareBookImport` exactly once.
 * - If a busy cycle completes outside Library after `showLibrary` was already sent (meaning the
 *   sidecar declined navigation), clears the stale request so it cannot ambush a later Library visit.
 */
export function advancePendingBookImport(
  pending: PendingBookImport | null,
  state: Pick<ReaderState, "view" | "busy"> | null,
): PendingImportStep {
  if (!pending || !state) return { kind: "wait" };
  if (state.busy) {
    if (pending.libraryRequested && state.view !== "LIBRARY" && !pending.sawBusyAfterRequest) {
      return { kind: "wait", next: { ...pending, sawBusyAfterRequest: true } };
    }
    return { kind: "wait" };
  }
  if (state.view === "LIBRARY") {
    return { kind: "prepareImport", path: pending.path };
  }
  if (!pending.libraryRequested) {
    return {
      kind: "showLibrary",
      next: { path: pending.path, libraryRequested: true, sawBusyAfterRequest: false },
    };
  }
  if (pending.sawBusyAfterRequest) {
    return { kind: "clear" };
  }
  return { kind: "wait" };
}
