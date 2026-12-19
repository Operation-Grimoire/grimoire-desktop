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
  phase: "prepare" | "openLibrary";
  libraryRequested?: boolean;
  sawBusy?: boolean;
}

export type PendingImportStep =
  | { kind: "wait"; next?: PendingBookImport }
  | { kind: "prepareImport"; path: string; next: PendingBookImport | null }
  | { kind: "showLibrary"; next: PendingBookImport }
  | { kind: "clear" };

/**
 * Advances a deferred `File → Import EPUB / TXT…` request without racing `showLibrary`'s
 * synchronous pre-busy LIBRARY snapshot.
 *
 * `prepareBookImport` runs first as soon as the engine is idle (it does not depend on the active
 * view and `showLibrary` preserves `bookImportPreview`). Once `bookImportPreview` is ready, if the
 * user is outside Library, we open Library so `LibraryView` displays the preview modal. Only an
 * error observed after `prepareBookImport` actually ran (after a busy cycle) clears the request,
 * so a stale pre-existing error from an earlier operation cannot discard a valid new import.
 */
export function advancePendingBookImport(
  pending: PendingBookImport | null,
  state: Pick<ReaderState, "view" | "busy" | "bookImportPreview" | "error"> | null,
): PendingImportStep {
  if (!pending || !state) return { kind: "wait" };

  if (state.busy) {
    if (pending.phase === "openLibrary" && !pending.sawBusy) {
      return { kind: "wait", next: { ...pending, sawBusy: true } };
    }
    return { kind: "wait" };
  }

  if (pending.phase === "prepare") {
    const next: PendingBookImport | null =
      state.view === "LIBRARY"
        ? null
        : { path: pending.path, phase: "openLibrary", libraryRequested: false, sawBusy: false };
    return { kind: "prepareImport", path: pending.path, next };
  }

  if (state.view === "LIBRARY") {
    return { kind: "clear" };
  }
  if (state.bookImportPreview) {
    if (!pending.libraryRequested) {
      return { kind: "showLibrary", next: { ...pending, libraryRequested: true } };
    }
    return { kind: "wait" };
  }
  if (pending.sawBusy && state.error) {
    return { kind: "clear" };
  }
  return { kind: "wait" };
}
