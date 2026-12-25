import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { after, before, test } from "node:test";
import { createServer } from "vite";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

/** Runs one component's hooks without a DOM, so a test can press its buttons and drive its effects. */
let hooks = null;
/** What read-aloud reports, or null while it is closed. */
let speech = null;
const reactShim = {
  name: "reader-test-react",
  enforce: "pre",
  resolveId: (source) => (source === "virtual:reader-test-react" ? "\0reader-test-react" : null),
  transform: (code, id) =>
    id.includes("/src/") ? code.replace(/from\s+["']react["']/g, 'from "virtual:reader-test-react"') : null,
  load: (id) =>
    id !== "\0reader-test-react"
      ? null
      : `import * as React from "react";
         export * from "react";
         export default React;
         const h = globalThis.__readerTestHooks;
         ${["useState", "useRef", "useMemo", "useCallback", "useEffect", "useContext", "useSyncExternalStore"]
           .map((name) => `export const ${name} = (...args) => h().${name}(...args);`)
           .join("\n")}`,
};

function mount(Component, props, attach) {
  const slots = [];
  let at = 0;
  let tree = null;
  let effects = [];
  const same = (a, b) => a && b && a.length === b.length && a.every((v, i) => Object.is(v, b[i]));
  const slot = (init) => (slots[at++] ??= init());
  const runner = {
    useState(init) {
      const s = slot(() => ({ value: typeof init === "function" ? init() : init }));
      return [s.value, (next) => { s.value = typeof next === "function" ? next(s.value) : next; }];
    },
    useRef: (init) => slot(() => ({ current: init })),
    useMemo(fn, deps) {
      const s = slot(() => ({}));
      if (!same(s.deps, deps)) Object.assign(s, { value: fn(), deps });
      return s.value;
    },
    useCallback: (fn, deps) => runner.useMemo(() => fn, deps),
    useEffect(fn, deps) {
      const s = slot(() => ({}));
      if (same(s.deps, deps)) return;
      s.deps = deps;
      effects.push(() => { s.cleanup?.(); s.cleanup = fn(); });
    },
    useContext: (context) => context._currentValue,
    useSyncExternalStore: (_subscribe, snapshot) => snapshot() ?? speech,
  };
  const render = (next = props) => {
    props = next;
    at = 0;
    hooks = runner;
    try { tree = Component(props); } finally { hooks = null; }
    attach(tree);
    const run = effects;
    effects = [];
    run.forEach((effect) => effect());
    return tree;
  };
  render();
  return { render, unmount: () => slots.forEach((s) => s.cleanup?.()) };
}

function find(node, matches) {
  if (Array.isArray(node)) {
    for (const child of node) {
      const found = find(child, matches);
      if (found) return found;
    }
    return null;
  }
  if (!node || typeof node !== "object") return null;
  return matches(node) ? node : find(node.props?.children, matches);
}

function textOf(node) {
  if (Array.isArray(node)) return node.map(textOf).join("");
  if (node && typeof node === "object") return textOf(node.props?.children);
  return typeof node === "string" || typeof node === "number" ? String(node) : "";
}

let server;
let ReaderView;
let rpcs = [];
const globals = ["window", "document", "localStorage", "ResizeObserver", "requestAnimationFrame", "cancelAnimationFrame"];
const saved = globals.map((name) => [name, Object.getOwnPropertyDescriptor(globalThis, name)]);

before(async () => {
  globalThis.__readerTestHooks = () => hooks;
  const events = { addEventListener() {}, removeEventListener() {} };
  const define = (name, value) => Object.defineProperty(globalThis, name, { value, configurable: true, writable: true });
  define("window", {
    ...events,
    setTimeout: (...args) => setTimeout(...args),
    clearTimeout: (id) => clearTimeout(id),
    matchMedia: () => ({ matches: false, ...events }),
    __TAURI_INTERNALS__: {
      metadata: { currentWindow: { label: "main" }, currentWebview: { label: "main", windowLabel: "main" } },
      transformCallback: () => 0,
      async invoke(command, args) {
        if (command === "rpc_call") rpcs.push([args.method, args.params]);
        return command.startsWith("plugin:window|is_") ? false : null;
      },
    },
  });
  define("document", { ...events, documentElement: { dataset: {} }, fonts: { ready: Promise.resolve() }, querySelector: () => null });
  define("localStorage", { getItem: () => null, setItem() {}, removeItem() {} });
  define("requestAnimationFrame", (run) => setTimeout(run, 16));
  define("cancelAnimationFrame", (id) => clearTimeout(id));
  server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
    plugins: [reactShim],
  });
  ({ ReaderView } = await server.ssrLoadModule("/src/views/ReaderView.tsx"));
});

