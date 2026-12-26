import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { en } from "../src/i18n/en.ts";
import {
  auditAndroidPreflight,
  auditCoverage,
  checkPluralForms,
  COMPLETE_FAMILIES,
  FALLBACK_CEILINGS,
  findInvalidBraces,
  formatCoverageReport,
  loadRepositoryI18n,
} from "./i18n-coverage.mjs";

test("shipped catalogs pass all dynamic coverage, structural, and complete-family gates without Android", () => {
  const data = loadRepositoryI18n();
  const report = auditCoverage(data);

  assert.equal(report.totalKeys, Object.keys(en).length, "denominator is derived dynamically from en.ts");
  assert.deepEqual(report.englishInvalidBraces, []);
  assert.deepEqual(report.unresolvedMappingKeys, []);
  assert.deepEqual(report.structuralErrors, []);
  assert.deepEqual(report.gateFailures, []);
  assert.equal(report.ok, true);
  assert.equal(report.locales.length, 18);

  for (const loc of report.locales) {
    assert.equal(loc.present, report.totalKeys, loc.code);
    assert.equal(loc.fallback, 0, loc.code);
    assert.deepEqual(loc.missingKeys, [], loc.code);
    assert.deepEqual(loc.extraKeys, [], loc.code);
    assert.deepEqual(loc.placeholderErrors, [], loc.code);
    assert.equal(loc.different + loc.identical, loc.present, `${loc.code}: different + identical == present`);
    assert.equal(loc.fallbackCeiling, 0, loc.code);
    assert.deepEqual(loc.orphanSourceEntries, [], `${loc.code}: no orphan desktop sources`);
    assert.deepEqual(loc.invalidBraces, [], `${loc.code}: no invalid braces`);
    assert.deepEqual(loc.pluralFormErrors, [], `${loc.code}: no per-form plural errors`);
  }

  const text = formatCoverageReport(report);
  assert.match(text, /English keys:/);
  assert.match(text, /Locale\s+Present\s+Identical\s+Fallback\s+Ceiling/);
});

test("detects a removed translation both in a complete family and via the non-increasing fallback ceiling", () => {
  const english = {
    "cloud.signIn": "Sign in",
    "cloud.sync": "Sync",
    "updates.title": "Updates",
    "updates.extra": "Extra",
  };
  const base = {
    english,
    localeCodes: ["de"],
    androidMap: { "cloud.signIn": "sign_in", "cloud.sync": "sync", "updates.title": "updates" },
    completeFamilies: ["cloud"],
    fallbackCeilings: { default: 1 },
  };

  // Baseline: 1 missing key ("updates.extra"), complete family "cloud" intact -> passes.
  const green = auditCoverage({
    ...base,
    catalogs: { de: { "cloud.signIn": "Anmelden", "cloud.sync": "Synchronisieren", "updates.title": "Updates" } },
  });
  assert.equal(green.ok, true);
  assert.equal(green.locales[0].identical, 1, "Updates == Updates counts as identical, not fallback");
  assert.equal(green.locales[0].fallback, 1);
  assert.deepEqual(green.locales[0].missingKeys, ["updates.extra"]);
  assert.deepEqual(green.locales[0].missingByPrefix, { updates: 1 });

  // Removing a translation from a complete family fails both gates.
  const removedComplete = auditCoverage({
    ...base,
    catalogs: { de: { "cloud.signIn": "Anmelden", "updates.title": "Updates" } },
  });
  assert.equal(removedComplete.ok, false);
  assert.deepEqual(removedComplete.locales[0].missingCompleteFamilyKeys, { cloud: ["cloud.sync"] });
  assert.ok(removedComplete.gateFailures.some((f) => f.includes('complete family "cloud" regressed')));
  assert.ok(removedComplete.gateFailures.some((f) => f.includes("exceeds non-increasing ceiling")));

  // Removing a non-complete-family translation still trips the non-increasing fallback ceiling.
  const removedOther = auditCoverage({
    ...base,
    catalogs: { de: { "cloud.signIn": "Anmelden", "cloud.sync": "Synchronisieren" } },
  });
  assert.equal(removedOther.ok, false);
  assert.ok(removedOther.gateFailures.some((f) => f.includes("fallback count 2 exceeds non-increasing ceiling 1")));
});

