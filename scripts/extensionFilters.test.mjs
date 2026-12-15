import assert from "node:assert/strict";
import { test } from "node:test";
import {
  groupExtensions,
  groupSourcesByLanguage,
  matchesContentLanguage,
  normalizeContentLanguages,
  toggleContentLanguage,
} from "../src/utils/extensionFilters.ts";

const row = (pkg, name, lang, status, adult = false) => ({
  pkg,
  name,
  lang,
  status,
  adult,
  repository: "official",
  installedVersion: status === "AVAILABLE" ? null : "1.0",
  availableVersion: "1.1",
  reason: null,
});

const rows = [
  row("io.grimoire.extension.en.zeta", "zeta", "en", "INSTALLED"),
  row("io.grimoire.extension.en.alpha", "Alpha", "en", "UPDATE"),
  row("io.grimoire.extension.ja.kaze", "Kaze", "ja", "UPDATE", true),
  row("io.grimoire.extension.all.multi", "Multi", "all", "AVAILABLE"),
  row("io.grimoire.extension.es.beta", "Beta", "es", "AVAILABLE", true),
  row("io.grimoire.extension.en.gamma", "gamma", "en", "INCOMPATIBLE"),
];
const none = { query: "", contentLanguages: [], adult: "ALL" };
const names = (list) => list.map((r) => r.name);

test("rows split into installed, updates and available, each sorted by name", () => {
  const groups = groupExtensions(rows, none);
  assert.deepEqual(names(groups.installed), ["Alpha", "Kaze", "zeta"]);
  assert.deepEqual(names(groups.updates), ["Alpha", "Kaze"]);
  assert.deepEqual(names(groups.available), ["Beta", "gamma", "Multi"]);
  assert.deepEqual(groups.languages, ["en", "es", "ja"]);
  assert.equal(groups.updateCount, 2);
});

test("content languages hide other languages but never multi-language sources", () => {
  const groups = groupExtensions(rows, { ...none, contentLanguages: ["ja"] });
  assert.deepEqual(names(groups.installed), ["Kaze"]);
  assert.deepEqual(names(groups.available), ["Multi"]);
  // The update count and language list ignore filters.
  assert.equal(groups.updateCount, 2);
  assert.deepEqual(groups.languages, ["en", "es", "ja"]);
  assert.equal(matchesContentLanguage("EN", ["en"]), true);
  assert.equal(matchesContentLanguage("en", []), true);
});

test("the adult filter hides or keeps only 18+ sources", () => {
  assert.deepEqual(names(groupExtensions(rows, { ...none, adult: "HIDE" }).updates), ["Alpha"]);
  const only = groupExtensions(rows, { ...none, adult: "ONLY" });
  assert.deepEqual(names([...only.installed, ...only.available]), ["Kaze", "Beta"]);
});

test("search matches name, package and exact language code", () => {
  assert.deepEqual(names(groupExtensions(rows, { ...none, query: "ALP" }).installed), ["Alpha"]);
  assert.deepEqual(names(groupExtensions(rows, { ...none, query: "extension.es" }).available), ["Beta"]);
  assert.deepEqual(names(groupExtensions(rows, { ...none, query: "ja" }).installed), ["Kaze"]);
});

test("toggling a language expands 'all' first and keeps an explicit full list", () => {
  const offered = ["en", "es", "ja"];
  assert.deepEqual(toggleContentLanguage("es", [], offered), ["en", "ja"]);
  assert.deepEqual(toggleContentLanguage("ES", ["en"], offered), ["en", "es"]);
  assert.deepEqual(toggleContentLanguage("en", ["en"], offered), []);
  assert.deepEqual(toggleContentLanguage("ja", ["en", "es"], offered), ["en", "es", "ja"]);
});

test("a conflict warns on the installed row instead of listing the package again", () => {
  const rows = [
    row("a", "Alpha", "en", "INSTALLED"),
    { ...row("a", "Alpha", "en", "CONFLICT"), reason: "Same version with different contents" },
    row("b", "Beta", "en", "AVAILABLE"),
  ];
  const groups = groupExtensions(rows, { query: "", contentLanguages: [], adult: "ALL" });
  assert.deepEqual(groups.installed.map((r) => [r.pkg, r.reason]), [["a", "Same version with different contents"]]);
  assert.deepEqual(groups.available.map((r) => r.pkg), ["b"]);
});

test("an installed row keeps its own reason over a conflict warning", () => {
  const rows = [
    { ...row("a", "Alpha", "en", "UNAVAILABLE"), reason: "Could not load" },
    { ...row("a", "Alpha", "en", "CONFLICT"), reason: "Same version with different contents" },
  ];
  const groups = groupExtensions(rows, { query: "", contentLanguages: [], adult: "ALL" });
  // The load failure explains why the source is missing, so it is the one shown; the package is still listed once.
  assert.deepEqual(groups.installed.map((r) => [r.pkg, r.reason]), [["a", "Could not load"]]);
  assert.deepEqual(groups.available, []);
});

test("saved content languages are trimmed, lowercased and deduplicated", () => {
  assert.deepEqual(normalizeContentLanguages([" EN", "en", "", "  ", 4, null, "Ja"]), ["en", "ja"]);
  assert.deepEqual(normalizeContentLanguages("en"), []);
  assert.deepEqual(normalizeContentLanguages(undefined), []);
});

test("the Browse source picker pins, filters by language and groups the rest", () => {
  const source = (sourceId, name, lang) => ({ sourceId, name, lang });
  const sources = [
    source("1", "Zeta", "en"),
    source("2", "alpha", "en"),
    source("3", "Kakuyomu", "ja"),
    source("4", "Syosetu", "ja"),
    source("5", "Multi A", "all"),
    source("6", "Multi B", "multi"),
    source("7", "Unknown", ""),
    source("8", "TuNovela", "es"),
  ];
  const picker = groupSourcesByLanguage(sources, ["en"], ["4", "1"], "8");
  // A pinned source in a filtered-out language stays hidden; pinned order follows the source list.
  assert.deepEqual(picker.pinned.map((s) => s.sourceId), ["1"]);
  // The open source stays even though Spanish is filtered out, and every multi-language code shares a group.
  assert.deepEqual(
    picker.groups.map((g) => [g.lang, g.sources.map((s) => s.name)]),
    // Groups sort by label: "English", "Multiple languages", "Spanish (español)".
    [
      ["en", ["alpha"]],
      ["multi", ["Multi A", "Multi B", "Unknown"]],
      ["es", ["TuNovela"]],
    ],
  );
  assert.equal(picker.hiddenCount, 2);
});
