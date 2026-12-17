import { useState } from "react";
import { Pause, Play, RotateCcw, X } from "lucide-react";
import { rpc } from "../api/client";
import type { ReaderState } from "../api/types";
import { useI18n } from "../i18n";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import { cn } from "@/lib/utils";

/** The next few queue entries, for the task menu. The Downloads screen lists everything. */
export function DownloadQueuePanel({ state }: { state: ReaderState }) {
  const { t } = useI18n();
  const [error, setError] = useState(false);
  const queue = state.downloadQueue;
  if (!queue) return null;

  const send = (method: string, params: Record<string, unknown> = {}) => {
    setError(false);
    void rpc(method, params).catch(() => setError(true));
  };

  const loadedSources = new Set(state.sources.map((source) => source.sourceId));
  const counts = [
    queue.queued ? t("queue.queuedCount", { count: queue.queued }) : "",
    queue.failed ? t("queue.failedCount", { count: queue.failed }) : "",
    queue.saved ? t("queue.savedCount", { count: queue.saved }) : "",
  ].filter(Boolean);
  const activeIds = queue.paused || state.offline ? [] : queue.activeIds ?? [queue.activeId];
  const items = queue.items.slice(0, 3);

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="text-meta text-muted-foreground" aria-live="polite">
          {[queue.paused ? t("queue.paused") : state.offline ? t("queue.offline") : "", ...counts].filter(Boolean).join(" · ") || t("queue.noneQueued")}
        </p>
        {(queue.queued > 0 || queue.paused) && (
          <Button size="sm" onClick={() => send("pauseDownloads", { paused: !queue.paused })}>
            {queue.paused ? <Play /> : <Pause />}
            {queue.paused ? t("downloads.resume") : t("downloads.pause")}
          </Button>
        )}
      </div>

      {error && <p role="alert" className="text-meta text-destructive">{t("queue.updateError")}</p>}
      {items.length > 0 && (
        <ul aria-label={t("queue.listAria")} className="divide-y divide-border rounded-surface border border-border bg-surface/55">
          {items.map((item) => {
            const failed = item.status === "FAILED";
            const active = activeIds.includes(item.id);
            return (
              <li key={item.id} className="flex items-center gap-2 px-3 py-2">
                <div className="min-w-0 flex-1">
                  <div className="truncate text-meta font-medium">{item.chapterTitle}</div>
                  <div className="truncate text-caption text-muted-foreground">{item.bookTitle}</div>
                  <div className={cn("truncate text-caption", failed ? "text-destructive" : active ? "text-accent" : "text-faint")}>
                    {failed ? item.error ?? t("queue.downloadFailed") : active ? t("queue.downloading") : loadedSources.has(item.sourceId) ? t("queue.queued") : t("queue.waitingForSource")}
                  </div>
                </div>
                {failed && (
                  <IconButton size="sm" label={t("queue.retryNamed", { title: item.chapterTitle })} tooltip={t("common.retry")}
                    disabled={state.offline} onClick={() => send("retryQueuedDownload", { id: item.id })}>
                    <RotateCcw />
                  </IconButton>
                )}
                <IconButton size="sm"
                  label={t(failed ? "queue.removeNamed" : "queue.cancelNamed", { title: item.chapterTitle })}
                  tooltip={t(failed ? "common.remove" : "queue.cancelDownload")}
                  onClick={() => send("cancelQueuedDownload", { id: item.id })}>
                  <X />
                </IconButton>
              </li>
            );
          })}
        </ul>
      )}
    </div>
  );
}
