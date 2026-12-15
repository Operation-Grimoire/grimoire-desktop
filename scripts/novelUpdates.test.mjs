import assert from "node:assert/strict";
import { test } from "node:test";
import {
  bookInfoFor,
  filterBookmarks,
  formatRating,
  isBookmarked,
  isNovelUpdatesUrl,
  linkFor,
  linkedNovels,
  seriesFacts,
  shouldAutoLoad,
} from "../src/utils/novelUpdates.ts";

const link = (sourceId, novelUrl, slug) => ({ sourceId, novelUrl, slug, title: null, linkedAt: 1 });
const bookmark = (slug, title, addedAt) => ({ slug, url: `https://www.novelupdates.com/series/${slug}/`, title, coverUrl: null, addedAt });

test("a link is found by source and address", () => {
  const links = [link("1", "a", "x"), link("2", "a", "y")];
  assert.equal(linkFor(links, "2", "a")?.slug, "y");
  assert.equal(linkFor(links, "3", "a"), null);
});

test("only this novel's section is shown", () => {
  const info = { sourceId: "1", novelUrl: "a", status: "LOADING", error: null, series: null, candidates: [] };
  assert.equal(bookInfoFor(info, "1", "a"), info);
  assert.equal(bookInfoFor(info, "1", "b"), null);
  assert.equal(bookInfoFor(null, "1", "a"), null);
});

test("a linked novel loads its series once, and never offline", () => {
  const l = link("1", "a", "x");
  assert.equal(shouldAutoLoad(l, null, false), true);
  assert.equal(shouldAutoLoad(l, null, true), false);
  assert.equal(shouldAutoLoad(null, null, false), false);
  assert.equal(shouldAutoLoad(l, { status: "ERROR" }, false), false);
});

test("library novels linked to a series are listed in library order", () => {
  const library = [{ sourceId: "1", novelUrl: "b" }, { sourceId: "1", novelUrl: "a" }, { sourceId: "2", novelUrl: "a" }];
  const links = [link("1", "a", "x"), link("1", "b", "x"), link("2", "a", "other")];
  assert.deepEqual(linkedNovels(links, library, "x").map((b) => b.novelUrl), ["b", "a"]);
  assert.deepEqual(linkedNovels(links, library, "none"), []);
});

test("bookmarks filter by title or slug and sort", () => {
  const list = [bookmark("sea", "Deep Sea", 1), bookmark("sky", "blue Sky", 3), bookmark("moon", "Moon", 2)];
  assert.deepEqual(filterBookmarks(list, "").map((b) => b.slug), ["sky", "moon", "sea"]);
  assert.deepEqual(filterBookmarks(list, "", "ADDED_ASC").map((b) => b.slug), ["sea", "moon", "sky"]);
  assert.deepEqual(filterBookmarks(list, "", "TITLE").map((b) => b.slug), ["sky", "sea", "moon"]);
  assert.deepEqual(filterBookmarks(list, "  SE ").map((b) => b.slug), ["sea"]);
  assert.deepEqual(filterBookmarks(list, "moo").map((b) => b.slug), ["moon"]);
  assert.equal(list[0].slug, "sea", "the stored list is not reordered");
  assert.equal(isBookmarked(list, "moon"), true);
  assert.equal(isBookmarked(list, "sun"), false);
});

test("ratings read like NovelUpdates shows them", () => {
  assert.equal(formatRating(4.1, 2345), "4.1 / 5 · 2,345 votes");
  assert.equal(formatRating(4, 1), "4.0 / 5 · 1 vote");
  assert.equal(formatRating(3.86, null), "3.9 / 5");
  assert.equal(formatRating(null, 10), null);
});

test("series facts leave out what the page did not give", () => {
  const facts = seriesFacts({
    type: "Web Novel (JP)", language: null, authors: ["Densuke"], artists: [], year: "2015", status: "412 WN Chapters",
    releaseFrequency: null, licensed: false, completelyTranslated: null, originalPublishers: ["Syosetu", "Hifumi"],
    englishPublishers: [], readingListCount: 30657,
  });
  assert.deepEqual(facts, [
    ["Type", "Web Novel (JP)"],
    ["Author", "Densuke"],
    ["Year", "2015"],
    ["Status in origin", "412 WN Chapters"],
    ["Licensed", "No"],
    ["Original publisher", "Syosetu · Hifumi"],
    ["Reading lists", "30,657"],
  ]);
});

test("only NovelUpdates https pages are opened", () => {
  assert.equal(isNovelUpdatesUrl("https://www.novelupdates.com/series/x/"), true);
  assert.equal(isNovelUpdatesUrl("https://novelupdates.com/group/y/"), true);
  assert.equal(isNovelUpdatesUrl("http://www.novelupdates.com/series/x/"), false);
  assert.equal(isNovelUpdatesUrl("https://www.novelupdates.com.evil.example/"), false);
  assert.equal(isNovelUpdatesUrl("javascript:alert(1)"), false);
  assert.equal(isNovelUpdatesUrl("not a url"), false);
});

test("ratings and series facts follow the active language", async () => {
  const { getActiveLocale, setActiveLocale } = await import("../src/i18n/runtime.ts");
  const before = getActiveLocale();
  try {
    setActiveLocale({
      locale: "de",
      catalog: { "nu.votes": { one: "{count} Stimme", other: "{count} Stimmen" }, "nu.factYear": "Jahr", "nu.no": "Nein", "nu.factLicensed": "Lizenziert" },
    });
    assert.equal(formatRating(4.1, 2345), "4,1 / 5 · 2.345 Stimmen");
    assert.equal(formatRating(4, 1), "4,0 / 5 · 1 Stimme");
    const facts = seriesFacts({
      type: null, language: null, authors: [], artists: [], year: "2015", status: null, releaseFrequency: null,
      licensed: false, completelyTranslated: null, originalPublishers: [], englishPublishers: [], readingListCount: 30657,
    });
    assert.deepEqual(facts, [["Jahr", "2015"], ["Lizenziert", "Nein"], ["Reading lists", "30.657"]]);
  } finally {
    setActiveLocale(before);
  }
});
