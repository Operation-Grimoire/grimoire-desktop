import { useState } from "react";
import { RotateCcw, X } from "lucide-react";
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
  const activeIds = queue.paused || state.offline ? [] : queue.activeIds ?? [queue.activeId];
  const items = queue.items.slice(0, 3);

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <p className="flex flex-wrap gap-x-3 text-meta text-muted-foreground" aria-live="polite">
          {queue.paused ? <span>{t("queue.paused")}</span> : state.offline && <span>{t("queue.offline")}</span>}
          {queue.queued > 0 && <span>{t("queue.queuedCount", { count: queue.queued })}</span>}
          {queue.failed > 0 && <span className="text-destructive">{t("queue.failedCount", { count: queue.failed })}</span>}
        </p>
        {(queue.queued > 0 || queue.paused) && (
          <Button size="sm" onClick={() => send("pauseDownloads", { paused: !queue.paused })}>
            {queue.paused ? t("downloads.resume") : t("downloads.pause")}
          </Button>
        )}
      </div>

      {error && <p role="alert" className="text-meta text-destructive">{t("queue.updateError")}</p>}
      {items.length > 0 && (
        <ul aria-label={t("queue.listAria")} className="flex flex-col gap-2">
          {items.map((item) => {
            const failed = item.status === "FAILED";
            const active = activeIds.includes(item.id);
            return (
              <li key={item.id} className="-me-2 flex items-center gap-1">
                <div className="min-w-0 flex-1">
                  <div dir="auto" title={item.chapterTitle} className="truncate text-meta font-medium">{item.chapterTitle}</div>
                  <div dir="auto" className="truncate text-caption text-muted-foreground">{item.bookTitle}</div>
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