after(async () => {
  await server?.close();
  delete globalThis.__readerTestHooks;
  for (const [name, descriptor] of saved) {
    if (descriptor) Object.defineProperty(globalThis, name, descriptor);
    else delete globalThis[name];
  }
});

const paragraph = (text, ordinal) => ({ ordinal, kind: "text", text, html: null });

function readerState(patch = {}) {
  const chapters = [
    { url: "/c/1", name: "One", locked: false, read: false, downloaded: true },
    { url: "/c/2", name: "Two", locked: false, read: false, downloaded: false },
  ];
  return {
    view: "READER",
    busy: false,
    offline: false,
    error: null,
    historyRecording: true,
    positionNotice: null,
    restoreViewport: null,
    sources: [],
    chapter: chapters[0],
    book: { sourceId: "1", novelUrl: "/story", readerTextAlign: "AUTO", readCount: 0, novel: { title: "Story", lang: "en" }, chapters },
    pages: ["First.", "Second.", "Third."].map(paragraph),
    readerSettings: {
      fontSize: 16, lineHeightTimes10: 16, paragraphSpacing: 16, font: "DEFAULT", colorTheme: null, textAlign: "AUTO",
      showChapterPercent: true, showBookPercent: true, grimoireEasterEgg: true, hideInlineImages: false,
      markAsReadStrategy: "PERCENT", markAsReadThreshold: 95, markAsReadParagraphsFromEnd: 3,
    },
    ...patch,
  };
}

/** The reader showing [state] in a window 800px tall, over content [scrollHeight] tall. */
function openReader(t, state, { scrollHeight = 800, images = [], speaking = null } = {}) {
  speech = speaking;
  t.mock.timers.enable({ apis: ["setTimeout"] });
  rpcs = [];
  let resized = () => {};
  Object.defineProperty(globalThis, "ResizeObserver", {
    configurable: true,
    writable: true,
    value: class {
      constructor(run) { resized = run; }
      observe() { resized(); }
      disconnect() { resized = () => {}; }
    },
  });
  const blocks = state.pages.map((page, i) => ({ offsetTop: 100 + i * 40, offsetHeight: 24, dataset: { ordinal: String(page.ordinal) } }));
  const listeners = {};
  const page = {
    scrollTop: 0, scrollHeight, clientHeight: 800, children: [{}],
    focus() {},
    getBoundingClientRect: () => ({ top: 0, bottom: 800 }),
    addEventListener: (type, run) => { listeners[type] = run; },
    removeEventListener: (type) => { delete listeners[type]; },
    querySelectorAll: (selector) => (selector.endsWith("img") ? images : blocks),
    querySelector: () => null,
  };
  let tree;
  const props = { state, coverBaseUrl: null, appDark: false, onChapterSwitchStart() {}, onChapterSwitchFail() {} };
  const view = mount(ReaderView, props, (rendered) => {
    tree = rendered;
    const surface = find(rendered, (el) => el.props?.onScroll);
    if (surface) surface.props.ref.current = page;
  });
  t.after(() => {
    view.unmount();
    speech = null;
  });
  return {
    page,
    resize: () => resized(),
    loaded: () => listeners.load?.(),
    show(next) { view.render({ ...props, state: next }); },
    /** Lets every pending timer and promise run, then draws the result. */
    async settle() {
      for (let i = 0; i < 12; i++) {
        t.mock.timers.tick(50);
        for (let j = 0; j < 5; j++) await Promise.resolve();
      }
      view.render();
    },
    find: (matches) => find(tree, matches),
    percent: () => textOf(find(tree, (el) => el.type === "span" && /%$/.test(textOf(el)))),
    sent: (method) => rpcs.filter(([name]) => name === method).map(([, params]) => params),
  };
}

