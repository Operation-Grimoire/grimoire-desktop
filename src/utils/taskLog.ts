import { useCallback, useEffect, useRef, useState } from "react";
import type { LibraryUpdateSummary, ReaderState } from "../api/types";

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

/** Logs library updates, download runs and automatic backups as they finish. */
export function useTaskLogRecorder(state: ReaderState | null) {
  const lastUpdate = state?.lastLibraryUpdate ?? null;
  const lastBackup = state?.lastAutoBackup ?? null;
  // Runs that finished before this window opened are already logged, or predate the log.
  const seenUpdate = useRef<number | null | undefined>(undefined);
  const seenBackup = useRef<number | null | undefined>(undefined);

  useEffect(() => {
    if (!state) return;
    const at = lastUpdate?.finishedAt ?? null;
    if (seenUpdate.current === undefined) seenUpdate.current = at;
    else if (lastUpdate && at !== seenUpdate.current) {
      seenUpdate.current = at;
      logTask("LIBRARY_UPDATE", lastUpdate.finishedAt, libraryUpdateSummary(lastUpdate));
    }
  }, [state, lastUpdate]);

  useEffect(() => {
    if (!state) return;
    const at = lastBackup?.at ?? null;
    if (seenBackup.current === undefined) seenBackup.current = at;
    else if (lastBackup && at !== seenBackup.current) {
      seenBackup.current = at;
      logTask("BACKUP", lastBackup.at, {
        success: lastBackup.success,
        summary: lastBackup.success ? "Backup saved" : "Backup failed",
      });
    }
  }, [state, lastBackup]);

  // A download run lasts while chapters are queued or one is in flight. The queue's saved count
  // resets when it goes idle, so keep the highest value seen; failures stay listed until cleared,
  // so count only the ones added during the run.
  const queue = state?.downloadQueue;
  const busy = Boolean(queue && (queue.queued > 0 || queue.activeId != null));
  const run = useRef<{ saved: number; failedBefore: number; failed: number } | null>(null);
  const finish = useCallback(() => {
    const current = run.current;
    run.current = null;
    const failed = current ? Math.max(0, current.failed - current.failedBefore) : 0;
    if (current && (current.saved > 0 || failed > 0)) {
      logTask("DOWNLOAD", Date.now(), downloadSummary(current.saved, failed));
    }
  }, []);
  useEffect(() => {
    if (!queue) return;
    if (busy) {
      const current = run.current ?? { saved: 0, failedBefore: queue.failed, failed: queue.failed };
      run.current = { ...current, saved: Math.max(current.saved, queue.saved), failed: queue.failed };
    } else if (run.current) {
      run.current.saved = Math.max(run.current.saved, queue.saved);
      run.current.failed = queue.failed;
      finish();
    }
  }, [queue, busy, finish]);
}
