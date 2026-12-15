#!/usr/bin/env node
// Rebuilds src/i18n/locales/<code>.json for the 18 shipped translations.
//
// Each catalog is Android's human-reviewed translation for every key mapped in
// src/i18n/sources/android-map.json, plus the Desktop-only strings in
// src/i18n/sources/desktop/<code>.json. Keys with neither fall back to English at runtime.
//
//   npm run i18n:sync -- --android ../grimoire/app/src/main/res
//   npm run i18n:sync -- --android <res> --check   # exit 1 if a catalog is out of date
//
// GRIMOIRE_ANDROID_RES can stand in for --android.
import { existsSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { en } from "../src/i18n/en.ts";
import { LOCALES } from "../src/i18n/locales.ts";
import { placeholdersOf } from "../src/i18n/format.ts";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const i18nDir = join(root, "src/i18n");

/** Android's `values-*` folder for each of our locale codes. */
export function androidFolder(code) {
  const [language, region] = code.split("-");
  return region ? `values-${language}-r${region}` : `values-${language}`;
}

function decodeEntities(text) {
  return text
    .replace(/&#x([0-9a-f]+);/gi, (_, hex) => String.fromCodePoint(parseInt(hex, 16)))
    .replace(/&#(\d+);/g, (_, dec) => String.fromCodePoint(Number(dec)))
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&amp;/g, "&");
}

/** An Android string resource's text as shown: entities, quoting and backslash escapes resolved. */
export function androidText(raw) {
  let text = decodeEntities(raw.trim());
  if (text.length >= 2 && text.startsWith('"') && text.endsWith('"')) text = text.slice(1, -1);
  return text.replace(/\\(u[0-9a-fA-F]{4}|.)/g, (_, c) => {
    if (c.length === 5) return String.fromCharCode(parseInt(c.slice(1), 16));
    return c === "n" ? "\n" : c === "t" ? "\t" : c;
  });
}

/** Every `<string>` and `<plurals>` in one resource file, by name. */
export function parseAndroidStrings(xml) {
  const out = new Map();
  const body = xml.replace(/<!--[\s\S]*?-->/g, "");
  for (const m of body.matchAll(/<string\s+([^>]*?)>([\s\S]*?)<\/string>/g)) {
    const name = /name="([^"]+)"/.exec(m[1])?.[1];
    if (!name || /translatable="false"/.test(m[1]) || m[2].includes("<")) continue;
    out.set(name, androidText(m[2]));
  }
  for (const m of body.matchAll(/<plurals\s+[^>]*?name="([^"]+)"[^>]*>([\s\S]*?)<\/plurals>/g)) {
    const forms = {};
    for (const item of m[2].matchAll(/<item\s+quantity="(\w+)"\s*>([\s\S]*?)<\/item>/g)) {
      if (!item[2].includes("<")) forms[item[1]] = androidText(item[2]);
    }
    if (forms.other !== undefined) out.set(m[1], forms);
  }
  return out;
}

function readFolder(dir) {
  const merged = new Map();
  if (!existsSync(dir)) return merged;
  for (const file of readdirSync(dir).filter((f) => f.endsWith(".xml")).sort()) {
    for (const [name, value] of parseAndroidStrings(readFileSync(join(dir, file), "utf8"))) merged.set(name, value);
  }
  return merged;
}

/** Android's `%1$s`, `%2$d` and `%1$,d` become our `{name}` placeholders; `%%` is a percent sign. */
export function convertPlaceholders(text, params) {
  let next = 0;
  return text.replace(/%(?:(\d+)\$)?,?([sdf%])/g, (whole, position, kind) => {
    if (kind === "%") return "%";
    const index = position ? Number(position) - 1 : next++;
    const name = params[index];
    if (!name) throw new Error(`no parameter name for ${whole} in "${text}"`);
    return `{${name}}`;
  });
}

function convert(value, params) {
  if (typeof value === "string") return convertPlaceholders(value, params);
  return Object.fromEntries(Object.entries(value).map(([q, text]) => [q, convertPlaceholders(text, params)]));
}

function samePlaceholders(a, b) {
  return JSON.stringify(placeholdersOf(a)) === JSON.stringify(placeholdersOf(b));
}

/**
 * Why a Desktop-only translation of [key] can't ship, or null when it can: it must translate a key
 * in en.ts, have English's shape (text or plural forms) and use exactly English's `{placeholders}`.
 */
