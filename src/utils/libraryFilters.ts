import type { SavedBook } from "../api/types";
import type { MessageKey } from "../i18n/en.ts";
import { percentRead } from "./format.ts";

export const LIBRARY_SORTS = [
  ["LAST_READ", "library.sortLastRead"], ["LAST_UPDATED", "library.sortLastUpdated"], ["TITLE", "library.sortTitle"],
  ["UNREAD", "library.sortUnread"], ["TOTAL", "library.sortTotal"], ["ADDED", "library.sortAdded"],
  ["RATING", "library.sortRating"],
] as const satisfies readonly (readonly [string, MessageKey])[];
export type LibrarySort = (typeof LIBRARY_SORTS)[number][0];

/** Android's `NovelTypeFilter`: EPUB also covers novels from whole-book sources. */
export const LIBRARY_TYPES = ["ALL", "WEB", "EPUB", "TXT"] as const;
export type LibraryTypeFilter = (typeof LIBRARY_TYPES)[number];

/** A category id, every visible book, or books with no category (shown when the All tab is off). */
export type LibraryTab = number | "ALL" | "NONE";

export type BookType = "WEB" | "EPUB" | "TXT";

export function bookType(book: Pick<SavedBook, "sourceId" | "novelUrl">, epubSourceIds: ReadonlySet<string>): BookType {
  if (book.sourceId !== "0") return epubSourceIds.has(book.sourceId) ? "EPUB" : "WEB";
  return book.novelUrl.startsWith("txt:") ? "TXT" : "EPUB";
}

type Counts = Pick<SavedBook, "totalChapters" | "lockedCount" | "unreadCount">;

/** Chapter total; locked chapters count only when the user opts in, as on Android. */
export function totalOf(book: Counts, includeLocked: boolean): number {
  return includeLocked ? book.totalChapters : Math.max(0, book.totalChapters - book.lockedCount);
}

/** Unread chapters; locked ones can never be read, so they count as unread only when included in totals. */
export function unreadOf(book: Counts, includeLocked: boolean): number {
  return includeLocked ? book.unreadCount + book.lockedCount : book.unreadCount;
}

/** Reading progress; null when no chapter counts, as in a book whose file is only in the cloud, so nobody shows "0/0". */
export function progressOf(
  book: Counts & Pick<SavedBook, "readCount">,
  includeLocked: boolean,
): { read: number; total: number; percent: number } | null {
  const total = totalOf(book, includeLocked);
  if (total <= 0) return null;
  return { read: book.readCount, total, percent: percentRead(book.readCount, total) };
}

export const LIBRARY_STATUSES = ["ONGOING", "COMPLETED", "ON_HIATUS", "CANCELLED", "UNKNOWN"] as const;
export type LibraryStatus = (typeof LIBRARY_STATUSES)[number];
/** A filter chip's state, as Android's tri-state rows: ignored, required, or ruled out. */
const TRI_STATES = ["ANY", "INCLUDE", "EXCLUDE"] as const;
export type TriState = (typeof TRI_STATES)[number];

/** Any → include → exclude → any, like tapping Android's tri-state checkbox. */
export function nextTriState(state: TriState): TriState {
  return TRI_STATES[(TRI_STATES.indexOf(state) + 1) % TRI_STATES.length];
}

/** A stored tri-state filter; `legacy` is what an older save held instead. */
export function savedTriState(value: unknown, legacy: TriState = "ANY"): TriState {
  return TRI_STATES.find((state) => state === value) ?? legacy;
}

/** Preserve 64-bit IDs as strings. Older views stored one source or the sentinel "ALL". */
export function savedSourceIds(saved: { sourceIds?: unknown; sourceFilter?: unknown; sourceId?: unknown }): string[] {
  const ids = Array.isArray(saved.sourceIds) ? saved.sourceIds : [saved.sourceFilter ?? saved.sourceId];
  return [...new Set(ids.filter((id): id is string => typeof id === "string" && !!id.trim() && id !== "ALL"))];
}

/** Only choices present in the current library count or filter. Leave saved preferences intact. */
export function availableSourceIds(selected: readonly string[], sources: readonly { id: string }[]): string[] {
  const available = new Set(sources.map(({ id }) => id));
  return selected.filter((id) => available.has(id));
}

function allows(state: TriState, matches: boolean): boolean {
  return state === "ANY" || matches === (state === "INCLUDE");
}

export const RATING_MIN = 1;
export const RATING_MAX = 10;

/** The full 1–10 range means "any rating"; once narrowed, only rated novels inside it show. */
export function ratingRangeActive(min: number, max: number): boolean {
  return min > RATING_MIN || max < RATING_MAX;
}

export function statusState(status: string, include: readonly string[], exclude: readonly string[]): TriState {
  if (include.includes(status)) return "INCLUDE";
  if (exclude.includes(status)) return "EXCLUDE";
  return "ANY";
}