const image = ({ complete, naturalWidth = 0, top = 200 }) => ({
  complete, naturalWidth, getBoundingClientRect: () => ({ top, bottom: top }),
});

const nextButton = (reader) => reader.find((el) => el.props?.["data-tour"] === "reader-next");

test("Next onto a chapter that is not downloaded keeps the open chapter, unread, while offline", async (t) => {
  const state = readerState({ offline: true });
  const reader = openReader(t, state, { scrollHeight: 5800 });
  await reader.settle();
  assert.equal(nextButton(reader).props.disabled, false);
  nextButton(reader).props.onClick();
  // The engine refuses and leaves its state as it was, with the reason.
  reader.show({ ...state, busy: true });
  reader.show({ ...state, error: "Download this chapter before reading offline" });
  await reader.settle();

  assert.equal(reader.sent("readNext").length, 1);
  assert.deepEqual(reader.sent("markCurrentChapterRead"), []);
  assert.deepEqual(reader.sent("markChaptersRead"), []);
  assert.deepEqual(reader.sent("back"), []);
  assert.equal(textOf(reader.find((el) => el.type === "h1")), "One");
  assert.equal(reader.percent(), "0%");
  assert.equal(nextButton(reader).props.disabled, false);
});

test("the → key asks the engine for the next chapter as the button does, and the loading page waits for it to leave this one", () => {
  const app = read("src/App.tsx");
  const arrow = app.slice(app.indexOf('e.key === "ArrowRight"'));
  assert.match(arrow.slice(0, arrow.indexOf("};")), /rpc\("readNext"\)/);
  assert.doesNotMatch(app, /markCurrentChapterRead|markChaptersRead/);
  assert.match(app, /switchingChapter && state\?\.view === "BOOK" && state\?\.busy/);
});

for (const markAsReadStrategy of ["PERCENT", "PARAGRAPHS_FROM_END", "AT_END"]) {
  test(`a chapter that fits on screen is at 100% and marked read once (${markAsReadStrategy})`, async (t) => {
    const state = readerState();
    const reader = openReader(t, { ...state, readerSettings: { ...state.readerSettings, markAsReadStrategy } });
    await reader.settle();
    assert.equal(reader.percent(), "100%");
    const chapter = { sourceId: "1", novelUrl: "/story", chapterUrl: "/c/1" };
    assert.deepEqual(reader.sent("markCurrentChapterRead"), [chapter]);
    assert.deepEqual(reader.sent("position"), [{ ...chapter, paragraph: 0, offset: 0, progress: 1, recording: true, userInitiated: true }]);

    reader.resize();
    await reader.settle();
    reader.resize();
    await reader.settle();
    assert.equal(reader.sent("markCurrentChapterRead").length, 1);
    assert.equal(reader.sent("position").length, 1);
  });
}

test("a chapter read in incognito only is reported again when it is finished again", async (t) => {
  for (const [patch, reported] of [[{ read: true }, 0], [{ read: true, incognitoRead: true }, 1]]) {
    const state = readerState();
    const book = { ...state.book, chapters: state.book.chapters.map((c, i) => (i === 0 ? { ...c, ...patch } : c)) };
    const reader = openReader(t, { ...state, book });
    await reader.settle();
    assert.equal(reader.sent("markCurrentChapterRead").length, reported);
    t.mock.timers.reset();
  }
});

test("a reading place says whether history was recorded when the reader scrolled there", async (t) => {
  const state = { ...readerState(), historyRecording: false };
  const reader = openReader(t, state, { scrollHeight: 5800 });
  await reader.settle();
  reader.page.scrollTop = 2500;
  reader.find((el) => el.props?.onScroll).props.onScroll();
  // Incognito ends before the place is saved.
  reader.show({ ...state, historyRecording: true });
  await reader.settle();
  assert.deepEqual(reader.sent("position").map((p) => p.recording), [false]);
});

