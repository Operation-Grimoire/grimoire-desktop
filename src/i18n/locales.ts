/**
 * UI languages Grimoire ships, in menu order, after Android's `AppLocale.kt`.
 *
 * `code` is Android's tag, so a catalog lines up with its `values-*` folder (`in` is Android's
 * legacy code for Indonesian). `htmlLang` is the BCP-47 tag for `<html lang>` and `Intl`.
 */
export const LOCALES = [
  { code: "en", htmlLang: "en", nativeName: "English" },
  { code: "in", htmlLang: "id", nativeName: "Bahasa Indonesia" },
  { code: "de", htmlLang: "de", nativeName: "Deutsch" },
  { code: "es", htmlLang: "es", nativeName: "Español" },
  { code: "fr", htmlLang: "fr", nativeName: "Français" },
  { code: "it", htmlLang: "it", nativeName: "Italiano" },
  { code: "pl", htmlLang: "pl", nativeName: "Polski" },
  { code: "pt-BR", htmlLang: "pt-BR", nativeName: "Português (Brasil)" },
  { code: "vi", htmlLang: "vi", nativeName: "Tiếng Việt" },
  { code: "tr", htmlLang: "tr", nativeName: "Türkçe" },
  { code: "ru", htmlLang: "ru", nativeName: "Русский" },
  { code: "uk", htmlLang: "uk", nativeName: "Українська" },
  { code: "ar", htmlLang: "ar", nativeName: "العربية", rtl: true },
  { code: "hi", htmlLang: "hi", nativeName: "हिन्दी" },
  { code: "th", htmlLang: "th", nativeName: "ไทย" },
  { code: "ja", htmlLang: "ja", nativeName: "日本語" },
  { code: "ko", htmlLang: "ko", nativeName: "한국어" },
  { code: "zh", htmlLang: "zh-CN", nativeName: "简体中文" },
  { code: "zh-TW", htmlLang: "zh-TW", nativeName: "繁體中文" },
] as const satisfies readonly { code: string; htmlLang: string; nativeName: string; rtl?: boolean }[];

export type LocaleCode = (typeof LOCALES)[number]["code"];

/** The persisted choice: follow the system, or one of [LOCALES]. */
export type AppLocalePref = "system" | LocaleCode;

export const DEFAULT_LOCALE: LocaleCode = "en";

const BY_CODE = new Map<string, (typeof LOCALES)[number]>(LOCALES.map((l) => [l.code, l]));

export function isLocaleCode(value: unknown): value is LocaleCode {
  return typeof value === "string" && BY_CODE.has(value);
}

/** A stored preference read back safely: anything unknown follows the system. */
export function normalizeAppLocale(value: unknown): AppLocalePref {
  return isLocaleCode(value) ? value : "system";
}

export function nativeLocaleName(code: LocaleCode): string {
  return BY_CODE.get(code)?.nativeName ?? code;
}

export function htmlLangOf(code: LocaleCode): string {
  return BY_CODE.get(code)?.htmlLang ?? code;
}

const RTL_LANGUAGES = new Set(["ar", "fa", "he", "iw", "ur", "ps", "sd", "ug", "yi", "dv", "ckb"]);

/** Whether a locale (ours, or any BCP-47 tag) is written right to left. */
export function isRtlLocale(tag: string): boolean {
  return RTL_LANGUAGES.has(tag.toLowerCase().split(/[-_]/)[0] ?? "");
}

/**
 * Maps one BCP-47 tag onto a shipped locale, or null when that language isn't shipped.
 * Chinese goes by script, then region (zh-HK and zh-MO read Traditional), as Android does.
 * Other languages take the same-region variant first, then any variant (pt-PT reads pt-BR).
 */
export function matchLocale(tag: string): LocaleCode | null {
  const parts = tag.trim().replace(/_/g, "-").split("-").filter(Boolean);
  let language = parts[0]?.toLowerCase();
  if (!language) return null;
  if (language === "id") language = "in";
  // Script and region belong to the language part, which ends at the first single-letter singleton
  // (`-u-nu-latn`, `-t-…`, `-x-…`); a 4-letter extension value such as `latn` is not a script.
  const singleton = parts.findIndex((p, i) => i > 0 && p.length === 1);
  const rest = parts.slice(1, singleton === -1 ? undefined : singleton);
  const script = rest.find((p) => /^[a-z]{4}$/i.test(p))?.toLowerCase();
  const region = rest.find((p) => /^[a-z]{2}$/i.test(p) || /^\d{3}$/.test(p))?.toUpperCase();
  if (language === "zh") {
    const traditional = script ? script === "hant" : region === "TW" || region === "HK" || region === "MO";
    return traditional ? "zh-TW" : "zh";
  }
  const sameLanguage = LOCALES.filter((l) => l.code.split("-")[0].toLowerCase() === language);
  const sameRegion = sameLanguage.find((l) => l.code.split("-")[1]?.toUpperCase() === region);
  return (sameRegion ?? sameLanguage[0])?.code ?? null;
}

/** The first of the system's preferred languages that we ship, else English. */
export function resolveSystemLocale(languages: readonly string[] | undefined | null): LocaleCode {
  for (const tag of languages ?? []) {
    if (typeof tag !== "string") continue;
    const match = matchLocale(tag);
    if (match) return match;
  }
  return DEFAULT_LOCALE;
}

/** The locale to show for a preference, given the system's preferred languages. */
export function resolveLocale(pref: unknown, languages: readonly string[] | undefined | null): LocaleCode {
  const normalized = normalizeAppLocale(pref);
  return normalized === "system" ? resolveSystemLocale(languages) : normalized;
}

/** `navigator.languages`, or `navigator.language`, outside of a browser an empty list. */
export function systemLanguages(): readonly string[] {
  if (typeof navigator === "undefined") return [];
  if (Array.isArray(navigator.languages) && navigator.languages.length > 0) return navigator.languages;
  return navigator.language ? [navigator.language] : [];
}
