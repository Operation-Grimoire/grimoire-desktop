import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { en } from "../src/i18n/en.ts";
import { formatMessage, interpolate, placeholdersOf, selectPlural, translate } from "../src/i18n/format.ts";
import {
  LOCALES,
  htmlLangOf,
  isLocaleCode,
  isRtlLocale,
  matchLocale,
  nativeLocaleName,
  normalizeAppLocale,
  resolveLocale,
  resolveSystemLocale,
} from "../src/i18n/locales.ts";
import { getActiveLocale, setActiveLocale, t, tEnglish } from "../src/i18n/runtime.ts";
import { GUIDED_TOURS } from "../src/utils/guidedTours.ts";
import { ONBOARDING_STEP_TITLES } from "../src/utils/onboarding.ts";
import { ISSUE_CHAPTERS_UNRECOGNISED, updateIssueMessage } from "../src/utils/chapterListing.ts";
import { androidFolder, androidText, convertPlaceholders, desktopTranslationProblem, parseAndroidStrings } from "./i18n-sync.mjs";

const i18nDir = join(dirname(fileURLToPath(import.meta.url)), "../src/i18n");
const readJson = (path) => JSON.parse(readFileSync(path, "utf8"));
const TRANSLATED = LOCALES.filter((l) => l.code !== "en").map((l) => l.code);
const PLURAL_CATEGORIES = new Set(["zero", "one", "two", "few", "many", "other"]);

test("ships Android's AppLocale list: English plus 18 translations", () => {
  assert.deepEqual(
    LOCALES.map((l) => l.code),
    ["en", "in", "de", "es", "fr", "it", "pl", "pt-BR", "vi", "tr", "ru", "uk", "ar", "hi", "th", "ja", "ko", "zh", "zh-TW"],
  );
  assert.equal(TRANSLATED.length, 18);
  for (const { code, nativeName } of LOCALES) {
    assert.ok(nativeName.trim(), code);
    assert.equal(nativeLocaleName(code), nativeName);
  }
  assert.equal(htmlLangOf("in"), "id");
  assert.equal(htmlLangOf("zh"), "zh-CN");
  assert.equal(htmlLangOf("zh-TW"), "zh-TW");
});

test("review notices name the localized book section and distinguish the three saved states", () => {
  for (const { code } of LOCALES) {
    const messages = code === "en" ? en : readJson(join(i18nDir, "locales", `${code}.json`));
    const states = ["review.read", "review.unread", "review.place"].map((key) => messages[key]);
    assert.equal(new Set(states).size, 3, code);
    const title = messages["review.title"];
    assert.ok(formatMessage(messages["review.hint"], { title }, code).includes(title), code);
    for (const key of ["review.restored", "review.count"]) {
      assert.match(formatMessage(messages[key], { count: 37 }, code), /37/, code);
    }
  }
});

test("a stored preference is a shipped code or system", () => {
  assert.equal(normalizeAppLocale("de"), "de");
  assert.equal(normalizeAppLocale("pt-BR"), "pt-BR");
  assert.equal(normalizeAppLocale("system"), "system");
  for (const bad of ["xx", "", null, undefined, 3, "DE", "pt"]) assert.equal(normalizeAppLocale(bad), "system", String(bad));
  assert.equal(isLocaleCode("zh-TW"), true);
  assert.equal(isLocaleCode("zh-CN"), false);
});

test("system languages map onto shipped locales", () => {
  assert.equal(matchLocale("en-US"), "en");
  assert.equal(matchLocale("de-AT"), "de");
  assert.equal(matchLocale("fr_CA"), "fr");
  assert.equal(matchLocale("pt-BR"), "pt-BR");
  assert.equal(matchLocale("pt-PT"), "pt-BR");
  assert.equal(matchLocale("pt"), "pt-BR");
  assert.equal(matchLocale("id-ID"), "in");
  assert.equal(matchLocale("in"), "in");
  assert.equal(matchLocale("zh-TW"), "zh-TW");
  assert.equal(matchLocale("zh-HK"), "zh-TW");
  assert.equal(matchLocale("zh-MO"), "zh-TW");
  assert.equal(matchLocale("zh-Hant"), "zh-TW");
  assert.equal(matchLocale("zh-Hant-CN"), "zh-TW");
  assert.equal(matchLocale("zh-CN"), "zh");
  assert.equal(matchLocale("zh-Hans-HK"), "zh");
  assert.equal(matchLocale("zh-SG"), "zh");
  assert.equal(matchLocale("zh"), "zh");
  assert.equal(matchLocale("xx-YY"), null);
  assert.equal(matchLocale(""), null);
});

