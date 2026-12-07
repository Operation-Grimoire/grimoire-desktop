import { useEffect, useRef, useState } from "react";
import { ArrowRight, Check, Loader2, RefreshCw, Search } from "lucide-react";
import type { MigrationState, SavedBook } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { ModalDialog } from "./ModalDialog";
import { CoverImage } from "./CoverImage";
import { useToast } from "./Toast";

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
      showToast(`Migrated to ${pendingConfirm.targetSourceName}`, "success");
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
      title={preview ? "Confirm source migration" : `Migrate "${book.novel.title}"`}
      onClose={handleClose}
      widthClass="w-[620px] max-w-[calc(100vw-32px)]"
      footer={
        preview ? (
          <>
            <button
              type="button"
              disabled={confirming}
              onClick={() => void rpc("clearMigrationPreview").catch(() => {})}
              className="h-8 rounded-full border border-[var(--border-strong)] px-3.5 text-[12px] text-[var(--text-secondary)] hover:text-[var(--text-primary)] disabled:opacity-40"
            >
              Back to results
            </button>
            <button
              type="button"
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
              className="inline-flex h-8 items-center gap-1.5 rounded-full bg-[var(--accent)] px-4 text-[12px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-40"
            >
              {confirming ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <Check className="h-3.5 w-3.5" />}
              Migrate novel
            </button>
          </>
        ) : (
          <div className="flex w-full items-center justify-between text-[12px] text-[var(--text-muted)]">
            <span>
              {migration
                ? migration.pending > 0
                  ? `Searching ${migration.pending} remaining ${migration.pending === 1 ? "source" : "sources"}…`
                  : `Searched ${migration.results.length} ${migration.results.length === 1 ? "source" : "sources"}`
                : "Searching other installed sources…"}
            </span>
            <button
              type="button"
              onClick={handleClose}
              className="h-8 rounded-full border border-[var(--border-strong)] px-3.5 text-[12px] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
            >
              Cancel
            </button>
          </div>
        )
      }
    >
      {preview ? (
        <div className="flex flex-col gap-4">
          {/* Side-by-side comparison card */}
          <div className="grid grid-cols-[1fr_auto_1fr] items-center gap-3 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/55 p-3.5">
            <div className="flex min-w-0 items-center gap-2.5">
              <div className="h-14 w-10 shrink-0 overflow-hidden rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
                <CoverImage src={coverUrl(coverBaseUrl, book.novel.thumbnailUrl)} alt="" iconClassName="h-4 w-4 opacity-40" />
              </div>
              <div className="min-w-0">
                <div className="truncate text-[13px] font-semibold text-[var(--text-primary)]">
                  {book.novel.title}
                </div>
                <div className="text-[11.5px] text-[var(--text-secondary)]">
                  Current · {book.totalChapters} ch ({preview.sourceReadCount} read)
                </div>
              </div>
            </div>

            <ArrowRight className="h-4 w-4 shrink-0 text-[var(--accent)]" />

            <div className="flex min-w-0 items-center gap-2.5">
              <div className="h-14 w-10 shrink-0 overflow-hidden rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
                <CoverImage
                  src={coverUrl(coverBaseUrl, preview.targetNovel.thumbnailUrl)}
                  alt=""
                  iconClassName="h-4 w-4 opacity-40"
                />
              </div>
              <div className="min-w-0">
                <div className="truncate text-[13px] font-semibold text-[var(--text-primary)]">
                  {preview.targetNovel.title}
                </div>
                <div className="text-[11.5px] text-[var(--accent)]">
                  {preview.targetSourceName} · {preview.targetChapterCount} ch
                </div>
              </div>
            </div>
          </div>

          <div className="rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/45 px-3.5 py-2.5 text-[12.5px] text-[var(--text-secondary)]">
            Matched <strong className="font-semibold tabular-nums text-[var(--text-primary)]">{preview.matchedReadCount}</strong>{" "}
            of <strong className="font-semibold tabular-nums text-[var(--text-primary)]">{preview.sourceReadCount}</strong>{" "}
            read chapters on the destination source.
          </div>

          {/* Transfer options */}
          <div className="flex flex-col gap-2.5 text-[13px]">
            <label className="flex cursor-pointer items-center gap-2.5">
              <input
                type="checkbox"
                checked={migrateChapters}
                onChange={(e) => setMigrateChapters(e.target.checked)}
                className="accent-[var(--accent)]"
              />
              <span>Transfer read chapter progress ({preview.matchedReadCount} matched)</span>
            </label>
            <label className="flex cursor-pointer items-center gap-2.5">
              <input
                type="checkbox"
                checked={migrateCategory}
                onChange={(e) => setMigrateCategory(e.target.checked)}
                className="accent-[var(--accent)]"
              />
              <span>Keep shelf / category assignment</span>
            </label>
            <label className="flex cursor-pointer items-center gap-2.5">
              <input
                type="checkbox"
                checked={migrateRating}
                onChange={(e) => setMigrateRating(e.target.checked)}
                className="accent-[var(--accent)]"
              />
              <span>Keep personal rating & reading preferences</span>
            </label>
            <label className="flex cursor-pointer items-center gap-2.5">
              <input
                type="checkbox"
                checked={deleteOld}
                onChange={(e) => setDeleteOld(e.target.checked)}
                className="accent-[var(--accent)]"
              />
              <span>Remove original entry from library after migrating</span>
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
            <div className="flex h-9 flex-1 items-center gap-2 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-canvas)] px-3 focus-within:border-[var(--accent)]">
              <Search className="h-3.5 w-3.5 text-[var(--text-muted)]" />
              <input
                type="text"
                aria-label="Search target title"
                value={query}
                onChange={(e) => setQuery(e.target.value)}
                placeholder="Search title across other sources…"
                className="w-full bg-transparent text-[13px] text-[var(--text-primary)] focus:outline-none"
              />
            </div>
            <button
              type="submit"
              disabled={!query.trim() || offline || migration?.previewLoading}
              className="inline-flex h-9 items-center gap-1.5 rounded-full bg-[var(--accent)] px-4 text-[12.5px] font-medium text-[var(--accent-fg)] disabled:opacity-40"
            >
              <RefreshCw className={`h-3.5 w-3.5 ${migration && migration.pending > 0 ? "animate-spin" : ""}`} />
              Search
            </button>
          </form>

          {migration?.error && (
            <div role="alert" className="rounded-xl border border-[var(--danger)]/35 bg-[var(--danger-soft)] px-3.5 py-2.5 text-[12.5px] text-[var(--danger)]">
              {migration.error}
            </div>
          )}

          {migration?.previewLoading ? (
            <div className="flex flex-col items-center justify-center gap-2.5 py-10 text-[13px] text-[var(--text-secondary)]">
              <Loader2 className="h-5 w-5 animate-spin text-[var(--accent)]" />
              <span>Loading destination novel & matching chapters…</span>
            </div>
          ) : migration && migration.results.length === 0 && migration.pending === 0 ? (
            <p className="py-8 text-center text-[13px] text-[var(--text-secondary)]">
              No other searchable sources are installed. Install another extension to migrate this novel.
            </p>
          ) : (
            <div className="flex flex-col gap-4">
              {(migration?.results ?? []).map((group) => (
                <section key={group.sourceId}>
                  <div className="mb-1.5 flex items-center justify-between text-[11.5px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">
                    <span>{group.name}</span>
                    {group.error ? (
                      <span className="font-normal normal-case text-[var(--danger)]">{group.error}</span>
                    ) : (
                      <span className="tabular-nums">
                        {group.novels.length > 6 ? `6 of ${group.novels.length}` : group.novels.length}
                      </span>
                    )}
                  </div>
                  {group.novels.length > 0 && (
                    <div className="divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/45">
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
                          className="flex w-full items-center gap-3 px-3 py-2 text-left transition-colors hover:bg-[var(--row-hover)] disabled:opacity-45"
                        >
                          <div className="h-11 w-8 shrink-0 overflow-hidden rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
                            <CoverImage
                              src={coverUrl(coverBaseUrl, novel.thumbnailUrl)}
                              alt=""
                              iconClassName="h-3.5 w-3.5 opacity-40"
                            />
                          </div>
                          <div className="min-w-0 flex-1">
                            <div className="truncate text-[13px] font-medium text-[var(--text-primary)]">
                              {novel.title}
                            </div>
                            {novel.author && (
                              <div className="truncate text-[11.5px] text-[var(--text-secondary)]">
                                {novel.author}
                              </div>
                            )}
                          </div>
                          <span className="shrink-0 text-[11.5px] font-medium text-[var(--accent)]">
                            Preview →
                          </span>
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
