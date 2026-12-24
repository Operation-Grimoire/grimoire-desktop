import { useEffect, useRef, useState } from "react";
import { UNCATEGORIZED_ID, type AutoBackupStatus, type DownloadRunSummary, type LibraryUpdateSummary, type ReaderState } from "../api/types.ts";
import { t, tEnglish, type Translate } from "../i18n/runtime.ts";

export type TaskKind = "LIBRARY_UPDATE" | "DOWNLOAD" | "BACKUP";
export type TaskStatus = "ok" | "warning" | "error" | "cancelled";

const COUNTS = ["checked", "newChapters", "downloaded", "novels", "warnings", "errors", "failed"] as const;
export type TaskCounts = Partial<Record<(typeof COUNTS)[number], number>>;

export interface TaskResult {
  status: TaskStatus;
  counts: TaskCounts;
}

/**
 * One finished background run, as in Android's task log. Only counts are kept, never a title, so
 * hidden shelves have nothing to redact; the words come from the language in use when it is shown.
 */
export interface TaskLogEntry extends TaskResult {
  id: string;
  kind: TaskKind;
  completedAt: number;
}

export interface TaskDetail {
  text: string;
  tone?: "accent" | "warning" | "error";
}

export const TASK_LOG_LIMIT = 50;
const STORAGE_KEY = "grimoire.task-log";
const CHANGE_EVENT = "grimoire:task-log";

/** What a library update covered, as a suffix; empty for the whole library. */
export function updateScopeSuffix(run: Pick<LibraryUpdateSummary, "targeted" | "categoryId">): string {
  if (run.targeted) return ` ${t("tasks.scopeRestored")}`;
  if (run.categoryId === UNCATEGORIZED_ID) return ` ${t("tasks.scopeUncategorized")}`;
  return run.categoryId != null ? ` ${t("tasks.scopeCategory")}` : "";
}

export function libraryUpdateResult(
  run: Pick<LibraryUpdateSummary, "checked" | "newChapters" | "warnings" | "errors" | "cancelled" | "failed">,
): TaskResult {
  if (run.failed) return { status: "error", counts: {} };
  const { checked, newChapters, warnings, errors } = run;
  return {
    status: run.cancelled ? "cancelled" : errors > 0 ? "error" : warnings > 0 ? "warning" : "ok",
    counts: { checked, newChapters, warnings, errors },
  };
}

/** Keeps only the count from "Backed up 12 novels": a failure's message could name a folder or a novel. */
export function backupResult(run: Pick<AutoBackupStatus, "success" | "message">): TaskResult {
  if (!run.success) return { status: "error", counts: {} };
  const novels = countIn(run.message);
  return { status: "ok", counts: novels === undefined ? {} : { novels } };
}

export function downloadResult(downloaded: number, failed: number): TaskResult {
  return { status: failed > 0 ? "error" : "ok", counts: { downloaded, failed } };
}

/** What a finished run did, one short phrase each, in the order they are shown. */
export function taskDetails({ status, counts }: TaskResult, t: Translate): TaskDetail[] {
  const { checked, newChapters = 0, downloaded, novels, warnings = 0, errors = 0, failed = 0 } = counts;
  const details: TaskDetail[] = [];
  if (checked !== undefined) details.push({ text: t("tasks.checkedNovels", { count: checked }) });
  if (newChapters > 0) details.push({ text: t("tasks.newChapters", { count: newChapters }), tone: "accent" });
  // Only worth saying when nothing else came of the update.
  else if (checked !== undefined && status === "ok") details.push({ text: t("tasks.noNewChapters") });
  if (downloaded !== undefined && (downloaded > 0 || failed === 0)) {
    details.push({ text: t("tasks.chaptersDownloaded", { count: downloaded }) });
  }
  if (novels !== undefined) details.push({ text: t("tasks.novels", { count: novels }) });
  if (warnings > 0) details.push({ text: t("tasks.warnings", { count: warnings }), tone: "warning" });
  if (errors > 0) details.push({ text: t("tasks.errors", { count: errors }), tone: "error" });
  if (failed > 0) details.push({ text: t("tasks.failedCount", { count: failed }), tone: "error" });
  if (status === "cancelled") details.push({ text: t("tasks.cancelled") });
  if (status === "error" && errors + failed === 0) details.push({ text: t("tasks.failed"), tone: "error" });
  return details;
}