/** {@link nextTriState} for one status in the include and exclude lists. */
export function cycleStatus(
  status: string,
  include: readonly string[],
  exclude: readonly string[],
): { include: string[]; exclude: string[] } {
  const without = (list: readonly string[]) => list.filter((s) => s !== status);
  switch (statusState(status, include, exclude)) {
    case "ANY":
      return { include: [...without(include), status], exclude: without(exclude) };
    case "INCLUDE":
      return { include: without(include), exclude: [...without(exclude), status] };
    case "EXCLUDE":
      return { include: without(include), exclude: without(exclude) };
  }
}

export interface LibraryFilterOptions {
  tab: LibraryTab;
  /** Ids of hidden shelves the client can see (only while unlocked). */
  hiddenCategoryIds: ReadonlySet<number>;
  includeHiddenInAll: boolean;
  includeLockedInTotals: boolean;
  unreadOnly: boolean;
  downloadedOnly: boolean;
  /** New-chapter notifications, for free or locked chapters. */
  notify: TriState;
  autoDownload: TriState;
  /** When not empty, only these statuses show. */
  statusInclude: readonly string[];
  /** These statuses never show. */
  statusExclude: readonly string[];
  type: LibraryTypeFilter;
  sourceIds: readonly string[];
  /** User rating range, 1–10 inclusive; the full range is off. */
  ratingMin: number;
  ratingMax: number;
  /** 18+ content, judged by the source's declared rating. */
  adult: TriState;
  adultSourceIds: ReadonlySet<string>;
  epubSourceIds: ReadonlySet<string>;
  query: string;
  sort: LibrarySort;
  ascending: boolean;
}

export function inLibraryTab(
  book: Pick<SavedBook, "categoryId">,
  tab: LibraryTab,
  hiddenCategoryIds: ReadonlySet<number>,
  includeHiddenInAll: boolean,
): boolean {
  if (tab === "NONE") return book.categoryId == null;
  if (tab !== "ALL") return book.categoryId === tab;
  return includeHiddenInAll || book.categoryId == null || !hiddenCategoryIds.has(book.categoryId);
}

export function filterLibrary(books: readonly SavedBook[], o: LibraryFilterOptions): SavedBook[] {
  const sources = new Set(o.sourceIds);
  const q = o.query.trim().toLowerCase();
  const list = books.filter((b) => {
    if (!inLibraryTab(b, o.tab, o.hiddenCategoryIds, o.includeHiddenInAll)) return false;
    if (o.unreadOnly && unreadOf(b, o.includeLockedInTotals) <= 0) return false;
    if (o.downloadedOnly && b.downloadedCount <= 0) return false;
    if (!allows(o.notify, !!(b.alerts?.notify || b.alerts?.notifyLocked))) return false;
    if (!allows(o.autoDownload, !!b.alerts?.autoDownload)) return false;
    const status = b.novel.status || "UNKNOWN";
    if (o.statusInclude.length > 0 && !o.statusInclude.includes(status)) return false;
    if (o.statusExclude.includes(status)) return false;
    if (o.type !== "ALL" && bookType(b, o.epubSourceIds) !== o.type) return false;
    if (sources.size && !sources.has(b.sourceId)) return false;
    if (
      ratingRangeActive(o.ratingMin, o.ratingMax) &&
      (b.userRating == null || b.userRating < o.ratingMin || b.userRating > o.ratingMax)
    ) {
      return false;
    }
    if (!allows(o.adult, o.adultSourceIds.has(b.sourceId))) return false;
    if (!q) return true;
    return b.novel.title.toLowerCase().includes(q) || (b.novel.author?.toLowerCase().includes(q) ?? false);
  });

  const dir = o.ascending ? 1 : -1;
  const byTitle = (a: SavedBook, b: SavedBook) => a.novel.title.localeCompare(b.novel.title);
  const locked = o.includeLockedInTotals;
  return list.sort((a, b) => {
    switch (o.sort) {
      case "TITLE":
        return byTitle(a, b) * dir;
      case "LAST_READ":
        return ((a.lastReadAt || 0) - (b.lastReadAt || 0)) * dir || byTitle(a, b);
      case "LAST_UPDATED":
        return (a.lastUpdated - b.lastUpdated) * dir || byTitle(a, b);
      case "UNREAD":
        return (unreadOf(a, locked) - unreadOf(b, locked)) * dir || byTitle(a, b);
      case "TOTAL":
        return (totalOf(a, locked) - totalOf(b, locked)) * dir || byTitle(a, b);
      case "ADDED":
        return ((a.addedAt || 0) - (b.addedAt || 0)) * dir || byTitle(a, b);
      case "RATING":
        return ((a.userRating ?? 0) - (b.userRating ?? 0)) * dir || byTitle(a, b);
    }
  });
}
