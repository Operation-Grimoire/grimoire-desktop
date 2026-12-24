import { useId, useLayoutEffect, useRef, useState, type ReactNode, type RefObject } from "react";
import { Archive, Ban, Check, CircleAlert, Download, ListChecks, RefreshCw, Search, TriangleAlert, X, type LucideIcon } from "lucide-react";
import { rpc } from "../api/client";
import type { ReaderState } from "../api/types";
import { currentLang, useI18n, type MessageKey, type Translate } from "../i18n";
import { clearTaskLog, useTaskLog, type TaskKind, type TaskLogEntry, type TaskStatus } from "../utils/taskLog";
import { DownloadQueuePanel } from "./DownloadQueuePanel";
import { TaskDetails } from "./TaskDetails";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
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
  cancel?: { label: string; method: string };
}

function queueShown({ downloadQueue }: ReaderState): boolean {
  return Boolean(downloadQueue && (downloadQueue.queued > 0 || downloadQueue.failed > 0));
}

function runningTasks(state: ReaderState, t: Translate): RunningTask[] {
  const tasks: RunningTask[] = [];
  const download = state.chapterDownload;
  if (download) {
    tasks.push({
      id: "download",
      label: t("tasks.downloadingChapters"),
      icon: Download,
      // The queue under the task names the chapters, with their cancel buttons.
      detail: queueShown(state) ? undefined : [download.bookTitle, download.chapterTitle],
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
      cancel: { label: t("libraryUpdate.cancel"), method: "cancelLibraryUpdate" },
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
  const [open, setOpen] = useState(false);
  // Idle, the menu stays reachable for the log of finished runs, as Android's Tasks screen does.
  // An open one also outlives its last entry, so clearing the log doesn't snatch it away.
  return tasks.length || log.length || open ? (
    <ActiveTaskMenu
      open={open}
      onOpenChange={setOpen}
      tasks={tasks}
      log={log}
      state={state}
      fallbackFocus={fallbackFocus}
      compact={compact}
      onOpenDownloads={onOpenDownloads}
    />
  ) : null;
}

function ActiveTaskMenu({ open, onOpenChange, tasks, log, state, fallbackFocus, compact, onOpenDownloads }: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  tasks: RunningTask[];
  log: TaskLogEntry[];
  state: ReaderState;
  fallbackFocus: RefObject<HTMLButtonElement | null>;
  compact: boolean;
  onOpenDownloads: () => void;
}) {
  const { t } = useI18n();
  const root = useRef<HTMLDivElement>(null);
  const trigger = useRef<HTMLButtonElement>(null);
  // The panel lives in a portal; keep the last one so unmounting can tell whether it held focus.
  const panel = useRef<HTMLDivElement | null>(null);
  const openRef = useRef(open);
  openRef.current = open;
  const panelId = useId();
  const focusPanel = () => panel.current?.focus();
  const idle = tasks.length === 0;
  const queued = queueShown(state);
  const queue = queued && (
    <div className="flex flex-col items-start gap-2 *:first:w-full">
      <DownloadQueuePanel state={state} />
      <Button size="sm" onClick={() => { onOpenChange(false); onOpenDownloads(); }}>
        {t("tasks.openDownloads")}
      </Button>
    </div>
  );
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
      <Popover open={open} onOpenChange={onOpenChange}>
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
          className="flex max-h-[min(30rem,var(--radix-popover-content-available-height))] w-[360px] max-w-[calc(100vw-1rem)] flex-col overflow-hidden p-0"
          onOpenAutoFocus={(event) => {
            // Focus the panel itself, as before, rather than its first button.
            event.preventDefault();
            focusPanel();
          }}
          tabIndex={-1}
        >
          <div className="flex h-11 shrink-0 items-center gap-1 border-b border-border ps-4 pe-2">
            <h2 id={`${panelId}-heading`} className="me-auto text-body font-semibold text-foreground">{t("tasks.title")}</h2>
            {log.length > 0 && (
              <Button variant="ghost" size="sm" onClick={() => { focusPanel(); clearTaskLog(); }}>
                {t("tasks.clearLog")}
              </Button>
            )}
            <PopoverClose asChild>
              <Button variant="ghost" size="icon-sm" aria-label={t("tasks.close")}><X /></Button>
            </PopoverClose>
          </div>
          <div className="min-h-0 divide-y divide-border overflow-y-auto">
            {(!idle || queued) && (
              <ul className="flex flex-col gap-4 px-4 py-3">
                {tasks.map((task) => (
                  <TaskProgress key={task.id} task={task} onCancel={focusPanel}>
                    {task.id === "download" && queue}
                  </TaskProgress>
                ))}
                {/* Paused or failed downloads wait here with none running. */}
                {!state.chapterDownload && queue && <li>{queue}</li>}
              </ul>
            )}
            {log.length > 0 && <TaskLogList log={log} titled={!idle || queued} />}
            {idle && !queued && log.length === 0 && (
              <p className="px-4 py-6 text-center text-meta text-muted-foreground">{t("tasks.empty")}</p>
            )}
          </div>
        </PopoverContent>
      </Popover>
    </div>
  );
}

/** Finished runs shown before "Show all". */
const LOG_PREVIEW = 5;

const KIND_LABEL: Record<TaskKind, MessageKey> = {
  LIBRARY_UPDATE: "tasks.libraryUpdate",
  DOWNLOAD: "nav.downloads",
  BACKUP: "tasks.backup",
};

const STATUS_ICON: Record<TaskStatus, { icon: LucideIcon; tone: string }> = {
  ok: { icon: Check, tone: "text-faint" },
  warning: { icon: TriangleAlert, tone: "text-warn" },
  error: { icon: CircleAlert, tone: "text-destructive" },
  cancelled: { icon: Ban, tone: "text-faint" },
};

/** Finished runs, newest first. [titled] names the list when running tasks are shown above it. */
export function TaskLogList({ log, titled }: { log: TaskLogEntry[]; titled: boolean }) {
  const { t } = useI18n();
  const [all, setAll] = useState(false);
  const list = useRef<HTMLUListElement>(null);
  const now = Date.now();
  return (
    <section>
      {titled && <h3 className="px-4 pt-3 text-meta font-semibold text-foreground">{t("tasks.recentHeading")}</h3>}
      <ul
        ref={list}
        tabIndex={-1}
        aria-label={t("tasks.recent")}
        className="divide-y divide-border outline-none"
      >
        {(all ? log : log.slice(0, LOG_PREVIEW)).map((entry) => <TaskLogRow key={entry.id} entry={entry} now={now} />)}
      </ul>
      {!all && log.length > LOG_PREVIEW && (
        <div className="border-t border-border px-1.5 py-1.5">
          <Button
            variant="ghost"
            size="sm"
            onClick={() => {
              setAll(true);
              // The button goes away; from the list, arrow keys scroll the rest.
              list.current?.focus({ preventScroll: true });
            }}
          >
            {t("nu.showAll", { count: log.length })}
          </Button>
        </div>
      )}
    </section>
  );
}

function TaskLogRow({ entry, now }: { entry: TaskLogEntry; now: number }) {
  const { t } = useI18n();
  const { icon: Icon, tone } = STATUS_ICON[entry.status];
  const finished = new Date(entry.completedAt);
  return (
    // The details name every status but "done", so the icon stays silent.
    <li className="grid grid-cols-[auto_1fr_auto] items-center gap-x-2.5 gap-y-0.5 px-4 py-2.5">
      <Icon aria-hidden="true" className={`size-3.5 ${tone}`} />
      <span className="min-w-0 text-meta font-medium text-foreground">{t(KIND_LABEL[entry.kind])}</span>
      <time
        dateTime={finished.toISOString()}
        title={finished.toLocaleString(currentLang())}
        className="text-caption tabular-nums text-muted-foreground"
      >
        {finishedAgo(entry.completedAt, now, t)}
      </time>
      <div className="col-span-2 col-start-2 text-meta text-muted-foreground">
        <TaskDetails status={entry.status} counts={entry.counts} />
      </div>
    </li>
  );
}

function TaskProgress({ task, onCancel, children }: {
  task: RunningTask;
  onCancel: () => void;
  children?: ReactNode;
}) {
  const { progress, cancel } = task;
  return (
    <li className="space-y-1.5">
      <div className="flex min-h-7 items-center gap-2">
        <span className="me-auto text-meta font-medium text-foreground">{task.label}</span>
        {progress && (
          <span className="shrink-0 text-caption tabular-nums text-muted-foreground">
            {progress.done}/{progress.total}
          </span>
        )}
        {cancel && (
          <IconButton
            size="sm"
            label={cancel.label}
            className="-me-2"
            onClick={() => {
              onCancel();
              void rpc(cancel.method);
            }}
          >
            <X />
          </IconButton>
        )}
      </div>
      {task.detail?.map((line) => (
        <p key={line} title={line} className="truncate text-caption text-muted-foreground">
          {line}
        </p>
      ))}
      <ProgressBar label={task.label} progress={progress} />
      {children && <div className="pt-1.5">{children}</div>}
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
