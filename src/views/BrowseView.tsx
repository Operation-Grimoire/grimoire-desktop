import { useEffect, useMemo, useRef, useState } from "react";
import { Compass, Flame, Clock, Search, Puzzle, WifiOff, ChevronDown, Eye, Pin, PinOff, SlidersHorizontal, X, LayoutGrid, List, Bookmark, Settings2 } from "lucide-react";
import type { BrowseMode, ReaderState } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { CoverCard } from "../components/CoverCard";
import { CoverImage } from "../components/CoverImage";
import { EmptyState } from "../components/EmptyState";
import { FilterDrawer } from "../components/FilterDrawer";
import { NovelQuickViewSheet } from "../components/NovelQuickViewSheet";
import { SourceWebMenu } from "../components/SourceWebMenu";
import { CoverGridSkeleton, useDelayedLoading } from "../components/Skeletons";
import { useScrollMemory } from "../utils/scrollMemory";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { groupSourcesByLanguage } from "../utils/extensionFilters";

const openQuickView = (sourceId: string, novelUrl: string) =>
  void rpc("openQuickView", { sourceId, novelUrl }).catch(() => {});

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
  const {
    pinned: pinnedSourcesList,
    groups: sourcesByLanguage,
    hiddenCount: hiddenSourceCount,
  } = useMemo(
    () => groupSourcesByLanguage(state.sources, desktopPrefs.contentLanguages, desktopPrefs.pinnedSources, state.browseSource),
    [state.sources, desktopPrefs.contentLanguages, desktopPrefs.pinnedSources, state.browseSource],
  );
  const currentSource = state.globalSearch ? undefined : state.sources.find((s) => s.sourceId === state.browseSource);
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
              {currentSource && <SourceWebMenu source={currentSource} offline={state.offline} />}
              {currentSource?.configurable && (
                <button
                  type="button"
                  title="Source settings"
                  aria-label={`${currentSource.name} settings`}
                  onClick={() => void rpc("openSourceSettings", { sourceId: currentSource.sourceId }).catch(() => {})}
                  className="flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
                >
                  <Settings2 className="h-3.5 w-3.5" />
                </button>
              )}
              {!state.globalSearch && state.browseSource && (
                <button
                  type="button"
                  title="Pin source to top"
                  aria-label="Pin source to top"
                  aria-pressed={currentSourcePinned}
                  data-tour="browse-pin"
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
              <div className="relative flex items-center" data-tour="browse-sources">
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
                    <option disabled value="__hidden-by-language__" className="bg-[var(--bg-canvas)]">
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
            contentLanguages={desktopPrefs.contentLanguages}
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

            <button
              type="button"
              title={desktopPrefs.browseView === "GRID" ? "Show as list" : "Show as grid"}
              aria-label={desktopPrefs.browseView === "GRID" ? "Show as list" : "Show as grid"}
              onClick={() => updateDesktopPrefs({ browseView: desktopPrefs.browseView === "GRID" ? "LIST" : "GRID" })}
              className="ml-auto flex h-8 w-8 items-center justify-center rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
            >
              {desktopPrefs.browseView === "GRID" ? <List className="h-3.5 w-3.5" /> : <LayoutGrid className="h-3.5 w-3.5" />}
            </button>
          </div>

          {/* Results */}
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
                {desktopPrefs.browseView === "LIST" ? (
                  <div className="mx-auto max-w-[900px] divide-y divide-[var(--border-hairline)] rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/45">
                    {state.novels.map((novel) => (
                      <div key={novel.url} className="flex items-center transition-colors hover:bg-[var(--row-hover)]">
                        <button
                          type="button"
                          onClick={() => rpc("details", { novelUrl: novel.url })}
                          onContextMenu={(e) => {
                            e.preventDefault();
                            if (state.browseSource) openQuickView(state.browseSource, novel.url);
                          }}
                          className="flex min-w-0 flex-1 items-center gap-3.5 px-3.5 py-2.5 text-left"
                        >
                          <div className="h-14 w-10 shrink-0 overflow-hidden rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
                            <CoverImage src={coverUrl(coverBaseUrl, novel.thumbnailUrl)} alt="" iconClassName="h-4 w-4 opacity-40" />
                          </div>
                          <div className="min-w-0 flex-1">
                            <div className="truncate text-[13.5px] font-medium text-[var(--text-primary)]">{novel.title}</div>
                            {novel.author && (
                              <div className="mt-0.5 truncate text-[12px] text-[var(--text-secondary)]">{novel.author}</div>
                            )}
                          </div>
                          {state.browseSource && libraryKeys.has(`${state.browseSource}:${novel.url}`) && (
                            <span className="flex shrink-0 items-center gap-1 rounded-md bg-[var(--accent-soft)] px-1.5 py-0.5 text-[11px] font-medium text-[var(--accent)]">
                              <Bookmark className="h-3 w-3 fill-current" />
                              In library
                            </span>
                          )}
                        </button>
                        <button
                          type="button"
                          title="Quick view"
                          aria-label={`Quick view of ${novel.title}`}
                          onClick={() => state.browseSource && openQuickView(state.browseSource, novel.url)}
                          className="mr-2.5 flex h-8 w-8 shrink-0 items-center justify-center rounded-full text-[var(--text-secondary)] transition-colors hover:bg-[var(--row-active)] hover:text-[var(--text-primary)]"
                        >
                          <Eye className="h-4 w-4" />
                        </button>
                      </div>
                    ))}
                  </div>
                ) : (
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
                        onQuickView={() => state.browseSource && openQuickView(state.browseSource, novel.url)}
                      />
                    ))}
                  </div>
                )}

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
      {state.quickView && (
        <NovelQuickViewSheet
          key={state.quickView.id}
          view={state.quickView}
          coverBaseUrl={coverBaseUrl}
          libraryKeys={libraryKeys}
          busy={state.busy}
        />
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

function languageKey(languages: string[]): string {
  return [...new Set(languages.map((code) => code.trim().toLowerCase()))].sort().join(",");
}

function GlobalSearchPanel({
  search,
  contentLanguages,
  coverBaseUrl,
  busy,
  libraryKeys,
}: {
  search: NonNullable<ReaderState["globalSearch"]>;
  /** Saved on Extensions; sources in other languages are not searched. */
  contentLanguages: string[];
  coverBaseUrl: string | null;
  busy: boolean;
  libraryKeys: Set<string>;
}) {
  const [query, setQuery] = useState(search.query);
  useEffect(() => {
    setQuery(search.query);
  }, [search.query]);
  // Changing content languages on Extensions reruns the last search, so results and the skipped count match them.
  const languagesKey = languageKey(contentLanguages);
  const searchedKey = languageKey(search.languages ?? []);
  const rerunFor = useRef<string | null>(null);
  useEffect(() => {
    if (!search.query || search.pending > 0 || busy || languagesKey === searchedKey) return;
    // One rerun per query and language set, until the daemon reports it back. contentLanguages is read via languagesKey.
    const request = `${search.query}\n${languagesKey}`;
    if (rerunFor.current === request) return;
    rerunFor.current = request;
    void rpc("searchAllSources", { query: search.query, languages: contentLanguages }).catch(() => {});
  }, [languagesKey, searchedKey, search.query, search.pending, busy]);
  const results = search.results.filter((result) => result.novels.length > 0 || result.error);
  return (
    <div className="flex min-h-0 flex-1 flex-col">
      <form className="flex gap-2 border-b border-[var(--border-hairline)] px-6 py-3" data-tour="browse-search"
        onSubmit={(event) => {
          event.preventDefault();
          if (query.trim()) void rpc("searchAllSources", { query: query.trim(), languages: contentLanguages });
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
        {search.query && search.skipped > 0 && (
          <p className="mb-3 text-[12px] text-[var(--text-muted)]">
            {search.skipped} {search.skipped === 1 ? "source" : "sources"} outside your content languages{" "}
            {search.skipped === 1 ? "was" : "were"} not searched (set in Extensions).
          </p>
        )}
        {search.query && search.pending === 0 && results.length === 0 && (
          <EmptyState
            icon={Search}
            title="No results"
            subtitle={
              search.results.length
                ? "Try a different title."
                : search.skipped > 0
                  ? "No searchable source is in your content languages. Change them in Extensions."
                  : "Install a source that supports search."
            }
          />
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
                  onQuickView={() => openQuickView(result.sourceId, novel.url)}
                />
              ))}
            </div>
          </section>
        ))}
      </div>
    </div>
  );
}
