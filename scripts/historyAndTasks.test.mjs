import assert from "node:assert/strict";
import { test } from "node:test";
import { addBrowsingEntry, browsingKey, removeBrowsingEntries, visibleBrowsingEntries } from "../src/utils/browsingHistory.ts";
import { addTaskLogEntry, backupSummary, downloadSummary, libraryUpdateSummary, updateScopeSuffix } from "../src/utils/taskLog.ts";

const entry = (url, openedAt, sourceId = "7") => ({ sourceId, novelUrl: url, title: url, thumbnailUrl: null, openedAt });

test("browsing history keeps one row per novel, newest first, capped", () => {
  let list = [];
  list = addBrowsingEntry(list, entry("/a", 1));
  list = addBrowsingEntry(list, entry("/b", 2));
  list = addBrowsingEntry(list, entry("/a", 3));
  assert.deepEqual(list.map((e) => [e.novelUrl, e.openedAt]), [["/a", 3], ["/b", 2]]);
  assert.deepEqual(addBrowsingEntry(list, entry("/c", 4), 2).map((e) => [e.novelUrl, e.openedAt]), [["/c", 4], ["/a", 3]]);
  // The same path on another source is another novel.
  const both = addBrowsingEntry(list, entry("/a", 5, "8"));
  assert.deepEqual(both.map((e) => [e.sourceId, e.novelUrl]), [["8", "/a"], ["7", "/a"], ["7", "/b"]]);
  const removed = removeBrowsingEntries(both, new Set([browsingKey(entry("/a", 0, "7"))]));
  assert.deepEqual(removed.map((e) => [e.sourceId, e.novelUrl]), [["8", "/a"], ["7", "/b"]]);
  assert.deepEqual(removeBrowsingEntries(list, new Set([browsingKey(entry("/a", 0))])).map((e) => e.novelUrl), ["/b"]);
});

test("browsing history withholds library novels and novels on a locked hidden shelf", () => {
  const list = [entry("/library", 3), entry("/hidden", 2), entry("/plain", 1)];
  const library = new Set(["7:/library"]);
  const shown = (locked) => visibleBrowsingEntries(list, library, new Set(locked)).map((e) => e.novelUrl);
  assert.deepEqual(shown(["7:/hidden"]), ["/plain"]);
  // Nothing was deleted: an unlocked shelf sends no locked novels, and the entry is back.
  assert.deepEqual(shown(undefined), ["/hidden", "/plain"]);
  assert.deepEqual(shown(["8:/hidden"]), ["/hidden", "/plain"]);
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

test("library update scopes are named without naming a category", () => {
  assert.equal(updateScopeSuffix(run), "");
  assert.equal(updateScopeSuffix({ ...run, categoryId: 4 }), " (one category)");
  assert.equal(updateScopeSuffix({ ...run, categoryId: -1 }), " (uncategorized)");
  assert.equal(updateScopeSuffix({ ...run, targeted: true }), " (restored novels)");
});

test("backup summaries keep the count but never a failure message", () => {
  assert.deepEqual(backupSummary({ success: true, message: "Backed up 12 novels" }), { success: true, summary: "Backed up 12 novels" });
  assert.deepEqual(backupSummary({ success: false, message: "Grimoire can't write to D:/Private" }), { success: false, summary: "Backup failed" });
});

test("download summaries and the log cap", () => {
  assert.deepEqual(downloadSummary(8, 0), { success: true, summary: "8 chapters downloaded" });
  assert.deepEqual(downloadSummary(1, 2), { success: false, summary: "1 chapter downloaded · 2 failed" });
  const log = Array.from({ length: 3 }, (_, i) => ({ id: `${i}`, kind: "BACKUP", completedAt: i, success: true, summary: "" }));
  const next = addTaskLogEntry(log, { ...log[0], id: "new" }, 3);
  assert.deepEqual(next.map((e) => e.id), ["new", "0", "1"]);
});
