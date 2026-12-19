import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { en } from "../src/i18n/en.ts";
import {
  bookInfoFor,
  filterBookmarks,
  formatRating,
  isBookmarked,
  isNovelUpdatesUrl,
  linkFor,
  linkedNovels,
  resolveVisibleView,
  seriesFacts,
  shouldAutoLoad,
} from "../src/utils/novelUpdates.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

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

test("a linked novel loads its series once, and never offline or when disabled", () => {
  const l = link("1", "a", "x");
  assert.equal(shouldAutoLoad(l, null, false), true);
  assert.equal(shouldAutoLoad(l, null, false, true), true);
  assert.equal(shouldAutoLoad(l, null, false, false), false);
  assert.equal(shouldAutoLoad(l, null, true), false);
  assert.equal(shouldAutoLoad(null, null, false), false);
  assert.equal(shouldAutoLoad(l, { status: "ERROR" }, false), false);
});

test("resolveVisibleView redirects NOVEL_UPDATES to LIBRARY when NovelUpdates is off", () => {
  assert.equal(resolveVisibleView("NOVEL_UPDATES", false), "LIBRARY");
  assert.equal(resolveVisibleView("NOVEL_UPDATES", true), "NOVEL_UPDATES");
  for (const view of ["LIBRARY", "UPDATES", "DOWNLOADS", "BROWSE", "BOOK", "READER", "HISTORY", "EXTENSIONS", "SETTINGS"]) {
    assert.equal(resolveVisibleView(view, false), view);
    assert.equal(resolveVisibleView(view, true), view);
  }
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

function installMockStorage() {
  const store = new Map();
  const prevStorage = globalThis.localStorage;
  const prevWindow = globalThis.window;
  const dispatched = [];
  globalThis.localStorage = {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => { store.set(k, String(v)); },
    removeItem: (k) => { store.delete(k); },
    clear: () => { store.clear(); },
  };
  globalThis.window = {
    dispatchEvent: (ev) => { dispatched.push(ev); return true; },
    addEventListener: () => {},
    removeEventListener: () => {},
  };
  return {
    store,
    dispatched,
    restore: () => {
      if (prevStorage === undefined) delete globalThis.localStorage;
      else globalThis.localStorage = prevStorage;
      if (prevWindow === undefined) delete globalThis.window;
      else globalThis.window = prevWindow;
    },
  };
}

test("showNovelUpdates preference defaults to false, ignores invalid values, and persists across reload", async (t) => {
  const env = installMockStorage();
  t.after(env.restore);
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { readDesktopPrefs, writeDesktopPrefs } = await server.ssrLoadModule("/src/utils/desktopPrefs.ts");

  assert.equal(readDesktopPrefs().showNovelUpdates, false);

  // Corrupt or non-boolean stored values stay OFF.
  globalThis.localStorage.setItem("grimoire.desktop-prefs", JSON.stringify({ showNovelUpdates: "true" }));
  assert.equal(readDesktopPrefs().showNovelUpdates, false);

  // Turning ON persists across a fresh read (simulated reload).
  writeDesktopPrefs({ showNovelUpdates: true });
  assert.equal(readDesktopPrefs().showNovelUpdates, true);
  assert.equal(JSON.parse(globalThis.localStorage.getItem("grimoire.desktop-prefs")).showNovelUpdates, true);

  // Turning OFF persists back to false.
  writeDesktopPrefs({ showNovelUpdates: false });
  assert.equal(readDesktopPrefs().showNovelUpdates, false);
});

test("Sidebar, NovelUpdatesSection, and SettingsView honor showNovelUpdates (default OFF, persists ON)", async (t) => {
  const env = installMockStorage();
  t.after(env.restore);
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { Sidebar } = await server.ssrLoadModule("/src/components/Sidebar.tsx");
  const { NovelUpdatesSection } = await server.ssrLoadModule("/src/components/NovelUpdatesSection.tsx");
  const { SettingsView } = await server.ssrLoadModule("/src/views/SettingsView.tsx");
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n/index.tsx");
  const { ToastProvider } = await server.ssrLoadModule("/src/components/Toast.tsx");
  const { writeDesktopPrefs } = await server.ssrLoadModule("/src/utils/desktopPrefs.ts");

  const baseState = {
    view: "BOOK",
    bookOrigin: "LIBRARY",
    offline: false,
    historyRecording: true,
    updates: [],
    updateIssues: [],
    library: [],
    history: [],
    extensionRows: [],
    appearance: { themeMode: "DARK", colorTheme: "OCEAN" },
    readerSettings: {},
    libraryUpdateSettings: {},
    novelUpdates: {
      tab: "SEARCH",
      search: { query: "", loading: false, searched: false, error: null, results: [] },
      linkSearch: { query: "", loading: false, searched: false, error: null, results: [] },
      series: null,
      bookmarks: [],
      links: [{ sourceId: "1", novelUrl: "a", slug: "lantern", title: "The Lantern", linkedAt: 1 }],
      book: null,
    },
  };
  const book = {
    sourceId: "1",
    novelUrl: "a",
    novel: { title: "The Lantern", url: "a", lang: "en", thumbnailUrl: null, author: null, description: null, status: "ONGOING", genres: [] },
  };
  const wrap = (node) => renderToStaticMarkup(h(I18nProvider, null, h(ToastProvider, null, h(UiProviders, null, node))));

  // Sidebar omits NovelUpdates by default (both omitted and explicit false) in expanded and compact layouts.
  for (const props of [
    { state: baseState, compact: false, appUpdate: {}, activeSection: "LIBRARY" },
    { state: baseState, compact: false, showNovelUpdates: false, appUpdate: {}, activeSection: "LIBRARY" },
    { state: baseState, compact: true, showNovelUpdates: false, appUpdate: {}, activeSection: "LIBRARY" },
  ]) {
    assert.doesNotMatch(wrap(h(Sidebar, props)), /data-tour="nav-novelupdates"/);
  }
  // Sidebar renders NovelUpdates when enabled in both layouts.
  for (const compact of [false, true]) {
    assert.match(
      wrap(h(Sidebar, { state: baseState, compact, showNovelUpdates: true, appUpdate: {}, activeSection: "LIBRARY" })),
      /data-tour="nav-novelupdates"/,
    );
  }

  // NovelUpdatesSection renders nothing when default OFF.
  assert.equal(renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null, h(NovelUpdatesSection, { state: baseState, book, coverBaseUrl: null })))), "");

  // SettingsView renders the Show NovelUpdates switch OFF by default.
  const settingsOff = wrap(
    h(SettingsView, { state: baseState, appUpdate: {}, resolvedDark: true, hostApi: null, onOpenShortcuts: () => {} }),
  );
  assert.match(settingsOff, /aria-label="Show NovelUpdates"[^>]*aria-checked="false"|aria-checked="false"[^>]*aria-label="Show NovelUpdates"/);

  // Enabling showNovelUpdates shows NovelUpdatesSection and flips the Settings switch ON.
  writeDesktopPrefs({ showNovelUpdates: true });
  const sectionOn = wrap(h(NovelUpdatesSection, { state: baseState, book, coverBaseUrl: null }));
  assert.match(sectionOn, /id="nu-section-title"/);
  const settingsOn = wrap(
    h(SettingsView, { state: baseState, appUpdate: {}, resolvedDark: true, hostApi: null, onOpenShortcuts: () => {} }),
  );
  assert.match(settingsOn, /aria-label="Show NovelUpdates"[^>]*aria-checked="true"|aria-checked="true"[^>]*aria-label="Show NovelUpdates"/);
});

