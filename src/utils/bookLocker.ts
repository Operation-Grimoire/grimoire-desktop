import type { MessageKey } from "../i18n/en.ts";

/** Why a Book Locker request for one book did not happen, as the sidecar names it. */
export type BookFileProblem =
  | "tooLarge"
  | "storageFull"
  /** The plan or trial ended, so the Book Locker takes nothing: not the same as a full one. */
  | "planEnded"
  | "blocked"
  | "unavailable"
  | "notFound"
  | "damaged"
  | "unreadable"
  | "failed";

/** One book's original file: on this computer, in the account's Book Locker, or both. */
export interface BookLockerFile {
  cloudHash?: string;
  localMatchesCloud?: boolean;
  canUpload?: boolean;
  chapter?: number;
  read?: number;
  local: boolean;
  inCloud: boolean;
  size?: number;
  /** Deleted from the cloud on purpose: it is not uploaded again by itself. */
  keptLocal: boolean;
  transfer?: "uploading" | "downloading" | "deleting";
  problem?: BookFileProblem;
  /** The problem came from an upload (true) or a download or delete (false). */
  upload?: boolean;
  /** The problem came from Delete from cloud. */
  delete?: boolean;
}

/** The signed-in account's Book Locker, as the sidecar projects it. Absent while signed out. */
export interface BookLocker {
  /** Unknown until the account was read once. */
  autoUploadSourceBooks?: boolean;
  sourceBookFiles?: boolean;
  enabled?: boolean;
  bookBytes?: number;
  limitBytes?: number;
  /** True while the account is on a trial plan (e.g. trial storage tier). */
  trial?: boolean;
  maxFileBytes: number;
  /** Imports by hash URL, source files by sourceId:novelUrl. */
  files: Record<string, BookLockerFile>;
}

/** What the Book Locker line of one book says. */
export type BookFileStatus =
  | { kind: "uploading" | "downloading" | "deleting" }
  | { kind: "failed"; problem: BookFileProblem; upload: boolean; delete?: boolean }
  /** Only in the cloud: Download from cloud brings it here. */
  | { kind: "cloudOnly" }
  /** Here and in the cloud: Delete from cloud is offered. */
  | { kind: "saved" }
  /** Here only, after Delete from cloud; Upload to Book Locker sends it again. */
  | { kind: "keptLocal" }
  /** Here only, and the next sync uploads it. */
  | { kind: "waiting" }
  /** Here only, and the account's Book Locker is off. */
  | { kind: "notUploaded" }
  /** Neither here nor in the cloud: only importing the file again brings the chapters back. */
  | { kind: "missing" };

export function cloudReadLabel(file: BookLockerFile, started: boolean): MessageKey {
  if (file.chapter) return "detail.continueChapter";
  return file.read || started ? "detail.continueReading" : "detail.startReading";
}

/** What the Book Locker holds of the book whose last copy is to be deleted, from one look just before. */
export interface LastCopy {
  kind: "same" | "only" | "other" | "unknown";
  /** The file here that the answer is about. Only that one is deleted. */
  sha256?: string | null;
  size?: number | null;
}

/** A deletion the person was asked about: for which book, and which file. `local`: nobody looked, as when signed out. */
export interface LocalDeletion {
  kind: LastCopy["kind"] | "local";
  sha256?: string;
  size?: number;
  /** The book it was for: an answer is no answer for another book. */
  book: string;
}

/** The warning of a deletion of the copy on this device. */
export function deleteMessageKey(kind: LocalDeletion["kind"]): MessageKey {
  switch (kind) {
    case "only": return "bookLocker.deleteOnly";
    case "other": return "bookLocker.deleteOther";
    case "unknown": return "bookLocker.deleteUnknown";
    default: return "detail.deleteDownloadsMessage";
  }
}

export function bookFileStatus(locker: BookLocker, file: BookLockerFile): BookFileStatus {
  if (file.transfer) return { kind: file.transfer };
  if (file.problem) {
    return file.delete
      ? { kind: "failed", problem: file.problem, upload: false, delete: true }
      : { kind: "failed", problem: file.problem, upload: Boolean(file.upload) };
  }
  if (file.inCloud) return file.local ? { kind: "saved" } : { kind: "cloudOnly" };
  if (!file.local) return { kind: "missing" };
  if (file.canUpload === false && file.keptLocal) return { kind: "keptLocal" };
  if (locker.enabled === false) return { kind: "notUploaded" };
  if (file.size != null && file.size > locker.maxFileBytes) return { kind: "failed", problem: "tooLarge", upload: true };
  if (file.keptLocal) return { kind: "keptLocal" };
  return { kind: "waiting" };
}

