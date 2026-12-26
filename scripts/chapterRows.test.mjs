import assert from "node:assert/strict";
import { after, before, test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { CHAPTER_ROW_HEIGHT, chapterNumbers, chapterPercent, chapterTitle, matchesChapter, missingNumber } from "../src/utils/chapterRows.ts";

const numbered = (...values) => values.map((chapterNumber) => ({ chapterNumber }));

test("a chapter shows its source's number, fractions included, and none when it was left out", () => {
  assert.deepEqual(chapterNumbers(numbered(0, 1, 2, 12.5, 13)), [0, 1, 2, 12.5, 13]);
  assert.deepEqual(chapterNumbers(numbered(-1, 1, 2)), [null, 1, 2]);
  assert.deepEqual(chapterNumbers([]), []);
});

test("a source that numbers nothing gets reading positions", () => {
  assert.deepEqual(chapterNumbers(numbered(-1, -1, -1)), [1, 2, 3]);
  assert.deepEqual(chapterNumbers(numbered(0, 0)), [1, 2]);
});

test("a title does not repeat the number beside it", () => {
  const same = [
    ["Chapter 12: The Gate", 12], ["Ch. 12 - The Gate", 12], ["chapter 012 – The Gate", 12], ["12. The Gate", 12],
    ["Chapter 12 The Gate", 12], ["Chương 12: The Gate", 12], ["Глава 12. The Gate", 12], ["Chapter 12.1: The Gate", Math.fround(12.1)],
  ];
  for (const [name, number] of same) assert.equal(chapterTitle(name, number), "The Gate", name);
});

test("a title keeps everything that is not that number", () => {
  const kept = [
    ["Divinity", 1], ["Level Up!", 6], ["Chapter 12", 12], ["Chapter 12: ", 12], ["Chapter 11: The Gate", 12], ["Chapter 12.5: The Gate", 12],
    ["Volume 1: The Gate", 1], ["3 Kings", 3], ["12:30 Train", 12], ["1-2 Players", 1], ["Chapter 12 (2)", 12], ["Chapter 1-2: The Gate", 1],
    ["Chapter 12: The Gate", null],
  ];
  for (const [name, number] of kept) assert.equal(chapterTitle(name, number), name, name);
});

test("only a chapter in progress shows a percentage", () => {
  assert.equal(chapterPercent({ progress: 0.42 }), 42);
  assert.equal(chapterPercent({ progress: 0.9999 }), 99);
  for (const chapter of [{}, { progress: null }, { progress: 0 }, { progress: 0.004 }, { progress: 1 }, { progress: 0.42, read: true }, { progress: 0.42, locked: true }]) {
    assert.equal(chapterPercent(chapter), null, JSON.stringify(chapter));
  }
});

test("a chapter named outside its list shows its number only when the name does not", () => {
  assert.equal(missingNumber("Fury", 38), 38);
  assert.equal(missingNumber("Fury 2", 38), 38);
  assert.equal(missingNumber("Chapter 38: Fury", 38), null);
  assert.equal(missingNumber("Chapter 038", 38), null);
  assert.equal(missingNumber("Interlude 12.1", Math.fround(12.1)), null);
  for (const none of [null, undefined, -1, 0]) assert.equal(missingNumber("Fury", none), null);
});

test("a chapter search finds a bare name by the number beside it", () => {
  assert.ok(matchesChapter("Fury", 38, "38"));
  assert.ok(matchesChapter("Fury", 380, "38"));
  assert.ok(matchesChapter("Fury", 38, "٣٨"));
  assert.ok(matchesChapter("Interlude", Math.fround(12.1), "12.1"));
  assert.ok(matchesChapter("Fury", 38, " fur "));
  assert.ok(!matchesChapter("Fury", 138, "38"));
  assert.ok(!matchesChapter("Prologue", null, "1"));
});

let server;
let render;
let BookDetailView;
let en;
before(async () => {
  server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
    ssr: { noExternal: ["@tanstack/react-virtual"] },
    plugins: [{
      // No window to scroll here, so every row is "on screen".
      name: "all-rows",
      enforce: "pre",
      resolveId: (source) => (source === "@tanstack/react-virtual" ? "\0all-rows" : null),
      load: (id) =>
        id !== "\0all-rows" ? null : `export const useVirtualizer = ({ count, estimateSize, getItemKey }) => ({
          options: { scrollMargin: 0 },
          getTotalSize: () => count * estimateSize(),
          getVirtualItems: () => Array.from({ length: count }, (_, index) => ({ index, key: getItemKey(index), size: estimateSize(), start: index * estimateSize() })),
        });`,
    }],
  });
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");
  ({ BookDetailView } = await server.ssrLoadModule("/src/views/BookDetailView.tsx"));
  ({ en } = await server.ssrLoadModule("/src/i18n/en.ts"));
  render = (node) => renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null, node)));
});
after(() => server?.close());

