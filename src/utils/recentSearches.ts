export const RECENT_SEARCH_LIMIT = 8;

const sameSearch = (a: string, b: string) => a.toLocaleLowerCase() === b.toLocaleLowerCase();

/** Newest first; searching for the same words again moves them to the top. */
export function addRecentSearch(list: readonly string[], query: string): string[] {
  const text = query.trim();
  if (!text) return [...list];
  return [text, ...list.filter((q) => !sameSearch(q, text))].slice(0, RECENT_SEARCH_LIMIT);
}

export function removeRecentSearch(list: readonly string[], query: string): string[] {
  return list.filter((q) => !sameSearch(q, query));
}

/** Reads a saved list: nonblank strings only, without repeats. */
export function normalizeRecentSearches(value: unknown): string[] {
  if (!Array.isArray(value)) return [];
  return value
    .filter((q): q is string => typeof q === "string" && q.trim() !== "")
    .reduceRight<string[]>((list, q) => addRecentSearch(list, q), []);
}
