import assert from "node:assert/strict";
import { test } from "node:test";
import { bookType, cycleStatus, filterLibrary, inLibraryTab, nextTriState, savedTriState, statusState, totalOf, unreadOf } from "../src/utils/libraryFilters.ts";

let n = 0;
const book = (patch = {}) => ({
  sourceId: "7",
  novelUrl: `/novel/${++n}`,
  novel: { title: `Book ${n}`, author: null, status: "ONGOING" },
  categoryId: null,
  lastReadAt: 0,
  lastUpdated: 0,
  addedAt: 0,
  userRating: null,
  totalChapters: 10,
  downloadedCount: 0,
  readCount: 0,
  unreadCount: 10,
  lockedCount: 0,
  alerts: { notify: false, notifyLocked: false, autoDownload: false },
  ...patch,
});

const defaults = {
  tab: "ALL",
  hiddenCategoryIds: new Set(),
  includeHiddenInAll: false,
  includeLockedInTotals: false,
  unreadOnly: false,
  downloadedOnly: false,
  notify: "ANY",
  autoDownload: "ANY",
  statusInclude: [],
  statusExclude: [],
  type: "ALL",
  source: "ALL",
  ratingMin: 1,
  ratingMax: 10,
  adult: "ANY",
  adultSourceIds: new Set(),
  epubSourceIds: new Set(),
  query: "",
  sort: "TITLE",
  ascending: true,
};
const titles = (list) => list.map((b) => b.novel.title);

test("imported books split into EPUB and TXT", () => {
  const web = book();
  const epub = book({ sourceId: "0", novelUrl: "epub:abc" });
  const txt = book({ sourceId: "0", novelUrl: "txt:def" });
  assert.deepEqual([web, epub, txt].map((b) => bookType(b, new Set())), ["WEB", "EPUB", "TXT"]);
  const all = [web, epub, txt];
  assert.deepEqual(filterLibrary(all, { ...defaults, type: "EPUB" }), [epub]);
  assert.deepEqual(filterLibrary(all, { ...defaults, type: "TXT" }), [txt]);
  assert.deepEqual(filterLibrary(all, { ...defaults, type: "WEB" }), [web]);
});

test("a whole-book source's novels are EPUB, not Web, as on Android", () => {
  const web = book();
  const sourceEpub = book({ sourceId: "8" });
  const txt = book({ sourceId: "0", novelUrl: "txt:def" });
  const epubSourceIds = new Set(["8"]);
  assert.deepEqual([web, sourceEpub, txt].map((b) => bookType(b, epubSourceIds)), ["WEB", "EPUB", "TXT"]);
  const all = [web, sourceEpub, txt];
  assert.deepEqual(filterLibrary(all, { ...defaults, type: "EPUB", epubSourceIds }), [sourceEpub]);
  assert.deepEqual(filterLibrary(all, { ...defaults, type: "WEB", epubSourceIds }), [web]);
});

test("notify, auto-download and 18+ each include or exclude", () => {
  const notify = book({ novel: { title: "A" }, alerts: { notify: true, notifyLocked: false, autoDownload: false } });
  const notifyLocked = book({ novel: { title: "B" }, alerts: { notify: false, notifyLocked: true, autoDownload: false } });
  const auto = book({ novel: { title: "C" }, alerts: { notify: false, notifyLocked: false, autoDownload: true } });
  const adult = book({ novel: { title: "D" }, sourceId: "9" });
  const all = [notify, notifyLocked, auto, adult];
  const only = (patch) => filterLibrary(all, { ...defaults, adultSourceIds: new Set(["9"]), ...patch });
  assert.equal(only({}).length, all.length);
  assert.deepEqual(only({ notify: "INCLUDE" }), [notify, notifyLocked]);
  assert.deepEqual(only({ notify: "EXCLUDE" }), [auto, adult]);
  assert.deepEqual(only({ autoDownload: "INCLUDE" }), [auto]);
  assert.deepEqual(only({ autoDownload: "EXCLUDE" }), [notify, notifyLocked, adult]);
  assert.deepEqual(only({ adult: "INCLUDE" }), [adult]);
  assert.deepEqual(only({ adult: "EXCLUDE" }), [notify, notifyLocked, auto]);
  // They combine: no alerts of any kind, and not 18+.
  assert.deepEqual(only({ notify: "EXCLUDE", autoDownload: "EXCLUDE", adult: "EXCLUDE" }), []);
  // A book whose alerts were never set has none.
  const bare = book({ alerts: undefined });
  assert.deepEqual(filterLibrary([bare], { ...defaults, notify: "EXCLUDE", autoDownload: "EXCLUDE" }), [bare]);
});

