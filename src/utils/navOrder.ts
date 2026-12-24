import type { ViewName } from "../api/types";
import type { MessageKey } from "../i18n/en.ts";

/** The screens the sidebar opens; a novel and the reader are reached from these. */
export type NavView = Exclude<ViewName, "BOOK" | "READER">;

/** The label, `data-tour="nav-…"` hook and engine call behind each sidebar entry. */
export const NAV_VIEWS: Record<NavView, { label: MessageKey; tourId: string; method: string }> = {
  LIBRARY: { label: "nav.library", tourId: "library", method: "showLibrary" },
  UPDATES: { label: "nav.updates", tourId: "updates", method: "showUpdates" },
  HISTORY: { label: "nav.history", tourId: "history", method: "showHistory" },
  DOWNLOADS: { label: "nav.downloads", tourId: "downloads", method: "showDownloads" },
  BROWSE: { label: "nav.browse", tourId: "browse", method: "showBrowse" },
  NOVEL_UPDATES: { label: "nu.title", tourId: "novelupdates", method: "showNovelUpdates" },
  EXTENSIONS: { label: "nav.extensions", tourId: "extensions", method: "showExtensions" },
  SETTINGS: { label: "nav.settings", tourId: "settings", method: "showSettings" },
};

export interface NavOptions {
  hasDownloads: boolean;
  showNovelUpdates: boolean;
}

/**
 * The sidebar's visible entries, top to bottom, in its three blocks. The sidebar renders this list
 * and Ctrl/Cmd+1–9 count through it, so the two can never disagree.
 */
export function navGroups({ hasDownloads, showNovelUpdates }: NavOptions): Record<"read" | "discover" | "footer", NavView[]> {
  return {
    read: ["LIBRARY", "UPDATES", "HISTORY", ...(hasDownloads ? (["DOWNLOADS"] as const) : [])],
    discover: ["BROWSE", ...(showNovelUpdates ? (["NOVEL_UPDATES"] as const) : []), "EXTENSIONS"],
    footer: ["SETTINGS"],
  };
}

/** Every visible entry in order: the view at index 0 opens with Ctrl/Cmd+1. */
export function navOrder(options: NavOptions): NavView[] {
  const { read, discover, footer } = navGroups(options);
  return [...read, ...discover, ...footer];
}

/** The view Ctrl/Cmd+[key] opens, or undefined when no entry has that number. */
export function navViewForDigit(key: string, options: NavOptions): NavView | undefined {
  return /^[1-9]$/.test(key) ? navOrder(options)[Number(key) - 1] : undefined;
}
