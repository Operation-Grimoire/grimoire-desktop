import assert from "node:assert/strict";
import { test } from "node:test";
import {
  groupExtensions,
  matchesContentLanguage,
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
