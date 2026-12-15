import assert from "node:assert/strict";
import { test } from "node:test";
import { addBrowsingEntry, browsingKey, removeBrowsingEntries } from "../src/utils/browsingHistory.ts";
import { addTaskLogEntry, downloadSummary, libraryUpdateSummary } from "../src/utils/taskLog.ts";

const entry = (url, openedAt) => ({ sourceId: "7", novelUrl: url, title: url, thumbnailUrl: null, openedAt });

test("browsing history keeps one row per novel, newest first, capped", () => {
  let list = [];
  list = addBrowsingEntry(list, entry("/a", 1));
  list = addBrowsingEntry(list, entry("/b", 2));
  list = addBrowsingEntry(list, entry("/a", 3));
  assert.deepEqual(list.map((e) => [e.novelUrl, e.openedAt]), [["/a", 3], ["/b", 2]]);
  assert.equal(addBrowsingEntry(list, entry("/c", 4), 2).length, 2);
  assert.deepEqual(removeBrowsingEntries(list, new Set([browsingKey(entry("/a", 0))])).map((e) => e.novelUrl), ["/b"]);
});

const run = { finishedAt: 1, checked: 12, newChapters: 5, warnings: 0, errors: 0, cancelled: false, failed: false, categoryId: null, targeted: false };

test("library update summaries hold counts only", () => {
  assert.deepEqual(libraryUpdateSummary(run), { success: true, summary: "Checked 12 novels · 5 new chapters" });
  assert.deepEqual(libraryUpdateSummary({ ...run, checked: 1, newChapters: 1, warnings: 2, errors: 1, cancelled: true }), {
    success: true,
    summary: "Checked 1 novel · 1 new chapter, 2 warnings, 1 error · cancelled",
  });
  assert.deepEqual(libraryUpdateSummary({ ...run, failed: true }), { success: false, summary: "Library update failed" });
});

test("download summaries and the log cap", () => {
  assert.deepEqual(downloadSummary(8, 0), { success: true, summary: "8 chapters downloaded" });
  assert.deepEqual(downloadSummary(1, 2), { success: false, summary: "1 chapter downloaded · 2 failed" });
  const log = Array.from({ length: 3 }, (_, i) => ({ id: `${i}`, kind: "BACKUP", completedAt: i, success: true, summary: "" }));
  const next = addTaskLogEntry(log, { ...log[0], id: "new" }, 3);
  assert.deepEqual(next.map((e) => e.id), ["new", "0", "1"]);
});
