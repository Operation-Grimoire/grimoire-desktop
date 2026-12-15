import { useCallback, useEffect, useState } from "react";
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

/**
 * Logs novels opened from Browse or global search, unless history recording is off (Android skips
 * incognito). A novel in the library is dropped from the log, as Android does when one is added.
 */
export function useBrowsingRecorder(state: ReaderState | null) {
  const book = state?.view === "BOOK" && state.bookOrigin === "BROWSE" ? state.book : null;
  const recording = state?.historyRecording ?? false;
  const sourceId = book?.sourceId;
  const novelUrl = book?.novelUrl;
  const title = book?.novel.title;
  const thumbnailUrl = book?.novel.thumbnailUrl ?? null;
  const favorite = book?.favorite ?? false;
  useEffect(() => {
    if (sourceId == null || novelUrl == null || title == null) return;
    if (favorite) {
      const keys = new Set([browsingKey({ sourceId, novelUrl })]);
      updateBrowsingHistory((list) => {
        const next = removeBrowsingEntries(list, keys);
        return next.length === list.length ? list : next;
      });
    } else if (recording) {
      updateBrowsingHistory((list) =>
        addBrowsingEntry(list, { sourceId, novelUrl, title, thumbnailUrl, openedAt: Date.now() }),
      );
    }
  }, [sourceId, novelUrl, title, thumbnailUrl, favorite, recording]);
}
