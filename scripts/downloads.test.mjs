import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { test } from "node:test";
import { en } from "../src/i18n/en.ts";
import {
  countByState,
  downloadRows,
  filterDownloads,
  isSelected,
  nextFilter,
  novelSelection,
  novelsToOpen,
  selectAll,
  selectRange,
  selectionTargets,
  sourceDownloads,
  summarizeSelection,
  toggleAll,
  toggleChapter,
  toggleNovel,
} from "../src/utils/downloads.ts";

const STATES = { d: "DOWNLOADING", q: "QUEUED", s: "DOWNLOADED", f: "FAILED" };

/** novel("a", "qqs") has chapters a/1 and a/2 queued and a/3 saved. */
function novel(id, states, { open = true, sourceId = "7" } = {}) {
  const chapters = [...states].map((s, i) => ({ url: `${id}/${i + 1}`, name: `Chapter ${i + 1}`, state: STATES[s] }));
  const counts = { DOWNLOADING: 0, QUEUED: 0, DOWNLOADED: 0, FAILED: 0 };
  for (const c of chapters) counts[c.state]++;
  return { sourceId, novelUrl: id, title: id, thumbnailUrl: null, counts, chapters: open ? chapters : null };
}
const all = new Set();
const none = new Map();
const key = (id, sourceId = "7") => `${sourceId}:${id}`;

test("counts cover every novel, loaded or not", () => {
  const novels = [novel("a", "dqqsf"), novel("b", "ss", { open: false })];
  assert.deepEqual(countByState(novels), { DOWNLOADING: 1, QUEUED: 2, DOWNLOADED: 3, FAILED: 1 });
});

test("a filter keeps the union of its states and drops novels left with nothing", () => {
  const novels = [novel("a", "dqqsf"), novel("b", "ss", { open: false }), novel("c", "f")];
  assert.deepEqual(filterDownloads(novels, all).map((n) => n.total), [5, 2, 1]);

  const shown = filterDownloads(novels, new Set(["QUEUED", "FAILED"]));
  assert.deepEqual(shown.map((n) => n.novel.title), ["a", "c"]);
  // Failed chapters lead, so they are not lost below a long queue; the rest keep their order.
  assert.deepEqual(shown[0].chapters.map((c) => c.url), ["a/5", "a/2", "a/3"]);
  assert.equal(shown[0].total, 3);
  // The header still shows the whole novel's tallies.
  assert.equal(shown[0].novel.counts.DOWNLOADED, 1);
  assert.deepEqual(filterDownloads(novels, new Set(["DOWNLOADED"])).map((n) => [n.novel.title, n.chapters]), [
    ["a", [{ url: "a/4", name: "Chapter 4", state: "DOWNLOADED" }]],
    ["b", null],
  ]);
});

test("states combine, and All clears them", () => {
  const queued = nextFilter(all, ["ALL", "QUEUED"]);
  assert.deepEqual([...queued], ["QUEUED"]);
  assert.deepEqual([...nextFilter(queued, ["QUEUED", "FAILED"])], ["QUEUED", "FAILED"]);
  assert.equal(nextFilter(queued, ["QUEUED", "ALL"]).size, 0);
  assert.equal(nextFilter(queued, []).size, 0);
  assert.equal(nextFilter(all, []).size, 0);
});

test("only expanded novels list their chapters, with a placeholder until they arrive", () => {
  const shown = filterDownloads([novel("a", "qs"), novel("b", "ss"), novel("c", "s", { open: false })], all);
  const rows = downloadRows(shown, new Set([key("a"), key("c")]));
  assert.deepEqual(rows.map((r) => [r.type, r.novel.novel.title]), [
    ["novel", "a"], ["chapter", "a"], ["chapter", "a"], ["novel", "b"], ["novel", "c"], ["loading", "c"],
  ]);
  assert.equal(new Set(rows.map((r) => r.id)).size, rows.length);
});

test("a novel header selects every visible chapter, then deselects them", () => {
  const [closed, open] = filterDownloads([novel("a", "ssf", { open: false }), novel("b", "qs")], all);
  let selection = toggleNovel(none, closed);
  assert.equal(novelSelection(selection, closed), true);
  assert.equal(summarizeSelection(selection, [closed, open]).total, 3);
  assert.equal(toggleNovel(selection, closed).size, 0);

  // A partly selected novel fills up first.
  selection = toggleChapter(none, open, "b/1");
  assert.equal(novelSelection(selection, open), "indeterminate");
  selection = toggleNovel(selection, open);
  assert.equal(novelSelection(selection, open), true);
  // Picking every chapter one by one is the same as picking the novel.
  selection = toggleChapter(toggleChapter(none, open, "b/1"), open, "b/2");
  assert.equal(novelSelection(selection, open), true);
  assert.equal(toggleNovel(selection, open).size, 0);
});

