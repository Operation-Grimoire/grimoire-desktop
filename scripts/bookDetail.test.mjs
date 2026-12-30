import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { test } from "node:test";
import { nextChapterSort, splitChapterSort } from "../src/utils/chapterSort.ts";
import { readButtonLabel } from "../src/utils/readButton.ts";
import { en } from "../src/i18n/en.ts";
import { tEnglish } from "../src/i18n/runtime.ts";
import { nuSummary, shortRating } from "../src/utils/novelUpdates.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

const NEW_KEYS = ["nu.notLinked", "nu.ratingLabel", "detail.continueChapter", "detail.chapterFilter", "detail.moreActions"];

test("the sort menu changes one half of the saved chapter order and skips a choice already made", () => {
  const all = ["NUMBER_ASC", "NUMBER_DESC", "DATE_ASC", "DATE_DESC"];
  for (const sort of all) {
    const { field, direction } = splitChapterSort(sort);
    assert.equal(`${field}_${direction}`, sort);
    assert.equal(nextChapterSort(sort, { field }), null);
    assert.equal(nextChapterSort(sort, { direction }), null);
  }
  assert.equal(nextChapterSort("NUMBER_DESC", { field: "DATE" }), "DATE_DESC");
  assert.equal(nextChapterSort("DATE_ASC", { field: "NUMBER" }), "NUMBER_ASC");
  assert.equal(nextChapterSort("NUMBER_ASC", { direction: "DESC" }), "NUMBER_DESC");
  assert.equal(nextChapterSort("DATE_DESC", { direction: "ASC" }), "DATE_ASC");
});

test("the new novel page strings exist and are translated everywhere", () => {
  for (const key of NEW_KEYS) assert.ok(key in en, `${key} is not in en.ts`);
  assert.match(en["detail.continueChapter"], /\{number\}/);
  const locales = readdirSync(new URL("../src/i18n/locales", import.meta.url)).filter((f) => f.endsWith(".json"));
  assert.equal(locales.length, 18);
  for (const file of locales) {
    const catalog = JSON.parse(read(`src/i18n/locales/${file}`));
    const missing = NEW_KEYS.filter((k) => !catalog[k]?.trim());
    assert.deepEqual(missing, [], `${file} is missing strings`);
    assert.match(catalog["detail.continueChapter"], /\{number\}/, `${file} drops the chapter number`);
  }
});

const link = { sourceId: "1", novelUrl: "a", slug: "lantern", title: "The Lantern", linkedAt: 1 };
const info = (status, extra = {}) => ({ sourceId: "1", novelUrl: "a", status, error: null, series: null, candidates: [], ...extra });

test("the collapsed NovelUpdates bar sums the section up in one line", () => {
  assert.deepEqual(nuSummary(null, null), { kind: "notLinked" });
  assert.deepEqual(nuSummary(link, null), { kind: "linked", title: "The Lantern" });
  assert.deepEqual(nuSummary({ ...link, title: null }, null), { kind: "linked", title: "lantern" });
  assert.deepEqual(nuSummary(link, info("LOADING")), { kind: "loading" });
  assert.deepEqual(nuSummary(null, info("AMBIGUOUS")), { kind: "ambiguous" });
  assert.deepEqual(nuSummary(null, info("NOT_FOUND")), { kind: "notFound" });
  assert.deepEqual(nuSummary(link, info("ERROR", { error: "Timed out" })), { kind: "error", message: "Timed out" });
  assert.deepEqual(nuSummary(link, info("MATCHED", { series: { title: "Lantern Keeper", rating: 4.3 } })), {
    kind: "matched",
    title: "Lantern Keeper",
    rating: 4.3,
  });
  // A match without its series falls back to the stored link.
  assert.deepEqual(nuSummary(link, info("MATCHED")), { kind: "linked", title: "The Lantern" });
});

test("the collapsed bar shows a rating as one decimal, and nothing without one", () => {
  assert.equal(shortRating(4.3), "4.3");
  assert.equal(shortRating(4), "4.0");
  assert.equal(shortRating(4.25), "4.3");
  assert.equal(shortRating(null), null);
  assert.equal(shortRating(Number.NaN), null);
  assert.equal(shortRating(Number.POSITIVE_INFINITY), null);
});

