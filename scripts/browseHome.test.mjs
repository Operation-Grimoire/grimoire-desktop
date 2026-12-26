import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { en } from "../src/i18n/en.ts";
import { coversPerRow } from "../src/utils/coverRow.ts";
import {
  activePinnedSourceIds,
  filterGlobalSearchResults,
  resolvePinnedResultFilter,
} from "../src/utils/browseResultFilters.ts";
import { findTour } from "../src/utils/guidedTours.ts";
import { addRecentSearch, normalizeRecentSearches, RECENT_SEARCH_LIMIT, removeRecentSearch } from "../src/utils/recentSearches.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

const NEW_KEYS = [
  "browse.pin", "browse.unpin", "browse.recentSearches", "browse.removeSearch", "browse.recentlyViewed", "browse.showAll",
  "browse.showLess", "browse.searchInstalled", "browse.seeAll", "browse.searchFailed", "tours.browse.search.body",
  "tours.browse.sources.body", "tours.browse.pin.body",
];

test("the start page's strings are translated everywhere, in English order", () => {
  const order = Object.keys(en);
  const locales = readdirSync(new URL("../src/i18n/locales", import.meta.url)).filter((f) => f.endsWith(".json"));
  assert.equal(locales.length, 18);
  for (const file of locales) {
    const catalog = JSON.parse(read(`src/i18n/locales/${file}`));
    assert.deepEqual(NEW_KEYS.filter((k) => !catalog[k]?.trim()), [], `${file} is missing strings`);
    for (const [key, name] of [["browse.removeSearch", "{query}"], ["browse.showAll", "{count}"], ["browse.searchFailed", "{sources}"]]) {
      assert.ok(catalog[key].includes(name), `${file}: ${key} drops ${name}`);
    }
    assert.deepEqual(Object.keys(catalog), order.filter((k) => k in catalog), `${file} is out of order`);
  }
});

test("recent searches keep the newest first, without repeats, up to the limit", () => {
  assert.deepEqual(addRecentSearch(["b", "a"], "  c "), ["c", "b", "a"]);
  assert.deepEqual(addRecentSearch(["b", "a"], "A"), ["A", "b"]);
  assert.deepEqual(addRecentSearch(["a"], "   "), ["a"]);
  const many = Array.from({ length: RECENT_SEARCH_LIMIT + 3 }, (_, i) => `q${i}`).reduce(addRecentSearch, []);
  assert.equal(many.length, RECENT_SEARCH_LIMIT);
  assert.equal(many[0], `q${RECENT_SEARCH_LIMIT + 2}`);
  assert.deepEqual(removeRecentSearch(["b", "a"], "B"), ["a"]);
  assert.deepEqual(normalizeRecentSearches(["b", " ", 4, "B", null, "a"]), ["b", "a"]);
  assert.deepEqual(normalizeRecentSearches("b"), []);
});

test("a cover row fills one line at every window size", () => {
  // The page column at a 1280px, 960px and 780px window.
  assert.equal(coversPerRow(912), 7);
  assert.equal(coversPerRow(675), 5);
  assert.equal(coversPerRow(495), 4);
  assert.equal(coversPerRow(0), 2);
});

test("the Browse tour starts at the search and is offered again", () => {
  const tour = findTour("browse");
  assert.equal(tour.version, 2);
  assert.deepEqual(tour.steps.map((s) => s.target), ["browse-search", "browse-sources", "browse-pin", "nav-extensions"]);
});

const source = (sourceId, name, lang, extra = {}) => ({
  sourceId, name, lang, adult: false, web: null, hasSessionCookies: false, pkg: null, configurable: false, ...extra,
});
const novel = (url, title) => ({ url, title, author: null, thumbnailUrl: null });
const web = { baseUrl: "https://a.test", site: "a.test", loginUrl: null, loginSuccessUrl: null };

/** Renders Browse with [state] over a start page with three sources, and [stored] in local storage. */
async function browse(t, tests) {
  const server = await createServer({
    server: { middlewareMode: true, ws: false, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { BrowseView } = await server.ssrLoadModule("/src/views/BrowseView.tsx");
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { ToastProvider } = await server.ssrLoadModule("/src/components/Toast.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");
  const base = {
    view: "BROWSE", busy: false, offline: false, historyRecording: true, library: [], lockedNovels: [], extensionRows: [],
    sources: [source("1", "Inkstone", "en", { web, hasSessionCookies: true }), source("2", "Night Market", "en", { adult: true }), source("3", "Kakuyomu", "ja")],
    browseSource: null, sourceName: null, browseMode: null, browseModes: [], browseQuery: "", browsePage: 0, browseHasMore: false,
    browseFilters: null, novels: [], quickView: null,
    globalSearch: { query: "", pending: 0, skipped: 0, languages: [], results: [] },
  };
  await tests((state = {}, stored = {}) => {
    globalThis.localStorage = { getItem: (k) => (k in stored ? JSON.stringify(stored[k]) : null), setItem() {} };
    try {
      return renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null, h(ToastProvider, null,
        h(BrowseView, { state: { ...base, ...state }, coverBaseUrl: null })))));
    } finally {
      delete globalThis.localStorage;
    }
  });
}

