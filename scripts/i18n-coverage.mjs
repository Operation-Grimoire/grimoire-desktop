#!/usr/bin/env node
// Read-only localization coverage, structural integrity, and Android preflight audit.
//
// Usage:
//   node --experimental-strip-types scripts/i18n-coverage.mjs
//   node --experimental-strip-types scripts/i18n-coverage.mjs --verbose
//   node --experimental-strip-types scripts/i18n-coverage.mjs --json
//   node --experimental-strip-types scripts/i18n-coverage.mjs --android ../grimoire/app/src/main/res
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { en } from "../src/i18n/en.ts";
import { htmlLangOf, LOCALES } from "../src/i18n/locales.ts";
import { isPluralMessage, placeholdersOf } from "../src/i18n/format.ts";
import {
  androidFolder,
  convertPlaceholders,
  desktopTranslationProblem,
  parseAndroidStrings,
} from "./i18n-sync.mjs";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");

/** Prefix families that are 100% translated across all shipped locales and must never regress. */
export const COMPLETE_FAMILIES = [
  "bookLocker",
  "chapterList",
  "cloud",
  "downloads",
  "github",
  "migrate",
  "nu",
  "privacy",
  "sourceSession",
  "theme",
  "webMenu",
];

/** New English keys must ship with translations in every locale. */
export const FALLBACK_CEILINGS = { default: 0 };

/**
 * Semantic inversion guards for Android resource preflight.
 * These catch meanings that diverge dangerously from Desktop behavior even when types and
 * placeholders match cleanly, keeping them distinct from ordinary advisory wording drift.
 */
export const UNSAFE_MAPPING_RULES = [
  {
    key: "hidden.removePinMessage",
    reason:
      "Android resource implies removing the PIN makes hidden categories visible, contradicting Desktop's rule that hidden categories stay hidden.",
    isUnsafe: (androidEnText, desktopEnText) => {
      const desktopKeepsHidden = /\bstay\s+hidden\b/i.test(desktopEnText);
      const androidReveals =
        /\b(become\s+visible|visible\s+to|unhide|shown\s+to|revealed)\b/i.test(androidEnText) &&
        !/\bstay\s+hidden\b/i.test(androidEnText);
      return desktopKeepsHidden && androidReveals;
    },
  },
  {
    key: "hidden.removePin",
    reason:
      "Android action label implies removing the PIN unhides categories, contradicting Desktop's rule that hidden categories stay hidden.",
    isUnsafe: (androidEnText, desktopEnText) =>
      !/\bunhide\b/i.test(desktopEnText) && /\bunhide\b/i.test(androidEnText),
  },
];

const PLURAL_CATEGORIES = new Set(["zero", "one", "two", "few", "many", "other"]);

function normalizeForComparison(value) {
  const raw = typeof value === "string" ? value : value.other;
  return raw.replace(/\.\.\./g, "…").replace(/[’‘]/g, "'").replace(/[“”]/g, '"').trim();
}

function readAndroidFolder(dir) {
  const merged = new Map();
  if (!existsSync(dir)) return merged;
  for (const file of readdirSync(dir).filter((f) => f.endsWith(".xml")).sort()) {
    for (const [name, value] of parseAndroidStrings(readFileSync(join(dir, file), "utf8"))) {
      merged.set(name, value);
    }
  }
  return merged;
}

/**
 * Finds malformed `{` or `}` brace sequences in a single string.
 * Valid placeholders are `{word}` where `word` matches `/^\w+$/`.
 */
export function findInvalidBraces(text) {
  if (typeof text !== "string") return [];
  const issues = [];
  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (ch === "{") {
      const rest = text.slice(i);
      const match = /^\{(\w+)\}/.exec(rest);
      if (match) {
        i += match[0].length - 1;
      } else {
        const close = text.indexOf("}", i + 1);
        const snippet = close === -1 ? text.slice(i, i + 24) : text.slice(i, Math.min(close + 1, i + 24));
        issues.push(`invalid brace "${snippet}"`);
        if (close !== -1) i = close;
      }
    } else if (ch === "}") {
      issues.push(`stray closing brace at index ${i}`);
    }
  }
  return issues;
}

