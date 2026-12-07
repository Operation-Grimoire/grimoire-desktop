import { useState } from "react";
import { ChevronLeft, ChevronRight, Download, Pause, Play, RotateCcw, X } from "lucide-react";
import { rpc } from "../api/client";
import type { ReaderState } from "../api/types";
import { EmptyState } from "./EmptyState";

const control = "inline-flex h-8 shrink-0 items-center gap-1.5 rounded-lg border border-[var(--border-hairline)] px-2.5 text-[12px] text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-40";
const iconControl = "flex h-8 w-8 shrink-0 items-center justify-center rounded-lg text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] disabled:opacity-40";

export function DownloadQueuePanel({ state, compact = false }: { state: ReaderState; compact?: boolean }) {
  const [error, setError] = useState(false);
  const queue = state.downloadQueue;
  if (!queue) return null;

  const send = (method: string, params: Record<string, unknown>) => {
    setError(false);
    void rpc(method, params).catch(() => setError(true));
  };
  const items = compact ? queue.items.slice(0, 3) : queue.items;
  const loadedSources = new Set(state.sources.map(source => source.sourceId));
  const counts = [
    queue.queued ? `${queue.queued} queued` : "",
    queue.failed ? `${queue.failed} failed` : "",
    queue.saved ? `${queue.saved} saved` : "",
  ].filter(Boolean);

  return (
    <div className="space-y-2.5">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-[12px] text-[var(--text-secondary)]" aria-live="polite">
          {[queue.paused ? "Paused" : state.offline ? "Offline" : "", ...counts].filter(Boolean).join(" · ") || "No chapters queued"}
        </p>
        {(queue.queued > 0 || queue.paused) && (
          <button type="button" className={control} onClick={() => send("pauseDownloads", { paused: !queue.paused })}>
            {queue.paused ? <Play className="h-3.5 w-3.5" aria-hidden="true" /> : <Pause className="h-3.5 w-3.5" aria-hidden="true" />}
            {queue.paused ? "Resume downloads" : "Pause downloads"}
          </button>
        )}
      </div>
      {error && <p role="alert" className="text-[12px] text-[var(--danger)]">Could not update the download queue.</p>}
      {items.length === 0 && !compact ? (
        <EmptyState
          icon={Download}
          title="No chapters queued"
          subtitle="Chapters you download for offline reading will appear here."
        />
      ) : items.length > 0 && (
        <ul aria-label="Download queue" className="divide-y divide-[var(--border-hairline)] rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
          {items.map(item => {
            const failed = item.status === "FAILED";
            const active = !queue.paused && !state.offline && queue.activeId === item.id;
            return (
              <li key={item.id} className="flex items-center gap-1.5 px-2.5 py-2">
                <div className="min-w-0 flex-1">
                  <div className="truncate text-[12px] font-medium">{item.chapterTitle}</div>
                  <div className="truncate text-[11px] text-[var(--text-secondary)]">{item.bookTitle}</div>
                  <div className={`text-[11px] ${failed ? "text-[var(--danger)]" : "text-[var(--text-muted)]"}`}>
                    {failed ? item.error ?? "Download failed" : active ? "Downloading" : loadedSources.has(item.sourceId) ? "Queued" : "Waiting for source"}
                  </div>
                </div>
                {failed && (
                  <button type="button" className={iconControl} title="Retry download" aria-label={`Retry ${item.chapterTitle}`}
                    onClick={() => send("retryQueuedDownload", { id: item.id })}>
                    <RotateCcw className="h-4 w-4" aria-hidden="true" />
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
    </div>
  );
}
