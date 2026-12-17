import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { test } from "node:test";
import { en } from "../src/i18n/en.ts";
import { GUIDED_TOURS } from "../src/utils/guidedTours.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

const NEW_KEYS = [
  "reader.moreActions",
  "reader.tabText",
  "reader.tabLayout",
  "reader.tabBehavior",
  "browse.searchSources",
  "browse.noSourceMatch",
  "browse.listing",
  "extensions.moreActions",
  "updates.moreActions",
  "history.recordShort",
  "history.moreActions",
];

test("the reader, browse and list-view strings exist and are translated everywhere", () => {
  for (const key of NEW_KEYS) assert.ok(key in en, `${key} is not in en.ts`);
  const locales = readdirSync(new URL("../src/i18n/locales", import.meta.url)).filter((f) => f.endsWith(".json"));
  assert.equal(locales.length, 18);
  for (const file of locales) {
    const catalog = JSON.parse(read(`src/i18n/locales/${file}`));
    const missing = NEW_KEYS.filter((k) => !catalog[k]?.trim());
    assert.deepEqual(missing, [], `${file} is missing strings`);
    assert.match(catalog["browse.noSourceMatch"], /\{query\}/, `${file} drops {query}`);
  }
});

/** Every view and component outside the book page, which Phase 1B reworks. */
function sourceFiles() {
  const out = [];
  for (const dir of ["src/views", "src/components"]) {
    for (const name of readdirSync(new URL(`../${dir}`, import.meta.url))) {
      if (name.endsWith(".tsx")) out.push(`${dir}/${name}`);
    }
  }
  return out.filter((f) => f !== "src/views/BookDetailView.tsx");
}

test("no native select, range or checkbox input is left outside the book page", () => {
  for (const file of sourceFiles()) {
    const src = read(file).replace(/\/\*[\s\S]*?\*\/|\/\/.*$/gm, "");
    assert.doesNotMatch(src, /<select\b/, `${file} renders <select>`);
    assert.doesNotMatch(src, /type="range"/, `${file} renders a range input`);
    assert.doesNotMatch(src, /type="checkbox"/, `${file} renders a checkbox input`);
  }
});

test("every guided tour step still has a target on screen", () => {
  const sources = [...sourceFiles(), "src/App.tsx"].map(read).join("\n");
  for (const tour of GUIDED_TOURS) {
    for (const step of tour.steps) {
      if (!step.target) continue;
      const nav = step.target.startsWith("nav-") ? step.target.slice(4) : null;
      const found =
        sources.includes(`data-tour="${step.target}"`) ||
        sources.includes(`tourTarget="${step.target}"`) ||
        (nav !== null && sources.includes(`tourId="${nav}"`));
      assert.ok(found, `${tour.id} step ${step.target} has no element`);
    }
  }
});

test("the reader's typography panel is a popover with Text, Layout and Behaviour tabs", () => {
  const reader = read("src/views/ReaderView.tsx");
  assert.match(reader, /<Popover open=\{showSettings\} onOpenChange=\{setShowSettings\}>/);
  for (const tab of ["text", "layout", "behavior"]) assert.match(reader, new RegExp(`<TabsContent value="${tab}"`));
  assert.match(reader, /<Slider\b/);
  // Secondary chapter actions moved into the ⋯ menu; the tour step points at it.
  const menu = reader.slice(reader.indexOf("<DropdownMenu>"), reader.indexOf("</DropdownMenu>"));
  assert.match(menu, /data-tour="reader-mark-read"/);
  for (const key of ["reader.markRead", "reader.saveOffline", "reader.revealImages"]) assert.ok(menu.includes(key), key);
});

test("read aloud keeps speed and pitch on sliders behind its options button", () => {
  const bar = read("src/components/ReadAloudBar.tsx");
  const popover = bar.slice(bar.indexOf("<PopoverContent"), bar.indexOf("</PopoverContent>"));
  assert.match(popover, /aria-label=\{t\("readAloud\.speed"\)\}/);
  assert.match(popover, /aria-label=\{t\("readAloud\.pitch"\)\}/);
  assert.doesNotMatch(bar.slice(0, bar.indexOf("<Popover ")), /readAloud\.speed/);
});

test("the filter drawer and quick view are Radix sheets", () => {
  for (const file of ["src/components/FilterDrawer.tsx", "src/components/NovelQuickViewSheet.tsx"]) {
    const src = read(file);
    assert.match(src, /<Sheet open onOpenChange=/, file);
    assert.match(src, /<SheetContent side="end"/, file);
  }
});

/** The text of each destructive menu item in [src]. */
const destructiveItems = (src) =>
  src.split('<DropdownMenuItem variant="destructive"').slice(1).map((part) => part.slice(0, part.indexOf("</DropdownMenuItem>")));

test("destructive list actions live in the overflow menu", () => {
  const updates = destructiveItems(read("src/views/UpdatesView.tsx"));
  for (const key of ["updates.clear", "updates.dismissAllIssues"]) {
    assert.ok(updates.some((item) => item.includes(`t("${key}")`)), key);
  }
  assert.ok(destructiveItems(read("src/views/HistoryView.tsx")).some((item) => item.includes('t("history.clearAll")')));
});

test("the source picker searches, groups and marks signed-in sources", () => {
  const picker = read("src/components/SourcePicker.tsx");
  assert.match(picker, /role="searchbox"/);
  assert.match(picker, /role="listbox"/);
  assert.match(picker, /t\("browse\.pinned"\)/);
  assert.match(picker, /hasSourceSession\(s\) \? <Badge/);
  const browse = read("src/views/BrowseView.tsx");
  assert.match(browse, /<span className="flex" data-tour="browse-sources">\s*<SourcePicker/);
});