test("extension and private-use subtags never pass for a script or region", () => {
  assert.equal(matchLocale("zh-TW-u-nu-latn"), "zh-TW");
  assert.equal(matchLocale("zh-HK-u-ca-gregory"), "zh-TW");
  assert.equal(matchLocale("zh-MO-u-nu-hans"), "zh-TW");
  assert.equal(matchLocale("zh-Hant-u-nu-hans"), "zh-TW");
  assert.equal(matchLocale("zh-CN-u-nu-hant"), "zh");
  assert.equal(matchLocale("zh-u-nu-hant"), "zh");
  assert.equal(matchLocale("zh-x-hant"), "zh");
  assert.equal(matchLocale("zh-t-hant-tw"), "zh");
  assert.equal(matchLocale("zh-Hans-TW-u-ca-chinese"), "zh");
  assert.equal(matchLocale("pt-BR-u-ca-gregory"), "pt-BR");
  assert.equal(matchLocale("pt-u-rg-brzzzz"), "pt-BR");
  assert.equal(matchLocale("de-DE-u-co-phonebk"), "de");
  assert.equal(matchLocale("en-US-x-twain"), "en");
  assert.equal(resolveSystemLocale(["zh-TW-u-nu-latn"]), "zh-TW");
});

test("system resolution takes the first shipped language, else English", () => {
  assert.equal(resolveSystemLocale(["xx", "nl-NL", "ja-JP", "de"]), "ja");
  assert.equal(resolveSystemLocale(["nl", "sv"]), "en");
  assert.equal(resolveSystemLocale([]), "en");
  assert.equal(resolveSystemLocale(undefined), "en");
  assert.equal(resolveLocale("system", ["ru-RU"]), "ru");
  assert.equal(resolveLocale("ko", ["ru-RU"]), "ko");
  assert.equal(resolveLocale("bogus", ["uk"]), "uk");
});

test("Arabic is the right-to-left locale", () => {
  assert.equal(isRtlLocale("ar"), true);
  assert.equal(isRtlLocale("ar-EG"), true);
  assert.equal(isRtlLocale("he-IL"), true);
  for (const { code } of LOCALES.filter((l) => l.code !== "ar")) assert.equal(isRtlLocale(code), false, code);
});

test("interpolation fills named and Android-style placeholders", () => {
  assert.equal(interpolate("Hi {name}, {name}!", { name: "Ada" }), "Hi Ada, Ada!");
  assert.equal(interpolate("Missing {gone}", { name: "x" }), "Missing {gone}");
  assert.equal(interpolate("%s of %s", ["3", 9]), "3 of 9");
  assert.equal(interpolate("%2$s before %1$s", ["a", "b"]), "b before a");
  assert.equal(interpolate("100%% sure, %d", [5]), "100% sure, 5");
  assert.equal(interpolate("No params {x}", undefined), "No params {x}");
});

test("plurals follow each language's categories", () => {
  const ru = { one: "{count} глава", few: "{count} главы", many: "{count} глав", other: "{count} главы" };
  assert.equal(formatMessage(ru, { count: 1 }, "ru"), "1 глава");
  assert.equal(formatMessage(ru, { count: 3 }, "ru"), "3 главы");
  assert.equal(formatMessage(ru, { count: 11 }, "ru"), "11 глав");
  assert.equal(formatMessage(ru, { count: 21 }, "ru"), "21 глава");
  const enMsg = { one: "{count} chapter", other: "{count} chapters" };
  assert.equal(formatMessage(enMsg, { count: 1 }, "en"), "1 chapter");
  assert.equal(formatMessage(enMsg, { count: 0 }, "en"), "0 chapters");
  assert.equal(formatMessage(enMsg, { count: 1234 }, "en"), "1,234 chapters");
  assert.equal(formatMessage(enMsg, { count: 3 }, "ar-EG"), "٣ chapters", "small counts use the language's digits too");
  assert.equal(selectPlural({ zero: "none", one: "one", other: "many" }, 0, "en"), "none");
  assert.equal(selectPlural({ other: "其他" }, 1, "ja"), "其他");
});

