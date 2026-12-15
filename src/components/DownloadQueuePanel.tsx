import { useEffect, useMemo, useState } from "react";
import { ChevronLeft, ChevronRight, ChevronsUp, Download, Minus, Pause, Play, Plus, RotateCcw, Trash2, X } from "lucide-react";
import { coverUrl, rpc } from "../api/client";
import type { ReaderState } from "../api/types";
import { EmptyState } from "./EmptyState";
import { CoverImage } from "./CoverImage";
import { useI18n } from "../i18n";
import { ConfirmDialog } from "./ConfirmDialog";

const control = "inline-flex h-8 shrink-0 items-center gap-1.5 rounded-lg border border-[var(--border-hairline)] px-2.5 text-[12px] text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-40";
const iconControl = "flex h-8 w-8 shrink-0 items-center justify-center rounded-lg text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-40";

type QueueFilter = "ALL" | "QUEUED" | "FAILED";

/** Android's "Parallel downloads" range. */
const MIN_CONCURRENCY = 1;
const MAX_CONCURRENCY = 5;

export function DownloadQueuePanel({
  state,
  compact = false,
  coverBaseUrl = null,
}: {
  state: ReaderState;
  compact?: boolean;
  coverBaseUrl?: string | null;
}) {
  const { t } = useI18n();
  const [error, setError] = useState(false);
  const [filter, setFilter] = useState<QueueFilter>("ALL");
  const [confirmCancelAll, setConfirmCancelAll] = useState(false);
  const queue = state.downloadQueue;

  const coverByNovel = useMemo(() => {
    const map = new Map<string, string | null>();
    for (const b of state.library) {
      map.set(`${b.sourceId}:${b.novelUrl}`, b.novel.thumbnailUrl);
    }
    return map;
  }, [state.library]);

  const queueItems = queue?.items ?? [];
  const filteredItems = useMemo(() => {
    if (compact) return queueItems.slice(0, 3);
    if (filter === "QUEUED") return queueItems.filter((i) => i.status === "QUEUED");
    if (filter === "FAILED") return queueItems.filter((i) => i.status === "FAILED");
    return queueItems;
  }, [compact, filter, queueItems]);

  useEffect(() => {
    if (!queue) return;
    if (filter === "FAILED" && queue.failed === 0) setFilter("ALL");
    else if (filter === "QUEUED" && queue.queued === 0) setFilter("ALL");
  }, [filter, queue?.failed, queue?.queued]);

  if (!queue) return null;

  const send = (method: string, params: Record<string, unknown> = {}) => {
    setError(false);
    void rpc(method, params).catch(() => setError(true));
  };

  const loadedSources = new Set(state.sources.map(source => source.sourceId));
  const counts = [
    queue.queued ? t("queue.queuedCount", { count: queue.queued }) : "",
    queue.failed ? t("queue.failedCount", { count: queue.failed }) : "",
    queue.saved ? t("queue.savedCount", { count: queue.saved }) : "",
  ].filter(Boolean);
  const totalPending = queue.queued + queue.failed;
  const activeIds = queue.paused || state.offline ? [] : queue.activeIds ?? [queue.activeId];
  // The entry that already starts next has nowhere to move.
  const nextId = queue.page === 0
    ? queueItems.find((i) => i.status === "QUEUED" && !activeIds.includes(i.id))?.id
    : undefined;

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-[12px] text-[var(--text-secondary)]" aria-live="polite">
          {[queue.paused ? t("queue.paused") : state.offline ? t("queue.offline") : "", ...counts].filter(Boolean).join(" · ") || t("queue.noneQueued")}
        </p>
        <div className="flex flex-wrap items-center gap-1.5">
          {!compact && (
            <ConcurrencyStepper
              value={queue.concurrency ?? MIN_CONCURRENCY}
              onChange={(count) => send("setDownloadConcurrency", { count })}
            />
          )}
          {!compact && queue.failed > 0 && (
            <>
              <button
                type="button"
                className={control}
                disabled={state.offline}
                onClick={() => send("retryAllFailedDownloads")}
              >
                <RotateCcw className="h-3.5 w-3.5 text-[var(--accent)]" aria-hidden="true" />
                {t("queue.retryAllFailed")}
              </button>
              <button
                type="button"
                className={control}
                onClick={() => send("clearFailedDownloads")}
              >
                <Trash2 className="h-3.5 w-3.5" aria-hidden="true" />
                {t("queue.clearFailed")}
              </button>
            </>
          )}
          {(queue.queued > 0 || queue.paused) && (
            <button type="button" className={control} onClick={() => send("pauseDownloads", { paused: !queue.paused })}>
              {queue.paused ? <Play className="h-3.5 w-3.5" aria-hidden="true" /> : <Pause className="h-3.5 w-3.5" aria-hidden="true" />}
              {queue.paused ? t("queue.resumeDownloads") : t("queue.pauseDownloads")}
            </button>
          )}
          {!compact && totalPending > 0 && (
            <button
              type="button"
              className="inline-flex h-8 shrink-0 items-center gap-1.5 rounded-lg border border-[var(--border-hairline)] px-2.5 text-[12px] text-[var(--danger)] hover:bg-[var(--danger-soft)]"
              onClick={() => setConfirmCancelAll(true)}
            >
              <X className="h-3.5 w-3.5" aria-hidden="true" />
              {t("queue.cancelAll")}
            </button>
          )}
        </div>
      </div>

      {/* Status filter pills in full Downloads view */}
      {!compact && totalPending > 0 && (
        <div className="flex items-center gap-1.5">
          {(
            [
              ["ALL", t("queue.filterAll"), totalPending],
              ["QUEUED", t("queue.filterQueued"), queue.queued],
              ["FAILED", t("queue.filterFailed"), queue.failed],
            ] as const
          ).map(([id, label, count]) => (
            <button
              key={id}
              type="button"
              aria-pressed={filter === id}
              onClick={() => setFilter(id)}
              className={`inline-flex h-7 items-center gap-1.5 rounded-full border px-2.5 text-[11.5px] font-medium transition-colors ${
                filter === id
                  ? "border-[var(--accent)]/60 bg-[var(--accent-soft)] text-[var(--accent)]"
                  : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
              }`}
            >
              <span>{label}</span>
              <span className="tabular-nums text-[10.5px] opacity-75">{count}</span>
            </button>
          ))}
        </div>
      )}

      {error && <p role="alert" className="text-[12px] text-[var(--danger)]">{t("queue.updateError")}</p>}
      {filteredItems.length === 0 && !compact ? (
        <EmptyState
          icon={Download}
          title={
            totalPending === 0
              ? t("queue.noneQueued")
              : (filter === "FAILED" && queue.failed === 0) || (filter === "QUEUED" && queue.queued === 0)
                ? t("queue.emptyFilter")
                : filter === "QUEUED"
                  ? t("queue.emptyQueuedPage")
                  : filter === "FAILED"
                    ? t("queue.emptyFailedPage")
                    : t("queue.emptyAllPage")
          }
          subtitle={
            totalPending === 0
              ? t("queue.emptySubtitle")
              : t("queue.emptyFilterSubtitle")
          }
        />
      ) : filteredItems.length > 0 && (
        <ul aria-label={t("queue.listAria")} className="divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/55">
          {filteredItems.map(item => {
            const failed = item.status === "FAILED";
            const active = activeIds.includes(item.id);
            const rawThumb = item.novelUrl ? coverByNovel.get(`${item.sourceId}:${item.novelUrl}`) ?? null : null;
            const thumb = coverUrl(coverBaseUrl, rawThumb);
            return (
              <li key={item.id} className="flex items-center gap-2.5 px-3 py-2.5">
                {!compact && (
                  <div className="h-10 w-7 shrink-0 overflow-hidden rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
                    <CoverImage src={thumb} alt="" iconClassName="h-3.5 w-3.5 opacity-40" />
                  </div>
                )}
                <div className="min-w-0 flex-1">
                  <div className="truncate text-[12.5px] font-medium">{item.chapterTitle}</div>
                  <div className="truncate text-[11.5px] text-[var(--text-secondary)]">{item.bookTitle}</div>
                  <div className={`text-[11px] ${failed ? "text-[var(--danger)]" : active ? "text-[var(--accent)]" : "text-[var(--text-muted)]"}`}>
                    {failed ? item.error ?? t("queue.downloadFailed") : active ? t("queue.downloading") : loadedSources.has(item.sourceId) ? t("queue.queued") : t("queue.waitingForSource")}
                  </div>
                </div>
                {failed && (
                  <button type="button" className={iconControl} title={t("queue.retryDownload")} aria-label={t("queue.retryNamed", { title: item.chapterTitle })}
                    disabled={state.offline}
                    onClick={() => send("retryQueuedDownload", { id: item.id })}>
                    <RotateCcw className="h-4 w-4" aria-hidden="true" />
                  </button>
                )}
                {!compact && !failed && !active && item.id !== nextId && (
                  <button type="button" className={iconControl} title={t("queue.moveToTop")} aria-label={t("queue.moveNamedToTop", { title: item.chapterTitle })}
                    onClick={() => send("moveQueuedDownloadToTop", { id: item.id })}>
                    <ChevronsUp className="h-4 w-4" aria-hidden="true" />
                  </button>
                )}
                <button type="button" className={iconControl} title={failed ? t("queue.removeFromQueue") : t("queue.cancelDownload")}
                  aria-label={failed ? t("queue.removeNamed", { title: item.chapterTitle }) : t("queue.cancelNamed", { title: item.chapterTitle })}
                  onClick={() => send("cancelQueuedDownload", { id: item.id })}>
                  <X className="h-4 w-4" aria-hidden="true" />
                </button>
              </li>
            );
          })}
        </ul>
      )}
      {!compact && queue.pageCount > 1 && (
        <nav aria-label={t("queue.pagesAria")} className="flex items-center justify-end gap-2">
          <button type="button" className={iconControl} disabled={queue.page === 0} aria-label={t("queue.previousPage")}
            onClick={() => send("showDownloadPage", { page: queue.page - 1 })}>
            <ChevronLeft className="h-4 w-4" aria-hidden="true" />
          </button>
          <span className="text-[12px] tabular-nums text-[var(--text-secondary)]">{queue.page + 1} / {queue.pageCount}</span>
          <button type="button" className={iconControl} disabled={queue.page + 1 >= queue.pageCount} aria-label={t("queue.nextPage")}
            onClick={() => send("showDownloadPage", { page: queue.page + 1 })}>
            <ChevronRight className="h-4 w-4" aria-hidden="true" />
          </button>
        </nav>
      )}

      {confirmCancelAll && (
        <ConfirmDialog
          title={t("queue.cancelAllTitle")}
          message={t("queue.cancelAllMessage", { count: totalPending })}
          confirmLabel={t("queue.cancelAll")}
          onCancel={() => setConfirmCancelAll(false)}
          onConfirm={() => {
            setConfirmCancelAll(false);
            send("cancelAllDownloads");
          }}
        />
      )}
    </div>
  );
}