const headings = (html) => [...html.matchAll(/<h[12][^>]*>(.*?)<\/h[12]>/gs)].map((m) => m[1].replace(/<span aria-hidden.*?<\/span>/g, "").replace(/<[^>]+>/g, ""));

test("Browse renders its start page, results and one source", async (t) => {
  await browse(t, async (render) => {
    const viewed = [{ sourceId: "1", novelUrl: "/a", title: "Seen Before", thumbnailUrl: null, openedAt: 1 }];

    const home = render({}, { "grimoire.browsing-history": viewed, "grimoire.desktop-prefs": { pinnedSources: ["3"] } });
    assert.deepEqual(headings(home), ["Browse", "Recently viewed", "Pinned", "English"]);
    assert.ok(home.includes("Seen Before"));
    assert.match(home, /placeholder="Search all sources…"/);
    for (const target of ["browse-search", "browse-sources", "browse-pin"]) {
      assert.equal(home.split(`data-tour="${target}"`).length, 2, `${target} marks one element`);
    }
    // The exceptions are marked; nothing else is.
    assert.equal(home.split(">18+<").length, 2);
    assert.equal(home.split('aria-label="Session active"').length, 2);
    assert.doesNotMatch(home, /bg-primary/, "no filled button before anything is typed");

    // Nothing viewed yet, or incognito: the row is gone, not empty.
    assert.deepEqual(headings(render()), ["Browse", "English", "Japanese (日本語)"]);
    assert.ok(!render({ historyRecording: false }, { "grimoire.browsing-history": viewed }).includes("Seen Before"));

    // A long language is capped until it is opened.
    const many = render({ sources: Array.from({ length: 12 }, (_, i) => source(String(i), `Source ${i}`, "en")) });
    assert.equal(many.split('aria-label="Actions for Source').length - 1, 8);
    assert.ok(many.includes("Show all 12"));

    assert.ok(render({ sources: [] }).includes("Manage extensions"));
    assert.ok(render({ offline: true }).includes("Go online"));

    const results = render({
      globalSearch: {
        query: "story", pending: 0, skipped: 0, languages: [],
        results: [
          { sourceId: "3", name: "Kakuyomu", error: null, novels: [novel("/z", "Zeta Story")] },
          { sourceId: "2", name: "Night Market", error: "The source timed out", novels: [] },
          { sourceId: "1", name: "Inkstone", error: null, novels: Array.from({ length: 9 }, (_, i) => novel(`/${i}`, `Story ${i}`)) },
        ],
      },
    });
    assert.deepEqual(headings(results), ["Browse", "KakuyomuSee all", "InkstoneSee all"], "rows stay in arrival order");
    assert.ok(!results.includes("Story 4"), "a source shows one line of covers");
    assert.match(results, /Couldn’t search Night Market\./);
    assert.ok(results.includes("Try again"));
    assert.ok(!results.includes("The source timed out"));
    // No pinned sources configured -> Pinned display toggle stays hidden.
    assert.doesNotMatch(results, /aria-pressed="[^"]*"[^>]*>Pinned<\/button>/);

    // With one pinned source, global search renders the Pinned display filter chip while defaulting to All.
    const resultsWithPin = render(
      {
        globalSearch: {
          query: "story", pending: 0, skipped: 0, languages: [],
          results: [
            { sourceId: "3", name: "Kakuyomu", error: null, novels: [novel("/z", "Zeta Story")] },
            { sourceId: "2", name: "Night Market", error: "The source timed out", novels: [] },
            { sourceId: "1", name: "Inkstone", error: null, novels: [novel("/a", "Alpha Story")] },
          ],
        },
      },
      { "grimoire.desktop-prefs": { pinnedSources: ["3"] } },
    );
    assert.match(resultsWithPin, /aria-pressed="false"[^>]*>Pinned<\/button>/);
    assert.deepEqual(headings(resultsWithPin), ["Browse", "KakuyomuSee all", "InkstoneSee all"]);

    const open = render({
      browseSource: "1", sourceName: "Inkstone", browseMode: "POPULAR", browseModes: ["POPULAR", "LATEST", "SEARCH"],
      novels: [novel("/p", "Popular One")],
    });
    assert.deepEqual(headings(open), ["Inkstone"]);
    assert.deepEqual([...open.matchAll(/role="radio"[^>]*>([^<]+)</g)].map((m) => m[1]), ["Popular", "Latest"]);
    assert.match(open, /placeholder="Search Inkstone…"/);
    assert.match(open, /data-tour="browse-pin"/);
  });
});