/** Checks a message (plain string or plural object) for invalid braces across every form. */
export function findMessageBraceIssues(value) {
  if (typeof value === "string") return findInvalidBraces(value);
  if (!isPluralMessage(value)) return [];
  const issues = [];
  for (const [form, text] of Object.entries(value)) {
    if (typeof text !== "string") continue;
    for (const issue of findInvalidBraces(text)) issues.push(`${form}: ${issue}`);
  }
  return issues;
}

/**
 * Validates every plural form of a translated message individually.
 * Catches unknown/renamed placeholders in any form, missing non-{count} parameters in any form,
 * missing {count} in `other` when English's `other` expects it, empty forms, and invalid categories.
 */
export function checkPluralForms(key, value, englishValue, localeCode) {
  const errors = [];
  if (!isPluralMessage(englishValue)) return errors;
  if (!isPluralMessage(value)) {
    errors.push(`${key}: expected plural object with an "other" form`);
    return errors;
  }

  const validCategories = new Set(new Intl.PluralRules(htmlLangOf(localeCode)).resolvedOptions().pluralCategories);
  validCategories.add("zero");

  const expectedAll = new Set(placeholdersOf(englishValue));
  const englishOtherPlaceholders = new Set(placeholdersOf(englishValue.other));
  const requiredNonCount = [...englishOtherPlaceholders].filter((p) => p !== "{count}");

  for (const [form, text] of Object.entries(value)) {
    if (!PLURAL_CATEGORIES.has(form) || !validCategories.has(form)) {
      errors.push(`${key}.${form}: invalid plural category for ${localeCode}`);
    }
    if (typeof text !== "string" || text.trim().length === 0) {
      errors.push(`${key}.${form}: empty plural form`);
      continue;
    }
    const formPlaceholders = placeholdersOf(text);
    for (const ph of formPlaceholders) {
      if (!expectedAll.has(ph)) {
        errors.push(`${key}.${form}: unexpected placeholder ${ph} (expected subset of ${JSON.stringify([...expectedAll].sort())})`);
      }
    }
    for (const req of requiredNonCount) {
      if (!formPlaceholders.includes(req)) {
        errors.push(`${key}.${form}: missing required placeholder ${req}`);
      }
    }
    if (form === "other" && englishOtherPlaceholders.has("{count}") && !formPlaceholders.includes("{count}")) {
      errors.push(`${key}.other: missing required placeholder {count}`);
    }
  }

  return errors;
}

/** Reads the repository's i18n JSON sources without modifying anything on disk. */
export function loadRepositoryI18n(repoRoot = root) {
  const i18nDir = join(repoRoot, "src/i18n");
  const androidMap = JSON.parse(readFileSync(join(i18nDir, "sources/android-map.json"), "utf8"));
  const localeCodes = LOCALES.filter((l) => l.code !== "en").map((l) => l.code);
  const catalogs = {};
  const desktopSources = {};
  for (const code of localeCodes) {
    const catalogPath = join(i18nDir, `locales/${code}.json`);
    catalogs[code] = existsSync(catalogPath) ? JSON.parse(readFileSync(catalogPath, "utf8")) : {};
    const desktopPath = join(i18nDir, `sources/desktop/${code}.json`);
    desktopSources[code] = existsSync(desktopPath) ? JSON.parse(readFileSync(desktopPath, "utf8")) : {};
  }
  return { english: en, localeCodes, androidMap, catalogs, desktopSources };
}

/**
 * Audits all translated catalogs against `english` dynamically (no exact total/order snapshots).
 * Returns rich per-locale metrics plus gate failures.
 */