function ConcurrencyStepper({ value, onChange }: { value: number; onChange: (count: number) => void }) {
  const { t } = useI18n();
  const step = "flex h-6 w-6 items-center justify-center rounded-md text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-30 disabled:hover:bg-transparent";
  return (
    <div
      role="group"
      aria-label={t("queue.parallel")}
      title={t("queue.parallelHint")}
      className="inline-flex h-8 shrink-0 items-center gap-1 rounded-lg border border-[var(--border-hairline)] pl-2.5 pr-1 text-[12px] text-[var(--text-secondary)]"
    >
      <span>{t("queue.parallel")}</span>
      <button
        type="button"
        className={step}
        aria-label={t("queue.fewerParallel")}
        disabled={value <= MIN_CONCURRENCY}
        onClick={() => onChange(value - 1)}
      >
        <Minus className="h-3 w-3" aria-hidden="true" />
      </button>
      <span className="w-3 text-center font-medium tabular-nums text-[var(--text-primary)]" aria-live="polite">{value}</span>
      <button
        type="button"
        className={step}
        aria-label={t("queue.moreParallel")}

        disabled={value >= MAX_CONCURRENCY}
        onClick={() => onChange(value + 1)}
      >
        <Plus className="h-3 w-3" aria-hidden="true" />
      </button>
    </div>
  );
}
