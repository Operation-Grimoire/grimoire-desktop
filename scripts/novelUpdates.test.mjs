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
  assert.equal(formatRating(4.1, 2345), "4.1 / 5 (2,345 votes)");
  assert.equal(formatRating(4, 1), "4.0 / 5 (1 vote)");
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
    ["Year", "2015"],
    ["Status in origin", "412 WN Chapters"],
    ["Licensed", "No"],
    ["Original publisher", "Syosetu, Hifumi"],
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
    assert.equal(formatRating(4.1, 2345), "4,1 / 5 (2.345 Stimmen)");
    assert.equal(formatRating(4, 1), "4,0 / 5 (1 Stimme)");
    const facts = seriesFacts({
      type: null, language: null, authors: [], artists: [], year: "2015", status: null, releaseFrequency: null,
      licensed: false, completelyTranslated: null, originalPublishers: [], englishPublishers: [], readingListCount: 30657,
    });
    assert.deepEqual(facts, [["Jahr", "2015"], ["Lizenziert", "Nein"], ["Reading lists", "30.657"]]);
  } finally {
    setActiveLocale(before);
  }
});

function installMockBrowser() {
  const store = new Map();
  let throwOnSet = false;
  const listeners = new Map();
  const prevStorage = globalThis.localStorage;
  const prevWindow = globalThis.window;
  const prevDocument = globalThis.document;
  const prevCustomEvent = globalThis.CustomEvent;

  const eventBus = {
    addEventListener: (type, fn) => {
      if (!listeners.has(type)) listeners.set(type, new Set());
      listeners.get(type).add(fn);
    },
    removeEventListener: (type, fn) => {
      listeners.get(type)?.delete(fn);
    },
    dispatchEvent: (ev) => {
      for (const fn of [...(listeners.get(ev.type) ?? [])]) fn(ev);
      return true;
    },
  };

  let nextCbId = 1;
  const tauriCallbacks = new Map();
  const eventListeners = new Map();
  const rpcs = [];

  const tauriInternals = {
    metadata: { currentWindow: { label: "main" }, currentWebview: { label: "main" } },
    transformCallback: (cb, once) => {
      const id = nextCbId++;
      tauriCallbacks.set(id, { cb, once });
      return id;
    },
    unregisterCallback: (id) => tauriCallbacks.delete(id),
    convertFileSrc: (p) => p,
    invoke: async (cmd, args) => {
      if (cmd === "rpc_call") {
        rpcs.push({ method: args?.method, params: args?.params ?? {} });
        return null;
      }
      if (cmd === "plugin:event|listen") {
        const eventName = args?.event;
        const handlerId = args?.handler;
        if (!eventListeners.has(eventName)) eventListeners.set(eventName, new Set());
        eventListeners.get(eventName).add(handlerId);
        return handlerId;
      }
      if (cmd === "plugin:event|unlisten") {
        eventListeners.get(args?.event)?.delete(args?.eventId);
        return null;
      }
      if (cmd === "get_initial_state") {
        return { generation: 1, ready: true, coverBaseUrl: null, hostApi: "1.0", state: null, startupError: null };
      }
      if (cmd === "get_app_version") return { version: "0.1.0", canUpdate: false };
      if (cmd === "take_repo_link") return null;
      return null;
    },
  };

  globalThis.localStorage = {
    getItem: (k) => (store.has(k) ? store.get(k) : null),
    setItem: (k, v) => {
      if (throwOnSet) throw new Error("QuotaExceededError");
      store.set(k, String(v));
    },
    removeItem: (k) => { store.delete(k); },
    clear: () => { store.clear(); },
  };
  globalThis.document = {
    documentElement: { dataset: {} },
    querySelector: () => null,
    addEventListener: () => {},
    removeEventListener: () => {},
  };
  globalThis.window = {
    ...eventBus,
    matchMedia: () => ({ matches: false, addEventListener: () => {}, removeEventListener: () => {} }),
    setTimeout,
    clearTimeout,
    __TAURI_INTERNALS__: tauriInternals,
    __TAURI_EVENT_PLUGIN_INTERNALS__: { unregisterListener: () => {} },
  };
  if (typeof globalThis.CustomEvent === "undefined") {
    globalThis.CustomEvent = class CustomEvent {
      constructor(type, init = {}) {
        this.type = type;
        this.detail = init.detail;
      }
    };
  }

  return {
    store,
    rpcs,
    setThrowOnSet: (v) => { throwOnSet = v; },
    emitTauriEvent: (eventName, payload) => {
      for (const id of [...(eventListeners.get(eventName) ?? [])]) {
        const entry = tauriCallbacks.get(id);
        if (entry) entry.cb({ event: eventName, id, payload });
      }
    },
    restore: () => {
      if (prevStorage === undefined) delete globalThis.localStorage;
      else globalThis.localStorage = prevStorage;
      if (prevWindow === undefined) delete globalThis.window;
      else globalThis.window = prevWindow;
      if (prevDocument === undefined) delete globalThis.document;
      else globalThis.document = prevDocument;
      if (prevCustomEvent === undefined) delete globalThis.CustomEvent;
      else globalThis.CustomEvent = prevCustomEvent;
    },
  };
}

