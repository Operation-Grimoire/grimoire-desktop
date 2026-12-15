import { useEffect, useMemo, useState } from "react";
import { Compass, Flame, Clock, Search, Puzzle, WifiOff, ChevronDown, Pin, PinOff, SlidersHorizontal, X } from "lucide-react";
import type { BrowseMode, ReaderState } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { CoverCard } from "../components/CoverCard";
import { EmptyState } from "../components/EmptyState";
import { FilterDrawer } from "../components/FilterDrawer";
import { CoverGridSkeleton, useDelayedLoading } from "../components/Skeletons";
import { useScrollMemory } from "../utils/scrollMemory";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { languageLabel, matchesContentLanguage, normalizeLanguage } from "../utils/extensionFilters";

const MODE_META: Record<BrowseMode, { label: string; icon: typeof Flame }> = {
  POPULAR: { label: "Popular", icon: Flame },
  LATEST: { label: "Latest", icon: Clock },
  SEARCH: { label: "Search", icon: Search },
};

export function BrowseView({
  state,
  coverBaseUrl,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
}) {
  const [queryInput, setQueryInput] = useState(state.browseQuery);
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const gridScrollRef = useScrollMemory(`browse:${state.browseSource ?? "none"}:${state.browseMode ?? "none"}`);
  const showSkeleton = useDelayedLoading(state.busy && state.novels.length === 0, 200);
  const pinnedSet = useMemo(() => new Set(desktopPrefs.pinnedSources), [desktopPrefs.pinnedSources]);
  // The saved content languages (set on Extensions) narrow the picker; the open source always stays listed.
  const languageSources = useMemo(
    () =>
      state.sources.filter(
        (s) => s.sourceId === state.browseSource || matchesContentLanguage(s.lang, desktopPrefs.contentLanguages),
      ),
    [state.sources, state.browseSource, desktopPrefs.contentLanguages],
  );
  const hiddenSourceCount = state.sources.length - languageSources.length;
  const pinnedSourcesList = useMemo(
    () => languageSources.filter((s) => pinnedSet.has(s.sourceId)),
    [languageSources, pinnedSet],
  );
  // Like Android's Browse home: unpinned sources grouped by language, groups and names sorted.
  const sourcesByLanguage = useMemo(() => {
    const groups = new Map<string, typeof languageSources>();
    for (const s of languageSources) {
      if (pinnedSet.has(s.sourceId)) continue;
      const lang = normalizeLanguage(s.lang);
      const list = groups.get(lang);
      if (list) list.push(s);
      else groups.set(lang, [s]);
    }
    return Array.from(groups, ([lang, list]) => ({
      lang,
      label: languageLabel(lang),
      sources: list.sort((a, b) => a.name.localeCompare(b.name, undefined, { sensitivity: "base" })),
    })).sort((a, b) => a.label.localeCompare(b.label));
  }, [languageSources, pinnedSet]);
  const currentSourcePinned = Boolean(
    !state.globalSearch && state.browseSource && pinnedSet.has(state.browseSource),
  );
  const togglePinCurrentSource = () => {
    const id = state.browseSource;
    if (!id) return;
    const next = pinnedSet.has(id)
      ? desktopPrefs.pinnedSources.filter((s) => s !== id)
      : [...desktopPrefs.pinnedSources, id];
    updateDesktopPrefs({ pinnedSources: next });
  };
  const libraryKeys = useMemo(
    () => new Set(state.library.map((b) => `${b.sourceId}:${b.novelUrl}`)),
    [state.library],
  );
  const filters = state.browseModes.includes("SEARCH") ? state.browseFilters : null;
  const filtered = filters?.applied === true && state.browseMode === "SEARCH";

  // Another source brings its own filters; never show the previous source's panel.
  useEffect(() => {
    setFiltersOpen(false);
  }, [state.browseSource]);

  useEffect(() => {
    setQueryInput(state.browseQuery);
  }, [state.browseQuery, state.browseSource]);

  const submitSearch = () => {
    const trimmed = queryInput.trim();
    if (trimmed) rpc("search", { query: trimmed });
  };

  return (
    <div className="flex h-full flex-col">
      <HeaderBar
        left={
          <h1 className="text-[15px] font-semibold tracking-[-0.015em]" data-tauri-drag-region>
            {state.sourceName ? "Browse" : "Browse sources"}
          </h1>
        }
        right={
          state.sources.length > 0 ? (
            <div className="flex items-center gap-1.5">
              {!state.globalSearch && state.browseSource && (
                <button
                  type="button"
                  title="Pin source to top"
                  aria-label="Pin source to top"
                  aria-pressed={currentSourcePinned}
                  onClick={togglePinCurrentSource}
                  className={`flex h-8 w-8 items-center justify-center rounded-full border transition-colors ${
                    currentSourcePinned
                      ? "border-[var(--accent)]/50 bg-[var(--accent-soft)] text-[var(--accent)]"
                      : "border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
                  }`}
                >
                  {currentSourcePinned ? <PinOff className="h-3.5 w-3.5" /> : <Pin className="h-3.5 w-3.5" />}
                </button>
              )}
              <div className="relative flex items-center">
                <select
                  aria-label="Select source"
                  value={state.globalSearch ? "all" : state.browseSource ?? ""}
                  onChange={(e) => e.target.value === "all"
                    ? rpc("showGlobalSearch") : rpc("selectSource", { sourceId: e.target.value })}
                  className="h-8 appearance-none rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] pl-3.5 pr-8 text-[12.5px] font-medium text-[var(--text-primary)] transition-colors hover:border-[var(--border-strong)] focus:border-[var(--accent)] focus:outline-none"
                >
                  <option value="all" className="bg-[var(--bg-canvas)]">All sources</option>
                  {pinnedSourcesList.length > 0 && (
                    <optgroup label="Pinned" className="bg-[var(--bg-canvas)]">
                      {pinnedSourcesList.map((s) => (
                        <option key={s.sourceId} value={s.sourceId} className="bg-[var(--bg-canvas)]">
                          ★ {s.name} ({s.lang.toUpperCase()})
                        </option>
                      ))}
                    </optgroup>
                  )}
                  {sourcesByLanguage.map((group) => (
                    <optgroup key={group.lang} label={group.label} className="bg-[var(--bg-canvas)]">
                      {group.sources.map((s) => (
                        <option key={s.sourceId} value={s.sourceId} className="bg-[var(--bg-canvas)]">
                          {s.name}
                        </option>
                      ))}
                    </optgroup>
                  ))}
                  {hiddenSourceCount > 0 && (
                    <option disabled value="" className="bg-[var(--bg-canvas)]">
                      {hiddenSourceCount} hidden by content languages (set in Extensions)
                    </option>
                  )}
                </select>
                <ChevronDown className="pointer-events-none absolute right-2.5 h-3.5 w-3.5 text-[var(--text-muted)]" />
              </div>
            </div>
          ) : null
        }
      />

      {state.globalSearch ? (
        state.offline ? (
          <div className="flex-1 overflow-y-auto animate-view-enter">
            <EmptyState
              icon={WifiOff}
              title="Offline mode"
              subtitle="Go online to search across installed sources."
              actionLabel="Go online"
              onAction={() => void rpc("offline", { offline: false }).catch(() => {})}
            />
          </div>
        ) : (
          <GlobalSearchPanel
            search={state.globalSearch}
            coverBaseUrl={coverBaseUrl}
            busy={state.busy}
            libraryKeys={libraryKeys}
          />
        )
      ) : state.sourceName == null ? (
        <div className="flex-1 overflow-y-auto animate-view-enter">
          <EmptyState
            icon={Puzzle}
            title="No sources installed"
            subtitle="Install an extension to browse its catalog."
            actionLabel="Manage extensions"
            onAction={() => rpc("showExtensions")}
          />
        </div>
      ) : state.offline ? (
        <div className="flex-1 overflow-y-auto animate-view-enter">
          <EmptyState
            icon={WifiOff}
            title="Offline mode"
            subtitle="Go online to browse this source."
            actionLabel="Go online"
            onAction={() => rpc("offline", { offline: false })}
          />
        </div>
      ) : state.browseModes.length === 0 ? (
        <div className="flex-1 overflow-y-auto animate-view-enter">
          <EmptyState
            icon={Compass}
            title="No catalog available"
            subtitle={`${state.sourceName} does not expose a browsable catalog.`}
          />
        </div>
      ) : (
        <div className="flex flex-1 flex-col overflow-hidden animate-view-enter">
          {/* Controls strip */}
          <div className="flex flex-wrap items-center gap-3 border-b border-[var(--border-hairline)] px-6 py-3">
            <div className="inline-flex rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] p-0.5">
              {state.browseModes.map((mode) => {
                const { label, icon: Icon } = MODE_META[mode];
                const active = state.browseMode === mode;
                return (
                  <button
                    key={mode}
                    type="button"
                    onClick={() => rpc("setBrowseMode", { mode })}
                    className={`flex items-center gap-1.5 rounded-md px-3 py-1 text-[12.5px] font-medium transition-colors duration-75 ${
                      active
                        ? "bg-[var(--bg-elevated)] text-[var(--text-primary)] shadow-xs"
                        : "text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                    }`}
                  >
                    <Icon className={`h-3.5 w-3.5 ${active ? "text-[var(--accent)]" : ""}`} />
                    {label}
                  </button>
                );
              })}
            </div>

            {filters && (
              <div className="inline-flex items-center">
                <button
                  type="button"
                  onClick={() => setFiltersOpen(true)}
                  aria-pressed={filtered}
                  className={`flex h-8 items-center gap-1.5 border px-3 text-[12.5px] font-medium transition-colors ${
                    filtered
                      ? "rounded-l-full border-[var(--accent)] bg-[var(--accent-soft)] text-[var(--accent)]"
                      : "rounded-full border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] hover:text-[var(--text-primary)]"
                  }`}
                >
                  <SlidersHorizontal className="h-3.5 w-3.5" />
                  Filters
                  {filtered && filters.activeCount > 0 && (
                    <span className="rounded-full bg-[var(--accent)] px-1.5 text-[10.5px] font-semibold text-[var(--accent-fg)]">
                      {filters.activeCount}
                    </span>
                  )}
                </button>
                {filtered && (
                  <button
                    type="button"
                    aria-label="Clear filters"
                    disabled={state.busy}
                    onClick={() => rpc("clearFilters")}
                    className="flex h-8 items-center rounded-r-full border border-l-0 border-[var(--accent)] bg-[var(--accent-soft)] px-2 text-[var(--accent)] transition-opacity hover:opacity-80 disabled:opacity-50"
                  >
                    <X className="h-3.5 w-3.5" />
                  </button>
                )}
              </div>
            )}

            {state.browseMode === "SEARCH" && (
              <div className="flex flex-1 items-center gap-2 max-w-[440px]">
                <SearchPill
                  value={queryInput}
                  onChange={setQueryInput}
                  onSubmit={submitSearch}
                  placeholder={`Search ${state.sourceName}…`}
                  className="flex-1"
                />
                <button
                  type="button"
                  onClick={submitSearch}
                  disabled={!queryInput.trim() || state.busy}
                  className="h-9 rounded-full bg-[var(--accent)] px-4 text-[12.5px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 disabled:opacity-40"
                >
                  Search
                </button>
              </div>
            )}
          </div>

          {/* Grid */}
          <div ref={gridScrollRef} className="flex-1 overflow-y-auto px-6 py-5">
            {showSkeleton ? (
              <CoverGridSkeleton />
            ) : state.novels.length === 0 && !state.busy ? (
              <EmptyState
                icon={Compass}
                title={
                  state.browseMode === "SEARCH" && !state.browseQuery && !filtered
                    ? `Search ${state.sourceName}`
                    : "No titles found"
                }
                subtitle={
                  state.browseMode === "SEARCH" && !state.browseQuery && !filtered
                    ? filters
                      ? "Enter a title above, or open Filters."
                      : "Enter a title above and press Enter."
                    : filtered
                      ? "Try different filters."
                      : "Try switching listings or adjusting your search query."
                }
                actionLabel={state.browseMode !== "SEARCH" || filtered ? "Retry" : undefined}
                onAction={state.browseMode !== "SEARCH" || filtered ? () => rpc("browse") : undefined}
              />
            ) : (
              <>
                <div className="grid grid-cols-[repeat(auto-fill,minmax(146px,1fr))] gap-x-4 gap-y-6">
                  {state.novels.map((novel) => (
                    <CoverCard
                      key={novel.url}
                      title={novel.title}
                      imageUrl={coverUrl(coverBaseUrl, novel.thumbnailUrl)}
                      inLibrary={Boolean(
                        state.browseSource && libraryKeys.has(`${state.browseSource}:${novel.url}`),
                      )}
                      onClick={() => rpc("details", { novelUrl: novel.url })}
                    />
                  ))}
                </div>

                {state.browseHasMore && (
                  <div className="mt-8 flex justify-center pb-4">
                    <button
                      type="button"
                      disabled={state.busy}
                      onClick={() => rpc("loadMore")}
                      className="rounded-full border border-[var(--border-strong)] bg-[var(--bg-surface)] px-5 py-2 text-[13px] font-medium text-[var(--text-primary)] transition-colors hover:bg-[var(--bg-surface-hover)] disabled:opacity-45"
                    >
                      {state.busy ? "Loading…" : "Load more"}
                    </button>
                  </div>
                )}
              </>
            )}
          </div>
        </div>
      )}
      {filtersOpen && filters && (
        <FilterDrawer
          filters={filters}
          query={state.browseQuery}
          busy={state.busy}
          onClose={() => setFiltersOpen(false)}
        />
      )}
    </div>
  );
}