export function desktopTranslationProblem(key, value, english = en) {
  if (!(key in english)) return "Desktop translation for a key not in en.ts";
  const ours = english[key];
  const plural = (v) => typeof v === "object" && v !== null && typeof v.other === "string";
  if (typeof value === "string" ? typeof ours !== "string" : !plural(value) || typeof ours === "string") {
    return "Desktop translation's shape differs from English";
  }
  if (!samePlaceholders(value, ours)) {
    return `placeholders ${JSON.stringify(placeholdersOf(value))} differ from English ${JSON.stringify(placeholdersOf(ours))}`;
  }
  return null;
}

function sameText(a, b) {
  const norm = (v) => (typeof v === "string" ? v : v.other).replace(/\.\.\./g, "…").replace(/[’‘]/g, "'").replace(/[“”]/g, '"');
  return norm(a) === norm(b);
}

function main() {
  const args = process.argv.slice(2);
  const check = args.includes("--check");
  const androidArg = args[args.indexOf("--android") + 1];
  const resDir = args.includes("--android") ? androidArg : process.env.GRIMOIRE_ANDROID_RES;
  if (!resDir || !existsSync(join(resDir, "values"))) {
    console.error("Pass Android's res folder: --android <grimoire>/app/src/main/res (or set GRIMOIRE_ANDROID_RES)");
    process.exit(2);
  }
  const map = JSON.parse(readFileSync(join(i18nDir, "sources/android-map.json"), "utf8"));
  const english = readFolder(join(resDir, "values"));
  const problems = [];
  const notes = [];

  const mapping = Object.entries(map).map(([key, spec]) => {
    const [name, ...given] = Array.isArray(spec) ? spec : [spec];
    if (!(key in en)) problems.push(`${key}: mapped but not in en.ts`);
    const params = given.length ? given : typeof en[key] === "object" ? ["count"] : [];
    const source = english.get(name);
    if (source === undefined) problems.push(`${key}: Android has no string "${name}"`);
    else {
      const ours = en[key];
      if ((typeof source === "string") !== (typeof ours === "string")) problems.push(`${key}: plural shape differs from ${name}`);
      else if (!sameText(convert(source, params), ours)) notes.push(`${key}: English differs from ${name}: "${typeof source === "string" ? source : source.other}"`);
    }
    return { key, name, params };
  });

  let stale = 0;
  const pending = [];
  for (const { code } of LOCALES) {
    if (code === "en") continue;
    const android = readFolder(join(resDir, androidFolder(code)));
    if (android.size === 0) problems.push(`${code}: no strings in ${androidFolder(code)}`);
    const catalog = {};
    for (const { key, name, params } of mapping) {
      const value = android.get(name);
      if (value === undefined || !(key in en)) continue;
      if ((typeof value === "string") !== (typeof en[key] === "string")) continue;
      let converted;
      try {
        converted = convert(value, params);
      } catch (err) {
        problems.push(`${code} ${key}: ${err.message}`);
        continue;
      }
      if (!samePlaceholders(converted, en[key])) {
        notes.push(`${code} ${key}: placeholders differ from English, left to fall back`);
        continue;
      }
      catalog[key] = converted;
    }
    const desktopFile = join(i18nDir, `sources/desktop/${code}.json`);
    const desktop = existsSync(desktopFile) ? JSON.parse(readFileSync(desktopFile, "utf8")) : {};
    for (const [key, value] of Object.entries(desktop)) {
      const problem = desktopTranslationProblem(key, value);
      if (problem) problems.push(`${code} ${key}: ${problem}`);
      else if (key in map) problems.push(`${code} ${key}: comes from Android; remove it from sources/desktop`);
      else catalog[key] = value;
    }
    const ordered = Object.fromEntries(Object.keys(en).filter((k) => k in catalog).map((k) => [k, catalog[k]]));
    const text = `${JSON.stringify(ordered, null, 2)}\n`;
    const out = join(i18nDir, `locales/${code}.json`);
    const current = existsSync(out) ? readFileSync(out, "utf8") : "";
    if (current !== text) {
      stale++;
      pending.push({ out, text });
    }
    const total = Object.keys(en).length;
    console.log(`${code.padEnd(5)} ${String(Object.keys(ordered).length).padStart(4)} / ${total}`);
  }
  if (args.includes("--verbose")) for (const note of notes) console.log(`note: ${note}`);
  else if (notes.length) console.log(`${notes.length} notes (run with --verbose to list)`);
  for (const problem of problems) console.error(`error: ${problem}`);
  // Nothing is written unless every catalog is valid.
  if (problems.length) process.exit(1);
  if (!check) for (const { out, text } of pending) writeFileSync(out, text);
  if (check && stale) {
    console.error(`${stale} catalog(s) out of date; run npm run i18n:sync`);
    process.exit(1);
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) main();