export function auditCoverage({
  english = en,
  localeCodes = LOCALES.filter((l) => l.code !== "en").map((l) => l.code),
  androidMap = {},
  catalogs = {},
  desktopSources = {},
  completeFamilies = COMPLETE_FAMILIES,
  fallbackCeilings = FALLBACK_CEILINGS,
} = {}) {
  const enKeys = Object.keys(english);
  const enKeySet = new Set(enKeys);
  const totalKeys = enKeys.length;

  const englishInvalidBraces = [];
  for (const key of enKeys) {
    for (const issue of findMessageBraceIssues(english[key])) {
      englishInvalidBraces.push({ key, issue });
    }
  }

  const unresolvedMappingKeys = Object.keys(androidMap)
    .filter((key) => !enKeySet.has(key))
    .sort();

  const familyKeys = Object.fromEntries(
    completeFamilies.map((prefix) => [prefix, enKeys.filter((k) => k.startsWith(`${prefix}.`))]),
  );

  const locales = [];
  const structuralErrors = [];
  const gateFailures = [];

  for (const { key, issue } of englishInvalidBraces) {
    structuralErrors.push(`en ${key}: ${issue}`);
  }
  for (const key of unresolvedMappingKeys) {
    structuralErrors.push(`android-map.json ${key}: key not found in en.ts`);
  }

  for (const code of localeCodes) {
    const catalog = catalogs[code] ?? {};
    const desktop = desktopSources[code] ?? {};
    const missingByPrefix = {};
    const missingKeys = [];
    const identicalKeys = [];
    const extraKeys = [];
    const orphanSourceEntries = [];
    const invalidBraces = [];
    const pluralFormErrors = [];
    const placeholderErrors = [];
    const shapeErrors = [];
    const emptyValues = [];
    const missingCompleteFamilyKeys = {};

    let present = 0;
    let different = 0;
    let fallback = 0;

    for (const key of Object.keys(catalog)) {
      if (!enKeySet.has(key)) {
        extraKeys.push(key);
        structuralErrors.push(`${code} ${key}: extra key not in en.ts`);
      }
    }

    for (const [key, value] of Object.entries(desktop)) {
      if (!enKeySet.has(key)) {
        orphanSourceEntries.push({ key, reason: "not in en.ts" });
        structuralErrors.push(`${code} desktop source ${key}: orphan entry not in en.ts`);
        continue;
      }
      if (key in androidMap) {
        orphanSourceEntries.push({ key, reason: "also mapped in android-map.json" });
        structuralErrors.push(`${code} desktop source ${key}: conflicts with android-map.json`);
        continue;
      }
      const desktopProblem = desktopTranslationProblem(key, value, english);
      if (desktopProblem) {
        orphanSourceEntries.push({ key, reason: desktopProblem });
        structuralErrors.push(`${code} desktop source ${key}: ${desktopProblem}`);
        continue;
      }
      if (JSON.stringify(catalog[key]) !== JSON.stringify(value)) {
        orphanSourceEntries.push({ key, reason: "differs from shipped locale catalog" });
        structuralErrors.push(`${code} desktop source ${key}: differs from shipped locales/${code}.json`);
      }
    }

    for (const key of enKeys) {
      const englishVal = english[key];
      const hasOwn = Object.prototype.hasOwnProperty.call(catalog, key);
      const val = hasOwn ? catalog[key] : undefined;
      const isEmptyString = typeof val === "string" && val.trim().length === 0;

      if (!hasOwn || val === undefined || isEmptyString) {
        fallback++;
        missingKeys.push(key);
        const prefix = key.split(".")[0];
        missingByPrefix[prefix] = (missingByPrefix[prefix] ?? 0) + 1;
        if (hasOwn && isEmptyString) {
          emptyValues.push(key);
          structuralErrors.push(`${code} ${key}: empty translation string`);
        }
        continue;
      }

      if (!Object.hasOwn(androidMap, key) && !Object.hasOwn(desktop, key)) {
        structuralErrors.push(`${code} ${key}: shipped translation missing from desktop source`);
      }

      present++;
      if (JSON.stringify(val) === JSON.stringify(englishVal)) {
        identicalKeys.push(key);
      } else {
        different++;
      }

      const problem = desktopTranslationProblem(key, val, english);
      if (problem) {
        if (problem.includes("shape")) {
          shapeErrors.push(`${key}: ${problem}`);
        } else {
          placeholderErrors.push(`${key}: ${problem}`);
        }
        structuralErrors.push(`${code} ${key}: ${problem}`);
      }

      for (const issue of findMessageBraceIssues(val)) {
        invalidBraces.push({ key, issue });
        structuralErrors.push(`${code} ${key}: ${issue}`);
      }

      if (isPluralMessage(englishVal)) {
        for (const err of checkPluralForms(key, val, englishVal, code)) {
          pluralFormErrors.push(err);
          structuralErrors.push(`${code} ${err}`);
        }
      }
    }

    for (const prefix of completeFamilies) {
      const missing = familyKeys[prefix].filter((k) => {
        const val = catalog[k];
        return val === undefined || (typeof val === "string" && val.trim().length === 0);
      });
      if (missing.length > 0) {
        missingCompleteFamilyKeys[prefix] = missing;
        gateFailures.push(
          `${code}: complete family "${prefix}" regressed (${missing.length} missing: ${missing.slice(0, 5).join(", ")})`,
        );
      }
    }

    const ceiling =
      Object.prototype.hasOwnProperty.call(fallbackCeilings, code)
        ? fallbackCeilings[code]
        : fallbackCeilings.default;
    if (typeof ceiling === "number" && fallback > ceiling) {
      gateFailures.push(`${code}: fallback count ${fallback} exceeds non-increasing ceiling ${ceiling}`);
    }

    const sortedMissingByPrefix = Object.fromEntries(
      Object.entries(missingByPrefix).sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])),
    );

    locales.push({
      code,
      totalKeys,
      present,
      different,
      identical: identicalKeys.length,
      identicalKeys,
      fallback,
      fallbackCeiling: ceiling ?? null,
      missingByPrefix: sortedMissingByPrefix,
      missingKeys,
      extraKeys,
      orphanSourceEntries,
      invalidBraces,
      pluralFormErrors,
      placeholderErrors,
      shapeErrors,
      emptyValues,
      missingCompleteFamilyKeys,
    });
  }

  return {
    totalKeys,
    englishInvalidBraces,
    unresolvedMappingKeys,
    locales,
    structuralErrors,
    gateFailures,
    ok: structuralErrors.length === 0 && gateFailures.length === 0,
  };
}