function GlobalSearchPanel({
  search,
  coverBaseUrl,
  busy,
  libraryKeys,
}: {
  search: NonNullable<ReaderState["globalSearch"]>;
  coverBaseUrl: string | null;
  busy: boolean;
  libraryKeys: Set<string>;
}) {
  const [query, setQuery] = useState(search.query);
  useEffect(() => {
    setQuery(search.query);
  }, [search.query]);
  const results = search.results.filter((result) => result.novels.length > 0 || result.error);
  return (
    <div className="flex min-h-0 flex-1 flex-col">
      <form className="flex gap-2 border-b border-[var(--border-hairline)] px-6 py-3"
        onSubmit={(event) => {
          event.preventDefault();
          if (query.trim()) void rpc("searchAllSources", { query: query.trim() });
        }}>
        <SearchPill value={query} onChange={setQuery} placeholder="Search installed sources…" className="w-full max-w-lg" />
        <button type="submit" disabled={!query.trim() || busy}
          className="rounded-full bg-[var(--accent)] px-4 text-sm text-[var(--accent-fg)] disabled:opacity-50">
          Search
        </button>
      </form>
      <div className="flex-1 overflow-y-auto px-6 py-4">
        {search.pending > 0 && <p role="status" className="mb-3 text-sm text-[var(--text-secondary)]">
          Searching {search.pending} {search.pending === 1 ? "source" : "sources"}…
        </p>}
        {search.query && search.pending === 0 && results.length === 0 && (
          <EmptyState icon={Search} title="No results" subtitle={search.results.length ? "Try a different title." : "Install a source that supports search."} />
        )}
        {results.map((result) => (
          <section key={result.sourceId} className="mb-5">
            <h2 className="mb-2 text-sm font-semibold">{result.name}</h2>
            {result.error && <p className="mb-2 text-sm text-[var(--text-secondary)]">{result.error}</p>}
            <div className="grid grid-cols-[repeat(auto-fill,minmax(140px,1fr))] gap-x-4 gap-y-5">
              {result.novels.map((novel) => (
                <CoverCard
                  key={novel.url}
                  title={novel.title}
                  imageUrl={coverUrl(coverBaseUrl, novel.thumbnailUrl)}
                  inLibrary={libraryKeys.has(`${result.sourceId}:${novel.url}`)}
                  onClick={() => {
                    if (!busy) void rpc("openSearchResult", { sourceId: result.sourceId, novelUrl: novel.url });
                  }}
                />
              ))}
            </div>
          </section>
        ))}
      </div>
    </div>
  );
}
