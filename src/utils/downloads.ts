import type { DownloadChapter, DownloadChapterState, NovelDownloads } from "../api/types";
import { isImportedBook } from "./chapterListing.ts";

/** Android's `DownloadStatusFilter`, in the order of its segments. */
export const DOWNLOAD_STATES = ["DOWNLOADING", "QUEUED", "DOWNLOADED", "FAILED"] as const satisfies readonly DownloadChapterState[];

/** Android's "Parallel downloads" range. */
export const MIN_CONCURRENCY = 1;
export const MAX_CONCURRENCY = 5;

/** The states shown; empty shows every chapter, as on Android. */
export type DownloadFilter = ReadonlySet<DownloadChapterState>;
export type DownloadCounts = Record<DownloadChapterState, number>;

/**
 * Selected chapters by novel key. "ALL" covers every chapter the filter shows, which lets a closed novel
 * be selected without loading its chapters; a novel with nothing selected has no entry.
 */
export type DownloadSelection = ReadonlyMap<string, "ALL" | ReadonlySet<string>>;

/** A novel as the active filter shows it: [shown] counts only the visible states, [chapters] only their rows. */
export interface ShownNovel {
  key: string;
  novel: NovelDownloads;
  shown: DownloadCounts;
  total: number;
  chapters: DownloadChapter[] | null;
}

export interface DownloadTarget {
  sourceId: string;
  novelUrl: string;
  /** Left out to cover the whole novel. */
  chapterUrls?: string[];
}

const none = (): DownloadCounts => ({ DOWNLOADING: 0, QUEUED: 0, DOWNLOADED: 0, FAILED: 0 });
const sum = (counts: DownloadCounts) => DOWNLOAD_STATES.reduce((total, state) => total + counts[state], 0);

export const novelKey = (novel: Pick<NovelDownloads, "sourceId" | "novelUrl">) => `${novel.sourceId}:${novel.novelUrl}`;

/** Imported books are not downloads: their chapters come from their file and cannot be deleted, so no action would apply. */
export const sourceDownloads = (novels: readonly NovelDownloads[]) => novels.filter((novel) => !isImportedBook(novel.sourceId));

/** Chapters per state over every novel, whatever the filter: the numbers on the filter itself. */
export function countByState(novels: readonly NovelDownloads[]): DownloadCounts {
  const counts = none();
  for (const novel of novels) for (const state of DOWNLOAD_STATES) counts[state] += novel.counts[state];
  return counts;
}

/** Failed chapters need a decision, so they lead a list that can run to hundreds. The rest keep their order. */
function failedFirst(chapters: DownloadChapter[] | null): DownloadChapter[] | null {
  if (!chapters?.some((c) => c.state === "FAILED")) return chapters;
  return [...chapters.filter((c) => c.state === "FAILED"), ...chapters.filter((c) => c.state !== "FAILED")];
}

/** Keeps the novels with a chapter in one of the filter's states, in the order given. */
export function filterDownloads(novels: readonly NovelDownloads[], filter: DownloadFilter): ShownNovel[] {
  const shows = (state: DownloadChapterState) => filter.size === 0 || filter.has(state);
  return novels.flatMap((novel) => {
    const shown = none();
    for (const state of DOWNLOAD_STATES) if (shows(state)) shown[state] = novel.counts[state];
    const total = sum(shown);
    if (total === 0) return [];
    return [{ key: novelKey(novel), novel, shown, total, chapters: failedFirst(novel.chapters?.filter((c) => shows(c.state)) ?? null) }];
  });
}

/**
 * The filter after its segments report [pressed]. "ALL" is the cleared filter: choosing it, or turning
 * off the last state, shows everything.
 */
export function nextFilter(current: DownloadFilter, pressed: readonly string[]): DownloadFilter {
  if (current.size > 0 && pressed.includes("ALL")) return new Set();
  return new Set(DOWNLOAD_STATES.filter((state) => pressed.includes(state)));
}

export function isSelected(selection: DownloadSelection, key: string, url: string): boolean {
  const entry = selection.get(key);
  return entry === "ALL" || Boolean(entry?.has(url));
}

/** The rows of [novel] that are selected; null when all of them are but they are not loaded. */
function selectedRows(selection: DownloadSelection, novel: ShownNovel): DownloadChapter[] | null {
  const entry = selection.get(novel.key);
  if (!entry) return [];
  if (entry === "ALL") return novel.chapters;
  return (novel.chapters ?? []).filter((c) => entry.has(c.url));
}

/** Whether a novel's visible chapters are all, partly or not selected. */
export function novelSelection(selection: DownloadSelection, novel: ShownNovel): boolean | "indeterminate" {
  const entry = selection.get(novel.key);
  if (!entry) return false;
  if (entry === "ALL") return true;
  const count = selectedRows(selection, novel)!.length;
  // Chapters chosen one by one stay chosen while their rows are being loaded again.
  if (!novel.chapters) return "indeterminate";
  return count === 0 ? false : count === novel.chapters.length ? true : "indeterminate";
}