test("a missing or empty translation falls back to English, a missing key to itself", () => {
  const english = { greet: "Hello {name}", items: { one: "{count} item", other: "{count} items" } };
  assert.equal(translate({ greet: "Hallo {name}" }, english, "de", "greet", { name: "Ada" }), "Hallo Ada");
  assert.equal(translate({}, english, "de", "greet", { name: "Ada" }), "Hello Ada");
  assert.equal(translate({ greet: "" }, english, "de", "greet", { name: "Ada" }), "Hello Ada");
  assert.equal(translate({}, english, "de", "items", { count: 2 }), "2 items");
  assert.equal(translate({}, english, "de", "nope"), "nope");
});

test("runtime t follows the active locale and tEnglish stays English", () => {
  const before = getActiveLocale();
  try {
    setActiveLocale({ locale: "de", catalog: { "common.cancel": "Abbrechen" } });
    assert.equal(t("common.cancel"), "Abbrechen");
    assert.equal(t("common.save"), en["common.save"]);
    assert.equal(tEnglish("common.cancel"), "Cancel");
  } finally {
    setActiveLocale(before);
  }
});

test("every guided tour and onboarding string is an English key", () => {
  for (const tour of GUIDED_TOURS) {
    for (const key of [tour.title, tour.hint].filter(Boolean)) assert.ok(key in en, key);
    for (const step of tour.steps) {
      assert.ok(step.title in en, step.title);
      assert.ok(step.body in en, step.body);
    }
  }
  for (const key of Object.values(ONBOARDING_STEP_TITLES)) assert.ok(key in en, key);
});

test("English catalog is well formed", () => {
  for (const [key, value] of Object.entries(en)) {
    if (typeof value === "string") {
      assert.ok(value.length > 0, key);
      continue;
    }
    assert.equal(typeof value.other, "string", key);
    for (const q of Object.keys(value)) assert.ok(PLURAL_CATEGORIES.has(q), `${key} ${q}`);
  }
});

test("every translated catalog exists and matches English keys, shapes and placeholders", () => {
  const files = readdirSync(join(i18nDir, "locales")).filter((f) => f.endsWith(".json")).sort();
  assert.deepEqual(files, TRANSLATED.map((c) => `${c}.json`).sort());
  for (const code of TRANSLATED) {
    const catalog = readJson(join(i18nDir, `locales/${code}.json`));
    const categories = new Set(new Intl.PluralRules(htmlLangOf(code)).resolvedOptions().pluralCategories);
    categories.add("zero");
    assert.deepEqual(Object.keys(catalog).sort(), Object.keys(en).sort(), code);
    for (const [key, value] of Object.entries(catalog)) {
      const where = `${code} ${key}`;
      assert.ok(key in en, `${where}: not in en.ts`);
      const english = en[key];
      assert.equal(typeof value, typeof english, `${where}: shape`);
      if (typeof value === "string") {
        assert.ok(value.trim().length > 0, `${where}: empty`);
      } else {
        assert.equal(typeof value.other, "string", `${where}: no other form`);
        for (const [q, text] of Object.entries(value)) {
          assert.ok(categories.has(q), `${where}: ${q} is not a plural category of ${code}`);
          assert.ok(text.trim().length > 0, `${where}.${q}: empty`);
        }
      }
      assert.deepEqual(placeholdersOf(value), placeholdersOf(english), `${where}: placeholders`);
      assert.doesNotMatch(JSON.stringify(value), /�|\?\?\?/, `${where}: garbled`);
    }
  }
});

