import assert from "node:assert/strict";
import { test } from "node:test";
import { bookType, filterLibrary, inLibraryTab, totalOf, unreadOf } from "../src/utils/libraryFilters.ts";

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
  notifyOnly: false,
  autoDownloadOnly: false,
  status: "ALL",
  type: "ALL",
  source: "ALL",
  minRating: 0,
  adult: "ANY",
  adultSourceIds: new Set(),
  query: "",
  sort: "TITLE",
  ascending: true,
};
const titles = (list) => list.map((b) => b.novel.title);

test("imported books split into EPUB and TXT", () => {
  const web = book();
  const epub = book({ sourceId: "0", novelUrl: "epub:abc" });
  const txt = book({ sourceId: "0", novelUrl: "txt:def" });
  assert.deepEqual([web, epub, txt].map(bookType), ["WEB", "EPUB", "TXT"]);
  const all = [web, epub, txt];
  assert.deepEqual(filterLibrary(all, { ...defaults, type: "EPUB" }), [epub]);
  assert.deepEqual(filterLibrary(all, { ...defaults, type: "TXT" }), [txt]);
  assert.deepEqual(filterLibrary(all, { ...defaults, type: "WEB" }), [web]);
});

test("notify, auto-download and adult filters", () => {
  const notify = book({ alerts: { notify: true, notifyLocked: false, autoDownload: false } });
  const notifyLocked = book({ alerts: { notify: false, notifyLocked: true, autoDownload: false } });
  const auto = book({ alerts: { notify: false, notifyLocked: false, autoDownload: true } });
  const adult = book({ sourceId: "9" });
  const all = [notify, notifyLocked, auto, adult];
  assert.deepEqual(filterLibrary(all, { ...defaults, notifyOnly: true }), [notify, notifyLocked]);
  assert.deepEqual(filterLibrary(all, { ...defaults, autoDownloadOnly: true }), [auto]);
  const adultSourceIds = new Set(["9"]);
  assert.deepEqual(filterLibrary(all, { ...defaults, adult: "ONLY", adultSourceIds }), [adult]);
  assert.deepEqual(filterLibrary(all, { ...defaults, adult: "HIDE", adultSourceIds }), [notify, notifyLocked, auto]);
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
