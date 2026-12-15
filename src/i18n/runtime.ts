/**
 * The active language and a translator usable anywhere, including plain modules and Node tests.
 * Loading catalogs and the React context live in `index.tsx`; this file has no bundler or JSX
 * dependencies, so `t` here reads English until the app activates another language.
 */
import { en, type MessageKey } from "./en.ts";
import { translate, type Catalog, type MessageParams } from "./format.ts";
import { htmlLangOf, type LocaleCode } from "./locales.ts";

export type Translate = (key: MessageKey, params?: MessageParams) => string;

export interface ActiveLocale {
  locale: LocaleCode;
  catalog: Catalog;
}

let active: ActiveLocale = { locale: "en", catalog: {} };

export function getActiveLocale(): ActiveLocale {
  return active;
}

export function setActiveLocale(next: ActiveLocale): void {
  active = next;
}

export function translateIn(state: ActiveLocale, key: MessageKey, params?: MessageParams): string {
  return translate(state.catalog, en, htmlLangOf(state.locale), key, params);
}

/**
 * Translates into the active language. Components use `useI18n().t` instead, so they re-render
 * when the language changes; this one suits callbacks, toasts and helpers.
 */
export const t: Translate = (key, params) => translateIn(active, key, params);

/** English regardless of the active language. */
export const tEnglish: Translate = (key, params) => translate({}, en, "en", key, params);

/** The active locale's BCP-47 tag, for `Intl` and `toLocaleString`. */
export function currentLang(): string {
  return htmlLangOf(active.locale);
}