test("taking one chapter out of a whole novel keeps the others", () => {
  const [a] = filterDownloads([novel("a", "sss")], all);
  const selection = toggleChapter(toggleNovel(none, a), a, "a/2");
  assert.deepEqual(["a/1", "a/2", "a/3"].map((url) => isSelected(selection, a.key, url)), [true, false, true]);
  assert.equal(toggleChapter(toggleChapter(selection, a, "a/1"), a, "a/3").size, 0);
});

test("shift-click selects a range in either direction", () => {
  const [a] = filterDownloads([novel("a", "sssss")], all);
  const first = toggleChapter(none, a, "a/4");
  const range = selectRange(first, a, "a/4", "a/2");
  assert.deepEqual([...range.get(a.key)].sort(), ["a/2", "a/3", "a/4"]);
  assert.equal(selectRange(first, a, "gone", "a/2"), first);
});

test("select all covers what the filter shows, and clears when everything is selected", () => {
  const novels = [novel("a", "qs", { open: false }), novel("b", "s")];
  const shown = filterDownloads(novels, new Set(["DOWNLOADED"]));
  const selection = toggleAll(none, shown);
  assert.deepEqual(summarizeSelection(selection, shown).counts, { DOWNLOADING: 0, QUEUED: 0, DOWNLOADED: 2, FAILED: 0 });
  assert.equal(toggleAll(selection, shown).size, 0);
  assert.equal(toggleAll(new Map([...selection].slice(1)), shown).size, 2);
});

test("actions target only the selected chapters they apply to", () => {
  const shown = filterDownloads([novel("a", "dqsf"), novel("b", "ss", { open: false }), novel("c", "f")], all);
  const [a, b] = shown;
  let selection = toggleNovel(none, b);
  for (const url of ["a/2", "a/3", "a/4"]) selection = toggleChapter(selection, a, url);
  assert.deepEqual(selectionTargets(selection, shown, ["DOWNLOADED"]), [
    { sourceId: "7", novelUrl: "a", chapterUrls: ["a/3"] },
    { sourceId: "7", novelUrl: "b" },
  ]);
  assert.deepEqual(selectionTargets(selection, shown, ["DOWNLOADING", "QUEUED"]), [
    { sourceId: "7", novelUrl: "a", chapterUrls: ["a/2"] },
  ]);
  assert.deepEqual(selectionTargets(selection, shown, ["FAILED"]), [{ sourceId: "7", novelUrl: "a", chapterUrls: ["a/4"] }]);
});

test("imported books are not downloads, so they are neither counted nor selectable", () => {
  const listed = sourceDownloads([novel("epub:1", "sss", { sourceId: "0" }), novel("a", "s")]);
  assert.deepEqual(listed.map((n) => n.novelUrl), ["a"]);
  assert.equal(countByState(listed).DOWNLOADED, 1);
  // The view reads the list only through that filter.
  const view = readFileSync(new URL("../src/views/DownloadsView.tsx", import.meta.url), "utf8");
  assert.deepEqual(view.match(/state\.downloads\b.*/g), ["state.downloads ?? []), [state.downloads]);"]);
  assert.match(view, /sourceDownloads\(state\.downloads \?\? \[\]\)/);
});

test("every selected chapter has an action in the selection bar", () => {
  const view = readFileSync(new URL("../src/views/DownloadsView.tsx", import.meta.url), "utf8");
  for (const guard of ["queued + downloading > 0", "failed > 0", "downloaded > 0"]) assert.ok(view.includes(`{${guard} && (`), guard);
});

test("chapters that leave the list or the filter leave the selection's count", () => {
  const [before] = filterDownloads([novel("a", "qqs")], all);
  const selection = toggleChapter(toggleChapter(none, before, "a/1"), before, "a/3");
  const after = filterDownloads([{ ...novel("a", "q"), chapters: [{ url: "a/3", name: "Chapter 3", state: "DOWNLOADED" }] }], all);
  assert.equal(summarizeSelection(selection, after).total, 1);
  assert.equal(summarizeSelection(selection, []).total, 0);
});

test("chapters are loaded for expanded and partly selected novels only", () => {
  const novels = [novel("a", "s"), novel("b", "s"), novel("c", "s"), novel("d", "s")];
  const selection = new Map([[key("b"), new Set(["b/1"])], [key("c"), "ALL"]]);
  assert.deepEqual(novelsToOpen(novels, new Set([key("a"), key("gone")]), selection).map((n) => n.novelUrl), ["a", "b"]);
});

test("every Downloads string is translated in all 18 languages", () => {
  const keys = Object.keys(en).filter((k) => k.startsWith("downloads."));
  assert.ok(keys.length > 10);
  const files = readdirSync(new URL("../src/i18n/locales", import.meta.url)).filter((f) => f.endsWith(".json"));
  assert.equal(files.length, 18);
  for (const file of files) {
    const catalog = JSON.parse(readFileSync(new URL(`../src/i18n/locales/${file}`, import.meta.url), "utf8"));
    assert.deepEqual(keys.filter((k) => !catalog[k]), [], file);
  }
});
