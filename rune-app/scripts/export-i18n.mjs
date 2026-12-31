// Node 22.18+ loads the same TypeScript modules as the desktop catalog tests.
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { en } from "../../src/i18n/en.ts";
import { LOCALES } from "../../src/i18n/locales.ts";
import { placeholdersOf } from "../../src/i18n/format.ts";

const destination = new URL("../crates/grimoire-i18n/locales/", import.meta.url);
mkdirSync(destination, { recursive: true });
// A Rune removal can target the only copy. Do not imply that copies exist.
const keys = Object.keys(en).filter(key => key !== "bookLocker.deleteText");
const reader = JSON.parse(readFileSync(new URL("./reader-translations.json", import.meta.url), "utf8"));
for (const { code, htmlLang } of LOCALES) {
  const name = htmlLang === "pt-BR" ? "pt" : htmlLang;
  const source = new URL(`../../src/i18n/locales/${code}.json`, import.meta.url);
  const catalog = code === "en" ? en : JSON.parse(readFileSync(source, "utf8"));
  if (Object.keys(catalog).length !== Object.keys(en).length) throw Error(`Unexpected key count in ${code}`);
  const entries = keys.map(key => {
    const text = key === "nav.incognitoOnTooltip" ? catalog["privacy.incognitoHint"] : catalog[key];
    const forms = typeof text === "string" ? [text] : Object.values(text ?? {});
    if (!forms.length || forms.some(t => !t.trim()) ||
        placeholdersOf(en[key]).join() !== placeholdersOf(text).join()) {
      throw Error(`Missing text or changed placeholders in ${code} ${key}`);
    }
    return [key, text];
  });
  for (const [key, translations] of Object.entries(reader)) {
    const text = translations[name];
    if (keys.includes(key) || !text?.trim() || placeholdersOf(translations.en).join() !== placeholdersOf(text).join()) {
      throw Error(`Missing or conflicting reader translation in ${name} ${key}`);
    }
    entries.push([key, text]);
  }
  writeFileSync(new URL(`${name}.json`, destination), JSON.stringify(Object.fromEntries(entries), null, 2) + "\n");
}
console.log(`Exported ${keys.length + Object.keys(reader).length} keys in each of ${LOCALES.length} locales`);