test("a search is remembered only while history is recorded, and never sent while typing", () => {
  const box = read("src/components/BrowseSearchBox.tsx");
  assert.match(box, /const recent = recording \? prefs\.recentSearches : \[\];/);
  assert.match(box, /if \(recording\) updatePrefs\(\{ recentSearches: addRecentSearch\(/);
  const change = box.slice(box.indexOf("const change ="), box.indexOf("const forget ="));
  assert.doesNotMatch(change, /onSearch/);
});

test("global search Pinned filter handles 0 pins, 1 pin, streaming pin/unpin, all errors, duplicate titles, and resets cleanly", () => {
  const sources = [source("1", "Inkstone", "en"), source("2", "Night Market", "en"), source("3", "Kakuyomu", "ja")];
  const dupTitle = "Shared Title";
  const mixedResults = [
    { sourceId: "3", name: "Kakuyomu", error: null, novels: [novel("/same", dupTitle)] },
    { sourceId: "2", name: "Night Market", error: "Timed out", novels: [] },
    { sourceId: "1", name: "Inkstone", error: null, novels: [novel("/same", dupTitle)] },
  ];

  // 0 pins: activePinnedSourceIds is empty (even with stale uninstalled IDs) and filter resets off.
  const noPins = activePinnedSourceIds(sources, ["999"], mixedResults);
  assert.equal(noPins.size, 0);
  assert.equal(resolvePinnedResultFilter("story", "story", noPins.size), false);

  // 1 pin: keeps only the pinned source's row, preserves duplicate titles per source and global failures.
  const onePin = activePinnedSourceIds(sources, ["1"], mixedResults);
  assert.deepEqual([...onePin], ["1"]);
  const filteredOne = filterGlobalSearchResults(mixedResults, {
    pending: 0,
    pinnedOnly: true,
    pinnedSourceIds: onePin,
  });
  assert.deepEqual(filteredOne.found.map((r) => r.sourceId), ["1"]);
  assert.deepEqual(filteredOne.allFound.map((r) => r.sourceId), ["3", "1"], "arrival order preserved");
  assert.deepEqual(filteredOne.failed.map((r) => r.sourceId), ["2"], "global failure summary preserved");

  // Duplicate titles across two pinned sources both remain in arrival order.
  const twoPins = activePinnedSourceIds(sources, ["1", "3"], mixedResults);
  const filteredTwo = filterGlobalSearchResults(mixedResults, {
    pending: 0,
    pinnedOnly: true,
    pinnedSourceIds: twoPins,
  });
  assert.deepEqual(filteredTwo.found.map((r) => [r.sourceId, r.novels[0].title]), [
    ["3", dupTitle],
    ["1", dupTitle],
  ]);

  // Streaming: pinning/unpinning while pending > 0 updates displayed hits immediately and hides failed until done.
  const streamingBeforePin = filterGlobalSearchResults(mixedResults.slice(0, 2), {
    pending: 1,
    pinnedOnly: true,
    pinnedSourceIds: onePin,
  });
  assert.deepEqual(streamingBeforePin.found, []);
  assert.deepEqual(streamingBeforePin.failed, [], "failures stay hidden until streaming finishes");
  const streamingAfterPin = filterGlobalSearchResults(mixedResults.slice(0, 2), {
    pending: 1,
    pinnedOnly: true,
    pinnedSourceIds: activePinnedSourceIds(sources, ["3"], mixedResults.slice(0, 2)),
  });
  assert.deepEqual(streamingAfterPin.found.map((r) => r.sourceId), ["3"]);

  // All errors: found and allFound are empty while all failures stay intact for global retry.
  const allErrors = filterGlobalSearchResults(
    [
      { sourceId: "1", name: "Inkstone", error: "500", novels: [] },
      { sourceId: "2", name: "Night Market", error: "Timeout", novels: [] },
    ],
    { pending: 0, pinnedOnly: true, pinnedSourceIds: onePin },
  );
  assert.deepEqual(allErrors.found, []);
  assert.deepEqual(allErrors.allFound, []);
  assert.deepEqual(allErrors.failed.map((r) => r.sourceId), ["1", "2"]);

  // Reset on query change, clear, or last unpin.
  assert.equal(resolvePinnedResultFilter("story", "story", 1), true);
  assert.equal(resolvePinnedResultFilter("story", "other", 1), false);
  assert.equal(resolvePinnedResultFilter("story", "", 1), false);
  assert.equal(resolvePinnedResultFilter("story", "story", 0), false);
});

test("toggling the Pinned display filter never triggers any RPC", () => {
  const home = read("src/views/BrowseHome.tsx");
  const chipStart = home.indexOf('label={t("browse.pinned")}');
  assert.ok(chipStart > 0);
  const chipBlock = home.slice(chipStart, home.indexOf("/>", chipStart));
  assert.match(chipBlock, /setPinnedQuery/);
  assert.doesNotMatch(chipBlock, /rpc\(|searchAll|retryGlobalSearch/);
});
