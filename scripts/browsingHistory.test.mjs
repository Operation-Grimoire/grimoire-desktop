import assert from "node:assert/strict";
import { test } from "node:test";
import { addBrowsingEntry, browsingKey, removeBrowsingEntries, visibleBrowsingEntries } from "../src/utils/browsingHistory.ts";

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
