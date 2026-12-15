import type { BrowseSource, ExtensionRow } from "../api/types";
import { currentLang, t } from "../i18n/runtime.ts";

/** Which extensions the screen lists, as on Android's Extensions "Show" choice. */
export type ExtensionSection = "ALL" | "INSTALLED" | "AVAILABLE" | "UPDATES";

/** Adult-content (18+) filter on the Extensions screen. */
export type AdultFilter = "ALL" | "HIDE" | "ONLY";

export interface ExtensionFilterOptions {
  query: string;
  /** Saved content languages (lowercase codes). Empty means every language. */
  contentLanguages: readonly string[];
  adult: AdultFilter;
}

export interface ExtensionGroups {
  /** Installed rows, including ones with a pending update, sorted by name. */
  installed: ExtensionRow[];
  /** Installed rows with a pending update, sorted by name. */
  updates: ExtensionRow[];
  /** Rows that are not installed, sorted by name. */
  available: ExtensionRow[];
  /** Every real language code on offer (unfiltered), for the language picker. */
  languages: string[];
  /** Updates across all rows, ignoring filters, for the "Update all" button. */
  updateCount: number;
}

const INSTALLED_STATUSES = new Set(["INSTALLED", "UPDATE", "UNAVAILABLE"]);

/** Codes that mean "several languages" or "unknown"; such sources always pass the language filter. */
const MULTI_LANGUAGE_CODES = new Set(["", "all", "multi", "mul", "und", "xx"]);

export function isInstalled(row: ExtensionRow): boolean {
  return INSTALLED_STATUSES.has(row.status);
}

export function normalizeLanguage(code: string): string {
  return code.trim().toLowerCase();
}

export function isMultiLanguage(code: string): boolean {
  return MULTI_LANGUAGE_CODES.has(normalizeLanguage(code));
}

/**
 * Whether a source in [code] passes the saved content-language selection. An empty selection shows
 * everything, and multi-language or unknown sources always show, as on Android.
 */
export function matchesContentLanguage(code: string, contentLanguages: readonly string[]): boolean {
  if (contentLanguages.length === 0 || isMultiLanguage(code)) return true;
  return contentLanguages.includes(normalizeLanguage(code));
}

/**
 * Toggles [code] in the saved selection. An empty selection ("every language") is first expanded to
 * [offered], so unticking one language keeps the rest. Like Android, ticking every offered language keeps
 * the explicit list: the saved set outlives the languages on offer today, so "everything listed" is not
 * "no filter". Unticking the last language leaves the empty set, which shows every language.
 */
export function toggleContentLanguage(
  code: string,
  contentLanguages: readonly string[],
  offered: readonly string[],
): string[] {
  const lang = normalizeLanguage(code);
  const current = new Set(contentLanguages.length > 0 ? contentLanguages : offered.map(normalizeLanguage));
  if (current.has(lang)) current.delete(lang);
  else current.add(lang);
  return Array.from(current).sort();
}

export function matchesExtensionQuery(row: ExtensionRow, query: string): boolean {
  const q = query.trim().toLowerCase();
  if (!q) return true;
  return (
    row.name.toLowerCase().includes(q) ||
    normalizeLanguage(row.lang) === q ||
    row.pkg.toLowerCase().includes(q)
  );
}

function matchesAdult(row: ExtensionRow, adult: AdultFilter): boolean {
  if (adult === "HIDE") return !row.adult;
  if (adult === "ONLY") return row.adult;
  return true;
}

const byName = (a: ExtensionRow, b: ExtensionRow) =>
  a.name.localeCompare(b.name, undefined, { sensitivity: "base" }) || a.pkg.localeCompare(b.pkg);