test("the collapsed bar names its rating for screen readers and leaves quotes to the translations", () => {
  const section = read("src/components/NovelUpdatesSection.tsx");
  assert.match(section, /<span className="sr-only">\{t\("nu\.ratingLabel"/);
  assert.doesNotMatch(section, /[“”]/);
});

test("the NovelUpdates section is collapsed by default and remembers being opened", () => {
  const prefs = read("src/utils/desktopPrefs.ts");
  assert.match(prefs, /novelUpdatesSectionOpen: boolean;/);
  assert.match(prefs, /novelUpdatesSectionOpen: false,/);
  // Only an explicit true opens it, so old or damaged prefs stay collapsed.
  assert.match(prefs, /novelUpdatesSectionOpen: rec\.novelUpdatesSectionOpen === true,/);
  const section = read("src/components/NovelUpdatesSection.tsx");
  assert.match(section, /from "@\/components\/ui\/collapsible"/);
  assert.match(section, /const open = prefs\.novelUpdatesSectionOpen;/);
  assert.match(section, /open=\{open\}\s+onOpenChange=\{\(next\) => setPrefs\(\{ novelUpdatesSectionOpen: next \}\)\}/);
  // Collapsed, the bar still shows the summary line and its quick actions.
  assert.match(section, /\{!open && line && \(/);
  assert.match(section, /\{open \? full : quick\}/);
});

test("the novel page runs on the Radix primitives with a desktop action hierarchy", () => {
  const view = read("src/views/BookDetailView.tsx");
  assert.doesNotMatch(view, /<select\b/, "BookDetailView still renders a native <select>");
  assert.match(view, /<SortTrigger\s+label=\{t\(CHAPTER_SORT_FIELDS\[sortField\]\)\}/);
  assert.match(view, /<OptionSelect\s+label=\{t\("detail\.fieldStatus"\)\}/);
  assert.match(view, /<ToggleGroup\s+type="single"/);
  // One filled primary action in the hero.
  assert.equal([...view.matchAll(/variant="primary"\s+size="lg"/g)].length, 1);
  // Rare actions live in the header's overflow menu.
  const overflow = view.slice(view.indexOf("overflow={"), view.indexOf("<div\n        ref={scrollRef}"));
  for (const key of ["detail.editMetadataCover", "detail.exportEpub", "detail.migrateToAnother", "detail.shareCard", "detail.openInBrowserWindow", "common.openInBrowser", "detail.copySourceUrl"]) {
    assert.ok(overflow.includes(`t("${key}")`), `${key} is not in the overflow menu`);
  }
  // The library control holds the shelf choice and removal.
  assert.match(view, /<DropdownMenuRadioGroup[\s\S]+?setBookCategory[\s\S]+?removal\.remove\(\[removalBook\(book\)\]\)[\s\S]+?library\.removeFromLibrary/);
});

test("the main button opens the chapter the engine names and says which", () => {
  const view = read("src/views/BookDetailView.tsx");
  assert.match(view, /const startChapter = orderedChapters\.find\(\(c\) => c\.url === book\.continueChapterUrl && !c\.locked\);/);
  // The list still marks and jumps to the chapter read last.
  assert.match(view, /displayedChapters\.findIndex\(\(c\) => c\.url === book\.resumeChapterUrl\)/);

  const label = (chapter, options) => readButtonLabel(chapter, { started: true, imported: false, lang: "en", ...options }, tEnglish);
  assert.equal(label({ name: "Gate", chapterNumber: 12.5 }), "Continue chapter 12.5");
  assert.equal(label({ name: "Gate", chapterNumber: 1 }, { started: false }), "Start reading");
  // An imported book numbers its cover and preface too.
  assert.equal(label({ name: " Chapter I. Loomings ", chapterNumber: 3 }, { imported: true }), "Continue Chapter I. Loomings");
  assert.equal(label({ name: "Cover", chapterNumber: 1 }, { imported: true, started: false }), "Start Cover");
  assert.equal(label({ name: "Prologue", chapterNumber: 0 }), "Continue Prologue");
  assert.equal(label({ name: " ", chapterNumber: 2 }, { imported: true }), "Continue reading");
  assert.equal(label(undefined, { started: false }), "Start reading");
});

test("selection actions stay below the scrolling page, as in Downloads", () => {
  const view = read("src/views/BookDetailView.tsx");
  assert.match(view, /\{selectMode && \(\s+<div role="region" aria-label=\{t\("detail\.selectionRegion"\)\} className="shrink-0 border-t/);
  assert.doesNotMatch(view, /fixed bottom-5/);
});

test("chapter row actions appear on hover and on keyboard focus", () => {
  const row = read("src/components/ChapterRow.tsx");
  assert.match(row, /const reveal = "opacity-0 group-hover:opacity-100 group-focus-within:opacity-100 focus-visible:opacity-100";/);
});

test("the chapter listing from #62 is kept as it was", () => {
  const view = read("src/views/BookDetailView.tsx");
  assert.match(view, /const listEmpty = listInput \? chapterListEmpty\(listInput\) : null;/);
  assert.match(view, /const askForList = listInput \? shouldListChapters\(listInput\) : false;/);
  assert.match(view, /if \(askForList\) askForChapters\(false\);/);
  assert.match(view, /<ChapterListEmptyState\s+empty=\{listEmpty\}\s+onRetry=\{\(\) => askForChapters\(true\)\}/);
  assert.match(view, /function ChapterListEmptyState\(/);
});

test("the novel page files use logical sides so RTL mirrors", () => {
  for (const file of ["src/views/BookDetailView.tsx", "src/components/ChapterRow.tsx", "src/components/NovelUpdatesSection.tsx", "src/components/NewChapterAlertsButton.tsx"]) {
    const physical = [...read(file).matchAll(/(?<![\w-])-?(?:ml|mr|pl|pr|left|right|border-l|border-r|rounded-l|rounded-r)-[\w[.]+|\btext-(?:left|right)\b/g)];
    assert.deepEqual(physical.map((m) => m[0]), [], `${file} uses physical left/right utilities`);
  }
});

test("an imported book's cover data never shows as the custom cover's placeholder", () => {
  const view = read("src/views/BookDetailView.tsx");
  const [, condition] = view.match(/placeholder=\{(.*) \? book\.sourceNovel\.thumbnailUrl! : "https:\/\/…"\}/) ?? [];
  assert.ok(condition, "the placeholder must be guarded");
  const shown = (thumbnailUrl) => new Function("book", `return ${condition}`)({ sourceNovel: { thumbnailUrl } });
  assert.equal(shown("https://covers.example/1.jpg"), true);
  assert.equal(shown("data:image/png;base64,iVBORw0KGgo="), false);
  assert.equal(shown(null), false);
});

test("importing a file that is in the library already says so and offers to open the book", () => {
  const library = read("src/views/LibraryView.tsx");
  assert.match(library, /preview\.inLibrary \? "library\.alreadyAdded" : "chapterList\.importBook"/);
  assert.match(library, /preview\.inLibrary \? "bookLocker\.openFile" : "library\.addToLibrary"/);
  for (const file of readdirSync(new URL("../src/i18n/locales", import.meta.url))) {
    const catalog = JSON.parse(read(`src/i18n/locales/${file}`));
    for (const key of ["library.alreadyAdded", "library.progressKept", "bookLocker.openFile"]) assert.ok(catalog[key]?.trim(), `${file}: ${key}`);
  }
});

test("missing source offers direct Install when available in catalog, and pre-filters Extensions search", async (t) => {
  const { createElement: h } = await import("react");
  const { renderToStaticMarkup } = await import("react-dom/server");
  const { createServer } = await import("vite");
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { BookDetailView } = await server.ssrLoadModule("/src/views/BookDetailView.tsx");
  const { ExtensionsView } = await server.ssrLoadModule("/src/views/ExtensionsView.tsx");
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");

  const baseState = {
    view: "BOOK",
    busy: false,
    offline: false,
    sources: [],
    knownSourceNames: { "42": "Royal Road" },
    bookSourceName: "Royal Road",
    library: [],
    categories: [],
    updates: [],
    updateIssues: [],
    history: [],
    extensionRows: [
      {
        pkg: "io.grimoire.ext.royalroad",
        sourceId: "42",
        name: "Royal Road",
        lang: "en",
        repository: "official",
        availableVersion: "1.2.0",
        status: "AVAILABLE",
        adult: false,
      },
      {
        pkg: "io.grimoire.ext.scribble",
        sourceId: "43",
        name: "Scribble Hub",
        lang: "en",
        repository: "official",
        availableVersion: "1.0.0",
        status: "AVAILABLE",
        adult: false,
      },
    ],
    extensionInstalls: [],
    repositories: [{ repository: "official", enabled: true, refreshed: true, builtin: true, trusted: true, indexUrl: "https://example.invalid" }],
    contentLanguages: [],
    globalSearch: { query: "", pending: 0, skipped: 0, languages: [], results: [] },
    chapterListing: { "42:/fiction/1": { loading: false, empty: false, unsupported: false, sourceName: "Royal Road" } },
    book: {
      sourceId: "42",
      novelUrl: "/fiction/1",
      title: "Synced Fiction",
      genres: [],
      novel: { title: "Synced Fiction", genres: [] },
      sourceNovel: { title: "Synced Fiction", genres: [] },
      overrides: {},
      inLibrary: true,
      started: false,
      chapterSortOrder: "NUMBER_ASC",
      readChapters: [],
      totalChapters: 0,
      readCount: 0,
      unreadCount: 0,
      downloadedCount: 0,
      lockedCount: 0,
      chapters: [],
    },
  };

  const plain = (html) => html.replace(/[\u2066\u2069]/g, "");
  const withCatalog = plain(renderToStaticMarkup(
    h(I18nProvider, null, h(UiProviders, null, h(BookDetailView, { state: baseState, onOpenExtensions: () => {} }))),
  ));
  assert.ok(withCatalog.includes("Royal Road isn&#x27;t installed"));
  assert.ok(withCatalog.includes("Install Royal Road"));
  assert.ok(withCatalog.includes("Open Extensions"));

  const withoutCatalog = plain(renderToStaticMarkup(
    h(I18nProvider, null, h(UiProviders, null, h(BookDetailView, { state: { ...baseState, extensionRows: [] }, onOpenExtensions: () => {} }))),
  ));
  assert.ok(withoutCatalog.includes("Royal Road isn&#x27;t installed"));
  assert.ok(!withoutCatalog.includes("Install Royal Road"));
  assert.ok(withoutCatalog.includes("Open Extensions"));

  const prefilteredExt = renderToStaticMarkup(
    h(I18nProvider, null, h(UiProviders, null,
      h(ExtensionsView, { state: { ...baseState, view: "EXTENSIONS" }, initialSearch: { query: "Royal Road", seq: 1 } }))),
  );
  assert.match(prefilteredExt, /value="Royal Road"/);
  assert.ok(prefilteredExt.includes("Royal Road"));
  assert.ok(!prefilteredExt.includes("Scribble Hub"));

  // Repository and extension consent stays available even when the library is locked.
  for (const hiddenShelvesUnlocked of [false, true]) {
    const state = {
      ...baseState, view: "EXTENSIONS", hiddenShelvesUnlocked,
      hasHiddenShelves: true, hiddenShelfPinConfigured: true,
      cloud: { extensionSyncAvailable: true, syncExtensionsEnabled: true },
      extensionSync: {
        offers: [{ repoId: "sample", token: "offer", name: "Example Catalog", host: "example.org",
          alreadyEnrolled: false, extensions: [{ pkg: "sample.title", name: "Sample Stories", lang: "en" }] }],
        hiddenCount: 2, restoreToken: "restore",
      },
    };
    const offers = renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null,
      h(ExtensionsView, { state, initialSearch: null }))));
    assert.match(offers, /data-extension-sync-card="true"/);
    assert.match(offers, /Example Catalog/);
    assert.match(offers, /Dismissed offers/);
    assert.match(offers, /Review/);
  }

  const normalExt = renderToStaticMarkup(
    h(I18nProvider, null, h(UiProviders, null,
      h(ExtensionsView, { state: { ...baseState, view: "EXTENSIONS" }, initialSearch: null }))),
  );
  assert.ok(normalExt.includes("Royal Road"));
  assert.ok(normalExt.includes("Scribble Hub"));
});