test("locked chapters count toward totals only when included", () => {
  const counts = { totalChapters: 10, lockedCount: 4, unreadCount: 2 };
  assert.equal(totalOf(counts, false), 6);
  assert.equal(totalOf(counts, true), 10);
  assert.equal(unreadOf(counts, false), 2);
  assert.equal(unreadOf(counts, true), 6);
  const allRead = book({ unreadCount: 0, lockedCount: 3 });
  assert.deepEqual(filterLibrary([allRead], { ...defaults, unreadOnly: true }), []);
  assert.deepEqual(filterLibrary([allRead], { ...defaults, unreadOnly: true, includeLockedInTotals: true }), [allRead]);
  const fewer = book({ novel: { title: "Fewer" }, totalChapters: 8, lockedCount: 0 });
  const more = book({ novel: { title: "More" }, totalChapters: 10, lockedCount: 4 });
  assert.deepEqual(titles(filterLibrary([fewer, more], { ...defaults, sort: "TOTAL" })), ["More", "Fewer"]);
  assert.deepEqual(
    titles(filterLibrary([fewer, more], { ...defaults, sort: "TOTAL", includeLockedInTotals: true })),
    ["Fewer", "More"],
  );
});

test("tabs: All honours hidden shelves, NONE lists uncategorized books", () => {
  const hidden = new Set([5]);
  assert.equal(inLibraryTab({ categoryId: 5 }, "ALL", hidden, false), false);
  assert.equal(inLibraryTab({ categoryId: 5 }, "ALL", hidden, true), true);
  assert.equal(inLibraryTab({ categoryId: null }, "NONE", hidden, false), true);
  assert.equal(inLibraryTab({ categoryId: 2 }, "NONE", hidden, false), false);
  assert.equal(inLibraryTab({ categoryId: 2 }, 2, hidden, false), true);
});

test("status chips cycle any, include, exclude and back", () => {
  let sets = { include: [], exclude: [] };
  const states = [];
  for (let i = 0; i < 3; i++) {
    sets = cycleStatus("ONGOING", sets.include, sets.exclude);
    states.push(statusState("ONGOING", sets.include, sets.exclude));
  }
  assert.deepEqual(states, ["INCLUDE", "EXCLUDE", "ANY"]);
  assert.deepEqual(sets, { include: [], exclude: [] });
});

test("status include and exclude sets", () => {
  const ongoing = book({ novel: { title: "Ongoing", author: null, status: "ONGOING" } });
  const done = book({ novel: { title: "Done", author: null, status: "COMPLETED" } });
  const unknown = book({ novel: { title: "Unknown", author: null, status: "" } });
  const all = [ongoing, done, unknown];
  assert.deepEqual(titles(filterLibrary(all, { ...defaults, statusInclude: ["ONGOING", "UNKNOWN"] })), ["Ongoing", "Unknown"]);
  assert.deepEqual(titles(filterLibrary(all, { ...defaults, statusExclude: ["COMPLETED"] })), ["Ongoing", "Unknown"]);
  // Exclusion wins when both name a status.
  assert.deepEqual(titles(filterLibrary(all, { ...defaults, statusInclude: ["ONGOING"], statusExclude: ["ONGOING"] })), []);
});

test("a narrowed rating range keeps only rated novels inside it", () => {
  const low = book({ novel: { title: "Low", author: null, status: "ONGOING" }, userRating: 3 });
  const high = book({ novel: { title: "High", author: null, status: "ONGOING" }, userRating: 9 });
  const unrated = book({ novel: { title: "Unrated", author: null, status: "ONGOING" }, userRating: null });
  const all = [low, high, unrated];
  assert.equal(filterLibrary(all, defaults).length, 3);
  assert.deepEqual(titles(filterLibrary(all, { ...defaults, ratingMin: 8 })), ["High"]);
  assert.deepEqual(titles(filterLibrary(all, { ...defaults, ratingMax: 5 })), ["Low"]);
  assert.deepEqual(titles(filterLibrary(all, { ...defaults, ratingMin: 3, ratingMax: 9 })), ["High", "Low"]);
});

test("tri-state filters cycle, and older saves keep their meaning", () => {
  assert.deepEqual(["ANY", "INCLUDE", "EXCLUDE"].map(nextTriState), ["INCLUDE", "EXCLUDE", "ANY"]);
  assert.equal(savedTriState("EXCLUDE", "INCLUDE"), "EXCLUDE");
  assert.equal(savedTriState(undefined, "INCLUDE"), "INCLUDE");
  assert.equal(savedTriState("bogus"), "ANY");
});