/** The file of one book, when someone is signed in. */
export function bookLockerFile(locker: BookLocker | undefined | null, novelUrl: string, sourceId = "0"): BookLockerFile | null {
  return locker?.files?.[sourceId === "0" ? novelUrl : `${sourceId}:${novelUrl}`] ?? null;
}

export function bookFileProblemKey(problem: BookFileProblem): MessageKey {
  switch (problem) {
    case "tooLarge": return "bookLocker.tooLarge";
    case "storageFull": return "bookLocker.full";
    case "planEnded": return "cloud.pausedTitle";
    case "blocked": return "bookLocker.blocked";
    case "unavailable": return "bookLocker.unavailable";
    case "notFound": return "bookLocker.notFound";
    case "damaged": return "bookLocker.damaged";
    case "unreadable": return "bookLocker.unreadable";
    default: return "bookLocker.failed";
  }
}

/** What to tell the person when a download did not happen: the reason the sidecar recorded for the book, else the general one. */
export function downloadFailureKey(file: BookLockerFile | null | undefined): MessageKey {
  return file?.problem && !file.upload && !file.delete ? bookFileProblemKey(file.problem) : "bookLocker.failed";
}

export function bookFileStatusKey(status: BookFileStatus): MessageKey | null {
  switch (status.kind) {
    case "uploading": return "bookLocker.uploading";
    case "downloading": return "bookLocker.downloading";
    case "deleting": return "bookLocker.deleting";
    case "failed": return bookFileProblemKey(status.problem);
    case "cloudOnly": return "bookLocker.cloudOnly";
    case "saved": return "bookLocker.saved";
    case "keptLocal": return "bookLocker.keptLocal";
    case "waiting": return "bookLocker.waiting";
    case "notUploaded": return "bookLocker.notUploaded";
    case "missing": return null;
  }
}

/**
 * What a book's Book Locker line offers. A failed download can be tried again while the file is still
 * in the cloud, and a failed Delete from cloud while the copy is still there; a failed upload or a
 * deliberately local book can be sent again, except a file that is too large or one the Book Locker refuses.
 */
export function bookFileAction(
  status: BookFileStatus, file: BookLockerFile, sourceBook = false, limit?: number,
): "download" | "uploadAgain" | "delete" | null {
  if (sourceBook) {
    // Continue fetches the file. Never add a second Download action here, even on failure.
    if (file.inCloud && !file.local) return null;
    if (status.kind === "saved") return "delete";
    if (!file.inCloud && (file.canUpload === false || !limit)) return null;
  }
  switch (status.kind) {
    case "cloudOnly": return "download";
    case "keptLocal": return "uploadAgain";
    case "failed":
      if (status.problem === "tooLarge" || status.problem === "blocked" || status.problem === "unreadable") return null;
      // The plan ended: choosing one is what helps, and the upload goes by itself once the account allows it.
      if (status.problem === "planEnded") return null;
      if (!status.upload && file.inCloud && !file.local) return "download";
      // A Delete from cloud that failed, never a download that did: the copy is still there.
      if (status.delete && file.inCloud) return "delete";
      return file.local ? "uploadAgain" : null;
    default: return null;
  }
}

/** Book Locker: 12.4 MB of 1 GB — the account's usage, when it is on and both numbers are known. */
export function bookLockerUsage(locker: BookLocker | undefined | null): { used: number; limit: number } | null {
  if (!locker?.enabled || locker.bookBytes == null || locker.limitBytes == null || locker.limitBytes <= 0) return null;
  return { used: locker.bookBytes, limit: locker.limitBytes };
}

/** Whether the Book Locker is full: a refused upload said so, or the next book would not fit. */
export function bookLockerFull(locker: BookLocker | undefined | null): boolean {
  if (!locker?.enabled) return false;
  // A limit of zero is a plan or trial that ended: sync is paused, and nothing is full.
  if (locker.limitBytes === 0) return false;
  if (Object.values(locker.files ?? {}).some((f) => f.problem === "storageFull")) return true;
  return locker.bookBytes != null && locker.limitBytes != null && locker.bookBytes >= locker.limitBytes;
}

const UNITS = ["B", "KB", "MB", "GB", "TB"] as const;

/** Decimal units, as the account page and the 100 MB file limit use them. */
export function formatBytes(bytes: number, lang: string): string {
  let value = Math.max(0, bytes);
  let unit = 0;
  const digitsOf = (v: number, u: number) => (u === 0 || v >= 100 ? 0 : 1);
  // Also when rounding reaches the next unit: 999.99 MB is 1 GB, never 1,000 MB.
  while (unit < UNITS.length - 1 && Number(value.toFixed(digitsOf(value, unit))) >= 1000) {
    value /= 1000;
    unit++;
  }
  const digits = digitsOf(value, unit);
  const number = new Intl.NumberFormat(lang, { maximumFractionDigits: digits }).format(value);
  return `${number} ${UNITS[unit]}`;
}
