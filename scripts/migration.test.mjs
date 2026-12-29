import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { after, before, test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { en } from "../src/i18n/en.ts";
import { LOCALES } from "../src/i18n/locales.ts";
import {
  migrationMatches, migrationSummary, otherTitles, previewOf, togglePicked, unsearchedSources,
} from "../src/utils/migration.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
const novel = (url, title) => ({ url, title, lang: "en", author: null, thumbnailUrl: null });
const result = (sourceId, name, novels = [], failure = null) => ({ sourceId, name, novels, failure });
const check = { kind: "BROWSER_CHECK", url: "https://check.test/s", site: "check.test", detail: null };
const down = { kind: "UNREACHABLE", url: null, site: null, detail: null };
const source = (sourceId, name, extra = {}) => ({
  sourceId, name, lang: "en", adult: false, web: null, hasSessionCookies: false, pkg: null, configurable: false, ...extra,
});
const book = {
  sourceId: "9", novelUrl: "/old", totalChapters: 762, readCount: 412, downloadedCount: 0, categoryId: null, resumeChapterUrl: "/c/413",
  novel: novel("/old", "The Count"), sourceNovel: novel("/old", "The Count"), chapters: [{ url: "/c/413", name: "413. A Broken Vase" }],
};
const migration = (over = {}) => ({
  sourceId: "9", novelUrl: "/old", query: "The Count", candidates: ["1", "2", "3", "4"], optional: [], searching: [], results: [],
  previewLoading: false, preview: null, previewFailure: null, ...over,
});
const answered = [
  result("3", "Zeta", [novel("/z", "The Count")]),
  result("2", "Foxglove", [], check),
  result("4", "Mirror Library", [], down),
  result("1", "Alpha", [novel("/a", "The Count Too")]),
];

test("matches stay in the order the sources answered, and later answers only add below", () => {
  const names = (results, picked = []) => migrationMatches(migration({ results }), picked).map((m) => m.sourceName);
  assert.deepEqual(names(answered), ["Zeta", "Alpha"]);
  assert.deepEqual(names([...answered, result("5", "Beta", [novel("/b", "B")])]), ["Zeta", "Alpha", "Beta"]);
  assert.deepEqual(names(answered, ["1"]), ["Alpha"]);
});

test("the summary counts what failed, found nothing or still searches, and a retry keeps its failure", () => {
  const retrying = migrationSummary(migration({ results: answered, searching: ["2"] }), []);
  assert.deepEqual(retrying.failed.map((r) => r.name), ["Foxglove", "Mirror Library"]);
  assert.equal(retrying.waiting, 0);
  const failing = (id) => result(id, id, [], down);
  assert.deepEqual(
    migrationSummary(migration({ candidates: ["1", "2"], results: [failing("2"), failing("1")] }), []).failed.map((r) => r.sourceId),
    ["1", "2"],
  );
  assert.equal(migrationSummary(migration({ results: answered.slice(0, 1), searching: ["1", "2", "4"] }), []).waiting, 3);
  assert.equal(migrationSummary(migration({ searching: ["1", "2"] }), ["2"]).waiting, 1);
  assert.deepEqual(migrationSummary(migration({ results: [result("1", "Alpha")] }), []).empty.map((r) => r.name), ["Alpha"]);
});

test("picking sources searches only what was not searched, and picking all of them is no filter", () => {
  const state = migration({ results: [result("1", "Alpha")], searching: ["2"] });
  assert.deepEqual(unsearchedSources(state, ["1", "2", "3"]), ["3"]);
  assert.deepEqual(unsearchedSources(state, []), ["3", "4"]);
  assert.deepEqual(togglePicked([], "1", ["1", "2"]), ["1"]);
  assert.deepEqual(togglePicked(["1"], "2", ["1", "2"]), []);
  assert.deepEqual(togglePicked(["1"], "1", ["1", "2"]), []);
});

test("whole-book sources wait to be picked for a novel that is not a whole book", () => {
  const state = migration({ optional: ["4"], results: [result("1", "Alpha"), result("4", "Mirror Library", [novel("/b", "The Count")])] });
  assert.deepEqual(unsearchedSources(state, []), ["2", "3"]);
  assert.deepEqual(unsearchedSources(migration({ optional: ["4"] }), ["4"]), ["4"]);
  assert.deepEqual(migrationMatches(state, []), []);
  assert.deepEqual(migrationMatches(state, ["4"]).map((m) => m.sourceName), ["Mirror Library"]);
  // Every usual source and a whole-book one is still a choice of its own.
  assert.deepEqual(togglePicked(["1", "4"], "2", ["1", "2"]), ["1", "4", "2"]);
  assert.deepEqual(togglePicked(["1", "2", "4"], "4", ["1", "2"]), []);
});

test("other titles come from the source and NovelUpdates, without repeats or the title searched for", () => {
  const edited = { ...book, novel: novel("/old", "My Count") };
  const info = { series: { title: "The Count", associatedNames: ["Lout of the Count", "the count", " ", "백작가의 망나니"] } };
  assert.deepEqual(otherTitles(edited, info, "my count"), ["The Count", "Lout of the Count", "백작가의 망나니"]);
  assert.deepEqual(otherTitles(book, null, "The Count"), []);
});

let server;
let render;
let ui;
before(async () => {
  server = await createServer({ server: { middlewareMode: true, hmr: false, watch: null }, optimizeDeps: { noDiscovery: true } });
  const load = (path) => server.ssrLoadModule(path);
  const { UiProviders } = await load("/src/components/ui/providers.tsx");
  const { I18nProvider } = await load("/src/i18n");
  ui = { ...(await load("/src/components/MigrateMatches.tsx")), ...(await load("/src/components/MigrateComparison.tsx")) };
  render = (component, props) => renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null, h(component, props))));
});
after(() => server?.close());