/**
 * Lightweight hook runner so Node tests can mount real function components, flush their
 * useEffect hooks, re-render on state/event updates, and invoke element callbacks directly.
 */
function createHookServerPlugin() {
  let active = null;
  globalThis.__TEST_REACT_HOOKS__ = {
    get active() { return active; },
  };
  const virtualName = "virtual:test-react-shim";
  const virtualId = "\0test-react-shim";
  const plugin = {
    name: "test-react-hooks",
    enforce: "pre",
    resolveId(source) {
      if (source === virtualName) return virtualId;
      return null;
    },
    transform(code, id) {
      if (id.includes("/src/") && !id.includes("node_modules")) {
        const replaced = code.replace(/from\s+["']react["']/g, `from "${virtualName}"`);
        if (replaced !== code) return replaced;
      }
      return null;
    },
    load(id) {
      if (id !== virtualId) return null;
      return `
        import * as RealReact from "react";
        export * from "react";
        export default RealReact;
        const h = () => globalThis.__TEST_REACT_HOOKS__.active;
        export const useState = (init) => h() ? h().useState(init) : RealReact.useState(init);
        export const useEffect = (fn, deps) => h() ? h().useEffect(fn, deps) : RealReact.useEffect(fn, deps);
        export const useLayoutEffect = (fn, deps) => h() ? h().useEffect(fn, deps) : RealReact.useLayoutEffect(fn, deps);
        export const useRef = (init) => h() ? h().useRef(init) : RealReact.useRef(init);
        export const useCallback = (fn, deps) => h() ? h().useCallback(fn, deps) : RealReact.useCallback(fn, deps);
        export const useMemo = (fn, deps) => h() ? h().useMemo(fn, deps) : RealReact.useMemo(fn, deps);
        export const useSyncExternalStore = (subscribe, get) => h() ? get() : RealReact.useSyncExternalStore(subscribe, get);
        export const useContext = (ctx) => h() ? h().useContext(ctx) : RealReact.useContext(ctx);
      `;
    },
  };

  const mountedSet = new Set();
  let batchDepth = 0;

  function act(fn) {
    batchDepth++;
    try {
      fn();
    } finally {
      batchDepth--;
      if (batchDepth === 0) {
        let guard = 0;
        let flushed = true;
        while (flushed && guard++ < 10) {
          flushed = false;
          for (const inst of [...mountedSet]) {
            if (inst.flushIfDirty()) flushed = true;
          }
        }
      }
    }
  }

  function mount(Component, initialProps) {
    let props = initialProps;
    let tree = null;
    const states = [];
    const refs = [];
    const memos = [];
    const effects = [];
    let pendingEffects = [];
    let cleanups = [];
    let dirty = false;

    const sameDeps = (a, b) =>
      a !== undefined && b !== undefined && a.length === b.length && a.every((v, i) => Object.is(v, b[i]));

    function render() {
      let sIdx = 0;
      let rIdx = 0;
      let mIdx = 0;
      let eIdx = 0;
      dirty = false;
      const runner = {
        useState(init) {
          const idx = sIdx++;
          if (!(idx in states)) states[idx] = typeof init === "function" ? init() : init;
          const set = (next) => {
            const val = typeof next === "function" ? next(states[idx]) : next;
            if (!Object.is(val, states[idx])) {
              states[idx] = val;
              dirty = true;
              if (batchDepth === 0) {
                act(() => {});
              }
            }
          };
          return [states[idx], set];
        },
        useRef(init) {
          const idx = rIdx++;
          if (!(idx in refs)) refs[idx] = { current: init };
          return refs[idx];
        },
        useMemo(fn, deps) {
          const idx = mIdx++;
          if (!(idx in memos) || !sameDeps(memos[idx].deps, deps)) {
            memos[idx] = { value: fn(), deps };
          }
          return memos[idx].value;
        },
        useCallback(fn, deps) {
          return runner.useMemo(() => fn, deps);
        },
        useEffect(fn, deps) {
          const idx = eIdx++;
          const prev = effects[idx];
          if (!prev || !sameDeps(prev.deps, deps)) {
            effects[idx] = { fn, deps, cleanup: prev?.cleanup };
            pendingEffects.push(idx);
          }
        },
        useContext(ctx) {
          return ctx._currentValue;
        },
      };
      const prev = active;
      active = runner;
      try {
        tree = Component(props);
      } finally {
        active = prev;
      }
      return tree;
    }

    function flushEffects() {
      const toRun = pendingEffects;
      pendingEffects = [];
      for (const idx of toRun) {
        const entry = effects[idx];
        if (!entry) continue;
        if (typeof entry.cleanup === "function") entry.cleanup();
        entry.cleanup = entry.fn() ?? undefined;
        cleanups[idx] = entry.cleanup;
      }
    }

    const instance = {
      get tree() { return tree; },
      flushIfDirty() {
        if (!dirty && pendingEffects.length === 0) return false;
        if (dirty) render();
        if (pendingEffects.length > 0) flushEffects();
        return true;
      },
      rerender(nextProps) {
        props = nextProps;
        dirty = true;
        act(() => {});
        return tree;
      },
      unmount() {
        mountedSet.delete(instance);
        for (const fn of cleanups) if (typeof fn === "function") fn();
        cleanups = [];
      },
    };

    mountedSet.add(instance);
    dirty = true;
    act(() => {});
    return instance;
  }

  function findElement(node, predicate) {
    if (!node || typeof node !== "object") return null;
    if (Array.isArray(node)) {
      for (const child of node) {
        const found = findElement(child, predicate);
        if (found) return found;
      }
      return null;
    }
    if (predicate(node)) return node;
    return node.props?.children !== undefined ? findElement(node.props.children, predicate) : null;
  }

  return { plugin, mount, act, findElement };
}

test("showNovelUpdates preference defaults to false, handles corrupt JSON and storage failure, and persists across reload", async (t) => {
  const env = installMockBrowser();
  t.after(env.restore);
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { readDesktopPrefs, writeDesktopPrefs } = await server.ssrLoadModule("/src/utils/desktopPrefs.ts");

  assert.equal(readDesktopPrefs().showNovelUpdates, false);

  // Corrupt JSON hits the DEFAULT_PREFS fallback in readDesktopPrefs.
  globalThis.localStorage.setItem("grimoire.desktop-prefs", "{");
  assert.equal(readDesktopPrefs().showNovelUpdates, false);

  // Non-boolean stored values stay OFF.
  globalThis.localStorage.setItem("grimoire.desktop-prefs", JSON.stringify({ showNovelUpdates: "true" }));
  assert.equal(readDesktopPrefs().showNovelUpdates, false);

  // Turning ON persists across a fresh read (simulated reload).
  writeDesktopPrefs({ showNovelUpdates: true });
  assert.equal(readDesktopPrefs().showNovelUpdates, true);
  assert.equal(JSON.parse(globalThis.localStorage.getItem("grimoire.desktop-prefs")).showNovelUpdates, true);

  // Turning OFF persists back to false.
  writeDesktopPrefs({ showNovelUpdates: false });
  assert.equal(readDesktopPrefs().showNovelUpdates, false);

  // If localStorage.setItem fails (unavailable/full), newly mounted views still read the live in-memory preference.
  env.setThrowOnSet(true);
  writeDesktopPrefs({ showNovelUpdates: true });
  assert.equal(readDesktopPrefs().showNovelUpdates, true);
  env.setThrowOnSet(false);
  writeDesktopPrefs({ showNovelUpdates: false });
  assert.equal(readDesktopPrefs().showNovelUpdates, false);
});

test("Sidebar, NovelUpdatesSection, and SettingsView honor showNovelUpdates (default OFF, persists ON)", async (t) => {
  const env = installMockBrowser();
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
    globalSearch: { query: "", pending: 0, skipped: 0, languages: [], results: [] },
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
    h(SettingsView, { state: baseState, appUpdate: {}, resolvedDark: true, onOpenShortcuts: () => {} }),
  );
  assert.match(settingsOff, /aria-label="Show NovelUpdates"[^>]*aria-checked="false"|aria-checked="false"[^>]*aria-label="Show NovelUpdates"/);

  // Enabling showNovelUpdates shows NovelUpdatesSection and flips the Settings switch ON.
  writeDesktopPrefs({ showNovelUpdates: true });
  const sectionOn = wrap(h(NovelUpdatesSection, { state: baseState, book, coverBaseUrl: null }));
  assert.match(sectionOn, /id="nu-section-title"/);
  const settingsOn = wrap(
    h(SettingsView, { state: baseState, appUpdate: {}, resolvedDark: true, onOpenShortcuts: () => {} }),
  );
  // The row's label names the switch by id, not the info button that comes before it.
  const rowId = settingsOn.match(/<label for="([^"]+)"[^>]*>(?:(?!<\/label>).)*Show NovelUpdates/s)?.[1];
  assert.ok(rowId);
  assert.ok(settingsOn.match(/<button[^>]*role="switch"[^>]*>/g).some((b) => b.includes(`id="${rowId}"`) && b.includes('aria-label="Show NovelUpdates"')));
  assert.match(settingsOn, /aria-label="Show NovelUpdates"[^>]*aria-checked="true"|aria-checked="true"[^>]*aria-label="Show NovelUpdates"/);
});