export function addTaskLogEntry(list: readonly TaskLogEntry[], entry: TaskLogEntry, limit = TASK_LOG_LIMIT) {
  return [entry, ...list].slice(0, limit);
}

/** Zeros of the digit sets a grouped count could have been written in: Latin, Arabic, Persian, Devanagari. */
const DIGIT_ZEROS = [0x30, 0x660, 0x6f0, 0x966];

/** The number in a phrase such as "1,078 chapters downloaded", whatever its digits and grouping. */
function countIn(text: string): number | undefined {
  let digits = "";
  for (const char of text) {
    const code = char.charCodeAt(0);
    const zero = DIGIT_ZEROS.find((z) => code >= z && code <= z + 9);
    if (zero !== undefined) digits += code - zero;
  }
  return digits ? Number(digits) : undefined;
}

/** Whether [phrase] counts errors, in the active language or in English. */
function countsErrors(phrase: string): boolean {
  const bare = (text: string) => text.replace(/\p{Nd}[\p{Nd}\s.,٬'’]*/gu, "#").trim();
  const count = countIn(phrase) ?? 0;
  return [t, tEnglish].some((translate) => bare(translate("tasks.errors", { count })) === bare(phrase));
}

/**
 * Reads the one-line summary that versions up to v0.1.0-alpha.20 stored, "Checked 55 novels · 0 new
 * chapters, 18 warnings · cancelled" (later joined by commas alone), in whichever language it was
 * written. Its phrases always came in this order, so all but a lone warning or error count go by place.
 */
function parseSummary(kind: TaskKind, success: boolean, summary: string): TaskResult {
  const phrases = summary.split(/\s*·\s*|,\s+/).filter(Boolean);
  if (kind === "BACKUP") return backupResult({ success, message: summary });
  if (kind === "DOWNLOAD") return downloadResult(countIn(phrases[0] ?? "") ?? 0, countIn(phrases[1] ?? "") ?? 0);
  const [checked = 0, newChapters = 0] = phrases.slice(0, 2).map(countIn);
  const rest = phrases.slice(2);
  // Only "cancelled" has no number.
  const cancelled = rest.some((phrase) => countIn(phrase) === undefined);
  const problems = rest.filter((phrase) => countIn(phrase) !== undefined);
  if (problems.length === 1 && countsErrors(problems[0])) problems.unshift("0");
  const [warnings = 0, errors = 0] = problems.map(countIn);
  return libraryUpdateResult({ checked, newChapters, warnings, errors, cancelled, failed: !success });
}

const isObject = (value: unknown): value is Record<string, unknown> => typeof value === "object" && value !== null;

/** A stored entry, brought up to the current shape; null when it isn't one. */
function toEntry(value: unknown): TaskLogEntry | null {
  if (!isObject(value)) return null;
  const { id, kind, completedAt, status, counts, success, summary } = value;
  if (typeof id !== "string" || typeof completedAt !== "number" || !Number.isFinite(completedAt)) return null;
  if (kind !== "LIBRARY_UPDATE" && kind !== "DOWNLOAD" && kind !== "BACKUP") return null;
  if (typeof success === "boolean" && typeof summary === "string") {
    return { id, kind, completedAt, ...parseSummary(kind, success, summary) };
  }
  if (status !== "ok" && status !== "warning" && status !== "error" && status !== "cancelled") return null;
  if (!isObject(counts)) return null;
  const known = COUNTS.filter((name) => Number.isFinite(counts[name])).map((name) => [name, counts[name]]);
  return { id, kind, completedAt, status, counts: Object.fromEntries(known) };
}

export function readTaskLog(): TaskLogEntry[] {
  try {
    const raw: unknown = JSON.parse(localStorage.getItem(STORAGE_KEY) ?? "[]");
    return Array.isArray(raw) ? raw.flatMap((item) => toEntry(item) ?? []).slice(0, TASK_LOG_LIMIT) : [];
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

function logTask(kind: TaskKind, completedAt: number, result: TaskResult) {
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

const logUpdate = (run: LibraryUpdateSummary) => logTask("LIBRARY_UPDATE", run.finishedAt, libraryUpdateResult(run));
const logDownload = (run: DownloadRunSummary) => logTask("DOWNLOAD", run.finishedAt, downloadResult(run.saved, run.failed));
const logBackup = (run: AutoBackupStatus) => {
  // A skipped run wrote nothing, so there is nothing to report.
  if (!run.skipped) logTask("BACKUP", run.at, backupResult(run));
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