test("a chapter of several screens stays at 0% and unread until it is scrolled", async (t) => {
  const reader = openReader(t, readerState(), { scrollHeight: 5800 });
  await reader.settle();
  assert.equal(reader.percent(), "0%");
  assert.deepEqual(reader.sent("markCurrentChapterRead"), []);
  assert.deepEqual(reader.sent("position"), []);

  reader.page.scrollTop = 5000;
  reader.find((el) => el.props?.onScroll).props.onScroll();
  await reader.settle();
  assert.equal(reader.percent(), "100%");
  assert.equal(reader.sent("markCurrentChapterRead").length, 1);
  assert.equal(reader.sent("position")[0].progress, 1);
});

test("a chapter whose illustration is still loading is not taken for a short one", async (t) => {
  const illustration = image({ complete: false });
  const state = readerState({ pages: [{ ordinal: 0, kind: "image", url: "https://img.test/1.png" }] });
  const reader = openReader(t, state, { images: [illustration] });
  await reader.settle();
  assert.equal(reader.percent(), "0%");
  assert.deepEqual(reader.sent("markCurrentChapterRead"), []);

  // It failed: there was nothing to read.
  illustration.complete = true;
  reader.loaded();
  await reader.settle();
  assert.equal(reader.percent(), "0%");
  assert.deepEqual(reader.sent("markCurrentChapterRead"), []);

  illustration.naturalWidth = 300;
  reader.loaded();
  await reader.settle();
  assert.equal(reader.percent(), "100%");
  assert.equal(reader.sent("markCurrentChapterRead").length, 1);
});

test("a broken illustration does not hold back a short chapter with text", async (t) => {
  const pages = [paragraph("A note.", 0), { ordinal: 1, kind: "image", url: "https://img.test/1.png" }];
  const reader = openReader(t, readerState({ pages }), { images: [image({ complete: true })] });
  await reader.settle();
  assert.equal(reader.percent(), "100%");
  assert.equal(reader.sent("markCurrentChapterRead").length, 1);
});

test("an illustration further down, which loads when scrolled to, does not hold back the chapter", async (t) => {
  const state = readerState();
  const pages = [...state.pages, { ordinal: 3, kind: "image", url: "https://img.test/1.png" }];
  const readerSettings = { ...state.readerSettings, markAsReadStrategy: "PARAGRAPHS_FROM_END" };
  for (const [top, marks] of [[400, 0], [2000, 1]]) {
    const reader = openReader(t, { ...state, pages, readerSettings }, { scrollHeight: 2400, images: [image({ complete: false, top })] });
    await reader.settle();
    assert.equal(reader.sent("markCurrentChapterRead").length, marks, `illustration at ${top}px`);
    t.mock.timers.reset();
  }
});

test("read-aloud saves its own place in a chapter that fits on screen", async (t) => {
  const speaking = { open: true, phase: "playing", index: 1, chapter: { url: "/c/1", utterances: [{ ordinal: 0 }, { ordinal: 1 }] } };
  const reader = openReader(t, readerState(), { speaking });
  await reader.settle();
  assert.equal(reader.percent(), "100%");
  assert.deepEqual(reader.sent("position"), []);
});

test("a saved position that could not be restored is kept when the chapter fits on screen", async (t) => {
  const reader = openReader(t, readerState({ positionNotice: "Saved reading position is invalid. It has been retained." }));
  await reader.settle();
  assert.equal(reader.percent(), "100%");
  assert.deepEqual(reader.sent("position"), []);
});

test("the shimmer keeps the spaces around the word and never asks for focus", (t) => {
  const text = "The ancient grimoire lay open, and two Grimoires lay (grimoire) beside it.";
  const reader = openReader(t, readerState({ pages: [paragraph(text, 0)] }));
  const prose = reader.find((el) => el.props?.["data-ordinal"] === 0);
  assert.equal(textOf(prose), text);
  const word = find(prose, (el) => el.props?.className === "grimoire-word");
  assert.equal(textOf(word), "grimoire");
  assert.equal(word.props.autoFocus, undefined);
  // The page keeps its white space, so none is dropped beside the word.
  assert.match(prose.props.className, /whitespace-pre-line/);
});

test("unbroken strings wrap inside the reading column", (t) => {
  const reader = openReader(t, readerState({ pages: [paragraph("=".repeat(200), 0)] }));
  assert.match(reader.find((el) => el.type === "article").props.className, /\breader-prose\b/);
  assert.match(read("src/index.css"), /\.reader-prose \{[^}]*overflow-wrap: anywhere;/);
});