test("Desktop sources cover exactly the unmapped keys with localized plurals and matching placeholders", () => {
  const map = readJson(join(i18nDir, "sources/android-map.json"));
  for (const key of Object.keys(map)) assert.ok(key in en, `android-map: ${key}`);
  const desktopKeys = Object.keys(en).filter((key) => !(key in map)).sort();
  const tokens = (text) => [...text.matchAll(/\{\w+\}/g)].map(([token]) => token).sort();
  for (const code of TRANSLATED) {
    const file = join(i18nDir, `sources/desktop/${code}.json`);
    const desktop = readJson(file);
    const catalog = readJson(join(i18nDir, `locales/${code}.json`));
    assert.deepEqual(Object.keys(desktop).sort(), desktopKeys, code);
    const rules = new Intl.PluralRules(htmlLangOf(code));
    // Exercise the integer counts used by Desktop, including Arabic zero, two, few and many.
    const forms = new Set([0, 1, 2, 3, 5, 11, 21, 100].map((count) => rules.select(count)));
    for (const [key, value] of Object.entries(desktop)) {
      const english = en[key];
      if (typeof value === "string") {
        assert.deepEqual(tokens(value), tokens(english), `${code} ${key}`);
      } else {
        for (const form of forms) assert.ok(value[form], `${code} ${key}: missing ${form}`);
        for (const [form, text] of Object.entries(value)) {
          // "Every hour" needs no count, but some languages also use "one" for 21 hours.
          const reference = form === "one" && rules.select(21) !== "one" ? english.one : english.other;
          assert.deepEqual(tokens(text), tokens(reference ?? english.other), `${code} ${key}.${form}`);
        }
      }
      assert.deepEqual(catalog[key], value, `${code} ${key}: run npm run i18n:sync`);
    }
  }
});

test("novel statuses are distinct and the reader shortcut names its button in every locale", () => {
  const statusKeys = Object.keys(en).filter((key) => key.startsWith("status."));
  for (const code of TRANSLATED) {
    const catalog = readJson(join(i18nDir, `locales/${code}.json`));
    const labels = statusKeys.map((key) => catalog[key]);
    assert.equal(new Set(labels).size, labels.length, `${code}: duplicate novel status in ${labels.join(", ")}`);
    assert.equal(catalog["reader.backToBookShortcut"], `${catalog["reader.backToBook"]} (Esc)`, code);
  }
});

test("every NovelUpdates string is translated in every language", () => {
  const keys = Object.keys(en).filter((k) => k.startsWith("nu."));
  assert.ok(keys.length > 50, `${keys.length} NovelUpdates keys`);
  for (const code of TRANSLATED) {
    const catalog = readJson(join(i18nDir, `locales/${code}.json`));
    const missing = keys.filter((k) => !(k in catalog));
    assert.deepEqual(missing, [], `${code} is missing NovelUpdates strings`);
  }
});

test("every source session and clear-cookies string is translated in every language", () => {
  const keys = Object.keys(en).filter((k) => k.startsWith("sourceSession.") || k.startsWith("webMenu."));
  assert.ok(keys.length >= 9, `${keys.length} source session keys`);
  for (const code of TRANSLATED) {
    const catalog = readJson(join(i18nDir, `locales/${code}.json`));
    const missing = keys.filter((k) => !(k in catalog));
    assert.deepEqual(missing, [], `${code} is missing source session strings`);
  }
});

test("every chapter-list empty state string is translated in every language", () => {
  const keys = Object.keys(en).filter((k) => k.startsWith("chapterList.") || k === "detail.sourceNotInstalled");
  assert.ok(keys.length >= 19, `${keys.length} chapter-list keys`);
  for (const code of TRANSLATED) {
    const catalog = readJson(join(i18nDir, `locales/${code}.json`));
    const missing = keys.filter((k) => !catalog[k]);
    assert.deepEqual(missing, [], `${code} is missing chapter-list strings`);
    for (const key of keys) assert.deepEqual(placeholdersOf(catalog[key]), placeholdersOf(en[key]), `${code} ${key}`);
  }
});