/** Filters and groups extension rows the way Android's Extensions screen does. */
export function groupExtensions(rows: readonly ExtensionRow[], options: ExtensionFilterOptions): ExtensionGroups {
  const matches = (row: ExtensionRow) =>
    matchesExtensionQuery(row, options.query) &&
    matchesContentLanguage(row.lang, options.contentLanguages) &&
    matchesAdult(row, options.adult);

  // A CONFLICT row describes a package that is already installed, so its warning goes on the installed row
  // instead of listing the package a second time under Available.
  const conflicts = new Map(rows.filter((r) => r.status === "CONFLICT").map((r) => [r.pkg, r.reason]));
  const installed = rows
    .filter((r) => isInstalled(r) && matches(r))
    .map((r) => (conflicts.has(r.pkg) && !r.reason ? { ...r, reason: conflicts.get(r.pkg) ?? null } : r))
    .sort(byName);
  const available = rows.filter((r) => !isInstalled(r) && r.status !== "CONFLICT" && matches(r)).sort(byName);
  const languages = Array.from(
    new Set(rows.map((r) => normalizeLanguage(r.lang)).filter((code) => !isMultiLanguage(code))),
  ).sort();

  return {
    installed,
    updates: installed.filter((r) => r.status === "UPDATE"),
    available,
    languages,
    updateCount: rows.filter((r) => r.status === "UPDATE").length,
  };
}

/** Reads a saved content-language list: strings only, trimmed, lowercase, without blanks or repeats. */
export function normalizeContentLanguages(value: unknown): string[] {
  if (!Array.isArray(value)) return [];
  return Array.from(
    new Set(
      value
        .filter((s): s is string => typeof s === "string" && s.trim() !== "")
        .map((s) => s.trim().toLowerCase()),
    ),
  );
}

export interface SourcePicker<S> {
  /** Pinned sources that pass the language filter, in source order. */
  pinned: S[];
  /** Unpinned sources by language: groups sorted by label, sources by name. All multi-language codes share one group. */
  groups: { lang: string; label: string; sources: S[] }[];
  /** Sources left out by the content-language filter. */
  hiddenCount: number;
}

/**
 * Browse's source picker, like Android's Browse home: the saved content languages narrow the list, the open
 * source always stays, pinned sources come first and the rest are grouped by language.
 */
export function groupSourcesByLanguage<S extends Pick<BrowseSource, "sourceId" | "name" | "lang">>(
  sources: readonly S[],
  contentLanguages: readonly string[],
  pinnedIds: readonly string[],
  openSourceId: string | null,
): SourcePicker<S> {
  const shown = sources.filter((s) => s.sourceId === openSourceId || matchesContentLanguage(s.lang, contentLanguages));
  const pinnedSet = new Set(pinnedIds);
  const pinned = shown.filter((s) => pinnedSet.has(s.sourceId));
  const groups = new Map<string, S[]>();
  for (const s of shown) {
    if (pinnedSet.has(s.sourceId)) continue;
    const lang = isMultiLanguage(s.lang) ? "multi" : normalizeLanguage(s.lang);
    const list = groups.get(lang);
    if (list) list.push(s);
    else groups.set(lang, [s]);
  }
  return {
    pinned,
    groups: Array.from(groups, ([lang, list]) => ({
      lang,
      label: languageLabel(lang),
      sources: list.sort((a, b) => a.name.localeCompare(b.name, undefined, { sensitivity: "base" })),
    })).sort((a, b) => a.label.localeCompare(b.label)),
    hiddenCount: sources.length - shown.length,
  };
}

const displayNamesByUi = new Map<string, Intl.DisplayNames | null>();

function uiDisplayNames(): Intl.DisplayNames | null {
  const ui = currentLang();
  if (!displayNamesByUi.has(ui)) {
    let names: Intl.DisplayNames | null = null;
    try {
      names = new Intl.DisplayNames([ui], { type: "language" });
    } catch {
      names = null;
    }
    displayNamesByUi.set(ui, names);
  }
  return displayNamesByUi.get(ui) ?? null;
}

/**
 * "Japanese (日本語)" style label for a language code, named in the UI language with the
 * language's own name after it; the code itself when unknown.
 */
export function languageLabel(code: string): string {
  const lang = normalizeLanguage(code);
  if (isMultiLanguage(lang)) return t("common.multipleLanguages");
  let english: string | undefined;
  let native: string | undefined;
  try {
    english = uiDisplayNames()?.of(lang);

    native = new Intl.DisplayNames([lang], { type: "language" }).of(lang);
  } catch {
    return lang.toUpperCase();
  }
  if (!english || english.toLowerCase() === lang) return lang.toUpperCase();
  return native && native !== english ? `${english} (${native})` : english;
}