const noop = () => {};
const sources = [source("1", "Alpha"), source("2", "Foxglove", { configurable: true }), source("3", "Zeta"), source("4", "Mirror Library", { configurable: true })];
const shared = { picked: [], optional: [], language: "en", sources, iconFor: () => null, coverBaseUrl: null, offline: false };
const buttons = (html) => [...html.matchAll(/<button[^>]*>(.*?)<\/button>/gs)].map((m) => m[1].replace(/<[^>]+>/g, "").trim()).filter(Boolean);

test("step one is one flat list: no source headings and no errors between the matches", () => {
  const list = (state) => render(ui.MigrateMatches, { ...shared, migration: state, nextTitle: "Lout of the Count", onChoose: noop, onSearch: noop });
  const html = list(migration({ results: answered }));
  assert.deepEqual([...html.matchAll(/data-match="([^"]+)"/g)].map((m) => m[1]), ["3 /z", "1 /a"]);
  assert.doesNotMatch(html, /<h[1-6]|Foxglove|Mirror Library|text-destructive|role="alert"/);
  assert.doesNotMatch(html, /animate-shimmer/);

  // The placeholders for what still loads are below the matches.
  const loading = list(migration({ results: answered.slice(0, 1), searching: ["1"] }));
  assert.ok(loading.indexOf("data-match") < loading.indexOf("animate-shimmer"));

  const none = list(migration({ results: [result("1", "Alpha")], candidates: ["1"] }));
  assert.match(none, /No matches/);
  assert.deepEqual(buttons(none), ["Search “Lout of the Count”"]);
  assert.match(list(migration({ candidates: [] })), /No source can be searched/);
});

test("copies on one source are told apart by author, and by language when it is another", () => {
  const editions = [{ ...novel("/book/1", "The Count"), author: "Ada Author", lang: "en" }, { ...novel("/book/2", "The Count"), author: "Bea Editor", lang: "de" }];
  const html = render(ui.MigrateMatches, {
    ...shared, migration: migration({ results: [result("9", "Old Source", editions)] }), nextTitle: null, onChoose: noop, onSearch: noop,
  });
  assert.match(html, /9 \/book\/1.*Old Source<.*Ada Author<.*9 \/book\/2.*Bea Editor<.*German/s);
  assert.equal(html.match(/English/g), null);
});

test("the search keeps the current copy above it and offers the sources that can be searched", () => {
  const html = render(ui.MigrateSearch, {
    ...shared, book, sourceName: "Old Source", sourceIcon: null, query: "The Count", titles: ["Lout of the Count"], candidates: sources,
    onSearch: noop, onPick: noop,
  });
  assert.match(html, /The Count<.*Old Source<.*762 chapters<.*412 read</s);
  assert.match(html, /<input[^>]*value="The Count"/);
  assert.match(html, /All sources/);
  assert.doesNotMatch(html, /Lout of the Count/, "the other titles wait until the field is used");
});

const footer = (over) => render(ui.MigrateSources, {
  ...shared, migration: migration({ results: [...answered, result("5", "Cale")] }), open: false, verifying: [], visited: {},
  onToggle: noop, onVerify: noop, onRetry: noop, onSettings: noop, ...over,
});

test("sources that failed or had nothing wait behind one line", () => {
  const closed = footer({});
  assert.deepEqual(buttons(closed), ["2 sources couldn’t be searched"]);
  assert.match(closed, /aria-expanded="false"/);
  assert.doesNotMatch(closed, /Foxglove|Cale/);

  assert.deepEqual(buttons(footer({ migration: migration({ results: [result("5", "Cale")] }) })), ["1 source had no matches"]);
  const searching = footer({ migration: migration({ results: answered.slice(0, 2), searching: ["1", "4"] }) });
  assert.match(searching, /Searching 2 more sources…/);
  assert.deepEqual(buttons(searching), []);
});

test("a browser check is verified and any other failure is tried again, from its own row", () => {
  const open = footer({ open: true });
  assert.deepEqual(buttons(open), ["Verify in browser", "Source settings", "Try again", "2 sources couldn’t be searched"]);
  assert.match(open, /Foxglove<.*Needs a browser check<.*Mirror Library<.*Couldn’t be reached</s);
  assert.match(open, /No matches in Cale\./);

  assert.ok(buttons(footer({ open: true, verifying: ["2"] })).includes("Waiting for browser"));
  const retrying = footer({ open: true, migration: migration({ results: answered, searching: ["4"] }) });
  assert.match(retrying, /<button[^>]*disabled=""[^>]*><svg[^>]*animate-spin.*?Try again/s);
  assert.match(retrying, /2 sources couldn’t be searched/, "trying one again keeps the line open");
});

test("a source verified in the browser shows it is searched again, and what to do when the check is still there", () => {
  const searching = footer({ open: true, visited: { 2: "asked" }, migration: migration({ results: answered, searching: ["2"] }) });
  assert.match(searching, /Foxglove<.*Searching again…/s);
  assert.doesNotMatch(searching, /browser check</);
  assert.match(searching, /<button[^>]*disabled=""[^>]*><svg[^>]*animate-spin.*?Verify in browser/s);

  const still = footer({ open: true, visited: { 2: "asked" } });
  assert.match(still, /Foxglove<.*Still needs a browser check</s);
  assert.deepEqual(buttons(still).slice(0, 2), ["Try again", "Verify in browser"]);
});

test("a visit whose browser session could not be saved says so instead of blaming the site", () => {
  const lost = footer({ open: true, visited: { 2: "unsaved" } });
  assert.match(lost, /Foxglove<.*The browser session wasn’t saved</s);
  assert.doesNotMatch(lost, /Still needs a browser check/);
  assert.deepEqual(buttons(lost).slice(0, 2), ["Try again", "Verify in browser"]);
  assert.match(compare({}, { preview: null, failure: check, visited: "unsaved" }), /The browser session wasn’t saved/);
  // Whatever asks a source again lets its own answer count.
  const modal = read("src/components/MigrateModal.tsx");
  for (const method of ["startMigration", "searchMigrationSources", "previewMigration", "downloadMigrationTarget"]) {
    const before = modal.slice(0, modal.indexOf(`rpc("${method}"`)).split("\n").slice(-4).join("\n");
    assert.match(before, /setVisited\(\(before\) => forgetUnsaved\(/, method);
    assert.equal(modal.split(`rpc("${method}"`).length, 2, `${method} is asked for in one place`);
  }
});

test("a source's own words say what is wrong before a general text does", () => {
  const quota = { ...down, kind: "FAILED", detail: "Daily download limit reached. Try again after it resets." };
  assert.match(footer({ open: true, migration: migration({ results: [result("4", "Mirror Library", [], quota)] }) }), /Daily download limit reached\./);
});

const preview = {
  targetSourceId: "3", targetSourceName: "Zeta", targetNovel: novel("/z", "The Count"), targetChapterCount: 801, sourceReadCount: 412,
  matchedReadCount: 412, sourceUpdatedAt: Date.UTC(2026, 9, 5, 12), targetUpdatedAt: null, sourceNextChapter: "413. A Broken Vase",
  targetNextChapter: "Ch. 413", targetFirstChapter: "Ch. 1", namesDiffer: false, needsDownload: false,
};
const options = { chapters: true, category: true, details: true, removeOriginal: true, deleteDownloads: false };
const compare = (over = {}, props = {}) => render(ui.MigrateComparison, {
  book, sourceName: "Old Source", sourceIcon: null, match: { sourceId: "3", sourceName: "Zeta", novel: novel("/z", "The Count") }, matchIcon: null,
  sourceIsBook: false, matchIsBook: false, preview: { ...preview, ...over }, failure: null, coverBaseUrl: null, hiddenShelf: false, options,
  verifying: false, visited: undefined, offline: false, onOptions: noop, onVerify: noop, onRetry: noop, onSearchAgain: noop, ...props,
});
const cells = (html) => [...html.matchAll(/<td[^>]*>(.*?)<\/td>/gs)].map((m) => m[1].replace(/<[^>]+>/g, " ").replace(/\s+/g, " ").trim()).filter(Boolean);

test("step two compares both copies and warns only about what would be missing", () => {
  const same = compare();
  assert.deepEqual(cells(same), ["762", "801 39 more", "Oct 5, 2026", "Unknown", "412", "412", "413. A Broken Vase", "Ch. 413"]);
  assert.doesNotMatch(same, /text-warn/);

  const worse = compare({ targetChapterCount: 640, matchedReadCount: 400, namesDiffer: true });
  assert.match(worse, /text-warn[^>]*>122 fewer/);
  assert.match(worse, /text-warn[^>]*>12 won’t carry over/);
  assert.match(worse, /This may be a different novel/);

  // Without read chapters, reading starts at the beginning.
  const fresh = cells(compare({}, { options: { ...options, chapters: false } }));
  assert.deepEqual(fresh.slice(4), ["412", "0", "413. A Broken Vase", "Ch. 1"]);
});

test("the options remove the original but never delete downloads unless asked", () => {
  const checks = (html) => [...html.matchAll(/<label[^>]*>.*?aria-checked="(\w+)".*?<span>(.*?)<\/span><\/label>/gs)].map((m) => [m[2], m[1]]);
  assert.deepEqual(checks(compare()), [
    ["Read chapters", "true"], ["Category", "true"], ["Rating, edits and reading settings", "true"], ["Remove from library", "true"],
  ]);
  assert.deepEqual(checks(compare({}, { book: { ...book, downloadedCount: 96 } })).at(-1), ["Delete its 96 downloads", "false"]);
  assert.match(read("src/components/MigrateModal.tsx"), /deleteDownloads: false,/);

  // A novel on a hidden shelf stays there, so that cannot be turned off.
  const hidden = compare({}, { hiddenShelf: true, options: { ...options, category: false } });
  assert.match(hidden, /aria-checked="true"[^>]*disabled=""/);
});

test("a match that does not load offers the same fixes, and another match's comparison is never shown", () => {
  const failed = compare({}, { preview: null, failure: check });
  assert.match(failed, /Couldn’t load this novel/);
  assert.deepEqual(buttons(failed), ["Verify in browser"]);
  assert.deepEqual(buttons(compare({}, { preview: null, failure: check, visited: "asked" })), ["Try again", "Verify in browser"]);
  assert.match(compare({}, { preview: null }), /animate-shimmer/);
  const match = { sourceId: "3", sourceName: "Zeta", novel: novel("/z", "The Count") };
  assert.equal(previewOf(migration({ preview }), match), preview);
  assert.equal(previewOf(migration({ preview: { ...preview, targetSourceId: "1" } }), match), null);
  assert.equal(previewOf(migration({ preview: { ...preview, targetNovel: novel("/y", "The Count") } }), match), null);
});

test("comparison offers the chosen source’s settings for failures except browser checks", () => {
  const props = { preview: null, failure: { ...down, kind: "FAILED" }, onSignIn: noop, onSettings: noop };
  assert.deepEqual(buttons(compare({}, props)), ["Source settings", "Search again", "Try again", "Sign in"]);
  assert.deepEqual(buttons(compare({}, { ...props, onSettings: undefined })), ["Search again", "Try again", "Sign in"]);
  assert.deepEqual(buttons(compare({}, { ...props, failure: check, onSignIn: undefined })), ["Verify in browser"]);
  assert.match(read("src/components/MigrateModal.tsx"), /onSettings=\{target\?\.configurable \? \(\) => openSettings\(chosen\.sourceId\) : undefined\}/);
});

test("fresh search drops the failed comparison, retries only that source and never downloads automatically", () => {
  const props = { preview: null, failure: { ...down, kind: "FAILED" }, onSignIn: noop, onSettings: noop };
  for (const extra of [{ offline: true }, { verifying: true }]) {
    assert.match(compare({}, { ...props, ...extra }), /<button[^>]*disabled=""[^>]*>Search again<\/button>/);
  }
  const modal = read("src/components/MigrateModal.tsx");
  assert.match(modal, /const refreshMatches = \(\) => \{\s*back\(\);\s*searchAgain\(chosen.sourceId\);\s*\}/);
  assert.match(modal, /onSearchAgain=\{refreshMatches\}/);
  assert.match(modal, /visit\(chosen.sourceId, login, refreshMatches\)/);
  assert.match(modal, /onRetry=\{reload\}/);
});

test("two copies on one source are current and new, and the source is not repeated", () => {
  const same = compare({ targetSourceId: "9" }, { match: { sourceId: "9", sourceName: "Old Source", novel: novel("/z", "The Count") } });
  assert.doesNotMatch(same, /Old Source/);
  assert.match(same, /Current<.*New<.*Current copy</s);
  assert.match(compare(), /Old Source copy</);
});

test("a whole book says its chapters are unknown until it is downloaded, and warns about nothing", () => {
  const books = { sourceIsBook: true, matchIsBook: true, book: { ...book, novel: { ...book.novel, author: "Ada Author", lang: "en" } } };
  const targetNovel = { ...novel("/book/2", "The Count"), author: "Bea Editor", lang: "de" };
  const before = compare({ needsDownload: true, targetChapterCount: 0, matchedReadCount: 0, targetNextChapter: null, targetFirstChapter: null, targetNovel }, books);
  assert.deepEqual(cells(before), ["762", "Known after download", "412", "–", "413. A Broken Vase", "–", "Ada Author", "Bea Editor", "English", "German (Deutsch)"]);
  assert.doesNotMatch(before, /text-warn|fewer|carry over<.*won’t|different novel|Last updated/);

  const after = compare({ targetChapterCount: 760, matchedReadCount: 412, targetNovel }, books);
  assert.deepEqual(cells(after).slice(0, 4), ["762", "760 2 fewer", "412", "412"]);
  // A copy that was never downloaded has no chapters to compare with.
  assert.equal(cells(compare({ targetNovel }, { ...books, book: { ...books.book, totalChapters: 0 } }))[0], "–");

  const quota = { ...down, kind: "FAILED", detail: "Daily download limit reached. Try again after it resets." };
  const failed = compare({ needsDownload: true, targetNovel }, { ...books, failure: quota, onSignIn: noop });
  assert.match(failed, /Couldn’t download this book<.*Daily download limit reached\./s);
  assert.deepEqual(buttons(failed), ["Search again", "Try again", "Sign in"]);
});

test("the window goes back to its matches, gives way to source settings and searches the saved languages", () => {
  const modal = read("src/components/MigrateModal.tsx");
  assert.match(modal, /if \(settingsOpen\) return null;/);
  assert.match(modal, /languages: contentLanguages/);
  const back = modal.slice(modal.indexOf("const back ="), modal.indexOf("const close ="));
  assert.match(back, /clearMigrationPreview/);
  assert.doesNotMatch(back, /startMigration|cancelMigration/, "going back keeps the results");
  // Verified: that source is asked again without another click, whatever the visit changed.
  assert.match(modal, /visits\.current\.finish\(event, /);
  assert.doesNotMatch(modal, /noNewCookies|verifyOutcome/);
  assert.match(modal, /preview\?\.needsDownload \? download : migrate/);
});

test("every migration string is translated everywhere, in English order", () => {
  const order = Object.keys(en);
  const keys = [...order.filter((k) => k.startsWith("migrate.")), "detail.migrateToAnother", "sourceBrowser.verifyInBrowser"];
  assert.ok(keys.length > 30);
  for (const { code } of LOCALES.filter((l) => l.code !== "en")) {
    const catalog = JSON.parse(read(`src/i18n/locales/${code}.json`));
    assert.deepEqual(keys.filter((k) => !catalog[k]), [], `${code} is missing strings`);
    assert.deepEqual(Object.keys(catalog), order.filter((k) => k in catalog), `${code} is out of order`);
  }
});
