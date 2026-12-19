import { currentLang, t } from "../i18n/runtime.ts";
import type { NovelUpdatesState, NuBookInfo, NuBookmark, NuLink, NuSeries, SavedBook, ViewName } from "../api/types";

/** An empty state, for a daemon that has not sent NovelUpdates yet. */
export const EMPTY_NOVEL_UPDATES: NovelUpdatesState = {
  tab: "SEARCH",
  search: { query: "", loading: false, searched: false, error: null, results: [] },
  linkSearch: { query: "", loading: false, searched: false, error: null, results: [] },
  series: null,
  bookmarks: [],
  links: [],
  book: null,
};

/** The series [sourceId]/[novelUrl] is linked to, if any. */
export function linkFor(links: NuLink[], sourceId: string, novelUrl: string): NuLink | null {
  return links.find((l) => l.sourceId === sourceId && l.novelUrl === novelUrl) ?? null;
}

/** The section loaded for this novel; another novel's section is not shown. */
export function bookInfoFor(info: NuBookInfo | null, sourceId: string, novelUrl: string): NuBookInfo | null {
  return info && info.sourceId === sourceId && info.novelUrl === novelUrl ? info : null;
}

/** View to show when NovelUpdates is hidden; keeps readers out of a disabled tab. */
export function resolveVisibleView(view: ViewName, showNovelUpdates: boolean): ViewName {
  return view === "NOVEL_UPDATES" && !showNovelUpdates ? "LIBRARY" : view;
}

/**
 * Whether opening a novel's page should read its linked series right away, as Android restores a stored link
 * without asking. Never when hidden, never offline, never twice, and not for a novel that was not linked.
 */
export function shouldAutoLoad(link: NuLink | null, info: NuBookInfo | null, offline: boolean, enabled = true): boolean {
  return enabled && link !== null && info === null && !offline;
}

/** What the collapsed NovelUpdates bar says about a novel, in one line. */
export type NuSummary =
  | { kind: "loading" }
  | { kind: "matched"; title: string; rating: number | null }
  | { kind: "ambiguous" }
  | { kind: "notFound" }
  | { kind: "error"; message: string }
  | { kind: "linked"; title: string }
  | { kind: "notLinked" };

export function nuSummary(link: NuLink | null, info: NuBookInfo | null): NuSummary {
  switch (info?.status) {
    case "LOADING":
      return { kind: "loading" };
    case "MATCHED":
      if (info.series) return { kind: "matched", title: info.series.title, rating: info.series.rating };
      break;
    case "AMBIGUOUS":
      return { kind: "ambiguous" };
    case "NOT_FOUND":
      return { kind: "notFound" };
    case "ERROR":
      return { kind: "error", message: info.error ?? "" };
  }
  return link ? { kind: "linked", title: link.title ?? link.slug } : { kind: "notLinked" };
}

/** A NovelUpdates rating as the compact "4.3" the collapsed bar shows. */
export function shortRating(rating: number | null): string | null {
  if (rating == null || !Number.isFinite(rating)) return null;
  return rating.toLocaleString(currentLang(), { minimumFractionDigits: 1, maximumFractionDigits: 1 });
}

/** Library novels linked to [slug], in library order. */
export function linkedNovels(links: NuLink[], library: SavedBook[], slug: string): SavedBook[] {
  const keys = new Set(links.filter((l) => l.slug === slug).map((l) => `${l.sourceId}\u0000${l.novelUrl}`));
  return library.filter((b) => keys.has(`${b.sourceId}\u0000${b.novelUrl}`));
}

export function isBookmarked(bookmarks: NuBookmark[], slug: string): boolean {
  return bookmarks.some((b) => b.slug === slug);
}

export type BookmarkSort = "ADDED_DESC" | "ADDED_ASC" | "TITLE";

/** Saved series matching [query] (title or slug, any case), sorted. */
export function filterBookmarks(bookmarks: NuBookmark[], query: string, sort: BookmarkSort = "ADDED_DESC"): NuBookmark[] {
  const q = query.trim().toLocaleLowerCase();
  const shown = q
    ? bookmarks.filter((b) => b.title.toLocaleLowerCase().includes(q) || b.slug.toLocaleLowerCase().includes(q))
    : [...bookmarks];
  switch (sort) {
    case "ADDED_ASC":
      return shown.sort((a, b) => a.addedAt - b.addedAt);
    case "TITLE":
      return shown.sort((a, b) => a.title.localeCompare(b.title, undefined, { sensitivity: "base" }));
    default:
      return shown.sort((a, b) => b.addedAt - a.addedAt);
  }
}

/** "4.1 / 5 · 2,345 votes", or null without a rating. */
export function formatRating(rating: number | null, votes?: number | null): string | null {
  if (rating == null || !Number.isFinite(rating)) return null;
  const base = `${rating.toLocaleString(currentLang(), { minimumFractionDigits: 1, maximumFractionDigits: 1 })} / 5`;
  return votes != null && votes > 0 ? `${base} · ${t("nu.votes", { count: votes })}` : base;
}

/** The label/value rows of a series' details, as Android's series screen lists them; empty values are left out. */
export function seriesFacts(series: NuSeries): [string, string][] {
  const yesNo = (v: boolean | null) => (v == null ? null : t(v ? "nu.yes" : "nu.no"));
  const rows: [string, string | null][] = [
    [t("nu.factType"), series.type],
    [t("nu.factLanguage"), series.language],
    [t("detail.fieldAuthor"), series.authors.join(" · ") || null],
    [t("nu.factArtist"), series.artists.join(" · ") || null],
    [t("nu.factYear"), series.year],
    [t("nu.factStatusInOrigin"), series.status],
    [t("nu.factReleaseFrequency"), series.releaseFrequency],
    [t("nu.factLicensed"), yesNo(series.licensed)],
    [t("nu.factCompletelyTranslated"), yesNo(series.completelyTranslated)],
    [t("nu.factOriginalPublisher"), series.originalPublishers.join(" · ") || null],
    [t("nu.factEnglishPublisher"), series.englishPublishers.join(" · ") || null],
    [t("nu.factReadingLists"), series.readingListCount == null ? null : series.readingListCount.toLocaleString(currentLang())],
  ];
  return rows.filter((r): r is [string, string] => r[1] != null && r[1].trim() !== "");
}

/** True for an https page on novelupdates.com, the only NovelUpdates addresses opened outside the app. */
export function isNovelUpdatesUrl(url: string): boolean {
  try {
    const parsed = new URL(url);
    return parsed.protocol === "https:" && /^(www\.)?novelupdates\.com$/i.test(parsed.hostname);
  } catch {
    return false;
  }
}
