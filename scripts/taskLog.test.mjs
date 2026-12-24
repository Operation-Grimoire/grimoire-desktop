import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { afterEach, test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { setActiveLocale, t } from "../src/i18n/runtime.ts";
import {
  addTaskLogEntry,
  backupResult,
  downloadResult,
  libraryUpdateResult,
  readTaskLog,
  taskDetails,
  updateScopeSuffix,
} from "../src/utils/taskLog.ts";

const run = { finishedAt: 1, checked: 12, newChapters: 5, warnings: 0, errors: 0, cancelled: false, failed: false, categoryId: null, targeted: false };
const texts = (result) => taskDetails(result, t).map((d) => d.text);

/** The log as read back from what [items] stored. */
function stored(items) {
  globalThis.localStorage = { getItem: () => (typeof items === "string" ? items : JSON.stringify(items)) };
  return readTaskLog();
}
const legacy = (kind, summary, success = true) => ({ id: summary, kind, completedAt: 1, success, summary });

afterEach(() => {
  delete globalThis.localStorage;
  setActiveLocale({ locale: "en", catalog: {} });
});

test("a finished run keeps its outcome and counts, and nothing that names a novel", () => {
  assert.deepEqual(libraryUpdateResult(run), { status: "ok", counts: { checked: 12, newChapters: 5, warnings: 0, errors: 0 } });
  assert.equal(libraryUpdateResult({ ...run, warnings: 2 }).status, "warning");
  assert.equal(libraryUpdateResult({ ...run, warnings: 2, errors: 1 }).status, "error");
  assert.equal(libraryUpdateResult({ ...run, warnings: 2, errors: 1, cancelled: true }).status, "cancelled");
  assert.deepEqual(libraryUpdateResult({ ...run, failed: true }), { status: "error", counts: {} });
  assert.deepEqual(downloadResult(8, 0), { status: "ok", counts: { downloaded: 8, failed: 0 } });
  assert.equal(downloadResult(8, 1).status, "error");
  assert.deepEqual(backupResult({ success: true, message: "Backed up 12 novels" }), { status: "ok", counts: { novels: 12 } });
  assert.deepEqual(backupResult({ success: false, message: "Grimoire can't write to D:/Private 7" }), { status: "error", counts: {} });
});

test("details are short phrases with a color only where one means something", () => {
  const details = (result) => taskDetails(result, t);
  assert.deepEqual(details(libraryUpdateResult(run)), [{ text: "12 novels checked" }, { text: "5 new chapters", tone: "accent" }]);
  assert.deepEqual(texts(libraryUpdateResult({ ...run, checked: 50, newChapters: 0 })), ["50 novels checked", "No new chapters"]);
  assert.deepEqual(texts(libraryUpdateResult({ ...run, checked: 2, newChapters: 0, cancelled: true })), ["2 novels checked", "Cancelled"]);
  assert.deepEqual(details(libraryUpdateResult({ ...run, checked: 55, newChapters: 0, warnings: 18 })), [
    { text: "55 novels checked" },
    { text: "18 warnings", tone: "warning" },
  ]);
  assert.deepEqual(details(libraryUpdateResult({ ...run, checked: 1, newChapters: 1, warnings: 2, errors: 1, cancelled: true })), [
    { text: "1 novel checked" },
    { text: "1 new chapter", tone: "accent" },
    { text: "2 warnings", tone: "warning" },
    { text: "1 error", tone: "error" },
    { text: "Cancelled" },
  ]);
  assert.deepEqual(details(libraryUpdateResult({ ...run, failed: true })), [{ text: "Failed", tone: "error" }]);
  assert.deepEqual(texts(downloadResult(1078, 0)), ["1,078 chapters downloaded"]);
  assert.deepEqual(details(downloadResult(1, 2)), [{ text: "1 chapter downloaded" }, { text: "2 failed", tone: "error" }]);
  assert.deepEqual(texts(downloadResult(0, 3)), ["3 failed"]);
  assert.deepEqual(texts(backupResult({ success: true, message: "Backed up 12 novels" })), ["12 novels"]);
  assert.deepEqual(texts(backupResult({ success: false, message: "" })), ["Failed"]);
});

test("library update scopes are named without naming a category", () => {
  assert.equal(updateScopeSuffix(run), "");
  assert.equal(updateScopeSuffix({ ...run, categoryId: 4 }), " (one category)");
  assert.equal(updateScopeSuffix({ ...run, categoryId: -1 }), " (uncategorized)");
  assert.equal(updateScopeSuffix({ ...run, targeted: true }), " (restored novels)");
});

test("the log is capped, newest first", () => {
  const log = Array.from({ length: 3 }, (_, i) => ({ id: `${i}`, kind: "BACKUP", completedAt: i, status: "ok", counts: {} }));
  assert.deepEqual(addTaskLogEntry(log, { ...log[0], id: "new" }, 3).map((e) => e.id), ["new", "0", "1"]);
});

test("one-line summaries stored by earlier versions become structured entries", () => {
  const read = (kind, summary, success) => {
    const [entry] = stored([legacy(kind, summary, success)]);
    assert.deepEqual(Object.keys(entry).sort(), ["completedAt", "counts", "id", "kind", "status"], summary);
    return [entry.status, ...texts(entry)];
  };
  const update = (summary, success) => read("LIBRARY_UPDATE", summary, success);
  assert.deepEqual(update("Checked 2 novels · 0 new chapters · cancelled"), ["cancelled", "2 novels checked", "Cancelled"]);
  assert.deepEqual(update("Checked 50 novels · 0 new chapters"), ["ok", "50 novels checked", "No new chapters"]);
  assert.deepEqual(update("Checked 55 novels · 0 new chapters, 18 warnings"), ["warning", "55 novels checked", "18 warnings"]);
  assert.deepEqual(update("Checked 1,200 novels · 3 new chapters, 1 error"), ["error", "1,200 novels checked", "3 new chapters", "1 error"]);
  assert.deepEqual(update("Checked 1 novel · 1 new chapter, 2 warnings, 1 error · cancelled"), [
    "cancelled", "1 novel checked", "1 new chapter", "2 warnings", "1 error", "Cancelled",
  ]);
  // v0.1.0-alpha.20 joined every phrase with commas.
  assert.deepEqual(update("Checked 12 novels, 5 new chapters, 1 warning, cancelled"), [
    "cancelled", "12 novels checked", "5 new chapters", "1 warning", "Cancelled",
  ]);
  assert.deepEqual(update("Library update failed", false), ["error", "Failed"]);
  assert.deepEqual(read("DOWNLOAD", "1,078 chapters downloaded"), ["ok", "1,078 chapters downloaded"]);
  assert.deepEqual(read("DOWNLOAD", "8 chapters downloaded · 2 failed", false), ["error", "8 chapters downloaded", "2 failed"]);
  assert.deepEqual(read("BACKUP", "Backed up 12 novels"), ["ok", "12 novels"]);
  assert.deepEqual(read("BACKUP", "Backup saved"), ["ok"]);
  assert.deepEqual(read("BACKUP", "Backup failed", false), ["error", "Failed"]);
});

test("summaries stored in any language are read the same way", () => {
  const dir = new URL("../src/i18n/locales/", import.meta.url);
  for (const file of readdirSync(dir)) {
    const locale = file.replace(".json", "");
    setActiveLocale({ locale, catalog: JSON.parse(readFileSync(new URL(file, dir), "utf8")) });
    const phrase = (key, count) => t(`tasks.${key}`, { count });
    for (const [warnings, errors] of [[0, 0], [18, 0], [0, 3], [2, 1200]]) {
      const summary = [
        phrase("checkedNovels", 1078),
        [phrase("newChapters", 4), warnings && phrase("warnings", warnings), errors && phrase("errors", errors)].filter(Boolean).join(", "),
        "cancelled",
      ].join(" · ");
      const [entry] = stored([legacy("LIBRARY_UPDATE", summary)]);
      assert.deepEqual(entry.counts, { checked: 1078, newChapters: 4, warnings, errors }, `${locale}: ${summary}`);
      assert.equal(entry.status, "cancelled", locale);
      assert.doesNotMatch(texts(entry).join(""), /[·|]/, locale);
    }
    const [download] = stored([legacy("DOWNLOAD", `${phrase("chaptersDownloaded", 1078)} · ${phrase("failedCount", 2)}`, false)]);
    assert.deepEqual(download.counts, { downloaded: 1078, failed: 2 }, locale);
  }
});

test("structured entries survive storage and anything unreadable is dropped", () => {
  const entry = { id: "a", kind: "DOWNLOAD", completedAt: 5, status: "ok", counts: { downloaded: 3, failed: 0 } };
  assert.deepEqual(stored([entry]), [entry]);
  assert.deepEqual(stored([{ ...entry, counts: { downloaded: 3, failed: null, other: 1 } }])[0].counts, { downloaded: 3 });
  assert.deepEqual(stored([null, 4, {}, { ...entry, kind: "X" }, { ...entry, status: "X" }, { ...entry, counts: null }, { ...entry, completedAt: null }]), []);
  assert.deepEqual(stored("not json"), []);
  assert.deepEqual(stored({}), []);
});

test("the popover shows each run as a titled row with its outcome, date and separate phrases", async (ctx) => {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  ctx.after(() => server.close());
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");
  const { TaskLogList } = await server.ssrLoadModule("/src/components/TaskMenu.tsx");
  const render = (node) => renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null, node)));
  const at = new Date(2025, 11, 17).getTime();
  const log = stored([
    legacy("LIBRARY_UPDATE", "Checked 2 novels · 0 new chapters · cancelled"),
    legacy("DOWNLOAD", "1,078 chapters downloaded"),
    legacy("LIBRARY_UPDATE", "Checked 55 novels · 0 new chapters, 18 warnings"),
    legacy("BACKUP", "Backup failed", false),
  ]).map((entry) => ({ ...entry, completedAt: at }));

  const html = render(h(TaskLogList, { log, titled: false }));
  const rows = html.match(/<li[\s\S]*?<\/li>/g);
  const words = (row) => [...row.matchAll(/>([^<]+)</g)].map((m) => m[1]);
  assert.deepEqual(rows.map(words), [
    ["Library update", "Dec 17", "2 novels checked", "Cancelled"],
    ["Downloads", "Dec 17", "1,078 chapters downloaded"],
    ["Library update", "Dec 17", "55 novels checked", "18 warnings"],
    ["Backup", "Dec 17", "Failed"],
  ]);
  assert.doesNotMatch(html, /·/);
  assert.match(html, /<ul[^>]*class="divide-y /);
  assert.deepEqual(rows.map((row) => row.match(/lucide-([a-z-]+)/)[1]), ["ban", "check", "triangle-alert", "circle-alert"]);
  for (const row of rows) assert.match(row, /<svg[^>]*aria-hidden="true"/);
  assert.match(rows[2], /class="text-warn">18 warnings/);
  assert.match(rows[3], /class="text-destructive">Failed/);

  // The heading only separates the log from running tasks above it.
  assert.doesNotMatch(html, /<h3/);
  assert.match(render(h(TaskLogList, { log, titled: true })), /<h3[^>]*>Recent<\/h3>/);
  // A long log starts short.
  const long = Array.from({ length: 8 }, (_, i) => ({ ...log[0], id: `${i}` }));
  const capped = render(h(TaskLogList, { log: long, titled: false }));
  assert.equal(capped.match(/<li/g).length, 5);
  assert.match(capped, />Show all 8</);
});
