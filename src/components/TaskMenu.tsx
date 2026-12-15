import { useEffect, useId, useLayoutEffect, useRef, useState, type RefObject } from "react";
import { Archive, Download, ListChecks, RefreshCw, Search, X, type LucideIcon } from "lucide-react";
import type { ReaderState } from "../api/types";
import { currentLang, useI18n, type MessageKey, type Translate } from "../i18n";
import { clearTaskLog, useTaskLog, type TaskKind, type TaskLogEntry } from "../utils/taskLog";
import { DownloadQueuePanel } from "./DownloadQueuePanel";

const TASK_LOG_ICONS: Record<TaskKind, LucideIcon> = { LIBRARY_UPDATE: RefreshCw, DOWNLOAD: Download, BACKUP: Archive };
const TASK_LOG_TITLES: Record<TaskKind, MessageKey> = {
  LIBRARY_UPDATE: "tasks.kindLibraryUpdate",
  DOWNLOAD: "tasks.kindDownloads",
  BACKUP: "tasks.kindBackup",
};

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
  detail?: string | null;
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
      detail: `${download.bookTitle} · ${download.chapterTitle}`,
      progress: download,
    });
  }
  const update = state.libraryUpdate;
  if (update) {
    tasks.push({
      id: "library-update",
      label: update.downloading ? t("tasks.downloadingNew") : t("tasks.updatingLibrary"),
      icon: update.downloading ? Download : RefreshCw,
      detail: update.current,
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
  const panel = useRef<HTMLDivElement>(null);
  const panelId = useId();
  const idle = tasks.length === 0;
  const { label, icon: Icon, progress } = tasks[0] ?? { label: t("tasks.recent"), icon: ListChecks };

  useLayoutEffect(() => {
    const menu = root.current;
    return () => {
      if (menu?.contains(document.activeElement) && fallbackFocus.current?.isConnected) {
        fallbackFocus.current.focus();
      }
    };
  }, [fallbackFocus]);

  useEffect(() => {
    if (!open) return;
    panel.current?.focus();
    const onPointerDown = (event: PointerEvent) => {
      if (!root.current?.contains(event.target as Node)) setOpen(false);
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== "Escape") return;
      event.preventDefault();
      event.stopPropagation();
      setOpen(false);
      trigger.current?.focus();
    };
    document.addEventListener("pointerdown", onPointerDown);
    window.addEventListener("keydown", onKeyDown, true);
    return () => {
      document.removeEventListener("pointerdown", onPointerDown);
      window.removeEventListener("keydown", onKeyDown, true);
    };
  }, [open]);

  return (
    <div ref={root} className="relative mb-2.5">
      <button
        ref={trigger}
        type="button"
        title={compact ? `${label}${progress ? ` (${progress.done}/${progress.total})` : ""}` : undefined}
        aria-expanded={open}
        aria-controls={open ? panelId : undefined}
        aria-haspopup="dialog"
        aria-label={
          idle
            ? t("tasks.recent")
            : progress
              ? t("tasks.showAllProgressAria", { label, done: progress.done, total: progress.total })
              : t("tasks.showAllAria", { label })
        }
        onClick={() => setOpen(!open)}
        className={
          compact
            ? `relative flex h-9 w-full items-center justify-center rounded-lg transition-colors hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] focus-visible:outline-2 focus-visible:outline-[var(--accent)] ${
                open ? "bg-[var(--row-active)] text-[var(--text-primary)]" : "text-[var(--text-secondary)]"
              }`
            : `flex w-full flex-col gap-2 rounded-lg px-2.5 py-2 text-[12px] transition-colors hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)] focus-visible:outline-2 focus-visible:outline-[var(--accent)] ${
                open ? "bg-[var(--row-active)] text-[var(--text-primary)]" : "text-[var(--text-secondary)]"
              }`
        }
      >
        {compact ? (
          <>
            <Icon aria-hidden="true" className={`h-[17px] w-[17px] shrink-0 ${idle ? "" : "text-[var(--accent)]"}`} />
            {!idle && (
              <span
                aria-hidden="true"
                className="absolute right-2 top-2 h-1.5 w-1.5 rounded-full bg-[var(--accent)] animate-pulse motion-reduce:animate-none"
              />
            )}
          </>
        ) : (
          <>
            <span className="flex w-full items-center gap-1.5">
              <Icon aria-hidden="true" className={`h-3.5 w-3.5 shrink-0 ${idle ? "" : "text-[var(--accent)]"}`} />
              <span className={`min-w-0 flex-1 truncate text-left ${idle ? "" : "font-medium"}`}>{label}</span>
              {progress && (
                <span className="shrink-0 text-[11px] tabular-nums">{progress.done} / {progress.total}</span>
              )}
            </span>
            {!idle && <ProgressBar progress={progress} />}
          </>
        )}
      </button>
      {open && (
        <div
          ref={panel}
          id={panelId}
          role="dialog"
          aria-labelledby={`${panelId}-heading`}
          tabIndex={-1}
          className={`absolute z-40 w-[300px] rounded-xl border border-[var(--border-strong)] bg-[var(--bg-elevated)] shadow-2xl outline-none ${
            compact ? "bottom-0 left-full ml-2" : "bottom-full left-0 mb-2"
          }`}
        >
          <div className="flex items-center justify-between border-b border-[var(--border-hairline)] px-3 py-2">
            <h2 id={`${panelId}-heading`} className="text-[13px] font-semibold text-[var(--text-primary)]">{t("tasks.title")}</h2>
            <button
              type="button"
              aria-label={t("tasks.close")}
              onClick={() => {
                setOpen(false);
                trigger.current?.focus();
              }}
              className="flex h-6 w-6 items-center justify-center rounded-md text-[var(--text-muted)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
          <div className="max-h-[calc(100vh-13rem)] overflow-y-auto">
            {idle ? (
              <p className="px-3 py-2.5 text-[12px] text-[var(--text-secondary)]">{t("tasks.noneRunning")}</p>
            ) : (
              <ul className="divide-y divide-[var(--border-hairline)]">
                {tasks.map((task) => <TaskProgress key={task.id} task={task} />)}
              </ul>
            )}
            {state.downloadQueue && (state.downloadQueue.queued > 0 || state.downloadQueue.failed > 0) && (
              <div className="space-y-2 border-t border-[var(--border-hairline)] px-3 py-2.5">
                <DownloadQueuePanel state={state} compact />
                <button type="button" className="text-[12px] text-[var(--accent)] hover:underline"
                  onClick={() => { setOpen(false); onOpenDownloads(); }}>
                  {t("tasks.openDownloads")}
                </button>
              </div>
            )}
            {log.length > 0 && <TaskLogList log={log} />}
          </div>
        </div>
      )}
    </div>
  );
}

function TaskLogList({ log }: { log: TaskLogEntry[] }) {
  const { t } = useI18n();
  const now = Date.now();
  return (
    <div className="border-t border-[var(--border-hairline)]">
      <div className="flex items-center justify-between px-3 pt-2.5">
        <h3 className="text-[11px] font-semibold uppercase tracking-wider text-[var(--text-muted)]">{t("tasks.recentHeading")}</h3>
        <button type="button" onClick={clearTaskLog} className="text-[11.5px] text-[var(--accent)] hover:underline">
          {t("tasks.clearLog")}
        </button>
      </div>
      <ul className="pb-1.5">
        {log.map((entry) => {
          const Icon = TASK_LOG_ICONS[entry.kind];
          return (
            <li key={entry.id} className="flex items-start gap-2 px-3 py-1.5">
              <Icon
                aria-hidden="true"
                className={`mt-0.5 h-3.5 w-3.5 shrink-0 ${entry.success ? "text-[var(--text-muted)]" : "text-[var(--danger)]"}`}
              />
              <div className="min-w-0 flex-1">
                <div className="flex items-baseline justify-between gap-2">
                  <span className="text-[12px] font-medium text-[var(--text-primary)]">{t(TASK_LOG_TITLES[entry.kind])}</span>
                  <span className="shrink-0 text-[10.5px] text-[var(--text-muted)]">{finishedAgo(entry.completedAt, now, t)}</span>

                </div>
                <p className={`text-[11.5px] ${entry.success ? "text-[var(--text-secondary)]" : "text-[var(--danger)]"}`}>
                  {entry.summary}
                </p>
              </div>
            </li>
          );
        })}
      </ul>
    </div>
  );
}

function TaskProgress({ task }: { task: RunningTask }) {
  const progress = task.progress;
  return (
    <li className="space-y-1.5 px-3 py-2.5">
      <div className="flex items-baseline justify-between gap-2">
        <span className="text-[12px] font-medium text-[var(--text-primary)]">{task.label}</span>
        {progress && (
          <span className="shrink-0 text-[11px] tabular-nums text-[var(--text-secondary)]">
            {progress.done} / {progress.total}
          </span>
        )}
      </div>
      {task.detail && (
        <p title={task.detail} className="truncate text-[11px] text-[var(--text-secondary)]">{task.detail}</p>
      )}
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
      className="block h-1 w-full overflow-hidden rounded-full bg-[var(--border-strong)]"
    >
      <span
        className={`block h-full rounded-full bg-[var(--accent)] ${
          percent === undefined ? "w-1/3 animate-pulse motion-reduce:animate-none" : "transition-[width] duration-200"
        }`}
        style={percent === undefined ? undefined : { width: `${percent}%` }}
      />
    </span>
  );
}
