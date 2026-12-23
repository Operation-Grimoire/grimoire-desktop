import { useId, useLayoutEffect, useRef, useState, type RefObject } from "react";
import { Archive, Download, ListChecks, RefreshCw, Search, X, type LucideIcon } from "lucide-react";
import type { ReaderState } from "../api/types";
import { currentLang, useI18n, type Translate } from "../i18n";
import { clearTaskLog, useTaskLog, type TaskLogEntry } from "../utils/taskLog";
import { DownloadQueuePanel } from "./DownloadQueuePanel";
import { Button } from "@/components/ui/button";
import { Popover, PopoverClose, PopoverContent, PopoverTrigger } from "@/components/ui/popover";

function finishedAgo(at: number, now: number, t: Translate): string {
  const minutes = Math.round((now - at) / 60_000);
  if (minutes < 1) return t("common.justNow");
  if (minutes < 60) return t("common.minutesAgo", { count: minutes });
  const hours = Math.round(minutes / 60);
  if (hours < 24) return t("common.hoursAgo", { count: hours });
  return new Date(at).toLocaleDateString(currentLang(), { month: "short", day: "numeric" });
}

interface Progress {
  done: number;
  total: number;
}

interface RunningTask {
  id: string;
  label: string;
  icon: LucideIcon;
  /** What is being worked on now, one line each. */
  detail?: string[];
  progress?: Progress;
}

function runningTasks(state: ReaderState, t: Translate): RunningTask[] {
  const tasks: RunningTask[] = [];
  const download = state.chapterDownload;
  if (download) {
    tasks.push({
      id: "download",
      label: t("tasks.downloadingChapters"),
      icon: Download,
      detail: [download.bookTitle, download.chapterTitle],
      progress: download,
    });
  }
  const update = state.libraryUpdate;
  if (update) {
    tasks.push({
      id: "library-update",
      label: update.downloading ? t("tasks.downloadingNew") : t("tasks.updatingLibrary"),
      icon: update.downloading ? Download : RefreshCw,
      detail: update.current ? [update.current] : undefined,
      progress: update.total > 0 ? update : undefined,
    });
  }
  const search = state.globalSearch;
  if (search && search.pending > 0) {
    tasks.push({
      id: "search",
      label: t("tasks.searchingSources"),
      icon: Search,
      progress: { done: search.results.length, total: search.results.length + search.pending },
    });
  }
  if (state.autoBackupRunning) {
    tasks.push({ id: "backup", label: t("tasks.backingUp"), icon: Archive });
  }
  return tasks;
}

export function TaskMenu({ state, fallbackFocus, compact = false, onOpenDownloads }: {
  state: ReaderState;
  fallbackFocus: RefObject<HTMLButtonElement | null>;
  compact?: boolean;
  onOpenDownloads: () => void;
}) {
  const { t } = useI18n();
  const tasks = runningTasks(state, t);
  const log = useTaskLog();
  // Idle, the menu stays reachable for the log of finished runs, as Android's Tasks screen does.
  return tasks.length || log.length ? (
    <ActiveTaskMenu
      tasks={tasks}
      log={log}
      state={state}
      fallbackFocus={fallbackFocus}
      compact={compact}
      onOpenDownloads={onOpenDownloads}
    />
  ) : null;
}

