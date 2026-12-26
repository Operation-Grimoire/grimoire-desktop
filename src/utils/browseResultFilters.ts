import type { BrowseSource, Novel } from "../api/types";

export interface GlobalSearchResultEntry {
  sourceId: string;
  name: string;
  error: string | null;
  novels: Novel[];
}

export interface FilteredGlobalSearchResults<R extends GlobalSearchResultEntry> {
  /** Positive-hit rows currently shown, in original arrival order. */
  found: R[];
  /** All positive-hit rows regardless of the Pinned display filter, in original arrival order. */
  allFound: R[];
  /** Failed source rows (empty while the search is still pending, matching global search behavior). */
  failed: R[];
  /** Positive-hit rows from pinned sources. */
  pinnedFoundCount: number;
}

/**
 * Pinned source IDs that are relevant to the current Browse session (installed sources or sources
 * that already returned a result for the active search). Ignores stale uninstalled IDs.
 */
export function activePinnedSourceIds(
  sources: readonly Pick<BrowseSource, "sourceId">[],
  pinnedIds: readonly string[],
  results: readonly Pick<GlobalSearchResultEntry, "sourceId">[] = [],
): Set<string> {
  if (pinnedIds.length === 0) return new Set();
  const known = new Set<string>();
  for (const s of sources) known.add(s.sourceId);
  for (const r of results) known.add(r.sourceId);
  const active = new Set<string>();
  for (const id of pinnedIds) {
    if (known.has(id)) active.add(id);
  }
  return active;
}

/**
 * Resolves whether the Pinned display filter is active for the current query.
 * Automatically resets whenever the query changes, clears, or the last pinned source is unpinned.
 */
export function resolvePinnedResultFilter(
  pinnedQuery: string | null,
  currentQuery: string,
  activePinnedCount: number,
): boolean {
  return Boolean(currentQuery) && pinnedQuery === currentQuery && activePinnedCount > 0;
}

/**
 * Pure display filter over returned global-search hits.
 * Preserves arrival order, ongoing pending state, global failure summary, and global retry scope
 * without issuing any new search requests.
 */
export function filterGlobalSearchResults<R extends GlobalSearchResultEntry>(
  results: readonly R[],
  options: {
    pending: number;
    pinnedOnly: boolean;
    pinnedSourceIds: ReadonlySet<string>;
  },
): FilteredGlobalSearchResults<R> {
  const allFound: R[] = [];
  let pinnedFoundCount = 0;
  for (const result of results) {
    if (result.novels.length > 0) {
      allFound.push(result);
      if (options.pinnedSourceIds.has(result.sourceId)) pinnedFoundCount++;
    }
  }
  const found = options.pinnedOnly
    ? allFound.filter((result) => options.pinnedSourceIds.has(result.sourceId))
    : allFound;
  const failed = options.pending === 0 ? results.filter((result) => Boolean(result.error)) : [];
  return { found, allFound, failed, pinnedFoundCount };
}
