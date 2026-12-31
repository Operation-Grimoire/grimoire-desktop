import assert from "node:assert/strict";
import { currentHooks, find, mount, reactShim, textOf } from "./componentHarness.mjs";
import { readFileSync } from "node:fs";
import { after, before, test } from "node:test";
import { createServer } from "vite";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

let speech = null;
let server;
let ReaderView;
let rpcs = [];
const globals = ["window", "document", "localStorage", "ResizeObserver", "requestAnimationFrame", "cancelAnimationFrame"];
const saved = globals.map((name) => [name, Object.getOwnPropertyDescriptor(globalThis, name)]);

before(async () => {
  globalThis.__componentTestHooks = currentHooks;
  const events = { addEventListener() {}, removeEventListener() {} };
  const define = (name, value) => Object.defineProperty(globalThis, name, { value, configurable: true, writable: true });
  define("window", {
    ...events,
    dispatchEvent() {},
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
  delete globalThis.__componentTestHooks;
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
    chapterSession: "session-a",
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
  const blocks = state.pages.map((page, i) => ({
    offsetTop: 100 + i * 40,
    offsetHeight: 24,
    dataset: { ordinal: String(page.ordinal), blockKind: page.kind },
    scrollIntoView() {},
  }));
  const listeners = {};
  const page = {
    scrollTop: 0, scrollHeight, clientHeight: 800, children: [{}],
    focus() {},
    getBoundingClientRect: () => ({ top: 0, bottom: 800, height: 800 }),
    addEventListener: (type, run) => { listeners[type] = run; },
    removeEventListener: (type) => { delete listeners[type]; },
    querySelectorAll: (selector) => (selector.endsWith("img") ? images : blocks),
    querySelector: (selector) => {
      const m = /^\[data-ordinal="(\d+)"\]$/.exec(selector);
      return m ? (blocks.find((b) => b.dataset.ordinal === m[1]) ?? null) : null;
    },
  };
  let tree;
  const props = { state, coverBaseUrl: null, appDark: false, onChapterSwitchStart() {}, onChapterSwitchFail() {} };
  const view = mount(ReaderView, props, (rendered) => {
    tree = rendered;
    const surface = find(rendered, (el) => el.props?.onScroll);
    if (surface) surface.props.ref.current = page;
  }, () => speech);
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
    async settle(ms = 600) {
      const steps = Math.max(1, Math.ceil(ms / 50));
      for (let i = 0; i < steps; i++) {
        t.mock.timers.tick(50);
        for (let j = 0; j < 5; j++) await Promise.resolve();
      }
      view.render();
    },
    unmount: () => view.unmount(),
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
  assert.match(arrow.slice(0, arrow.indexOf("};")), /rpc\("readNext", \{ chapterSession: stateRef\.current\?\.chapterSession \}\)/);
  assert.doesNotMatch(app, /markCurrentChapterRead|markChaptersRead/);
  assert.match(app, /switchingChapter && state\?\.view === "BOOK" && state\?\.busy/);
});

for (const markAsReadStrategy of ["PERCENT", "PARAGRAPHS_FROM_END", "AT_END"]) {
  test(`a chapter that fits on screen writes nothing on open, marks read once, and finishes after 3s on leave (${markAsReadStrategy})`, async (t) => {
    const state = readerState();
    const reader = openReader(t, { ...state, readerSettings: { ...state.readerSettings, markAsReadStrategy } });
    await reader.settle();
    // Opening writes nothing and starts at 0%, while bottom-of-screen auto-mark-as-read still runs.
    assert.equal(reader.percent(), "0%");
    const chapter = { chapterSession: "session-a", sourceId: "1", novelUrl: "/story", chapterUrl: "/c/1" };
    assert.deepEqual(reader.sent("markCurrentChapterRead"), [chapter]);
    assert.deepEqual(reader.sent("position"), []);

    // After 3 seconds wholly visible in front, it reaches 100% and writes End when leaving.
    await reader.settle(3100);
    assert.equal(reader.percent(), "100%");
    assert.deepEqual(reader.sent("position"), []);
    reader.unmount();
    assert.deepEqual(reader.sent("position"), [
      { ...chapter, paragraph: 2, offset: 0, progress: 1, top: { kind: "end" }, recording: true, userInitiated: false, final: true },
    ]);
    assert.equal(reader.sent("markCurrentChapterRead").length, 1);
  });
}

test("leaving a one-screen chapter before 3 seconds writes no reading place", async (t) => {
  const reader = openReader(t, readerState());
  await reader.settle(1500);
  assert.equal(reader.percent(), "0%");
  reader.unmount();
  assert.deepEqual(reader.sent("position"), []);
});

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

test("a private scroll is discarded when history resumes and only later scrolling is saved", async (t) => {
  const state = { ...readerState(), historyRecording: false };
  const reader = openReader(t, state, { scrollHeight: 5800 });
  await reader.settle();
  reader.page.scrollTop = 2500;
  reader.find((el) => el.props?.onScroll).props.onScroll();
  // Incognito ends before the place is saved.
  reader.show({ ...state, historyRecording: true });
  await reader.settle();
  assert.deepEqual(reader.sent("position"), []);
  assert.deepEqual(reader.sent("markCurrentChapterRead"), []);
  reader.page.scrollTop = 2700;
  reader.find((el) => el.props?.onScroll).props.onScroll();
  await reader.settle();
  assert.deepEqual(reader.sent("position").map((p) => p.recording), [true]);
});

test("a one-screen chapter in Incognito never sends automatic completion or a place", async (t) => {
  const reader = openReader(t, { ...readerState(), historyRecording: false });
  await reader.settle(4000);
  reader.unmount();
  assert.deepEqual(reader.sent("position"), []);
  assert.deepEqual(reader.sent("markCurrentChapterRead"), []);
});

test("layout after leaving Incognito cannot complete a private chapter, but a new scroll can", async (t) => {
  const state = readerState();
  const reader = openReader(t, { ...state, historyRecording: false });
  await reader.settle();
  reader.show(state);
  reader.resize();
  await reader.settle(4000);
  assert.deepEqual(reader.sent("markCurrentChapterRead"), []);
  reader.page.scrollHeight = 5800;
  reader.page.scrollTop = 5000;
  reader.find((el) => el.props?.onScroll).props.onScroll();
  await reader.settle();
  assert.deepEqual(reader.sent("markCurrentChapterRead").map((p) => p.afterScroll), [true]);
  assert.equal(reader.sent("position")[0].progress, 1);
});

test("leaving Incognito in the reader does not add the private book to browsing history", async (t) => {
  const { useBrowsingRecorder } = await server.ssrLoadModule("/src/utils/browsingHistory.ts");
  const writes = t.mock.method(localStorage, "setItem");
  const book = readerState({ view: "BOOK", bookOrigin: "BROWSE" });
  const view = mount(useBrowsingRecorder, { ...book, historyRecording: false });
  view.render({ ...book, view: "READER", historyRecording: false });
  view.render({ ...book, view: "READER" });
  view.render(book);
  assert.equal(writes.mock.callCount(), 0);
  view.render({ ...book, view: "BROWSE", book: null });
  view.render(book);
  assert.equal(writes.mock.callCount(), 1);
  view.unmount();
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
  assert.equal(reader.percent(), "0%");
  assert.equal(reader.sent("markCurrentChapterRead").length, 1);
  await reader.settle(3100);
  assert.equal(reader.percent(), "100%");
});

test("a broken illustration does not hold back a short chapter with text", async (t) => {
  const pages = [paragraph("A note.", 0), { ordinal: 1, kind: "image", url: "https://img.test/1.png" }];
  const reader = openReader(t, readerState({ pages }), { images: [image({ complete: true })] });
  await reader.settle();
  assert.equal(reader.percent(), "0%");
  assert.equal(reader.sent("markCurrentChapterRead").length, 1);
  await reader.settle(3100);
  assert.equal(reader.percent(), "100%");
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

test("read-aloud shows its spoken place and writes no scroll position in a chapter that fits on screen", async (t) => {
  const speaking = { open: true, phase: "playing", index: 1, chapter: { url: "/c/1", utterances: [{ ordinal: 0, letter: 0 }, { ordinal: 1, letter: 0 }] } };
  const reader = openReader(t, readerState(), { speaking });
  await reader.settle(3500);
  // "First." (6) / ("First." 6 + "Second." 7 + "Third." 6 = 19) = 31%
  assert.equal(reader.percent(), "31%");
  assert.deepEqual(reader.sent("position"), []);
});

test("a saved position that could not be restored is kept when the chapter fits on screen", async (t) => {
  const reader = openReader(t, readerState({ positionNotice: "Saved reading position is invalid. It has been retained." }));
  await reader.settle(3500);
  assert.equal(reader.percent(), "0%");
  reader.unmount();
  assert.deepEqual(reader.sent("position"), []);
});

test("quiet reading-place offers render without a modal and invoke accept or dismiss RPCs", async (t) => {
  const further = openReader(t, readerState({ placeOffer: { kind: "further", fraction: 0.8, percent: 80 } }), { scrollHeight: 5800 });
  const banner = further.find((el) => el.props?.["data-place-offer"] === "further");
  assert.ok(banner);
  assert.match(textOf(banner), /You were further on another device \(80%\)/);
  const goThere = find(banner, (el) => el.type === "button" && textOf(el) === "Go there");
  assert.ok(goThere);
  goThere.props.onClick();
  assert.equal(further.sent("acceptPlaceOffer").length, 1);
  const dismiss = find(banner, (el) => el.props?.label === "Dismiss");
  assert.ok(dismiss);
  dismiss.props.onClick();
  assert.equal(further.sent("dismissPlaceOffer").length, 1);
  further.unmount();
  t.mock.timers.reset();

  const finished = openReader(t, readerState({ placeOffer: { kind: "finished", hasNext: true, isImmediateNext: true } }), { scrollHeight: 5800 });
  const finBanner = finished.find((el) => el.props?.["data-place-offer"] === "finished");
  assert.ok(finBanner);
  assert.match(textOf(finBanner), /You finished this chapter on another device/);
  const nextBtn = find(finBanner, (el) => el.type === "button" && textOf(el) === "Next chapter");
  assert.ok(nextBtn);
  nextBtn.props.onClick();
  assert.equal(finished.sent("acceptPlaceOffer").length, 1);
  finished.unmount();
  t.mock.timers.reset();

  // When the Continue target is beyond current + 1, label the offer button "Continue".
  const finishedSkip = openReader(t, readerState({ placeOffer: { kind: "finished", hasNext: true, isImmediateNext: false } }), { scrollHeight: 5800 });
  const skipBanner = finishedSkip.find((el) => el.props?.["data-place-offer"] === "finished");
  assert.ok(skipBanner);
  assert.equal(find(skipBanner, (el) => el.type === "button" && textOf(el) === "Next chapter"), null);
  const continueBtn = find(skipBanner, (el) => el.type === "button" && textOf(el) === "Continue");
  assert.ok(continueBtn);
  continueBtn.props.onClick();
  assert.equal(finishedSkip.sent("acceptPlaceOffer").length, 1);
  finishedSkip.unmount();
  t.mock.timers.reset();

  // Last chapter finished elsewhere hides the Next chapter / Continue button cleanly.
  const lastFinished = openReader(t, readerState({ placeOffer: { kind: "finished", hasNext: false } }), { scrollHeight: 5800 });
  const lastBanner = lastFinished.find((el) => el.props?.["data-place-offer"] === "finished");
  assert.ok(lastBanner);
  assert.equal(find(lastBanner, (el) => el.type === "button" && (textOf(el) === "Next chapter" || textOf(el) === "Continue")), null);
  lastFinished.unmount();
  t.mock.timers.reset();

  const opened = openReader(t, readerState({ placeOffer: { kind: "opened" } }), { scrollHeight: 5800 });
  const openBanner = opened.find((el) => el.props?.["data-place-offer"] === "opened");
  assert.ok(openBanner);
  assert.match(textOf(openBanner), /Opened at your place from another device/);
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

test("switching chapters without unmounting never flushes chapter A's place under chapter B", async (t) => {
  const chA = { url: "/c/1", name: "Chapter 1", chapterNumber: 1, uploadDate: 0, locked: false, downloaded: true, read: false };
  const chB = { url: "/c/2", name: "Chapter 2", chapterNumber: 2, uploadDate: 0, locked: false, downloaded: true, read: false };
  const pagesA = [paragraph("Alpha one", 0), paragraph("Alpha two", 1)];
  const pagesB = [paragraph("Beta one", 0), paragraph("Beta two", 1)];
  const stateA = readerState({
    book: { ...readerState().book, chapters: [chA, chB] },
    chapter: chA,
    pages: pagesA,
  });
  const reader = openReader(t, stateA, { scrollHeight: 5800 });
  await reader.settle(200);
  // Scroll chapter A to the very bottom (100% / end), then let debounce fire.
  reader.page.scrollTop = 5000;
  reader.find((el) => el.props?.onScroll).props.onScroll();
  await reader.settle(250);
  assert.ok(reader.sent("position").some((p) => p.chapterUrl === chA.url));

  // Switch ReaderView directly to chapter B without unmounting (simulating a conflated fast transition).
  const stateB = readerState({
    book: { ...readerState().book, chapters: [chA, chB] },
    chapter: chB,
    chapterSession: "session-b",
    pages: pagesB,
  });
  reader.show(stateB);

  const sentForB = reader.sent("position").filter((p) => p.chapterUrl === chB.url);
  assert.equal(sentForB.length, 0, "chapter A's position must never be sent under chapter B's URL");
  const sentForA = reader.sent("position").filter((p) => p.chapterUrl === chA.url && p.final);
  assert.equal(sentForA[0]?.chapterSession, "session-a");
  assert.equal(sentForA.length, 1, "chapter A flushes its final place under chapter A's URL");
  reader.unmount();
  t.mock.timers.reset();

  // One-screen chapter A -> B transition without unmounting also flushes A under A, never B.
  const shortA = openReader(t, readerState({
    book: { ...readerState().book, chapters: [chA, chB] },
    chapter: chA,
    pages: [paragraph("Short A", 0)],
  }), { scrollHeight: 400 });
  await shortA.settle(3500);
  shortA.show(stateB);
  assert.equal(shortA.sent("position").filter((p) => p.chapterUrl === chB.url).length, 0);
  assert.equal(shortA.sent("position").filter((p) => p.chapterUrl === chA.url && p.final && p.progress === 1).length, 1);
  shortA.unmount();
});

test("leaving after read-aloud advances never flushes an earlier manual scroll over the voice place", async (t) => {
  const ch = { url: "/c/1", name: "Chapter 1", chapterNumber: 1, uploadDate: 0, locked: false, downloaded: true, read: false };
  const pages = [
    paragraph("First paragraph text.", 0),
    paragraph("Second paragraph text.", 1),
    paragraph("Third paragraph text.", 2),
    paragraph("Fourth paragraph text.", 3),
  ];
  const state = readerState({ book: { ...readerState().book, chapters: [ch] }, chapter: ch, pages });
  const reader = openReader(t, state, { scrollHeight: 5800 });
  await reader.settle(200);

  // 1) User manually scrolls near the top -> debounced save sends final=false.
  reader.page.scrollTop = 120;
  reader.find((el) => el.props?.onScroll).props.onScroll();
  await reader.settle(250);
  const manualCount = reader.sent("position").length;
  assert.equal(manualCount, 1);
  assert.equal(reader.sent("position")[0].final, false);

  // 2) Read-aloud plays forward to paragraph 3.
  speech = {
    open: true,
    phase: "playing",
    index: 3,
    chapter: {
      url: ch.url,
      utterances: pages.map((p, i) => ({ ordinal: p.ordinal, letter: 0, text: p.text })),
    },
  };
  reader.show(state);
  await reader.settle(100);

  // 3) User pauses read-aloud, a layout resize fires (must NOT re-pin back to opening 0%), and leaves -> must NOT flush stale scroll!
  speech = { ...speech, phase: "paused" };
  reader.show(state);
  reader.resize();
  await reader.settle(150);
  assert.notEqual(reader.percent(), "0%", "pausing read-aloud and resizing must not re-pin back to opening 0%");
  reader.unmount();
  assert.equal(
    reader.sent("position").length,
    manualCount,
    "stale manual scroll must not overwrite the further read-aloud place on leave",
  );
});

test("unbroken strings wrap inside the reading column", (t) => {
  const reader = openReader(t, readerState({ pages: [paragraph("=".repeat(200), 0)] }));
  assert.match(reader.find((el) => el.type === "article").props.className, /\breader-prose\b/);
  assert.match(read("src/index.css"), /\.reader-prose \{[^}]*overflow-wrap: anywhere;/);
});

test("a Read aloud utterance started in Incognito cannot save a late completion", async (t) => {
  let utterance;
  rpcs = [];
  window.speechSynthesis = { getVoices: () => [], speak: (value) => { utterance = value; } };
  globalThis.SpeechSynthesisUtterance = class {};
  t.after(() => {
    delete window.speechSynthesis;
    delete globalThis.SpeechSynthesisUtterance;
  });
  // Load the runtime with a voice available, independently of ReaderView's default test window.
  const { readAloud, useReadAloudSync } = await server.ssrLoadModule("/src/utils/readAloudRuntime.ts?privatePlayback");
  const state = readerState({ pages: [paragraph("One sentence.", 0)], offline: true });
  const view = mount((s) => useReadAloudSync(s, null, () => {}, () => {}), { ...state, historyRecording: false });
  readAloud.play();
  assert.ok(utterance);
  view.render(state);
  utterance.onend();
  await new Promise((resolve) => setImmediate(resolve));
  assert.deepEqual(rpcs, []);
  readAloud.play();
  utterance.onend();
  await new Promise((resolve) => setImmediate(resolve));
  assert.deepEqual(rpcs.map(([method]) => method), ["position", "markCurrentChapterRead", "position"]);
  readAloud.close();
  view.unmount();
});