const chapter = (name, chapterNumber, over) => ({
  url: `/c/${name}`, name, chapterNumber, uploadDate: 0, locked: false, read: false, downloaded: false, queueStatus: null, progress: null, ...over,
});

/** The rows of the novel page's list: their number and title as shown, and their markup. */
function rows(chapters, book = {}, state = {}) {
  const html = page(chapters, book, state);
  return html.split('<div style="position:absolute').slice(1).map((row) => ({
    html: row,
    number: row.match(/tabular-nums">(?:<span[^>]*>)?([^<]*)</)[1],
    title: row.match(/min-w-0 flex-1 truncate[^>]*>([^<]*)</)[1],
    trailing: row.match(/lucide-(chevron-right|lock)\b/g)?.at(-1) ?? null,
  }));
}

/** The whole novel page. */
function page(chapters, book = {}, state = {}) {
  const novel = { url: "/n", title: "Novel", thumbnailUrl: null, author: null, description: null, status: "ONGOING", genres: [] };
  return render(h(BookDetailView, {
    coverBaseUrl: null,
    state: {
      sources: [{ sourceId: "7", name: "Source", lang: "en" }], categories: [], library: [], updateIssues: [], busy: false, offline: false, ...state,
      book: {
        sourceId: "7", novelUrl: "/n", novel, sourceNovel: novel, overrides: {}, favorite: false, userRating: null, chapterSortOrder: "NUMBER_ASC",
        totalChapters: chapters.length, downloadedCount: 0, readCount: 0, unreadCount: chapters.length, lockedCount: 0, resumeChapterUrl: null,
        alerts: {}, chapters, started: false, ...book,
      },
    },
  }));
}

const shown = (list) => list.map((r) => `${r.number} ${r.title}`);

test("bare titles sit beside their numbers, in either direction and by date", () => {
  const chapters = [
    chapter("Prologue", -1, { uploadDate: 5 }), chapter("Divinity", 1, { uploadDate: 1 }), chapter("Interlude", 1.5, { uploadDate: 9 }), chapter("Fury", 2, { uploadDate: 3 }),
  ];
  assert.deepEqual(shown(rows(chapters)), ["— Prologue", "1 Divinity", "1.5 Interlude", "2 Fury"]);
  assert.deepEqual(shown(rows(chapters, { chapterSortOrder: "NUMBER_DESC" })), ["2 Fury", "1.5 Interlude", "1 Divinity", "— Prologue"]);
  assert.deepEqual(shown(rows(chapters, { chapterSortOrder: "DATE_DESC" })), ["1.5 Interlude", "— Prologue", "2 Fury", "1 Divinity"]);
  const unnumbered = ["A", "B", "C"].map((name) => chapter(name, -1));
  assert.deepEqual(shown(rows(unnumbered, { chapterSortOrder: "NUMBER_DESC" })), ["3 C", "2 B", "1 A"]);
});

test("every row is one line of the same height, with one number column as wide as the longest number", () => {
  const list = rows(Array.from({ length: 1402 }, (_, i) => chapter(`Title ${i}`, i + 1)));
  assert.equal(list.length, 1402);
  assert.equal(list[1401].number, "1402", "no digit grouping");
  for (const row of [list[0], list[700], list[1401]]) {
    assert.match(row.html, new RegExp(`height:${CHAPTER_ROW_HEIGHT}px`));
    assert.match(row.html, /style="width:4ch"/);
  }
});

test("the end of a row says what a click does before it is hovered", () => {
  const list = rows([chapter("Open", 1), chapter("Closed", 2, { locked: true }), chapter("Saved", 3, { downloaded: true })]);
  assert.deepEqual(list.map((r) => r.trailing), ["lucide-chevron-right", "lucide-lock", "lucide-chevron-right"]);
  assert.match(list[1].html, /<button[^>]*disabled=""/);
  // The row's button covers the arrow, which must not catch the click itself.
  for (const r of list) assert.match(r.html, /pointer-events-none"><(?:svg|span role="img")[^>]*(?:chevron-right|Locked)/);
  assert.match(list[1].html, new RegExp(`role="img" aria-label="${en["detail.filterLocked"]}"`));
  const offline = rows([chapter("Open", 1), chapter("Saved", 2, { downloaded: true })], {}, { offline: true });
  assert.deepEqual(offline.map((r) => r.trailing), [null, "lucide-chevron-right"]);
});

test("the dates keep one column when a novel has any, and take no room when it has none", () => {
  const column = /min-w-24 shrink-0 text-end/;
  assert.ok(rows([chapter("A", 1), chapter("B", 2)]).every((r) => !column.test(r.html)));
  const dated = rows([chapter("A", 1, { uploadDate: Date.UTC(2026, 11, 3, 12) }), chapter("B", 2)]);
  assert.ok(dated.every((r) => column.test(r.html)));
  assert.match(dated[0].html, /Dec 3, 2026/);
});

test("the current chapter, a read one and one in progress differ by tone and percentage, never by weight", () => {
  const list = rows(
    [chapter("Read", 1, { read: true, progress: 1 }), chapter("Now", 2, { progress: 0.42 }), chapter("Next", 3)],
    { resumeChapterUrl: "/c/Now", started: true },
  );
  const tone = (r) => r.html.match(/truncate text-body (text-[\w-]+)/)[1];
  assert.deepEqual(list.map(tone), ["text-faint", "text-accent", "text-foreground"]);
  assert.deepEqual(list.map((r) => r.html.includes("42%")), [false, true, false]);
  assert.match(list[1].html, /aria-current="true"/);
  for (const r of list) assert.doesNotMatch(r.html, /font-(?:medium|semibold|bold)[^"]*truncate/);
});

test("an imported book, saved by definition, has no download column", () => {
  const local = rows([chapter("One", 1, { downloaded: true })], { sourceId: "0", novelUrl: "epub:1" });
  assert.doesNotMatch(local[0].html, /lucide-(?:check|download)\b/);
});

test("a novel that was never opened says Start reading, and none of its chapters is the current one", () => {
  const list = [chapter("One", 1), chapter("Two", 2)];
  // The engine names the first unread chapter to open either way.
  const fresh = page(list, { resumeChapterUrl: "/c/One", continueChapterUrl: "/c/One", started: false });
  assert.ok(fresh.includes(en["detail.startReading"]));
  assert.doesNotMatch(fresh, /aria-current/);
  const started = page(list, { resumeChapterUrl: "/c/Two", continueChapterUrl: "/c/Two", started: true });
  assert.ok(started.includes(en["detail.continueChapter"].replace("{number}", "2")));
  assert.equal(started.match(/aria-current="true"/g).length, 1);
});

test("chapter counts are grouped, and an imported book has no Downloaded filter", () => {
  const html = page([chapter("One", 1)], { totalChapters: 3278, downloadedCount: 1187 });
  assert.ok(html.includes(">3,278<") && html.includes(">1,187<"));
  const local = page([chapter("One", 1, { downloaded: true })], { sourceId: "0", novelUrl: "epub:1", downloadedCount: 1 });
  assert.ok(html.includes(`>${en["detail.filterDownloaded"]}<`));
  assert.ok(!local.includes(`>${en["detail.filterDownloaded"]}<`));
});

test("a list that failed has no filters to use, and signing in leads when the source asks for it", () => {
  const web = { baseUrl: "https://a.example", site: "a.example", loginUrl: "https://a.example/login", loginSuccessUrl: null };
  const failed = (error) =>
    page([], { chapterListing: { loading: false, error, empty: false, unsupported: false, sourceName: null } }, {
      sources: [{ sourceId: "7", name: "Source", lang: "en", web }],
    });
  const primary = (html) => html.match(/<button[^>]*bg-accent[^>]*>([^<]*)<\/button>/)?.[1];
  const signIn = failed("Sign in to read this novel");
  assert.equal(primary(signIn), en["webMenu.logIn"]);
  assert.ok(signIn.includes(`>${en["chapterList.retry"]}<`));
  assert.ok(!signIn.includes(`aria-label="${en["detail.chapterFilter"]}"`));
  assert.equal(primary(failed("Timed out")), en["chapterList.retry"]);
});

test("an unknown status is left out, and a title without spaces wraps", () => {
  const novel = { url: "/n", title: "my_scanned_novel_volume_01", thumbnailUrl: null, author: null, description: null, status: "UNKNOWN", genres: [] };
  const html = page([chapter("One", 1)], { novel });
  assert.ok(!html.includes(`>${en["status.unknown"]}<`));
  assert.match(html, /<h1 dir="auto" class="[^"]*\bmin-w-0\b[^"]*\bwrap-anywhere\b/);
});

test("a novel whose new chapter list was refused says so, and offers another try", () => {
  const issue = { sourceId: "7", novelUrl: "/n", novelTitle: "Novel", severity: "WARNING", message: "Kept the existing list", occurredAt: 1, listKept: true, retrying: false };
  const chapters = [chapter("One", 1)];
  assert.match(page(chapters, {}, { updateIssues: [issue] }), /Kept the existing list/);
  assert.doesNotMatch(page(chapters, {}, { updateIssues: [{ ...issue, novelUrl: "/other" }] }), /Kept the existing list/);
});
