import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { ReaderState } from "../api/types";

/**
 * A novel opened from Browse that is not in the library, as in Android's browsing history.
 * Snapshot fields only, so an entry outlives the source listing it came from.
 */
export interface BrowsingEntry {
  sourceId: string;
  novelUrl: string;
  title: string;
  thumbnailUrl: string | null;
  openedAt: number;
}

export const BROWSING_HISTORY_LIMIT = 200;
const STORAGE_KEY = "grimoire.browsing-history";
const CHANGE_EVENT = "grimoire:browsing-history";

export const browsingKey = (e: Pick<BrowsingEntry, "sourceId" | "novelUrl">) => `${e.sourceId}:${e.novelUrl}`;

/** Newest first; reopening a novel moves it to the top instead of adding a second row. */
export function addBrowsingEntry(
  list: readonly BrowsingEntry[],
  entry: BrowsingEntry,
  limit = BROWSING_HISTORY_LIMIT,
): BrowsingEntry[] {
  const key = browsingKey(entry);
  return [entry, ...list.filter((e) => browsingKey(e) !== key)].slice(0, limit);
}

export function removeBrowsingEntries(list: readonly BrowsingEntry[], keys: ReadonlySet<string>): BrowsingEntry[] {
  return list.filter((e) => !keys.has(browsingKey(e)));
}

/**
 * What History may show: neither library novels, which leave this list, nor novels on a locked hidden shelf.
 * The second kind stays stored and shows again once the shelves are unlocked, as reading history does.
 */
export function visibleBrowsingEntries(
  list: readonly BrowsingEntry[],
  library: ReadonlySet<string>,
  locked: ReadonlySet<string>,
): BrowsingEntry[] {
  return list.filter((e) => !library.has(browsingKey(e)) && !locked.has(browsingKey(e)));
}

function isEntry(value: unknown): value is BrowsingEntry {
  if (!value || typeof value !== "object") return false;
  const e = value as Record<string, unknown>;
  return (
    typeof e.sourceId === "string" &&
    typeof e.novelUrl === "string" &&
    typeof e.title === "string" &&
    (e.thumbnailUrl === null || typeof e.thumbnailUrl === "string") &&
    typeof e.openedAt === "number"
  );
}

export function readBrowsingHistory(): BrowsingEntry[] {
  try {
    const raw: unknown = JSON.parse(localStorage.getItem(STORAGE_KEY) ?? "[]");
    return Array.isArray(raw) ? raw.filter(isEntry).slice(0, BROWSING_HISTORY_LIMIT) : [];
  } catch {
    return [];
  }
}

function writeBrowsingHistory(list: BrowsingEntry[]) {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(list));
  } catch {
    // History is best-effort; the app keeps working without storage.
  }
  window.dispatchEvent(new CustomEvent<BrowsingEntry[]>(CHANGE_EVENT, { detail: list }));
}

export function updateBrowsingHistory(change: (list: BrowsingEntry[]) => BrowsingEntry[]) {
  const current = readBrowsingHistory();
  const next = change(current);
  if (next !== current) writeBrowsingHistory(next);
}

export function useBrowsingHistory(): [BrowsingEntry[], typeof updateBrowsingHistory] {
  const [list, setList] = useState<BrowsingEntry[]>(readBrowsingHistory);
  useEffect(() => {
    const onChange = (e: Event) => {
      const detail = (e as CustomEvent<BrowsingEntry[]>).detail;
      if (detail) setList(detail);
    };
    window.addEventListener(CHANGE_EVENT, onChange);
    return () => window.removeEventListener(CHANGE_EVENT, onChange);
  }, []);
  const update = useCallback((change: (list: BrowsingEntry[]) => BrowsingEntry[]) => updateBrowsingHistory(change), []);
  return [list, update];
}

const purge = (keys: ReadonlySet<string>) =>
  updateBrowsingHistory((list) => {
    const next = removeBrowsingEntries(list, keys);
    return next.length === list.length ? list : next;
  });

/**
 * Logs novels opened from Browse or global search, unless history recording is off (Android skips
 * incognito). A novel that joins the library is dropped from the log, as Android does, however it got
 * there: from Browse, from this log, from another view or from a restored backup. Dropping it as soon as
 * it shows up in the library means it is gone before it can be moved to a hidden shelf.
 */
export function useBrowsingRecorder(state: ReaderState | null) {
  const open = state?.view === "BOOK" ? state.book : null;
  const book = open && state?.bookOrigin === "BROWSE" ? open : null;
  const recording = state?.historyRecording ?? false;
  const sourceId = book?.sourceId;
  const novelUrl = book?.novelUrl;
  const title = book?.novel.title;
  const thumbnailUrl = book?.novel.thumbnailUrl ?? null;
  const favorite = book?.favorite ?? false;
  // Re-enabling history while looking at a private book is not a new visit.
  const privateVisit = useRef<string | null>(null);
  const visit = state?.book && (state.view === "BOOK" || state.view === "READER") ? browsingKey(state.book) : null;
  useEffect(() => {
    if (privateVisit.current !== visit) privateVisit.current = null;
    if (!recording) privateVisit.current = visit;
    if (sourceId == null || novelUrl == null || title == null || favorite || !recording || privateVisit.current) return;
    updateBrowsingHistory((list) =>
      addBrowsingEntry(list, { sourceId, novelUrl, title, thumbnailUrl, openedAt: Date.now() }),
    );
  }, [sourceId, novelUrl, title, thumbnailUrl, favorite, recording, visit]);

  const openFavoriteKey = open?.favorite ? browsingKey(open) : null;
  useEffect(() => {
    if (openFavoriteKey) purge(new Set([openFavoriteKey]));
  }, [openFavoriteKey]);

  // Every state event carries a new library array; compare the keys so storage is read only when they change.
  const library = state?.library;
  const libraryKeys = useMemo(() => (library ? library.map(browsingKey).join("\n") : ""), [library]);
  useEffect(() => {
    if (libraryKeys) purge(new Set(libraryKeys.split("\n")));
  }, [libraryKeys]);
}
