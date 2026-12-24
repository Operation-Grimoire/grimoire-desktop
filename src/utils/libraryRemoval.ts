import type { SavedBook } from "../api/types";
import type { Translate } from "../i18n/runtime.ts";
import type { CloudAccount } from "./cloudAccount.ts";

export interface RemovalBook {
  sourceId: string;
  novelUrl: string;
  title: string;
}

export interface RemovalQuestion {
  title: string;
  message: string;
}

/** The source every imported EPUB and TXT book has. */
const IMPORTED = "0";

export const removalBook = ({ sourceId, novelUrl, novel }: Pick<SavedBook, "sourceId" | "novelUrl" | "novel">): RemovalBook => ({
  sourceId,
  novelUrl,
  title: novel.title,
});

/**
 * What to ask before [books] leave the library, or null to remove them at once and offer Undo. A novel can
 * be found again at its source. An imported book cannot, so one among them is enough to ask: it says that
 * the book leaves every device the account syncs, and that a file in the Book Locker stays.
 */
export function removalQuestion(books: readonly RemovalBook[], cloud: CloudAccount | undefined, t: Translate): RemovalQuestion | null {
  const imported = books.filter((book) => book.sourceId === IMPORTED);
  if (imported.length === 0) return null;
  const signedIn = Boolean(cloud?.email);
  const inCloud = signedIn && imported.some((book) => cloud?.bookLocker?.files[book.novelUrl]?.inCloud);
  if (books.length === 1) {
    return {
      title: t("library.removeTitle", { title: imported[0].title }),
      message: [
        t(signedIn ? "library.removeEverywhere" : "library.removeHere"),
        ...(inCloud ? [t("library.removeKeepsFile")] : []),
      ].join(" "),
    };
  }
  return {
    title: t("library.bulkRemoveTitle", { count: books.length }),
    message: [
      t("library.bulkRemoveImported", { count: imported.length }),
      t(signedIn ? "library.bulkRemoveEverywhere" : "library.bulkRemoveHere"),
      ...(inCloud ? [t("library.bulkRemoveKeepsFiles")] : []),
    ].join(" "),
  };
}

/** Long enough to read the message, notice the mistake and reach the button. */
export const UNDO_MS = 8000;

/** Takes [books] out of the library and says so. With [undo], the message can put them back as they were. */
export async function removeBooks(
  books: readonly RemovalBook[],
  undo: boolean,
  { rpc, showToast, t }: {
    rpc: (method: "removeFromLibrary" | "restoreToLibrary", params: Record<string, unknown>) => Promise<unknown>;
    showToast: (message: string, tone: "info", durationMs?: number, action?: { label: string; onClick: () => void }) => void;
    t: Translate;
  },
): Promise<void> {
  const params = { books: books.map(({ sourceId, novelUrl }) => ({ sourceId, novelUrl })) };
  try {
    await rpc("removeFromLibrary", params);
  } catch {
    // The RPC bridge reports it.
    return;
  }
  const message = books.length === 1 ? t("library.removed") : t("library.removedBooks", { count: books.length });
  if (!undo) return showToast(message, "info");
  showToast(message, "info", UNDO_MS, {
    label: t("common.undo"),
    onClick: () => void rpc("restoreToLibrary", params).catch(() => {}),
  });
}