/**
 * Optional read-only preflight against an Android `app/src/main/res` directory (or in-memory
 * resource maps for tests). Explicitly distinguishes:
 * - missingResources (structural failure)
 * - shapeErrors (structural failure: type/placeholder/per-form errors)
 * - unsafeMappings (semantic failure: e.g. PIN-removal meaning inversion)
 * - wordingDrift (advisory only, never mixed with structural failure)
 */
export function auditAndroidPreflight({
  resDir,
  androidMap,
  english = en,
  localeCodes = LOCALES.filter((l) => l.code !== "en").map((l) => l.code),
  unsafeRules = UNSAFE_MAPPING_RULES,
  baseResources,
  localeResources,
}) {
  const base = baseResources ?? readAndroidFolder(join(resDir, "values"));
  const missingResources = [];
  const shapeErrors = [];
  const unsafeMappings = [];
  const wordingDrift = [];

  const rulesByKey = new Map();
  for (const rule of unsafeRules) {
    const list = rulesByKey.get(rule.key) ?? [];
    list.push(rule);
    rulesByKey.set(rule.key, list);
  }

  const entries = Object.entries(androidMap).map(([key, spec]) => {
    const [name, ...given] = Array.isArray(spec) ? spec : [spec];
    const params = given.length ? given : typeof english[key] === "object" ? ["count"] : [];
    return { key, name, params };
  });

  let resolvableBaseCount = 0;

  for (const { key, name, params } of entries) {
    if (!(key in english)) {
      shapeErrors.push({ key, androidName: name, locale: "en", message: "mapped key not in en.ts" });
      continue;
    }
    const ours = english[key];
    const source = base.get(name);
    if (source === undefined) {
      missingResources.push({ key, androidName: name, locale: "en" });
      continue;
    }
    if ((typeof source === "string") !== (typeof ours === "string")) {
      shapeErrors.push({ key, androidName: name, locale: "en", message: `plural shape differs from Android "${name}"` });
      continue;
    }

    let converted;
    try {
      converted =
        typeof source === "string"
          ? convertPlaceholders(source, params)
          : Object.fromEntries(Object.entries(source).map(([q, text]) => [q, convertPlaceholders(text, params)]));
    } catch (err) {
      shapeErrors.push({ key, androidName: name, locale: "en", message: err.message });
      continue;
    }

    const problem = desktopTranslationProblem(key, converted, english);
    if (problem) {
      shapeErrors.push({ key, androidName: name, locale: "en", message: problem });
      continue;
    }

    resolvableBaseCount++;

    const androidEnText = typeof converted === "string" ? converted : converted.other;
    const desktopEnText = typeof ours === "string" ? ours : ours.other;
    const matchingRules = rulesByKey.get(key) ?? [];
    let flaggedUnsafe = false;
    for (const rule of matchingRules) {
      if (rule.isUnsafe(androidEnText, desktopEnText)) {
        flaggedUnsafe = true;
        unsafeMappings.push({
          key,
          androidName: name,
          androidText: androidEnText,
          desktopText: desktopEnText,
          reason: rule.reason,
        });
      }
    }

    if (!flaggedUnsafe && normalizeForComparison(converted) !== normalizeForComparison(ours)) {
      wordingDrift.push({
        key,
        androidName: name,
        androidText: androidEnText,
        desktopText: desktopEnText,
      });
    }
  }

  for (const code of localeCodes) {
    const folder = androidFolder(code);
    const resources = localeResources ? (localeResources[code] ?? new Map()) : readAndroidFolder(join(resDir, folder));
    if (resources.size === 0) {
      missingResources.push({ key: "*", androidName: folder, locale: code });
      continue;
    }
    for (const { key, name, params } of entries) {
      if (!(key in english) || !base.has(name)) continue;
      const value = resources.get(name);
      if (value === undefined) {
        missingResources.push({ key, androidName: name, locale: code });
        continue;
      }
      if ((typeof value === "string") !== (typeof english[key] === "string")) {
        shapeErrors.push({ key, androidName: name, locale: code, message: `plural shape differs from en.ts` });
        continue;
      }
      let converted;
      try {
        converted =
          typeof value === "string"
            ? convertPlaceholders(value, params)
            : Object.fromEntries(Object.entries(value).map(([q, text]) => [q, convertPlaceholders(text, params)]));
      } catch (err) {
        shapeErrors.push({ key, androidName: name, locale: code, message: err.message });
        continue;
      }
      const problem = desktopTranslationProblem(key, converted, english);
      if (problem) {
        shapeErrors.push({ key, androidName: name, locale: code, message: problem });
      }
      if (isPluralMessage(english[key])) {
        for (const err of checkPluralForms(key, converted, english[key], code)) {
          shapeErrors.push({ key, androidName: name, locale: code, message: err });
        }
      }
      for (const issue of findMessageBraceIssues(converted)) {
        shapeErrors.push({ key, androidName: name, locale: code, message: issue });
      }
    }
  }

  return {
    totalMappings: entries.length,
    resolvableBaseCount,
    missingResources,
    shapeErrors,
    unsafeMappings,
    wordingDrift,
    ok: missingResources.length === 0 && shapeErrors.length === 0 && unsafeMappings.length === 0,
  };
}

