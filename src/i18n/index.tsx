/// <reference types="vite/client" />
import { createContext, useCallback, useContext, useEffect, useMemo, useState, type ReactNode } from "react";
import { readDesktopPrefs, useDesktopPrefs } from "../utils/desktopPrefs";
import type { Catalog } from "./format";
import {
  htmlLangOf,
  isRtlLocale,
  resolveLocale,
  systemLanguages,
  type AppLocalePref,
  type LocaleCode,
} from "./locales";

import { currentLang, getActiveLocale, setActiveLocale, t, translateIn, type ActiveLocale, type Translate } from "./runtime";

export type { MessageKey } from "./en";
export type { MessageParams } from "./format";
export { LOCALES, nativeLocaleName, type AppLocalePref, type LocaleCode } from "./locales";
export { currentLang, t, tEnglish, type Translate } from "./runtime";

/** Each translation is its own chunk, fetched only when that language is picked. */
const loaders = import.meta.glob<Catalog>("./locales/*.json", { import: "default" });

type Active = ActiveLocale;

const loaded = new Map<LocaleCode, Catalog>([["en", {}]]);

/** The catalog for [locale], or null when its chunk could not be loaded (tried again next time). */
async function loadCatalog(locale: LocaleCode): Promise<Catalog | null> {
  const cached = loaded.get(locale);
  if (cached) return cached;
  const loader = loaders[`./locales/${locale}.json`];
  if (!loader) return null;
  try {
    const catalog = await loader();
    loaded.set(locale, catalog);
    return catalog;
  } catch (err) {
    console.warn(`Could not load the ${locale} translation; keeping the current language`, err);
    return null;
  }
}

function applyToDocument(locale: LocaleCode) {
  if (typeof document === "undefined") return;
  const lang = htmlLangOf(locale);
  document.documentElement.lang = lang;
  document.documentElement.dir = isRtlLocale(lang) ? "rtl" : "ltr";
}

let generation = 0;

/** Switches to [locale] once loaded, unless a later switch overtook it. */
async function activate(locale: LocaleCode): Promise<Active> {
  const mine = ++generation;
  const catalog = await loadCatalog(locale);
  if (catalog && mine === generation) {
    setActiveLocale({ locale, catalog });
    applyToDocument(locale);
  }
  return getActiveLocale();
}

/** Loads the saved language before the first render, so the app doesn't flash English. */
export async function initI18n(): Promise<void> {
  await activate(resolveLocale(readDesktopPrefs().appLocale, systemLanguages()));
}

interface I18nValue {
  /** The language on screen. */
  locale: LocaleCode;
  /** BCP-47 tag of [locale], for `Intl`. */
  lang: string;
  /** Text direction of [locale]; also set on `<html dir>`. */
  dir: "ltr" | "rtl";
  /** What the user picked: a language, or "system". */
  preference: AppLocalePref;
  setPreference: (pref: AppLocalePref) => void;
  t: Translate;
}

const I18nContext = createContext<I18nValue | null>(null);

export function I18nProvider({ children }: { children: ReactNode }) {
  const [prefs, updatePrefs] = useDesktopPrefs();
  const [state, setState] = useState<Active>(getActiveLocale);
  const [systemTick, setSystemTick] = useState(0);

  useEffect(() => {
    const onChange = () => setSystemTick((n) => n + 1);
    window.addEventListener("languagechange", onChange);
    return () => window.removeEventListener("languagechange", onChange);
  }, []);

  useEffect(() => {
    const wanted = resolveLocale(prefs.appLocale, systemLanguages());
    const current = getActiveLocale();
    if (wanted === current.locale && current === state) {
      // Already showing it, but a switch to another language may still be loading: overtake it.
      generation++;
      return;
    }
    let cancelled = false;
    // The old language stays up until the new one has loaded.
    void activate(wanted).then((next) => {
      if (!cancelled) setState(next);
    });
    return () => {
      cancelled = true;
    };
  }, [prefs.appLocale, systemTick, state]);

  const setPreference = useCallback((pref: AppLocalePref) => updatePrefs({ appLocale: pref }), [updatePrefs]);

  const value = useMemo<I18nValue>(
    () => ({
      locale: state.locale,
      lang: htmlLangOf(state.locale),
      dir: isRtlLocale(htmlLangOf(state.locale)) ? "rtl" : "ltr",
      preference: prefs.appLocale,
      setPreference,
      t: (key, params) => translateIn(state, key, params),
    }),
    [state, prefs.appLocale, setPreference],
  );

  return <I18nContext.Provider value={value}>{children}</I18nContext.Provider>;
}

/** The active language and its translator. Outside a provider it reads the module state. */
export function useI18n(): I18nValue {
  const value = useContext(I18nContext);
  if (value) return value;
  return {
    locale: getActiveLocale().locale,
    lang: currentLang(),
    dir: isRtlLocale(currentLang()) ? "rtl" : "ltr",
    preference: readDesktopPrefs().appLocale,
    setPreference: () => {},
    t,
  };
}
