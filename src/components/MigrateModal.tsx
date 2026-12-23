import { useEffect, useRef, useState } from "react";
import { ArrowRight, ChevronRight, Loader2 } from "lucide-react";
import type { MigrationState, SavedBook } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { ModalDialog } from "./ModalDialog";
import { CoverThumb } from "./CoverThumb";
import { SearchPill } from "./SearchPill";
import { useToast } from "./Toast";
import { useI18n } from "../i18n";
import { Button } from "@/components/ui/button";
import { Checkbox } from "@/components/ui/checkbox";

export function MigrateModal({
  book,
  migration,
  coverBaseUrl,
  offline,
  busy,
  error,
  onClose,
}: {
  book: SavedBook;
  migration: MigrationState | null;
  coverBaseUrl: string | null;
  offline: boolean;
  busy: boolean;
  error: string | null;
  onClose: () => void;
}) {
  const { showToast } = useToast();
  const { t } = useI18n();
  const [query, setQuery] = useState(book.novel.title);
  const [migrateChapters, setMigrateChapters] = useState(true);
  const [migrateCategory, setMigrateCategory] = useState(true);
  const [migrateRating, setMigrateRating] = useState(true);
  const [deleteOld, setDeleteOld] = useState(true);
  const [pendingConfirm, setPendingConfirm] = useState<{
    targetSourceId: string;
    targetNovelUrl: string;
    targetSourceName: string;
    initialError: string | null;
  } | null>(null);
  const sawBusyRef = useRef(false);

  useEffect(() => {
    if (!migration && !offline) {
      void rpc("startMigration", { query: book.novel.title }).catch(() => {});
    }
  }, []);

  // Wait for the sidecar to actually switch to the migrated book before toasting success.
  useEffect(() => {
    if (!pendingConfirm) {
      sawBusyRef.current = false;
      return;
    }
    if (
      book.sourceId === pendingConfirm.targetSourceId &&
      book.novelUrl === pendingConfirm.targetNovelUrl
    ) {
      showToast(t("migrate.toast", { source: pendingConfirm.targetSourceName }), "success");
      setPendingConfirm(null);
      onClose();
      return;
    }
    if (busy) {
      sawBusyRef.current = true;
      return;
    }
    if (sawBusyRef.current || (error != null && error !== pendingConfirm.initialError)) {
      setPendingConfirm(null);
    }
  }, [pendingConfirm, book.sourceId, book.novelUrl, busy, error, showToast, onClose]);

  const handleClose = () => {
    setPendingConfirm(null);
    void rpc("cancelMigration").catch(() => {});
    onClose();
  };

  const runSearch = () => {
    const q = query.trim();
    if (!q || offline) return;
    void rpc("startMigration", { query: q }).catch(() => {});
  };

  const preview = migration?.preview ?? null;
  const confirming = busy || pendingConfirm != null;

  return (
    <ModalDialog
      title={preview ? t("migrate.confirmTitle") : t("migrate.title", { title: book.novel.title })}
      onClose={handleClose}
      widthClass="w-[620px] max-w-[calc(100vw-32px)]"
      footer={
        preview ? (
          <>
            <Button
              disabled={confirming}
              onClick={() => void rpc("clearMigrationPreview").catch(() => {})}
            >
              {t("migrate.backToResults")}
            </Button>
            <Button
              variant="primary"
              disabled={confirming}
              onClick={() => {
                sawBusyRef.current = false;
                setPendingConfirm({
                  targetSourceId: preview.targetSourceId,
                  targetNovelUrl: preview.targetNovel.url,
                  targetSourceName: preview.targetSourceName,
                  initialError: error,
                });
                void rpc("confirmMigration", {
                  migrateChapters,
                  migrateCategory,
                  migrateRating,
                  deleteOld,
                }).catch(() => {
                  setPendingConfirm(null);
                });
              }}
            >
              {confirming && <Loader2 className="animate-spin" />}
              {t("migrate.action")}
            </Button>
          </>
        ) : (
          <div className="flex w-full items-center justify-between text-meta text-muted-foreground">
            <span>
              {migration
                ? migration.pending > 0
                  ? t("migrate.searchingRemaining", { count: migration.pending })
                  : t("migrate.searched", { count: migration.results.length })
                : t("migrate.searchingAll")}
            </span>
            <Button onClick={handleClose}>{t("common.cancel")}</Button>
          </div>
        )
      }
    >
      {preview ? (
        <div className="flex flex-col gap-4">
          <div className="grid grid-cols-[1fr_auto_1fr] items-center gap-4">
            <div className="flex min-w-0 items-center gap-2.5">
              <CoverThumb src={coverUrl(coverBaseUrl, book.novel.thumbnailUrl)} />
              <div className="min-w-0">
                <div className="truncate text-body font-semibold text-foreground">
                  {book.novel.title}
                </div>
                <div className="text-meta text-muted-foreground">
                  {t("detail.readOf", { read: preview.sourceReadCount, total: book.totalChapters })}
                </div>
              </div>
            </div>

            <ArrowRight className="h-4 w-4 shrink-0 text-faint rtl:-scale-x-100" />

            <div className="flex min-w-0 items-center gap-2.5">
              <CoverThumb src={coverUrl(coverBaseUrl, preview.targetNovel.thumbnailUrl)} />
              <div className="min-w-0">
                <div className="truncate text-body font-semibold text-foreground">
                  {preview.targetNovel.title}
                </div>
                <div className="flex flex-wrap gap-x-4 text-meta text-muted-foreground">
                  <span>{preview.targetSourceName}</span>
                  <span>{t("common.chapterCount", { count: preview.targetChapterCount })}</span>
                </div>
              </div>
            </div>
          </div>

          <div className="flex flex-col gap-2.5 text-body">
            <label className="flex cursor-default items-center gap-2.5">
              <Checkbox checked={migrateChapters} onCheckedChange={(v) => setMigrateChapters(v === true)} />
              <span>{t("migrate.transferProgress", { count: preview.matchedReadCount })}</span>
            </label>
            <label className="flex cursor-default items-center gap-2.5">
              <Checkbox checked={migrateCategory} onCheckedChange={(v) => setMigrateCategory(v === true)} />
              <span>{t("migrate.keepCategory")}</span>
            </label>
            <label className="flex cursor-default items-center gap-2.5">
              <Checkbox checked={migrateRating} onCheckedChange={(v) => setMigrateRating(v === true)} />
              <span>{t("migrate.keepRating")}</span>
            </label>
            <label className="flex cursor-default items-center gap-2.5">
              <Checkbox checked={deleteOld} onCheckedChange={(v) => setDeleteOld(v === true)} />
              <span>{t("migrate.deleteOld")}</span>
            </label>
          </div>
        </div>
      ) : (
        <div className="flex flex-col gap-4">
          <form
            onSubmit={(e) => {
              e.preventDefault();
              runSearch();
            }}
            className="flex items-center gap-2"
          >
            <SearchPill
              value={query}
              onChange={setQuery}
              placeholder={t("migrate.searchPlaceholder")}
              ariaLabel={t("migrate.searchAria")}
              className="flex-1"
            />
            <Button type="submit" variant="primary" disabled={!query.trim() || offline || migration?.previewLoading}>
              {t("common.search")}
            </Button>
          </form>

          {migration?.error && (
            <div role="alert" className="rounded-control bg-destructive-soft px-3 py-2 text-meta text-destructive">
              {migration.error}
            </div>
          )}

          {migration?.previewLoading ? (
            <div className="flex flex-col items-center justify-center gap-2.5 py-10 text-body text-muted-foreground">
              <Loader2 className="size-5 animate-spin" />
              <span>{t("migrate.loadingPreview")}</span>
            </div>
          ) : migration && migration.results.length === 0 && migration.pending === 0 ? (
            <p className="py-8 text-center text-body text-muted-foreground">
              {t("migrate.noSources")}
            </p>
          ) : (
            <div className="flex flex-col gap-4">
              {(migration?.results ?? []).map((group) => (
                <section key={group.sourceId}>
                  <h3 className="mb-1 text-body font-semibold text-foreground">{group.name}</h3>
                  {group.error && <p className="text-meta text-destructive">{group.error}</p>}
                  {group.novels.length > 0 && (
                    <div className="-mx-3">
                      {group.novels.slice(0, 6).map((novel) => (
                        <button
                          key={novel.url}
                          type="button"
                          disabled={busy || offline}
                          onClick={() =>
                            void rpc("previewMigration", {
                              sourceId: group.sourceId,
                              novelUrl: novel.url,
                            }).catch(() => {})
                          }
                          className="flex w-full cursor-default items-center gap-3 rounded-control px-3 py-1.5 text-start transition-colors hover:bg-highlight disabled:opacity-50"
                        >
                          <CoverThumb src={coverUrl(coverBaseUrl, novel.thumbnailUrl)} />
                          <div className="min-w-0 flex-1">
                            <div className="truncate text-body font-medium text-foreground">
                              {novel.title}
                            </div>
                            {novel.author && (
                              <div className="truncate text-meta text-muted-foreground">
                                {novel.author}
                              </div>
                            )}
                          </div>
                          <ChevronRight className="size-4 shrink-0 text-faint rtl:-scale-x-100" />
                        </button>
                      ))}
                    </div>
                  )}
                </section>
              ))}
            </div>
          )}
        </div>
      )}
    </ModalDialog>
  );
}