/** Formats a concise human-readable report for terminal output. */
export function formatCoverageReport(report, preflight = null, { verbose = false } = {}) {
  const lines = [];
  lines.push(`English keys: ${report.totalKeys} (${report.locales.length} translated locales)`);
  lines.push("Locale  Present  Identical  Fallback  Ceiling  Top missing prefixes");
  for (const loc of report.locales) {
    const topPrefixes = Object.entries(loc.missingByPrefix)
      .slice(0, verbose ? 10 : 4)
      .map(([prefix, count]) => `${prefix}:${count}`)
      .join(", ");
    const ceilingText = loc.fallbackCeiling === null ? "-" : String(loc.fallbackCeiling);
    lines.push(
      `${loc.code.padEnd(6)}  ${String(loc.present).padStart(7)}  ${String(loc.identical).padStart(9)}  ${String(loc.fallback).padStart(8)}  ${ceilingText.padStart(7)}  ${topPrefixes || "none"}`,
    );
    if (verbose && loc.missingKeys.length) lines.push(`  Missing: ${loc.missingKeys.join(", ")}`);
  }
  if (report.structuralErrors.length > 0) {
    lines.push("", `Structural errors (${report.structuralErrors.length}):`);
    for (const err of report.structuralErrors) lines.push(`  - ${err}`);
  }
  if (report.gateFailures.length > 0) {
    lines.push("", `Gate failures (${report.gateFailures.length}):`);
    for (const fail of report.gateFailures) lines.push(`  - ${fail}`);
  }
  if (preflight) {
    lines.push(
      "",
      `Android preflight: ${preflight.resolvableBaseCount}/${preflight.totalMappings} base mappings resolved`,
      `  Missing resources: ${preflight.missingResources.length}`,
      `  Shape/placeholder errors: ${preflight.shapeErrors.length}`,
      `  Unsafe semantic mappings: ${preflight.unsafeMappings.length}`,
      `  Advisory wording drift: ${preflight.wordingDrift.length}`,
    );
    for (const item of preflight.unsafeMappings) {
      lines.push(`  [UNSAFE] ${item.key} -> ${item.androidName}: ${item.reason}`);
    }
    if (verbose) {
      for (const item of preflight.missingResources) {
        lines.push(`  [MISSING] (${item.locale}) ${item.key} -> ${item.androidName}`);
      }
      for (const item of preflight.shapeErrors) {
        lines.push(`  [SHAPE] (${item.locale}) ${item.key} -> ${item.androidName}: ${item.message}`);
      }
      for (const item of preflight.wordingDrift) {
        lines.push(`  [ADVISORY] ${item.key} -> ${item.androidName}: "${item.androidText}" vs "${item.desktopText}"`);
      }
    }
  }
  return lines.join("\n");
}

function main() {
  const args = process.argv.slice(2);
  const asJson = args.includes("--json");
  const verbose = args.includes("--verbose");
  const androidFlagIndex = args.indexOf("--android");
  const androidDir = androidFlagIndex !== -1 ? args[androidFlagIndex + 1] : null;

  if (androidFlagIndex !== -1 && (!androidDir || !existsSync(join(androidDir, "values")))) {
    console.error("Pass a valid Android res directory after --android (containing values/)");
    process.exit(2);
  }

  const data = loadRepositoryI18n();
  const coverage = auditCoverage(data);
  const preflight = androidDir
    ? auditAndroidPreflight({
        resDir: androidDir,
        androidMap: data.androidMap,
        english: data.english,
        localeCodes: data.localeCodes,
      })
    : null;

  if (asJson) {
    console.log(JSON.stringify({ coverage, preflight }, null, 2));
  } else {
    console.log(formatCoverageReport(coverage, preflight, { verbose }));
  }

  const passed = coverage.ok && (preflight ? preflight.ok : true);
  process.exit(passed ? 0 : 1);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) main();