test("removing novels and what sync waits for are translated in every language", () => {
  const keys = Object.keys(en).filter((k) =>
    /^(library\.(remove|bulkRemove)|cloud\.(held|liveOff))|^detail\.(continue|start)Named$|^common\.undo$/.test(k),
  );
  assert.ok(keys.length >= 18, `${keys.length} keys`);
  for (const code of TRANSLATED) {
    const catalog = readJson(join(i18nDir, `locales/${code}.json`));
    assert.deepEqual(keys.filter((k) => !catalog[k]), [], code);
  }
});

test("the novel page's sort menu is translated in every language", () => {
  const keys = ["detail.sortChapters", "detail.sortNumber", "detail.sortDate", "library.ascending", "library.descending"];
  for (const code of TRANSLATED) {
    const catalog = readJson(join(i18nDir, `locales/${code}.json`));
    assert.deepEqual(keys.filter((k) => !(k in en) || !catalog[k]), [], code);
  }
});

test("the neutral filter label Any never reads as a rating", () => {
  const map = readJson(join(i18nDir, "sources/android-map.json"));
  assert.notEqual([map["filters.any"]].flat()[0], "library_filter_rating_any");
  for (const code of TRANSLATED) {
    const catalog = readJson(join(i18nDir, `locales/${code}.json`));
    assert.ok(catalog["filters.any"], `${code} translates filters.any`);
  }
  assert.equal(readJson(join(i18nDir, "locales/ar.json"))["filters.any"], "أي");
});

test("the sync rejects Desktop translations whose placeholders or shape differ from English", () => {
  const english = {
    greet: "Hello {name}",
    plain: "Library",
    items: { one: "{count} item", other: "{count} items" },
  };
  assert.equal(desktopTranslationProblem("greet", "Hallo {name}", english), null);
  assert.equal(desktopTranslationProblem("plain", "Bibliothek", english), null);
  assert.equal(desktopTranslationProblem("items", { one: "{count} Eintrag", other: "{count} Einträge" }, english), null);
  assert.match(desktopTranslationProblem("greet", "Hallo {nom}", english), /placeholders/);
  assert.match(desktopTranslationProblem("greet", "Hallo", english), /placeholders/);
  assert.match(desktopTranslationProblem("plain", "Bibliothek {name}", english), /placeholders/);
  assert.match(desktopTranslationProblem("greet", "Hallo %1$s", english), /placeholders/);
  assert.match(desktopTranslationProblem("items", { one: "{n} Eintrag", other: "{count} Einträge" }, english), /placeholders/);
  assert.match(desktopTranslationProblem("items", "{count} Einträge", english), /shape/);
  assert.match(desktopTranslationProblem("plain", { other: "Bibliothek" }, english), /shape/);
  assert.match(desktopTranslationProblem("gone", "Weg", english), /not in en\.ts/);
  // The real catalog is the default.
  assert.equal(desktopTranslationProblem("common.closeNamed", "Fermer {name}"), null);
  assert.match(desktopTranslationProblem("common.closeNamed", "Fermer {title}"), /placeholders/);
});

test("the Android import reads resources as Android shows them", () => {
  assert.equal(androidFolder("de"), "values-de");
  assert.equal(androidFolder("pt-BR"), "values-pt-rBR");
  assert.equal(androidFolder("zh-TW"), "values-zh-rTW");
  assert.equal(androidText(`"Don\\'t stop"`), "Don't stop");
  assert.equal(androidText("A &amp; B\\nC"), "A & B\nC");
  assert.equal(androidText("\\u00e9t\\u00e9"), "été");
  const parsed = parseAndroidStrings(`
    <resources>
      <!-- <string name="commented">no</string> -->
      <string name="plain">Library</string>
      <string name="fixed" translatable="false">Grimoire</string>
      <string name="styled">Hello <b>world</b></string>
      <plurals name="count"><item quantity="one">%1$d novel</item><item quantity="other">%1$d novels</item></plurals>
    </resources>`);
  assert.deepEqual([...parsed.keys()].sort(), ["count", "plain"]);
  assert.deepEqual(parsed.get("count"), { one: "%1$d novel", other: "%1$d novels" });
  assert.equal(convertPlaceholders("%1$s · %2$,d new · 50%%", ["title", "count"]), "{title} · {count} new · 50%");
  assert.equal(convertPlaceholders("%s of %s", ["a", "b"]), "{a} of {b}");
  assert.throws(() => convertPlaceholders("%3$s", ["a"]));
});

