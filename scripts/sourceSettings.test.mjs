import assert from "node:assert/strict";
import { test } from "node:test";
import {
  configurableSourceFor,
  defaultNote,
  hasStoredValues,
  isDirty,
  pruneDrafts,
  shownValue,
} from "../src/utils/sourceSettings.ts";

const field = (key, type, value, extra = {}) => ({
  key,
  type,
  title: key,
  summary: null,
  default: type === "SWITCH" ? "false" : "",
  value,
  isDefault: true,
  hasValue: value.length > 0,
  ...extra,
});

test("finds the settings source of an installed extension by package", () => {
  const sources = [
    { sourceId: "1", name: "Plain", lang: "en", adult: false, pkg: "io.grimoire.extension.plain", configurable: false },
    { sourceId: "2", name: "Config", lang: "en", adult: false, pkg: "io.grimoire.extension.config", configurable: true },
  ];
  assert.equal(configurableSourceFor(sources, "io.grimoire.extension.config")?.sourceId, "2");
  assert.equal(configurableSourceFor(sources, "io.grimoire.extension.plain"), null);
  assert.equal(configurableSourceFor(sources, "io.grimoire.extension.missing"), null);
});

test("a draft is dirty only when it differs from what is stored", () => {
  const mirror = field("mirror", "TEXT", "a.example");
  assert.equal(isDirty(mirror, undefined), false);
  assert.equal(isDirty(mirror, "a.example"), false);
  assert.equal(isDirty(mirror, "b.example"), true);
  assert.equal(isDirty(mirror, ""), true);

  const token = field("token", "PASSWORD", "", { hasValue: true });
  assert.equal(isDirty(token, ""), false);
  assert.equal(isDirty(token, "x"), true);
});

test("a password never shows a stored value", () => {
  assert.equal(shownValue(field("token", "PASSWORD", "", { hasValue: true }), undefined), "");
  assert.equal(shownValue(field("mirror", "TEXT", "a.example"), undefined), "a.example");
  assert.equal(shownValue(field("mirror", "TEXT", "a.example"), "typed"), "typed");
});

test("saved or removed fields drop their drafts", () => {
  const fields = [field("mirror", "TEXT", "saved.example"), field("token", "PASSWORD", "")];
  assert.deepEqual(pruneDrafts(fields, { mirror: "saved.example", token: "pending", gone: "x" }), { token: "pending" });
});

test("the default note says what reset would restore", () => {
  assert.equal(defaultNote(field("mirror", "TEXT", "x")), "Default");
  assert.equal(defaultNote(field("mirror", "TEXT", "x", { isDefault: false, default: "d.example" })), "Default: d.example");
  assert.equal(defaultNote(field("mirror", "TEXT", "x", { isDefault: false })), "Default: empty");
  assert.equal(defaultNote(field("adult", "SWITCH", "false", { isDefault: false, default: "true" })), "Default: On");
  assert.equal(defaultNote(field("token", "PASSWORD", "", { hasValue: true, isDefault: false })), "Saved");
  assert.equal(defaultNote(field("token", "PASSWORD", "", { hasValue: false, isDefault: false })), "Saved as empty");
  assert.equal(defaultNote(field("token", "PASSWORD", "")), "Not set");
  // A secret the source declares as its default is not reported as saved.
  assert.equal(defaultNote(field("token", "PASSWORD", "", { hasValue: true })), "Default");
  assert.equal(hasStoredValues([field("a", "TEXT", "")]), false);
  assert.equal(hasStoredValues([field("a", "TEXT", ""), field("b", "SWITCH", "true", { isDefault: false })]), true);
});