test("a complete catalog cannot mask a missing Desktop source", () => {
  const report = auditCoverage({
    english: { "settings.title": "Settings" },
    localeCodes: ["de"],
    catalogs: { de: { "settings.title": "Einstellungen" } },
  });
  assert.equal(report.locales[0].fallback, 0);
  assert.equal(report.ok, false);
  assert.deepEqual(report.structuralErrors, ["de settings.title: shipped translation missing from desktop source"]);
});

test("detects renamed placeholders, invalid braces, orphan desktop sources, and per-form plural errors", () => {
  const english = {
    "greet.user": "Hello {name}",
    "backup.restoreNovels": {
      one: "{file} has {count} novel.",
      other: "{file} has {count} novels.",
    },
    "items.count": {
      one: "{count} item",
      other: "{count} items",
    },
  };

  // Renamed placeholder in plain string & missing non-count parameter in one plural form.
  const bad = auditCoverage({
    english,
    localeCodes: ["de"],
    androidMap: { "gone.key": "android_gone" },
    catalogs: {
      de: {
        "greet.user": "Hallo {user}",
        "backup.restoreNovels": {
          one: "Enthält {count} Roman.", // Drops {file} in `one`, even though `other` has {file}!
          other: "{file} enthält {count} Romane.",
        },
        "items.count": {
          one: "Ein Eintrag", // Omitting {count} in singular form is allowed when `other` keeps {count}.
          other: "{count} Einträge",
        },
      },
    },
    desktopSources: {
      de: {
        "orphan.key": "Verwaist",
      },
    },
    completeFamilies: [],
    fallbackCeilings: { default: 0 },
  });

  assert.equal(bad.ok, false);
  assert.deepEqual(bad.unresolvedMappingKeys, ["gone.key"]);
  assert.ok(bad.locales[0].placeholderErrors.some((e) => e.includes("greet.user")));
  assert.ok(
    bad.locales[0].pluralFormErrors.some((e) => e.includes("backup.restoreNovels.one") && e.includes("{file}")),
    "per-form scan catches {file} dropped from singular form even though union across forms contains {file}",
  );
  assert.ok(
    bad.locales[0].pluralFormErrors.every((e) => !e.includes("items.count")),
    "omitting {count} in a singular form is allowed when other keeps {count}",
  );
  assert.deepEqual(bad.locales[0].orphanSourceEntries, [{ key: "orphan.key", reason: "not in en.ts" }]);

  // Invalid braces detector catches unclosed, empty, nested, and stray braces.
  assert.deepEqual(findInvalidBraces("Hello {name}, {count} left"), []);
  assert.ok(findInvalidBraces("Hello {name").length > 0);
  assert.ok(findInvalidBraces("Hello name}").length > 0);
  assert.ok(findInvalidBraces("Hello {}").length > 0);
  assert.ok(findInvalidBraces("Hello {bad name}").length > 0);

  // Per-form check catches renamed placeholder inside one plural form even if another form has {count}.
  const renamedInForm = checkPluralForms(
    "items.count",
    { one: "{num} Eintrag", other: "{count} Einträge" },
    english["items.count"],
    "de",
  );
  assert.ok(renamedInForm.some((e) => e.includes("unexpected placeholder {num}")));
});

