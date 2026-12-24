import { useState, type ReactNode } from "react";
import { rpc } from "../api/client";
import { useI18n } from "../i18n";
import type { CloudAccount } from "../utils/cloudAccount";
import { removalQuestion, removeBooks, type RemovalBook } from "../utils/libraryRemoval";
import { ConfirmDialog } from "./ConfirmDialog";
import { useToast } from "./Toast";

export interface LibraryRemoval {
  /** Removes [books], after a question if one of them is an imported book. [onRemove] runs once it is certain. */
  remove: (books: readonly RemovalBook[], onRemove?: () => void) => void;
  /** Whether the question is open. */
  asking: boolean;
  /** The question; render it once. */
  dialog: ReactNode;
}

/** Removing novels from the library, the same way wherever it is offered. */
export function useLibraryRemoval(cloud: CloudAccount | undefined): LibraryRemoval {
  const { t } = useI18n();
  const { showToast } = useToast();
  const [asked, setAsked] = useState<{ books: readonly RemovalBook[]; onRemove?: () => void } | null>(null);

  const run = (books: readonly RemovalBook[], undo: boolean, onRemove?: () => void) => {
    onRemove?.();
    void removeBooks(books, undo, { rpc, showToast, t });
  };

  const question = asked && removalQuestion(asked.books, cloud, t);
  return {
    remove: (books, onRemove) => {
      if (books.length === 0) return;
      if (removalQuestion(books, cloud, t)) setAsked({ books, onRemove });
      else run(books, true, onRemove);
    },
    asking: question != null,
    dialog: asked && question && (
      <ConfirmDialog
        title={question.title}
        message={question.message}
        confirmLabel={t("common.remove")}
        onCancel={() => setAsked(null)}
        onConfirm={() => {
          setAsked(null);
          run(asked.books, false, asked.onRemove);
        }}
      />
    ),
  };
}