test("SettingsView switch, NovelUpdatesSection autoload effect, and App navigation/redirect effects work end-to-end", async (t) => {
  const env = installMockBrowser();
  const hooks = createHookServerPlugin();
  const server = await createServer({
    plugins: [hooks.plugin],
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  const mounted = [];
  t.after(() => {
    while (mounted.length) mounted.pop().unmount();
    delete globalThis.__TEST_REACT_HOOKS__;
  });
  t.after(env.restore);
  t.after(() => server.close());

  const { readDesktopPrefs, writeDesktopPrefs } = await server.ssrLoadModule("/src/utils/desktopPrefs.ts");
  const { SettingsView } = await server.ssrLoadModule("/src/views/SettingsView.tsx");
  const { SwitchRow } = await server.ssrLoadModule("/src/components/SettingRow.tsx");
  const { NovelUpdatesSection } = await server.ssrLoadModule("/src/components/NovelUpdatesSection.tsx");
  const { Sidebar } = await server.ssrLoadModule("/src/components/Sidebar.tsx");
  const { LibraryView } = await server.ssrLoadModule("/src/views/LibraryView.tsx");
  const { NovelUpdatesView } = await server.ssrLoadModule("/src/views/NovelUpdatesView.tsx");
  const AppModule = await server.ssrLoadModule("/src/App.tsx");

  const makeState = (overrides = {}) => ({
    view: "BOOK",
    bookOrigin: "LIBRARY",
    busy: false,
    offline: false,
    error: null,
    historyRecording: true,
    hasHiddenShelves: false,
    hiddenShelvesUnlocked: false,
    updates: [],
    updateIssues: [],
    globalSearch: { query: "", pending: 0, skipped: 0, languages: [], results: [] },
    library: [],
    history: [],
    extensionRows: [],
    chapterAlerts: [],
    appearance: { themeMode: "DARK", colorTheme: "OCEAN" },
    readerSettings: { colorTheme: null },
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
    ...overrides,
  });
  const book = {
    sourceId: "1",
    novelUrl: "a",
    novel: { title: "The Lantern", url: "a", lang: "en", thumbnailUrl: null, author: null, description: null, status: "ONGOING", genres: [] },
  };

  // 1. SettingsView toggle interaction persists showNovelUpdates false -> true -> false.
  const settings = hooks.mount(SettingsView, {
    state: makeState({ view: "SETTINGS" }),
    appUpdate: {},
    resolvedDark: true,
    onOpenShortcuts: () => {},
  });
  mounted.push(settings);
  const findToggle = () => hooks.findElement(settings.tree, (el) => el.type === SwitchRow && el.props?.title === en["settings.showNovelUpdates"]);
  assert.equal(readDesktopPrefs().showNovelUpdates, false);
  assert.equal(findToggle()?.props.checked, false);
  hooks.act(() => findToggle().props.onChange(true));
  assert.equal(readDesktopPrefs().showNovelUpdates, true);
  assert.equal(findToggle()?.props.checked, true);
  hooks.act(() => findToggle().props.onChange(false));
  assert.equal(readDesktopPrefs().showNovelUpdates, false);
  assert.equal(findToggle()?.props.checked, false);

  // 2. NovelUpdatesSection does NOT call nuLoadBook when mounted with showNovelUpdates=false,
  //    and DOES call nuLoadBook once showNovelUpdates is enabled.
  env.rpcs.length = 0;
  const nuSection = hooks.mount(NovelUpdatesSection, { state: makeState(), book, coverBaseUrl: null });
  mounted.push(nuSection);
  assert.equal(nuSection.tree, null);
  assert.deepEqual(env.rpcs.filter((r) => r.method === "nuLoadBook"), []);

  hooks.act(() => writeDesktopPrefs({ showNovelUpdates: true }));
  assert.notEqual(nuSection.tree, null);
  assert.equal(env.rpcs.filter((r) => r.method === "nuLoadBook").length, 1);
  hooks.act(() => writeDesktopPrefs({ showNovelUpdates: false }));
  nuSection.unmount();

  // 3. AppShell: navigate("NOVEL_UPDATES") sends showLibrary when OFF and showNovelUpdates when ON,
  //    renders neither NovelUpdatesView nor an interactive LibraryView during redirect, and waits
  //    for busy=false before sending showLibrary.
  const appEl = AppModule.default();
  const appShellEl = hooks.findElement(appEl, (el) => typeof el.type === "function" && el.type.name === "AppShell");
  assert.ok(appShellEl, "AppShell component not found inside App");
  const app = hooks.mount(appShellEl.type, {});
  mounted.push(app);

  // Flush the subscribeDaemon Promise chain so daemon://state is registered.
  await new Promise((r) => setImmediate(r));

  // Feed LIBRARY state and exercise Sidebar's onNavigate callback directly.
  env.rpcs.length = 0;
  hooks.act(() => env.emitTauriEvent("daemon://state", makeState({ view: "LIBRARY", busy: false })));
  const sidebarOff = hooks.findElement(app.tree, (el) => el.type === Sidebar);
  assert.ok(sidebarOff, "Sidebar not rendered");
  assert.equal(sidebarOff.props.showNovelUpdates, false);
  assert.ok(hooks.findElement(app.tree, (el) => el.type === LibraryView));
  assert.equal(hooks.findElement(app.tree, (el) => el.type === NovelUpdatesView), null);
  hooks.act(() => sidebarOff.props.onNavigate("NOVEL_UPDATES"));
  assert.deepEqual(env.rpcs.map((r) => r.method), ["showLibrary"]);

  // When enabled, navigate("NOVEL_UPDATES") sends showNovelUpdates and NOVEL_UPDATES renders NovelUpdatesView.
  env.rpcs.length = 0;
  hooks.act(() => {
    writeDesktopPrefs({ showNovelUpdates: true });
    env.emitTauriEvent("daemon://state", makeState({ view: "NOVEL_UPDATES", busy: false }));
  });
  const sidebarOn = hooks.findElement(app.tree, (el) => el.type === Sidebar);
  assert.equal(sidebarOn.props.showNovelUpdates, true);
  assert.ok(hooks.findElement(app.tree, (el) => el.type === NovelUpdatesView));
  assert.equal(hooks.findElement(app.tree, (el) => el.type === LibraryView), null);
  hooks.act(() => sidebarOn.props.onNavigate("NOVEL_UPDATES"));
  assert.deepEqual(env.rpcs.map((r) => r.method), ["showNovelUpdates"]);

  // Turn OFF again, then simulate sidecar publishing NOVEL_UPDATES with busy=true followed by busy=false.
  hooks.act(() => env.emitTauriEvent("daemon://state", makeState({ view: "LIBRARY", busy: false })));
  hooks.act(() => writeDesktopPrefs({ showNovelUpdates: false }));
  env.rpcs.length = 0;
  hooks.act(() => env.emitTauriEvent("daemon://state", makeState({ view: "NOVEL_UPDATES", busy: true })));
  assert.deepEqual(env.rpcs.map((r) => r.method), [], "must wait until sidecar is idle before sending showLibrary");
  assert.equal(hooks.findElement(app.tree, (el) => el.type === NovelUpdatesView), null, "never render NovelUpdatesView while off");
  assert.equal(hooks.findElement(app.tree, (el) => el.type === LibraryView), null, "keep redirect surface noninteractive until daemon reaches LIBRARY");

  hooks.act(() => env.emitTauriEvent("daemon://state", makeState({ view: "NOVEL_UPDATES", busy: false })));
  assert.deepEqual(env.rpcs.map((r) => r.method), ["showLibrary"], "must redirect once sidecar becomes idle");

  // Once daemon transitions to LIBRARY, LibraryView renders and no further redirect is sent.
  env.rpcs.length = 0;
  hooks.act(() => env.emitTauriEvent("daemon://state", makeState({ view: "LIBRARY", busy: false })));
  assert.ok(hooks.findElement(app.tree, (el) => el.type === LibraryView));
  assert.deepEqual(env.rpcs.map((r) => r.method), []);

  // Batched intermediate busy -> idle NOVEL_UPDATES snapshots still redirect cleanly once committed.
  env.rpcs.length = 0;
  hooks.act(() => {
    env.emitTauriEvent("daemon://state", makeState({ view: "NOVEL_UPDATES", busy: true }));
    env.emitTauriEvent("daemon://state", makeState({ view: "NOVEL_UPDATES", busy: false }));
  });
  assert.deepEqual(env.rpcs.map((r) => r.method), ["showLibrary"]);
});

test("BookDetailView conditionally mounts NovelUpdatesSection only when showNovelUpdates is enabled", () => {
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
