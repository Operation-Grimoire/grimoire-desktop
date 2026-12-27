import assert from "node:assert/strict";
import { test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { availableSourceIds, progressOf } from "../src/utils/libraryFilters.ts";

const counts = (patch) => ({ totalChapters: 0, readCount: 0, unreadCount: 0, lockedCount: 0, ...patch });

test("progress has no value without a chapter to count, so 0/0 never shows", () => {
  assert.equal(progressOf(counts({}), false), null);
  assert.equal(progressOf(counts({}), true), null);
  const allLocked = counts({ totalChapters: 24, lockedCount: 24 });
  assert.equal(progressOf(allLocked, false), null);
  assert.deepEqual(progressOf(allLocked, true), { read: 0, total: 24, percent: 0 });
});

test("progress follows the locked-chapters setting and stops at 100%", () => {
  assert.deepEqual(progressOf(counts({ totalChapters: 3278, readCount: 2085 }), false), { read: 2085, total: 3278, percent: 63 });
  const locked = counts({ totalChapters: 548, readCount: 40, lockedCount: 60 });
  assert.deepEqual(progressOf(locked, false), { read: 40, total: 488, percent: 8 });
  assert.deepEqual(progressOf(locked, true), { read: 40, total: 548, percent: 7 });
  assert.equal(progressOf(counts({ totalChapters: 10, readCount: 10, lockedCount: 2 }), false).percent, 100);
  // One chapter short is not finished.
  assert.equal(progressOf(counts({ totalChapters: 1009, readCount: 1008 }), false).percent, 99);
});

let n = 0;
const book = (title, patch = {}) => {
  const novelUrl = patch.novelUrl ?? `/n/${++n}`;
  const novel = { url: novelUrl, title, lang: "en", thumbnailUrl: null, author: "Author", description: null, status: "ONGOING", genres: [] };
  return {
    sourceId: "77", novelUrl, novel, sourceNovel: novel, overrides: {}, favorite: true, categoryId: null, lastReadAt: 0,
    lastUpdated: 0, addedAt: 0, userRating: null, totalChapters: 0, downloadedCount: 0, readCount: 0, unreadCount: 0,
    lockedCount: 0, alerts: { notify: false, notifyLocked: false, autoDownload: false }, ...patch,
  };
};

/** Every list row's HTML, by title. */
async function listRows(t, library, { prefs = {}, files = {} } = {}) {
  const stored = {
    "grimoire.library-view": JSON.stringify({ viewMode: "LIST", sortBy: "TITLE" }),
    "grimoire.desktop-prefs": JSON.stringify({ appLocale: "en", ...prefs }),
  };
  const before = Object.getOwnPropertyDescriptor(globalThis, "localStorage");
  Object.defineProperty(globalThis, "localStorage", {
    configurable: true,
    value: { getItem: (key) => stored[key] ?? null, setItem() {}, removeItem() {} },
  });
  t.after(() => (before ? Object.defineProperty(globalThis, "localStorage", before) : delete globalThis.localStorage));
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");
  const { LibraryView } = await server.ssrLoadModule("/src/views/LibraryView.tsx");
  const state = {
    library, categories: [], sources: [], history: [], extensionRows: [], libraryUpdate: null, busy: false, offline: false,
    cloud: { email: "reader@example.com", bookLocker: { files } },
  };
  const html = renderToStaticMarkup(
    h(I18nProvider, null, h(UiProviders, null, h(LibraryView, { state, coverBaseUrl: null }))),
  );
  const rows = [...html.matchAll(/<button[^>]*group\/row[\s\S]*?<\/button>/g)].map((m) => m[0]);
  assert.equal(rows.length, library.length);
  return Object.fromEntries(library.map((b) => [b.novel.title, rows.find((row) => row.includes(`title="${b.novel.title}"`))]));
}

/** The fixed-width class of each stat column, in order. */
const columns = (row) => [...row.matchAll(/<span[^>]*? class="([^"]*)"/g)].flatMap((m) => m[1].split(" ").filter((c) => /^w-\d+$/.test(c)));
const text = (row) => row.replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim();

test("list rows keep the same columns whatever values a book has", async (t) => {
  const rows = await listRows(
    t,
    [
      book("Everything", { userRating: 9, downloadedCount: 1187, totalChapters: 3278, readCount: 2085, unreadCount: 1193 }),
      book("Locked", { totalChapters: 548, readCount: 40, unreadCount: 448, lockedCount: 60 }),
      book("Cloud", { sourceId: "0", novelUrl: "epub:a" }),
    ],
    { files: { "epub:a": { local: false, inCloud: true, keptLocal: false } } },
  );
  // Cover, rating, downloaded, progress, percent, unread.
  assert.deepEqual(columns(rows.Everything), ["w-10", "w-10", "w-16", "w-26", "w-10", "w-12"]);
  assert.deepEqual(columns(rows.Locked), columns(rows.Everything));
  assert.deepEqual(columns(rows.Cloud), columns(rows.Everything));

  const everything = text(rows.Everything);
  for (const shown of ["1,187", "2,085 / 3,278", "63%", "1,193"]) assert.ok(everything.includes(shown), `${shown} in ${everything}`);
  assert.match(text(rows.Locked), /Author 60 .*40 \/ 488 8% Unread 448$/);
});

test("a book with no chapters shows no progress, only where it is", async (t) => {
  const rows = await listRows(
    t,
    [book("Cloud", { sourceId: "0", novelUrl: "epub:a" }), book("Unlisted")],
    { files: { "epub:a": { local: false, inCloud: true, keptLocal: false } } },
  );
  assert.equal(text(rows.Cloud), "Cloud Author EPUB Cloud only");
  assert.equal(text(rows.Unlisted), "Unlisted Author");
});

test("a badge turned off in the Display menu drops its column from every row", async (t) => {
  const rows = await listRows(
    t,
    [book("A", { userRating: 9, downloadedCount: 5, totalChapters: 9, unreadCount: 9, lockedCount: 2 }), book("B")],
    { prefs: { showRatingBadge: false, showDownloadedBadge: false, showUnreadBadge: false, showLockedBadge: false } },
  );
  assert.deepEqual(columns(rows.A), ["w-10", "w-26", "w-10"]);
  assert.deepEqual(columns(rows.B), columns(rows.A));
  assert.equal(text(rows.A), "A Author 0/7 read (0%) 0 / 7 0%");
});

test("SourceFilter checkboxes update only the chosen ID while another source is locked", async (t) => {
  // Capture the real callbacks at the Checkbox boundary, without mounting a Radix portal in Node.
  const server = await createServer({
    server: { middlewareMode: true, ws: false, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
    plugins: [{
      name: "capture-source-checkboxes",
      enforce: "pre",
      load(id) {
        if (id.endsWith("/components/ui/checkbox.tsx")) {
          return "export const boxes = []; export function Checkbox(props) { boxes.push(props); return null; }";
        }
      },
    }],
  });
  t.after(() => server.close());
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");
  const { SourceFilter } = await server.ssrLoadModule("/src/views/LibraryView.tsx");
  const { boxes } = await server.ssrLoadModule("/src/components/ui/checkbox.tsx");
  const sources = [{ id: "8", name: "Eight" }, { id: "9", name: "Nine" }];
  let saved = ["7", "8"];
  const setSelection = (update) => { saved = typeof update === "function" ? update(saved) : update; };
  function render() {
    boxes.length = 0;
    const selected = availableSourceIds(saved, sources);
    renderToStaticMarkup(h(I18nProvider, null, h(SourceFilter, { sources, selected, setSelection })));
    return boxes.map((box) => box.checked);
  }

  assert.deepEqual(render(), [true, false]);
  boxes[1].onCheckedChange(true);
  assert.deepEqual(saved, ["7", "8", "9"]);
  assert.deepEqual(render(), [true, true]);
  boxes[0].onCheckedChange(false);
  assert.deepEqual(saved, ["7", "9"]);
  sources.unshift({ id: "7", name: "Seven" });
  assert.deepEqual(render(), [true, false, true]);
});
