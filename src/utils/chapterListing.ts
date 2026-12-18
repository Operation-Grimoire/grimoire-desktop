import type { ChapterListing } from "../api/types";
import type { BookFileStatus } from "./bookLocker";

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
  const source = input.installedSource ?? listing?.sourceName ?? null;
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