test("Android read-only preflight distinguishes missing resources, shape errors, unsafe PIN-meaning drift, and advisory wording drift", () => {
  const resDir = mkdtempSync(join(tmpdir(), "grimoire-i18n-preflight-"));
  try {
    mkdirSync(join(resDir, "values"), { recursive: true });
    mkdirSync(join(resDir, "values-de"), { recursive: true });
    writeFileSync(
      join(resDir, "values/strings.xml"),
      `<resources>
        <string name="hidden_remove_pin_action">Remove PIN and unhide all</string>
        <string name="hidden_remove_pin_message">All hidden categories will become visible to anyone using the app.</string>
        <string name="updates_empty">No updates yet. Pull down to refresh.</string>
        <string name="wrong_shape">Just a string</string>
        <string name="clean_title">Updates</string>
      </resources>`,
    );
    writeFileSync(
      join(resDir, "values-de/strings.xml"),
      `<resources>
        <string name="hidden_remove_pin_action">PIN entfernen und alle einblenden</string>
        <string name="hidden_remove_pin_message">Alle versteckten Kategorien werden sichtbar.</string>
        <string name="updates_empty">Noch keine Updates.</string>
        <string name="wrong_shape">Nur ein Text</string>
        <string name="clean_title">Updates</string>
      </resources>`,
    );

    const english = {
      "hidden.removePin": "Remove PIN",
      "hidden.removePinMessage": "Hidden categories stay hidden until you set a new PIN.",
      "tasks.noNewChapters": "No new chapters",
      "items.count": { one: "{count} item", other: "{count} items" },
      "updates.title": "Updates",
      "cloud.missing": "Cloud only",
    };
    const androidMap = {
      "hidden.removePin": "hidden_remove_pin_action",
      "hidden.removePinMessage": "hidden_remove_pin_message",
      "tasks.noNewChapters": "updates_empty",
      "items.count": ["wrong_shape", "count"],
      "updates.title": "clean_title",
      "cloud.missing": "android_does_not_exist",
    };

    const preflight = auditAndroidPreflight({
      resDir,
      androidMap,
      english,
      localeCodes: ["de"],
    });

    assert.equal(preflight.ok, false);
    assert.deepEqual(
      preflight.missingResources.map((m) => [m.locale, m.key, m.androidName]),
      [["en", "cloud.missing", "android_does_not_exist"]],
    );
    assert.deepEqual(
      preflight.shapeErrors.map((e) => [e.locale, e.key]),
      [
        ["en", "items.count"],
        ["de", "items.count"],
      ],
    );

    // Unsafe PIN-meaning drift is flagged as an explicit failure, separate from advisory wording drift.
    assert.deepEqual(
      preflight.unsafeMappings.map((u) => u.key).sort(),
      ["hidden.removePin", "hidden.removePinMessage"],
    );
    assert.deepEqual(
      preflight.wordingDrift.map((w) => w.key),
      ["tasks.noNewChapters"],
      "advisory wording drift stays separate from unsafe mappings and structural failures",
    );

    // Pure advisory wording drift without structural/unsafe issues still passes preflight.ok.
    const advisoryOnly = auditAndroidPreflight({
      resDir,
      androidMap: { "tasks.noNewChapters": "updates_empty", "updates.title": "clean_title" },
      english,
      localeCodes: ["de"],
    });
    assert.equal(advisoryOnly.ok, true);
    assert.equal(advisoryOnly.wordingDrift.length, 1);
    assert.equal(advisoryOnly.unsafeMappings.length, 0);
  } finally {
    rmSync(resDir, { recursive: true, force: true });
  }
});

test("gates stay merge-safe when additional translated keys are added to en.ts and locales", () => {
  // Simulates a concurrent branch extending en.ts (including complete families) with translated keys.
  const data = loadRepositoryI18n();
  const extendedEnglish = {
    ...data.english,
    "cloud.concurrentFeature": "Concurrent sync detail",
    "bookLocker.concurrentAction": "Manage concurrent files",
    "settings.concurrentLabel": "Concurrent setting",
  };
  const extendedCatalogs = {};
  const extendedDesktopSources = {};
  for (const code of data.localeCodes) {
    extendedCatalogs[code] = {
      ...data.catalogs[code],
      "cloud.concurrentFeature": `[${code}] Concurrent sync detail`,
      "bookLocker.concurrentAction": `[${code}] Manage concurrent files`,
      "settings.concurrentLabel": `[${code}] Concurrent setting`,
    };
    extendedDesktopSources[code] = {
      ...data.desktopSources[code],
      "cloud.concurrentFeature": `[${code}] Concurrent sync detail`,
      "bookLocker.concurrentAction": `[${code}] Manage concurrent files`,
      "settings.concurrentLabel": `[${code}] Concurrent setting`,
    };
  }
  const report = auditCoverage({
    ...data,
    english: extendedEnglish,
    catalogs: extendedCatalogs,
    desktopSources: extendedDesktopSources,
  });
  assert.equal(report.ok, true);
  assert.equal(report.totalKeys, Object.keys(en).length + 3);
  assert.deepEqual(report.gateFailures, []);
  assert.deepEqual(report.structuralErrors, []);
  assert.ok(COMPLETE_FAMILIES.includes("cloud"));
  assert.ok(COMPLETE_FAMILIES.includes("bookLocker"));
  assert.equal(FALLBACK_CEILINGS.default, 0);
});