function ActiveTaskMenu({ tasks, log, state, fallbackFocus, compact, onOpenDownloads }: {
  tasks: RunningTask[];
  log: TaskLogEntry[];
  state: ReaderState;
  fallbackFocus: RefObject<HTMLButtonElement | null>;
  compact: boolean;
  onOpenDownloads: () => void;
}) {
  const { t } = useI18n();
  const [open, setOpen] = useState(false);
  const root = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  // The panel lives in a portal; keep the last one so unmounting can tell whether it held focus.
  const panel = useRef<HTMLDivElement | null>(null);
  const openRef = useRef(open);
  openRef.current = open;
  const panelId = useId();
  const idle = tasks.length === 0;
  const { label, icon: Icon, progress } = tasks[0] ?? { label: t("tasks.recent"), icon: ListChecks };

  useLayoutEffect(() => {
    const menu = root.current;
    return () => {
      const active = document.activeElement;
      const hadFocus =
        menu?.contains(active) || panel.current?.contains(active) || (openRef.current && active === document.body);
      if (hadFocus && fallbackFocus.current?.isConnected) fallbackFocus.current.focus();
    };
  }, [fallbackFocus]);

  return (
    <div ref={root} className="relative mb-1">
      <Popover open={open} onOpenChange={setOpen}>
        <PopoverTrigger asChild>
          <button
            ref={trigger}
            type="button"
            title={compact ? `${label}${progress ? ` (${progress.done}/${progress.total})` : ""}` : undefined}
            aria-label={
              idle
                ? t("tasks.recent")
                : progress
                  ? t("tasks.showAllProgressAria", { label, done: progress.done, total: progress.total })
                  : t("tasks.showAllAria", { label })
            }
            className={
              compact
                ? `relative flex h-9 w-full items-center justify-center rounded-control transition-colors hover:bg-highlight hover:text-foreground focus-visible:outline-2 focus-visible:outline-accent ${
                    open ? "bg-selected text-foreground" : "text-muted-foreground"
                  }`
                : `flex w-full flex-col gap-2 rounded-control px-2.5 py-2 text-body transition-colors hover:bg-highlight hover:text-foreground focus-visible:outline-2 focus-visible:outline-accent ${
                    open ? "bg-selected text-foreground" : "text-muted-foreground"
                  }`
            }
          >
            {compact ? (
              <>
                <Icon aria-hidden="true" className={`h-[17px] w-[17px] shrink-0 ${idle ? "" : "text-accent"}`} />
                {!idle && (
                  <span
                    aria-hidden="true"
                    className="absolute end-2 top-2 h-1.5 w-1.5 rounded-full bg-accent"
                  />
                )}
              </>
            ) : (
              <>
                <span className="flex w-full items-center gap-2.5">
                  <Icon aria-hidden="true" className={`size-[17px] shrink-0 stroke-[1.75] ${idle ? "" : "text-accent"}`} />
                  <span className="min-w-0 flex-1 truncate text-start">{label}</span>
                  {progress && (
                    <span className="shrink-0 text-caption tabular-nums">{progress.done}/{progress.total}</span>
                  )}
                </span>
                {!idle && <ProgressBar progress={progress} />}
              </>
            )}
          </button>
        </PopoverTrigger>
        <PopoverContent
          ref={(el) => {
            if (el) panel.current = el;
          }}
          aria-labelledby={`${panelId}-heading`}
          side={compact ? "right" : "top"}
          align={compact ? "end" : "start"}
          sideOffset={8}
          className="flex w-[300px] flex-col overflow-hidden p-0"
          onOpenAutoFocus={(event) => {
            // Focus the panel itself, as before, rather than its first button (Close).
            event.preventDefault();
            panel.current?.focus();
          }}
          tabIndex={-1}
        >
          <div className="flex items-center justify-between px-3 pt-2 pb-1">
            <h2 id={`${panelId}-heading`} className="text-body font-semibold text-foreground">{t("tasks.title")}</h2>
            <PopoverClose
              aria-label={t("tasks.close")}
              className="flex size-6 items-center justify-center rounded-control text-muted-foreground transition-colors hover:bg-highlight hover:text-foreground"
            >
              <X className="size-3.5" />
            </PopoverClose>
          </div>
          <div className="flex max-h-[calc(100vh-13rem)] flex-col gap-4 overflow-y-auto px-3 pb-3">
            {!idle && (
              <ul className="flex flex-col gap-3">
                {tasks.map((task) => <TaskProgress key={task.id} task={task} />)}
              </ul>
            )}
            {state.downloadQueue && (state.downloadQueue.queued > 0 || state.downloadQueue.failed > 0) && (
              <div className="flex flex-col items-start gap-2 *:first:w-full">
                <DownloadQueuePanel state={state} />
                <Button size="sm" onClick={() => { setOpen(false); onOpenDownloads(); }}>
                  {t("tasks.openDownloads")}
                </Button>
              </div>
            )}
            {log.length > 0 && <TaskLogList log={log} />}
          </div>
        </PopoverContent>
      </Popover>
    </div>
  );
}

/** Finished runs shown before "Show all". */
const LOG_PREVIEW = 5;

function TaskLogList({ log }: { log: TaskLogEntry[] }) {
  const { t } = useI18n();
  const [all, setAll] = useState(false);
  const now = Date.now();
  return (
    <div>
      <div className="flex items-center justify-between">
        <h3 className="text-meta font-semibold text-foreground">{t("tasks.recentHeading")}</h3>
        <Button variant="ghost" size="sm" className="-me-2.5" onClick={clearTaskLog}>
          {t("tasks.clearLog")}
        </Button>
      </div>
      <ul className="flex flex-col gap-1.5">
        {(all ? log : log.slice(0, LOG_PREVIEW)).map((entry) => (
          <li key={entry.id} className="flex items-baseline justify-between gap-3 text-meta">
            <span className={entry.success ? "text-muted-foreground" : "text-destructive"}>{entry.summary}</span>
            <span className="shrink-0 text-caption tabular-nums text-muted-foreground">
              {finishedAgo(entry.completedAt, now, t)}
            </span>
          </li>
        ))}
      </ul>
      {!all && log.length > LOG_PREVIEW && (
        <Button variant="ghost" size="sm" className="-ms-2.5 mt-1" onClick={() => setAll(true)}>
          {t("nu.showAll", { count: log.length })}
        </Button>
      )}
    </div>
  );
}

function TaskProgress({ task }: { task: RunningTask }) {
  const progress = task.progress;
  return (
    <li className="space-y-1.5">
      <div className="flex items-baseline justify-between gap-2">
        <span className="text-meta font-medium text-foreground">{task.label}</span>
        {progress && (
          <span className="shrink-0 text-caption tabular-nums text-muted-foreground">
            {progress.done}/{progress.total}
          </span>
        )}
      </div>
      {task.detail?.map((line) => (
        <p key={line} title={line} className="truncate text-caption text-muted-foreground">
          {line}
        </p>
      ))}
      <ProgressBar label={task.label} progress={progress} />
    </li>
  );
}

function ProgressBar({ label, progress }: { label?: string; progress?: Progress }) {
  const percent = progress ? (progress.done / progress.total) * 100 : undefined;
  return (
    <span
      role={label ? "progressbar" : undefined}
      aria-hidden={label ? undefined : true}
      aria-label={label}
      aria-valuenow={label ? progress?.done : undefined}
      aria-valuemax={label ? progress?.total : undefined}
      className="block h-1 w-full overflow-hidden rounded-full bg-border-strong"
    >
      <span
        className={`block h-full rounded-full bg-accent ${
          percent === undefined ? "w-1/3 animate-busy-sweep" : "transition-[width] duration-200"
        }`}
        style={percent === undefined ? undefined : { width: `${percent}%` }}
      />
    </span>
  );
}