test("App and BookDetailView guard NovelUpdates views and auto-fetch when disabled", () => {
  const app = read("src/App.tsx");
  assert.match(app, /resolveVisibleView\(currentView,\s*desktopPrefs\.showNovelUpdates\)\s*!==\s*currentView/);
  assert.match(app, /void rpc\("showLibrary"\)/);
  assert.match(app, /showNovelUpdates=\{desktopPrefs\.showNovelUpdates\}/);
  assert.match(app, /\{visibleView === "NOVEL_UPDATES" && <NovelUpdatesView/);

  const detail = read("src/views/BookDetailView.tsx");
  assert.match(detail, /\{desktopPrefs\.showNovelUpdates && \(\s*<NovelUpdatesSection/);
});

test("Show NovelUpdates settings strings exist and are translated in all 18 locales in en.ts key order", () => {
  const keys = ["settings.showNovelUpdates", "settings.showNovelUpdatesHint"];
  const enKeys = Object.keys(en);
  for (const key of keys) assert.ok(key in en, `${key} missing from en.ts`);
  const locales = readdirSync(new URL("../src/i18n/locales", import.meta.url)).filter((f) => f.endsWith(".json"));
  assert.equal(locales.length, 18);
  for (const file of locales) {
    const catalog = JSON.parse(read(`src/i18n/locales/${file}`));
    for (const key of keys) {
      assert.ok(typeof catalog[key] === "string" && catalog[key].trim().length > 0, `${file} missing ${key}`);
    }
    const catKeys = Object.keys(catalog);
    const positions = catKeys.map((k) => enKeys.indexOf(k));
    assert.deepEqual(positions, [...positions].sort((a, b) => a - b), `${file} keys are not in en.ts order`);
  }
});
