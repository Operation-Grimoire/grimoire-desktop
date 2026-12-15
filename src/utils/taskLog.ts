import { useEffect, useRef, useState } from "react";
import { UNCATEGORIZED_ID, type AutoBackupStatus, type DownloadRunSummary, type LibraryUpdateSummary, type ReaderState } from "../api/types.ts";

export type TaskKind = "LIBRARY_UPDATE" | "DOWNLOAD" | "BACKUP";

/**
 * One finished background run, as in Android's task log. Only aggregate results are kept
 * ("Checked 12 novels · 5 new chapters"), never a title, so hidden shelves have nothing to redact.
 */
export interface TaskLogEntry {
  id: string;
  kind: TaskKind;
  completedAt: number;
  success: boolean;
  summary: string;
}

export const TASK_LOG_LIMIT = 50;
const STORAGE_KEY = "grimoire.task-log";
const CHANGE_EVENT = "grimoire:task-log";

const plural = (count: number, noun: string) => `${count} ${noun}${count === 1 ? "" : "s"}`;

/** What a library update covered, as a suffix; empty for the whole library. */
export function updateScopeSuffix(run: Pick<LibraryUpdateSummary, "targeted" | "categoryId">): string {
  if (run.targeted) return " (restored novels)";
  if (run.categoryId === UNCATEGORIZED_ID) return " (uncategorized)";
  return run.categoryId != null ? " (one category)" : "";
}

export function libraryUpdateSummary(run: LibraryUpdateSummary): { success: boolean; summary: string } {
  if (run.failed) return { success: false, summary: "Library update failed" };
  const parts = [`Checked ${plural(run.checked, "novel")}`];
  const details = [plural(run.newChapters, "new chapter")];
  if (run.warnings > 0) details.push(plural(run.warnings, "warning"));
  if (run.errors > 0) details.push(plural(run.errors, "error"));
  parts.push(details.join(", "));
  if (run.cancelled) parts.push("cancelled");
  return { success: true, summary: parts.join(" · ") };
}

/** "Backed up 12 novels"; a failure keeps no message, which could name a folder or a novel. */
export function backupSummary(run: Pick<AutoBackupStatus, "success" | "message">): { success: boolean; summary: string } {
  return run.success ? { success: true, summary: run.message || "Backup saved" } : { success: false, summary: "Backup failed" };
}

export function downloadSummary(saved: number, failed: number): { success: boolean; summary: string } {
  const parts = [`${plural(saved, "chapter")} downloaded`];
  if (failed > 0) parts.push(`${failed} failed`);
  return { success: failed === 0, summary: parts.join(" · ") };
}

export function addTaskLogEntry(list: readonly TaskLogEntry[], entry: TaskLogEntry, limit = TASK_LOG_LIMIT) {
  return [entry, ...list].slice(0, limit);
}

function isEntry(value: unknown): value is TaskLogEntry {
  if (!value || typeof value !== "object") return false;
  const e = value as Record<string, unknown>;
  return (
    typeof e.id === "string" &&
    (e.kind === "LIBRARY_UPDATE" || e.kind === "DOWNLOAD" || e.kind === "BACKUP") &&
    typeof e.completedAt === "number" &&
    typeof e.success === "boolean" &&
    typeof e.summary === "string"
  );
}

export function readTaskLog(): TaskLogEntry[] {
  try {
    const raw: unknown = JSON.parse(localStorage.getItem(STORAGE_KEY) ?? "[]");
    return Array.isArray(raw) ? raw.filter(isEntry).slice(0, TASK_LOG_LIMIT) : [];
  } catch {
    return [];
  }
}

function writeTaskLog(list: TaskLogEntry[]) {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(list));
  } catch {
    // The log is best-effort.
  }
  window.dispatchEvent(new CustomEvent<TaskLogEntry[]>(CHANGE_EVENT, { detail: list }));
}

function logTask(kind: TaskKind, completedAt: number, result: { success: boolean; summary: string }) {
  const entry: TaskLogEntry = { id: `${kind}:${completedAt}:${Math.random().toString(36).slice(2, 8)}`, kind, completedAt, ...result };
  writeTaskLog(addTaskLogEntry(readTaskLog(), entry));
}

export function clearTaskLog() {
  writeTaskLog([]);
}

export function useTaskLog(): TaskLogEntry[] {
  const [list, setList] = useState<TaskLogEntry[]>(readTaskLog);
  useEffect(() => {
    const onChange = (e: Event) => {
      const detail = (e as CustomEvent<TaskLogEntry[]>).detail;
      if (detail) setList(detail);
    };
    window.addEventListener(CHANGE_EVENT, onChange);
    return () => window.removeEventListener(CHANGE_EVENT, onChange);
  }, []);
  return list;
}

/**
 * Calls [onChange] when [at] moves past the value seen on mount: runs that finished before this window
 * opened are already logged, or predate the log.
 */
function useFinishedRun<T>(item: T | null, at: number | null, ready: boolean, onChange: (item: T) => void) {
  const seen = useRef<number | null | undefined>(undefined);
  useEffect(() => {
    if (!ready) return;
    if (seen.current === undefined) seen.current = at;
    else if (item && at !== seen.current) {
      seen.current = at;
      onChange(item);
    }
  }, [ready, item, at, onChange]);
}

const logUpdate = (run: LibraryUpdateSummary) => logTask("LIBRARY_UPDATE", run.finishedAt, libraryUpdateSummary(run));
const logDownload = (run: DownloadRunSummary) => logTask("DOWNLOAD", run.finishedAt, downloadSummary(run.saved, run.failed));
const logBackup = (run: AutoBackupStatus) => {
  // A skipped run wrote nothing, so there is nothing to report.
  if (!run.skipped) logTask("BACKUP", run.at, backupSummary(run));
};

/** Logs library updates, download runs and automatic backups as they finish. */
export function useTaskLogRecorder(state: ReaderState | null) {
  const ready = state != null;
  const update = state?.lastLibraryUpdate ?? null;
  const download = state?.lastDownloadRun ?? null;
  const backup = state?.lastAutoBackup ?? null;
  useFinishedRun(update, update?.finishedAt ?? null, ready, logUpdate);
  useFinishedRun(download, download?.finishedAt ?? null, ready, logDownload);
  useFinishedRun(backup, backup?.at ?? null, ready, logBackup);
}
