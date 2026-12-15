import { useEffect, useMemo, useState } from "react";
import { ChevronLeft, ChevronRight, ChevronsUp, Download, Minus, Pause, Play, Plus, RotateCcw, Trash2, X } from "lucide-react";
import { coverUrl, rpc } from "../api/client";
import type { ReaderState } from "../api/types";
import { EmptyState } from "./EmptyState";
import { CoverImage } from "./CoverImage";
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
    queue.queued ? `${queue.queued} queued` : "",
    queue.failed ? `${queue.failed} failed` : "",
    queue.saved ? `${queue.saved} saved` : "",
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
          {[queue.paused ? "Paused" : state.offline ? "Offline" : "", ...counts].filter(Boolean).join(" · ") || "No chapters queued"}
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
                Retry all failed
              </button>
              <button
                type="button"
                className={control}
                onClick={() => send("clearFailedDownloads")}
              >
                <Trash2 className="h-3.5 w-3.5" aria-hidden="true" />
                Clear failed
              </button>
            </>
          )}
          {(queue.queued > 0 || queue.paused) && (
            <button type="button" className={control} onClick={() => send("pauseDownloads", { paused: !queue.paused })}>
              {queue.paused ? <Play className="h-3.5 w-3.5" aria-hidden="true" /> : <Pause className="h-3.5 w-3.5" aria-hidden="true" />}
              {queue.paused ? "Resume downloads" : "Pause downloads"}
            </button>
          )}
          {!compact && totalPending > 0 && (
            <button
              type="button"
              className="inline-flex h-8 shrink-0 items-center gap-1.5 rounded-lg border border-[var(--border-hairline)] px-2.5 text-[12px] text-[var(--danger)] hover:bg-[var(--danger-soft)]"
              onClick={() => setConfirmCancelAll(true)}
            >
              <X className="h-3.5 w-3.5" aria-hidden="true" />
              Cancel all
            </button>
          )}
        </div>
      </div>

      {/* Status filter pills in full Downloads view */}
      {!compact && totalPending > 0 && (
        <div className="flex items-center gap-1.5">
          {(
            [
              ["ALL", "All", totalPending],
              ["QUEUED", "Queued", queue.queued],
              ["FAILED", "Failed", queue.failed],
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

      {error && <p role="alert" className="text-[12px] text-[var(--danger)]">Could not update the download queue.</p>}
      {filteredItems.length === 0 && !compact ? (
        <EmptyState
          icon={Download}
          title={
            totalPending === 0
              ? "No chapters queued"
              : (filter === "FAILED" && queue.failed === 0) || (filter === "QUEUED" && queue.queued === 0)
                ? "No chapters in this filter"
                : `No ${filter.toLowerCase()} downloads on this page`
          }
          subtitle={
            totalPending === 0
              ? "Chapters you download for offline reading will appear here."
              : "Switch tabs or check another page of the queue."
          }
        />
      ) : filteredItems.length > 0 && (
        <ul aria-label="Download queue" className="divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/55">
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
                    {failed ? item.error ?? "Download failed" : active ? "Downloading…" : loadedSources.has(item.sourceId) ? "Queued" : "Waiting for source"}
                  </div>
                </div>
                {failed && (
                  <button type="button" className={iconControl} title="Retry download" aria-label={`Retry ${item.chapterTitle}`}
                    disabled={state.offline}
                    onClick={() => send("retryQueuedDownload", { id: item.id })}>
                    <RotateCcw className="h-4 w-4" aria-hidden="true" />
                  </button>
                )}
                {!compact && !failed && !active && item.id !== nextId && (
                  <button type="button" className={iconControl} title="Move to top" aria-label={`Move ${item.chapterTitle} to top`}
                    onClick={() => send("moveQueuedDownloadToTop", { id: item.id })}>
                    <ChevronsUp className="h-4 w-4" aria-hidden="true" />
                  </button>
                )}
                <button type="button" className={iconControl} title={failed ? "Remove from queue" : "Cancel download"}
                  aria-label={`${failed ? "Remove" : "Cancel"} ${item.chapterTitle}`}
                  onClick={() => send("cancelQueuedDownload", { id: item.id })}>
                  <X className="h-4 w-4" aria-hidden="true" />
                </button>
              </li>
            );
          })}
        </ul>
      )}
      {!compact && queue.pageCount > 1 && (
        <nav aria-label="Download queue pages" className="flex items-center justify-end gap-2">
          <button type="button" className={iconControl} disabled={queue.page === 0} aria-label="Previous page"
            onClick={() => send("showDownloadPage", { page: queue.page - 1 })}>
            <ChevronLeft className="h-4 w-4" aria-hidden="true" />
          </button>
          <span className="text-[12px] tabular-nums text-[var(--text-secondary)]">{queue.page + 1} / {queue.pageCount}</span>
          <button type="button" className={iconControl} disabled={queue.page + 1 >= queue.pageCount} aria-label="Next page"
            onClick={() => send("showDownloadPage", { page: queue.page + 1 })}>
            <ChevronRight className="h-4 w-4" aria-hidden="true" />
          </button>
        </nav>
      )}

      {confirmCancelAll && (
        <ConfirmDialog
          title="Cancel all pending downloads?"
          message={`Remove all ${totalPending} queued and failed chapters from the download queue? Already-downloaded chapters will not be affected.`}
          confirmLabel="Cancel all"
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
  const step = "flex h-6 w-6 items-center justify-center rounded-md text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-30 disabled:hover:bg-transparent";
  return (
    <div
      role="group"
      aria-label="Parallel downloads"
      title="How many chapters download at the same time"
      className="inline-flex h-8 shrink-0 items-center gap-1 rounded-lg border border-[var(--border-hairline)] pl-2.5 pr-1 text-[12px] text-[var(--text-secondary)]"
    >
      <span>Parallel downloads</span>
      <button
        type="button"
        className={step}
        aria-label="Fewer parallel downloads"
        disabled={value <= MIN_CONCURRENCY}
        onClick={() => onChange(value - 1)}
      >
        <Minus className="h-3 w-3" aria-hidden="true" />
      </button>
      <span className="w-3 text-center font-medium tabular-nums text-[var(--text-primary)]" aria-live="polite">{value}</span>
      <button
        type="button"
        className={step}
        aria-label="More parallel downloads"
        disabled={value >= MAX_CONCURRENCY}
        onClick={() => onChange(value + 1)}
      >
        <Plus className="h-3 w-3" aria-hidden="true" />
      </button>
    </div>
  );
}
