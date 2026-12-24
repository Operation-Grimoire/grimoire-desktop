import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { after, before, test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { findOpener, liveOpener, movedOn } from "../src/components/ui/return-focus.ts";
import { formatChapterNumber, formatCount, formatPercent, formatProgress, percentRead } from "../src/utils/format.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

let server;
let render;
let module;
before(async () => {
  server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  module = (path) => server.ssrLoadModule(path);
  const { UiProviders } = await module("/src/components/ui/providers.tsx");
  const { I18nProvider } = await module("/src/i18n");
  render = (node) => renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null, node)));
});
after(() => server?.close());

test("quantities are grouped, chapter numbers are not, and 100% means nothing is left", () => {
  assert.equal(formatCount(3278, "en"), "3,278");
  assert.equal(formatProgress(7, 1018, "en"), "7/1,018");
  assert.equal(formatChapterNumber(1187, "en"), "1187");
  assert.equal(formatChapterNumber(Math.fround(12.1), "en"), "12.1");
  assert.equal(percentRead(1008, 1009), 99);
  assert.equal(percentRead(1009, 1009), 100);
  assert.equal(percentRead(0, 0), 0);
  assert.equal(formatPercent(42, "en"), "42%");
});

const update = (id, chapterName, over) => ({
  id, sourceId: "7", novelUrl: "/n", chapterUrl: `/c/${id}`, novelTitle: "Novel", thumbnailUrl: null, chapterName, chapterNumber: id,
  foundAt: Date.now(), locked: false, unlocked: false, read: false, downloaded: false, ...over,
});
const updatesState = (updates, over) => ({
  updates, updateIssues: [], library: [{}], lastLibraryUpdate: null, libraryUpdate: null, busy: false, offline: false, ...over,
});

test("the hidden Unread word in Updates is outside the cut-off chapter name, so the page never scrolls sideways", async () => {
  const { UpdatesView } = await module("/src/views/UpdatesView.tsx");
  const html = render(h(UpdatesView, { state: updatesState([update(38, "Fury")]), coverBaseUrl: null }));
  assert.match(html, /class="min-w-0 truncate">Fury<\/span><\/span><span class="sr-only">/);
  // A bare name comes with its number.
  assert.match(html, />38<\/span><span dir="auto"[^>]*>Fury</);
});

test("Updates has one update button, off while the library is empty", async () => {
  const { UpdatesView } = await module("/src/views/UpdatesView.tsx");
  const html = render(h(UpdatesView, { state: updatesState([], { library: [] }), coverBaseUrl: null }));
  const buttons = html.match(/<button[^>]*>/g).filter((b) => /update/i.test(b) || b.includes("disabled"));
  assert.equal(buttons.length, 1);
  assert.match(buttons[0], /aria-disabled="true"/);
});

/** Just enough of an element: a parent, attributes and whether it is still on the page. */
const element = (over = {}) => ({ isConnected: true, focus() {}, id: "", closest: () => null, ...over });

test("a dialog gives the focus back to the button that opened it, or to that of the menu it was chosen from", () => {
  const doc = { body: {}, querySelector: () => null };
  const button = element();
  assert.equal(liveOpener(findOpener(button, doc)), button);
  assert.equal(findOpener(doc.body, doc), null);

  const trigger = element();
  const menu = { id: "menu-1" };
  const item = element({ closest: () => menu });
  const inMenu = { body: {}, querySelector: (selector) => (selector === '[aria-controls="menu-1"]' ? trigger : null) };
  const opener = findOpener(item, inMenu);
  assert.equal(liveOpener(opener), item);
  item.isConnected = false;
  assert.equal(liveOpener(opener), trigger);
  trigger.isConnected = false;
  assert.equal(liveOpener(opener), null);
});

test("a dialog that another one replaced leaves the focus in the new one", () => {
  const button = element();
  const replacement = { contains: () => false };
  assert.equal(movedOn(element({ closest: () => replacement }), button), true);
  // Around the button, it is the window the closed one was opened from.
  assert.equal(movedOn(element({ closest: () => ({ contains: (x) => x === button }) }), button), false);
  assert.equal(movedOn(element(), button), false);
});

test("every dialog gives the focus back, and messages show above all of them", () => {
  for (const path of ["dialog", "alert-dialog"]) assert.match(read(`src/components/ui/${path}.tsx`), /useReturnFocus\(\)/, path);
  const layer = Number(read("src/components/Toast.tsx").match(/data-toast-area[\s\S]*?z-\[(\d+)\]/)[1]);
  const dialogs = ["ui/dialog", "ui/alert-dialog", "ui/sheet"].flatMap((path) =>
    [...read(`src/components/${path}.tsx`).matchAll(/\bz-\[?(\d+)\]?/g)].map((m) => Number(m[1])),
  );
  assert.ok(dialogs.length > 0 && dialogs.every((z) => z < layer), `${layer} over ${dialogs}`);
});

test("a repository error is shown beside its field, not only as a message behind the dialog", () => {
  const view = read("src/views/ExtensionsView.tsx");
  assert.match(view, /id="repo-error" role="alert"/);
  assert.match(view, /aria-describedby=\{[^}]*"repo-error"/);
  assert.match(view, /takeError\(/);
  assert.match(read("src/App.tsx"), /useUntakenError\(state\?\.error \?\? null\)/);
});

test("a long name without spaces wraps in a confirmation", () => {
  const dialog = read("src/components/ui/alert-dialog.tsx");
  assert.equal(dialog.match(/wrap-anywhere/g)?.length, 2, "title and description");
});

test("names keep their own direction but line up with the interface", () => {
  const css = read("src/index.css");
  assert.match(css, /:where\(\[dir="ltr"\]\) :where\(\[dir="auto"\]\) \{\s+text-align: left;/);
  assert.match(css, /:where\(\[dir="rtl"\]\) :where\(\[dir="auto"\]\) \{\s+text-align: right;/);
  assert.match(read("src/views/ReaderView.tsx"), /<ArrowLeft className="rtl:-scale-x-100" \/>/);
});

test("a right-click menu opens at the pointer: its anchor is outside the animated screens", () => {
  const menu = read("src/components/PointerMenu.tsx");
  assert.match(menu, /createPortal\(\s*<DropdownMenuTrigger[\s\S]*?<\/DropdownMenuTrigger>,\s*document\.body,/);
});

test("a failure shown on a screen never names a class", async () => {
  const { userError } = await module("/src/api/client.ts");
  assert.equal(userError("Royal Road returned HTTP 503"), "Royal Road returned HTTP 503");
  for (const raw of ["SocketTimeoutException", "java.lang.NullPointerException: null", "ExceptionInInitializerError"]) {
    assert.equal(userError(raw), "Something went wrong completing that action.");
  }
});
