import type { BrowseSource, ChapterListing, ExtensionRow, UpdateIssue } from "../api/types";
import type { BookFileStatus } from "./bookLocker";
import type { MessageKey } from "../i18n/en.ts";

/** Sidecar sentinel message for a refresh refused because too many saved chapters with reader state would be lost. */
export const ISSUE_CHAPTERS_UNRECOGNISED = "Source's chapters could not be matched — kept the existing list";

/** Translates known sidecar update-issue messages while passing through source-specific messages verbatim. */
export function updateIssueMessage(message: string, t: (key: MessageKey) => string): string {
  if (message === ISSUE_CHAPTERS_UNRECOGNISED) return t("updates.issueChaptersUnrecognised");
  return message;
}

/** What the Chapters section of a novel with no chapters says, and what it offers. */
export type ChapterListEmpty =
  /** The first list is being fetched. */
  | { kind: "loading"; source: string | null }
  /** An imported book whose file is not on this computer. */
  | { kind: "localFile" }
  /** An imported book whose file is in the account's Book Locker and not on this computer. */
  | { kind: "cloudFile"; status: BookFileStatus }
  /** An imported book with no chapters whose file is on this computer, such as one kept through an account switch. */
  | { kind: "keptFile"; status: BookFileStatus }
  /** The novel's source is not installed here; [source] is what the device that added it called it. */
  | { kind: "sourceMissing"; source: string | null }
  | { kind: "offline" }
  /** The installed source has no chapter list this app can read. */
  | { kind: "unsupported"; source: string | null }
  | { kind: "failed"; message: string }
  /** The source answered, and lists no chapters. */
  | { kind: "empty" }
  /** The window asked and has no answer yet: the fetch is about to start. */
  | { kind: "idle" }
  /** Nothing stands in the way and nothing was fetched, and the engine will not fetch by itself: the user can. */
  | { kind: "notFetched" };

export interface ChapterListInput {
  sourceId: string;
  totalChapters: number;
  /** The installed source's name, or null when it is not installed. */
  installedSource: string | null;
  /** Resolved source name from sync or extension catalog, available immediately before listing runs. */
  knownSource?: string | null;
  offline: boolean;
  listing: ChapterListing | null | undefined;
  /** The window's last ask failed before the engine answered. */
  askFailed?: boolean;
  /** An imported book's file in the Book Locker, while someone is signed in; [inCloud] when only the cloud has it. */
  bookFile?: { status: BookFileStatus; inCloud: boolean; local: boolean } | null;
}

/** Imported books have source 0: their chapters come from the file, never from a source. */
export const isImportedBook = (sourceId: string) => sourceId === "0";

/** Null when the novel has chapters. */
export function chapterListEmpty(input: ChapterListInput): ChapterListEmpty | null {
  const { listing } = input;
  if (input.totalChapters > 0) return null;
  if (isImportedBook(input.sourceId)) {
    const file = input.bookFile;
    if (file?.local) return { kind: "keptFile", status: file.status };
    return file?.inCloud ? { kind: "cloudFile", status: file.status } : { kind: "localFile" };
  }
  const source = input.installedSource ?? listing?.sourceName ?? input.knownSource ?? null;
  if (listing?.loading) return { kind: "loading", source };
  if (input.installedSource == null) return { kind: "sourceMissing", source };
  if (listing?.unsupported) return { kind: "unsupported", source };
  if (input.offline) return { kind: "offline" };
  if (listing?.error) return { kind: "failed", message: listing.error };
  if (listing?.empty) return { kind: "empty" };
  return listing == null && !input.askFailed ? { kind: "idle" } : { kind: "notFetched" };
}

/**
 * Whether the window asks the engine about the first list of this novel: once when it opens, which also
 * tells the window the source's name from sync, and again when nothing stands in the way of a fetch any
 * more (back online, the source installed). The engine fetches it by itself once a session per novel and
 * ignores the rest, so a failure or an empty answer is not asked again by itself; only Try again does.
 */
export function shouldListChapters(input: ChapterListInput): boolean {
  const empty = chapterListEmpty(input);
  if (empty == null || empty.kind === "localFile" || empty.kind === "cloudFile" || empty.kind === "keptFile" || empty.kind === "loading" || input.askFailed) return false;
  return input.listing == null || empty.kind === "notFetched";
}

/**
 * What a failed chapter list offers beside Try again, for a source with a website: Sign in when the source supports
 * signing in (Z-Library's "Book redirected away. Open Z-Library in the source browser and sign in."), else the novel's
 * page in the source browser, where the user can pass a check or see what the site says. Either way the list is asked
 * again once the browser window saves and closes. Null for any other empty state, or a source with no website.
 */
export type ChapterFailureAction = { kind: "signIn" } | { kind: "openBrowser"; url: string };

export function chapterFailureAction(
  empty: ChapterListEmpty | null,
  source: Pick<BrowseSource, "web"> | null | undefined,
  webUrl: string | null | undefined,
): ChapterFailureAction | null {
  const web = source?.web;
  if (empty?.kind !== "failed" || !web) return null;
  if (web.loginUrl) return { kind: "signIn" };
  const page = webUrl && /^https?:\/\//i.test(webUrl) ? webUrl : web.baseUrl;
  return /^https?:\/\//i.test(page) ? { kind: "openBrowser", url: page } : null;
}

/** Whether a failed list says signing in is what helps, so trying again before that cannot. */
export function asksToSignIn(empty: ChapterListEmpty | null): boolean {
  return empty?.kind === "failed" && /\b(sign|log)(ged|ging)?[ -]?in\b|\b40[13]\b/i.test(empty.message ?? "");
}

/**
 * Whether a source browser window that just reported back should ask for the failed list again: only once it closed
 * (a save on demand keeps it open) with its session saved (an [error] means it was discarded), only when this page opened it ([pending] is the novel it was opened for), and only
 * while that novel is still the open one.
 */
export function shouldRetryAfterBrowser(event: { closed: boolean; error?: string | null }, pending: string | null, current: string): boolean {
  return event.closed && !event.error && pending != null && pending === current;
}

/** The refused refresh the page of this novel has to mention: its list may be older than the source's. */
export function keptListIssue(issues: UpdateIssue[], book: { sourceId: string; novelUrl: string } | null | undefined): UpdateIssue | null {
  if (!book) return null;
  return issues.find((i) => i.listKept && i.sourceId === book.sourceId && i.novelUrl === book.novelUrl) ?? null;
}

/**
 * Returns the catalog extension that can be installed right away for an uninstalled [sourceId],
 * preferring an `AVAILABLE` row over an `UPDATE` row when multiple match.
 */
export function installableExtensionForSource(
  rows: readonly ExtensionRow[] | null | undefined,
  sourceId: string,
): ExtensionRow | null {
  if (!rows || !sourceId || isImportedBook(sourceId)) return null;
  let fallback: ExtensionRow | null = null;
  for (const row of rows) {
    if (row.sourceId !== sourceId) continue;
    if (row.status === "AVAILABLE") return row;
    if (row.status === "UPDATE" && fallback == null) fallback = row;
  }
  return fallback;
}
