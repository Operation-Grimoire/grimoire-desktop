import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { findTour, shownSteps } from "../src/utils/guidedTours.ts";
import { NAV_VIEWS, navOrder, navViewForDigit } from "../src/utils/navOrder.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

const DEFAULT = ["LIBRARY", "UPDATES", "HISTORY", "DOWNLOADS", "BROWSE", "EXTENSIONS", "SETTINGS"];
const WITH_NU = ["LIBRARY", "UPDATES", "HISTORY", "DOWNLOADS", "BROWSE", "NOVEL_UPDATES", "EXTENSIONS", "SETTINGS"];

async function load(t, platform = "windows") {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
    plugins: [{
      name: "platform",
      transform(code, id) {
        if (id.endsWith("/src/utils/platform.ts")) return `export const platform = "${platform}";`;
      },
    }],
  });
  t.after(() => server.close());
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");
  return {
    module: (path) => server.ssrLoadModule(path),
    render: (node) => renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null, node))),
  };
}

test("Ctrl/Cmd+number counts down the visible sidebar", () => {
  const keys = (options) => Array.from({ length: 9 }, (_, i) => navViewForDigit(String(i + 1), options));
  assert.deepEqual(keys({ hasDownloads: true, showNovelUpdates: false }), [...DEFAULT, undefined, undefined]);
  assert.deepEqual(keys({ hasDownloads: true, showNovelUpdates: true }), [...WITH_NU, undefined]);
  assert.deepEqual(navOrder({ hasDownloads: false, showNovelUpdates: false }), DEFAULT.filter((v) => v !== "DOWNLOADS"));
  for (const key of ["0", "10", "a", "", "F1"]) {
    assert.equal(navViewForDigit(key, { hasDownloads: true, showNovelUpdates: true }), undefined, key);
  }
  const app = read("src/App.tsx");
  assert.match(app, /navViewForDigit\(e\.key, navOptionsRef\.current\)/);
  assert.doesNotMatch(app, /\["LIBRARY", "UPDATES"/, "App keeps no order of its own");
});

test("the sidebar and the shortcuts list show that same order", async (t) => {
  const { module, render } = await load(t);
  const { Sidebar } = await module("/src/components/Sidebar.tsx");
  const { ShortcutList } = await module("/src/components/ShortcutsModal.tsx");
  const { en } = await module("/src/i18n/en.ts");
  const state = {
    updates: [], updateIssues: [], library: [], extensionRows: [], historyRecording: true,
    globalSearch: { query: "", pending: 0, skipped: 0, languages: [], results: [] },
    history: [{ id: 1 }], downloadQueue: { queued: 0, failed: 0 },
  };
  for (const [showNovelUpdates, views] of [[false, DEFAULT], [true, WITH_NU]]) {
    const sidebar = render(h(Sidebar, { state, compact: false, appUpdate: {}, activeSection: "LIBRARY", showNovelUpdates }));
    const hooks = [...sidebar.matchAll(/data-tour="nav-(\w+)"/g)].map((m) => m[1]).filter((id) => id !== "incognito" && id !== "offline");
    assert.deepEqual(hooks, views.map((v) => NAV_VIEWS[v].tourId));
    // One evenly spaced run: a box around some of the entries would bring back a gap between groups.
    for (const compact of [false, true]) {
      const nav = render(h(Sidebar, { state, compact, appUpdate: {}, activeSection: "LIBRARY", showNovelUpdates })).match(/<nav[^>]*>([\s\S]*?)<\/nav>/)[1];
      assert.doesNotMatch(nav, /<div/);
      const boxes = [...nav.matchAll(/<button[^>]*data-tour="nav-[^>]*class="([^"]*)"/g)].map((m) => m[1]);
      assert.equal(boxes.length, views.length - 1);
      for (const box of boxes) assert.doesNotMatch(box, /(?:^|\s)(?:m[ty]|p[ty])-/);
    }

    const list = render(h(ShortcutList, { nav: { hasDownloads: true, showNovelUpdates } }));
    const rows = [...list.matchAll(/<span[^>]*>([^<]+)<\/span><span[^>]*><kbd[^>]*>(?:Ctrl|Cmd)<\/kbd><kbd[^>]*>(\d)<\/kbd>/g)];
    assert.deepEqual(rows.map((m) => [m[2], m[1]]), views.map((v, i) => [String(i + 1), en[NAV_VIEWS[v].label]]));
  }
});

test("nothing in the header can push the caption buttons out of the window", async (t) => {
  const { module, render } = await load(t);
  const { HeaderBar } = await module("/src/components/HeaderBar.tsx");
  const html = render(h(HeaderBar, { title: h("h1", null, "Library"), search: h("input"), actions: h("button", null, "A"), overflow: h("button", null, "B") }));
  const slots = html.match(/<header[^>]*><div class="([^"]*)">/)[1].split(" ");
  for (const name of ["min-w-0", "flex-1", "overflow-x-clip"]) assert.ok(slots.includes(name), `the slots lost ${name}`);
  // The captions are the header's own last child, beside the box that shrinks, and never shrink themselves.
  const captions = html.slice(html.lastIndexOf("<div"));
  assert.match(captions, /^<div class="flex shrink-0 /);
  assert.equal([...captions.matchAll(/aria-label="(Minimize|Maximize|Close)"/g)].length, 3);
  assert.match(html, /B<\/button><\/div><\/div><div class="flex shrink-0 /);
});

test("a settings control moves below its title instead of covering it", async (t) => {
  const { module, render } = await load(t);
  const { SettingRow } = await module("/src/components/SettingRow.tsx");
  const html = render(h(SettingRow, { title: "App language" }, h("button", null, "English")));
  // All rows change together at one page width, so no control lines up with nothing.
  assert.match(html, /^<div class="[^"]*@max-\[400px\]\/settings:flex-col\b/);
  assert.match(html, /<div class="min-w-32 grow basis-32\b/);
});

test("a book card's name holds its title once, and a missing cover is not a nameless button", async (t) => {
  const { module, render } = await load(t);
  const { CoverCard } = await module("/src/components/CoverCard.tsx");
  const card = render(h(CoverCard, { title: "Mother of Learning", imageUrl: "https://example.com/c.png", onClick() {} }));
  assert.match(card, /<img[^>]* alt=""/);
  // The tooltip for a cut title is not part of the name.
  assert.equal(card.replace(/ title="[^"]*"/g, "").split("Mother of Learning").length - 1, 1);

  const detail = read("src/views/BookDetailView.tsx");
  assert.match(detail, /\{cover \? \(\s+<button\s+type="button"\s+onClick=\{\(\) => setShowCoverLightbox\(true\)\}\s+aria-label=/);
});

test("the Library tour only shows steps the Library page has a control for", async (t) => {
  const { module, render } = await load(t);
  const { LibraryView } = await module("/src/views/LibraryView.tsx");
  const tour = findTour("library");
  const novel = { url: "/n", title: "A", lang: "en", thumbnailUrl: null, author: null, description: null, status: "ONGOING", genres: [] };
  const book = {
    sourceId: "77", novelUrl: "/n", novel, sourceNovel: novel, overrides: {}, favorite: true, categoryId: null,
    lastReadAt: 0, lastUpdated: 0, addedAt: 0, userRating: null, totalChapters: 1, downloadedCount: 0, readCount: 0,
    unreadCount: 1, lockedCount: 0, alerts: { notify: false, notifyLocked: false, autoDownload: false },
  };
  const targets = (library) => {
    const state = { library, categories: [], sources: [], history: [], extensionRows: [], libraryUpdate: null, busy: false, offline: false };
    const html = render(h(LibraryView, { state, coverBaseUrl: null }));
    return shownSteps(tour, (target) => html.includes(`data-tour="${target}"`)).map((i) => tour.steps[i].target);
  };
  assert.deepEqual(targets([]), ["library-import"]);
  assert.deepEqual(targets([book]), tour.steps.map((step) => step.target));
});
