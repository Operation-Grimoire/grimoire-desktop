import type { BrowseSource, MigrationPreview, MigrationState, Novel, NuBookInfo, SavedBook } from "../api/types";

/** Matches shown per source: a loose search can return a page of unrelated novels. */
const MATCHES_PER_SOURCE = 6;

export interface MigrationMatch {
  sourceId: string;
  sourceName: string;
  novel: Novel;
}

/** Whether [sourceId] is shown: while none is [picked], every source is that is not optional. */
export const isPicked = (migration: Pick<MigrationState, "optional">, picked: readonly string[], sourceId: string) =>
  picked.length === 0 ? !migration.optional.includes(sourceId) : picked.includes(sourceId);

/** Every match in the order the sources answered, so none moves while others still load. */
export function migrationMatches(migration: Pick<MigrationState, "optional" | "results">, picked: readonly string[]): MigrationMatch[] {
  return migration.results
    .filter((r) => isPicked(migration, picked, r.sourceId))
    .flatMap((r) => r.novels.slice(0, MATCHES_PER_SOURCE).map((novel) => ({ sourceId: r.sourceId, sourceName: r.name, novel })));
}

/** What the line under the matches sums up. */
export function migrationSummary(migration: MigrationState, picked: readonly string[]) {
  const results = migration.results.filter((r) => isPicked(migration, picked, r.sourceId));
  const answered = new Set(results.map((r) => r.sourceId));
  return {
    /** In a fixed order: a source that fails again must not move under the pointer. */
    failed: migration.candidates.flatMap((id) => results.find((r) => r.sourceId === id && r.failure) ?? []),
    empty: results.filter((r) => !r.failure && r.novels.length === 0),
    /** Not answered yet. A source tried again keeps its failure until it answers. */
    waiting: migration.searching.filter((id) => isPicked(migration, picked, id) && !answered.has(id)).length,
  };
}

/** The picked sources the current title was not searched in yet. */
export function unsearchedSources(migration: MigrationState, picked: readonly string[]): string[] {
  const asked = new Set([...migration.searching, ...migration.results.map((r) => r.sourceId)]);
  return migration.candidates.filter((id) => isPicked(migration, picked, id) && !asked.has(id));
}

/** Adds or removes [sourceId]; picking exactly the sources shown without a filter ([shown]) is the same as picking none. */
export function togglePicked(picked: readonly string[], sourceId: string, shown: readonly string[]): string[] {
  const next = picked.includes(sourceId) ? picked.filter((id) => id !== sourceId) : [...picked, sourceId];
  return next.length === shown.length && shown.every((id) => next.includes(id)) ? [] : next;
}

/** The sources a novel can move to, by name. */
export function candidateSources(migration: MigrationState | null, sources: readonly BrowseSource[]): BrowseSource[] {
  const ids = new Set(migration?.candidates);
  return sources.filter((s) => ids.has(s.sourceId));
}

/** The comparison with [match]; one of another match may still be in the state while this one starts to load. */
export function previewOf(migration: MigrationState | null, match: MigrationMatch): MigrationPreview | null {
  const preview = migration?.preview;
  return preview?.targetSourceId === match.sourceId && preview.targetNovel.url === match.novel.url ? preview : null;
}

/** Titles this novel also goes by, from its source and its NovelUpdates series, without [query] itself. */
export function otherTitles(book: SavedBook, info: NuBookInfo | null, query: string): string[] {
  const seen = new Set([query.trim().toLowerCase()]);
  const titles = [book.novel.title, book.sourceNovel?.title, info?.series?.title, ...(info?.series?.associatedNames ?? [])];
  return titles.flatMap((title) => {
    const text = title?.trim();
    if (!text || seen.has(text.toLowerCase())) return [];
    seen.add(text.toLowerCase());
    return [text];
  });
}