test("ElevenLabs guidance names the actual Settings and Read aloud entries in every language", () => {
  for (const { code } of LOCALES) {
    const catalog = code === "en" ? en : readJson(join(i18nDir, "locales", code + ".json"));
    const path = [catalog["settings.title"], catalog["readAloud.title"]].join(code === "ar" ? " ← " : " → ");
    for (const key of ["readAloud.plan", "readAloud.missing", "readAloud.noVoice"]) {
      assert.ok(catalog[key].includes(path), `${code} ${key} should direct readers to ${path}`);
    }
  }
});

test("every Book Locker string is translated in every language, with its placeholders", () => {
  const keys = Object.keys(en).filter((k) => k.startsWith("bookLocker."));
  assert.ok(keys.length >= 20);
  for (const code of TRANSLATED) {
    const catalog = readJson(join(i18nDir, "locales", `${code}.json`));
    for (const key of keys) {
      const text = catalog[key];
      assert.ok(typeof text === "string" && text.trim(), `${code} ${key}`);
      assert.deepEqual(placeholdersOf(text).sort(), placeholdersOf(en[key]).sort(), `${code} ${key}`);
    }
  }
});

test("reader place offers, chapter-match refusal, and category naming are translated in every language in en.ts order", () => {
  const keys = [
    "reader.continue",
    "reader.offerChapter",
    "reader.offerFinished",
    "reader.offerFurther",
    "reader.offerGoThere",
    "reader.offerOpened",
    "updates.issueChaptersUnrecognised",
    "hidden.lock",
    "hidden.unlock",
    "hidden.pinTitle",
    "hidden.removePinMessage",
    "library.noneUncategorized",
    "cloud.warning",
  ];
  assert.equal(en["library.noneUncategorized"], "Uncategorized");
  assert.equal(updateIssueMessage(ISSUE_CHAPTERS_UNRECOGNISED, (k) => String(en[k])), "The source’s chapters do not match the saved ones. Your list was kept.");
  // User-facing English uses "category"/"categories", never "shelf"/"shelves".
  for (const [key, value] of Object.entries(en)) {
    const text = typeof value === "string" ? value : Object.values(value).join(" ");
    assert.doesNotMatch(text, /\bshel(f|ves)\b/i, `${key} should use category/categories`);
  }
  const enKeys = Object.keys(en);
  for (const code of TRANSLATED) {
    const catalog = readJson(join(i18nDir, "locales", `${code}.json`));
    for (const key of keys) {
      assert.ok(catalog[key], `${code} is missing ${key}`);
      assert.deepEqual(placeholdersOf(catalog[key]), placeholdersOf(en[key]), `${code} ${key}`);
    }
    assert.equal(
      catalog["library.noneUncategorized"],
      catalog["library.uncategorized"],
      `${code}: library.noneUncategorized must match library.uncategorized`,
    );
    const present = Object.keys(catalog);
    const expectedOrder = enKeys.filter((k) => k in catalog);
    assert.deepEqual(present, expectedOrder, `${code} keys must follow en.ts order`);
  }
});

test("Cloud setup, account scope and all Incognito controls ship directly in every locale", () => {
  for (const { code } of LOCALES) {
    const strings = code === "en" ? en : readJson(join(i18nDir, "locales", code + ".json"));
    for (const key of [
      "privacy.incognitoHint", "incognito.turnOff", "history.record", "history.incognitoActive",
      "onboarding.returning", "cloud.whatSyncs", "cloud.syncLibrary", "cloud.syncPin", "cloud.syncReading", "cloud.syncHistory", "cloud.syncLocker",
    ]) assert.ok(strings[key]?.trim(), code + " " + key);
  }
});