/** Android's header tap: deselects the novel when every visible chapter is selected, otherwise selects them all. */
export function toggleNovel(selection: DownloadSelection, novel: ShownNovel): DownloadSelection {
  const next = new Map(selection);
  if (novelSelection(selection, novel) === true) next.delete(novel.key);
  else next.set(novel.key, "ALL");
  return next;
}

export function toggleChapter(selection: DownloadSelection, novel: ShownNovel, url: string): DownloadSelection {
  const entry = selection.get(novel.key);
  const urls = new Set(entry === "ALL" ? (novel.chapters ?? []).map((c) => c.url) : entry);
  if (!urls.delete(url)) urls.add(url);
  const next = new Map(selection);
  if (urls.size === 0) next.delete(novel.key);
  else next.set(novel.key, urls);
  return next;
}

/** Shift-click: adds every visible chapter between two rows of one novel, in either direction. */
export function selectRange(selection: DownloadSelection, novel: ShownNovel, from: string, to: string): DownloadSelection {
  const rows = novel.chapters ?? [];
  const ends = [rows.findIndex((c) => c.url === from), rows.findIndex((c) => c.url === to)].sort((a, b) => a - b);
  const entry = selection.get(novel.key);
  if (ends[0] < 0 || entry === "ALL") return selection;
  const urls = new Set(entry);
  for (const row of rows.slice(ends[0], ends[1] + 1)) urls.add(row.url);
  return new Map(selection).set(novel.key, urls);
}

export const selectAll = (novels: readonly ShownNovel[]): DownloadSelection => new Map(novels.map((n) => [n.key, "ALL"]));

const allSelected = (selection: DownloadSelection, novels: readonly ShownNovel[]) =>
  novels.length > 0 && novels.every((n) => novelSelection(selection, n) === true);

/** Android's "Select all" in the selection bar, which clears a full selection. */
export const toggleAll = (selection: DownloadSelection, novels: readonly ShownNovel[]): DownloadSelection =>
  allSelected(selection, novels) ? new Map() : selectAll(novels);

function selectedIn(selection: DownloadSelection, novel: ShownNovel): DownloadCounts {
  if (selection.get(novel.key) === "ALL") return novel.shown;
  const counts = none();
  for (const row of selectedRows(selection, novel) ?? []) counts[row.state]++;
  return counts;
}

export interface SelectionSummary {
  total: number;
  counts: DownloadCounts;
}

/** What the selection covers now. Chapters the filter hides, or that have left the list, do not count. */
export function summarizeSelection(selection: DownloadSelection, novels: readonly ShownNovel[]): SelectionSummary {
  const counts = none();
  for (const novel of novels) {
    const selected = selectedIn(selection, novel);
    for (const state of DOWNLOAD_STATES) counts[state] += selected[state];
  }
  return { total: sum(counts), counts };
}

/** The selected chapters in one of [states], as the engine's bulk actions take them. */
export function selectionTargets(
  selection: DownloadSelection,
  novels: readonly ShownNovel[],
  states: readonly DownloadChapterState[],
): DownloadTarget[] {
  return novels.flatMap((novel) => {
    const selected = selectedIn(selection, novel);
    if (!states.some((state) => selected[state] > 0)) return [];
    const { sourceId, novelUrl } = novel.novel;
    if (selection.get(novel.key) === "ALL") return [{ sourceId, novelUrl }];
    const chapterUrls = selectedRows(selection, novel)!.filter((c) => states.includes(c.state)).map((c) => c.url);
    return [{ sourceId, novelUrl, chapterUrls }];
  });
}

/** Novels whose chapters must be loaded: those on screen, and those with chapters chosen one by one. */
export function novelsToOpen(
  novels: readonly NovelDownloads[],
  expanded: ReadonlySet<string>,
  selection: DownloadSelection,
): NovelDownloads[] {
  return novels.filter((novel) => {
    const key = novelKey(novel);
    const entry = selection.get(key);
    return expanded.has(key) || (entry !== undefined && entry !== "ALL");
  });
}

export type DownloadRow =
  | { type: "novel"; id: string; novel: ShownNovel; expanded: boolean }
  | { type: "chapter"; id: string; novel: ShownNovel; chapter: DownloadChapter; last: boolean }
  | { type: "loading"; id: string; novel: ShownNovel };

/** The list as it is drawn: a row per novel, followed by its chapters while it is expanded. */
export function downloadRows(novels: readonly ShownNovel[], expanded: ReadonlySet<string>): DownloadRow[] {
  return novels.flatMap((novel): DownloadRow[] => {
    const open = expanded.has(novel.key);
    const header: DownloadRow = { type: "novel", id: novel.key, novel, expanded: open };
    if (!open) return [header];
    if (!novel.chapters) return [header, { type: "loading", id: `${novel.key}\nloading`, novel }];
    const last = novel.chapters.length - 1;
    return [
      header,
      ...novel.chapters.map((chapter, i): DownloadRow => ({
        type: "chapter", id: `${novel.key}\n${chapter.url}`, novel, chapter, last: i === last,
      })),
    ];
  });
}
