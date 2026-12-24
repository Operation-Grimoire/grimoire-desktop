import { useEffect, useLayoutEffect, useRef, useState } from "react";
import { ArrowLeft, Compass, Eye, LayoutGrid, List, Pin, Settings2, TriangleAlert, WifiOff, X } from "lucide-react";
import type { BrowseMode, BrowseSource, ReaderState } from "../api/types";
import { coverUrl, rpc, userError } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { CoverCard } from "../components/CoverCard";
import { CoverThumb } from "../components/CoverThumb";
import { EmptyState } from "../components/EmptyState";
import { FilterDrawer } from "../components/FilterDrawer";
import { FiltersButton } from "../components/FiltersButton";
import { scrollY, scrollYAlways, wideToolbar } from "../components/page";
import { SourceIcon, useSourceIcons } from "../components/SourceIcon";
import { SourceWebMenu } from "../components/SourceWebMenu";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import { ToggleGroup, ToggleGroupItem } from "@/components/ui/toggle-group";
import { cn } from "@/lib/utils";
import { CoverGridSkeleton, CoverListSkeleton, useDelayedLoading } from "../components/Skeletons";
import { takeError } from "../utils/inlineError";
import { useScrollMemory } from "../utils/scrollMemory";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { useI18n, type MessageKey } from "../i18n";

const LISTINGS: { mode: BrowseMode; label: MessageKey }[] = [
  { mode: "POPULAR", label: "browse.popular" },
  { mode: "LATEST", label: "browse.latest" },
];

/** One source's own page: its listings as tabs, its search and its filters. */
export function SourceCatalog({
  state,
  source,
  coverBaseUrl,
  libraryKeys,
  onQuickView,
}: {
  state: ReaderState;
  source: BrowseSource;
  coverBaseUrl: string | null;
  libraryKeys: ReadonlySet<string>;
  onQuickView: (novelUrl: string) => void;
}) {
  const { t } = useI18n();
  const [queryInput, setQueryInput] = useState(state.browseQuery);
  const [filtersOpen, setFiltersOpen] = useState(false);
  const [desktopPrefs, updateDesktopPrefs] = useDesktopPrefs();
  const iconFor = useSourceIcons(state.extensionRows, coverBaseUrl);
  const listing = `${source.sourceId}:${state.browseMode ?? "none"}:${state.browseQuery}`;
  const scrollRef = useScrollMemory(`browse:${listing}`);
  const showSkeleton = useDelayedLoading(state.busy && state.novels.length === 0, 200);
  const pinned = desktopPrefs.pinnedSources.includes(source.sourceId);
  const togglePin = () =>
    updateDesktopPrefs({
      pinnedSources: pinned
        ? desktopPrefs.pinnedSources.filter((id) => id !== source.sourceId)
        : [...desktopPrefs.pinnedSources, source.sourceId],
    });
  const searchable = state.browseModes.includes("SEARCH");
  const listings = LISTINGS.filter(({ mode }) => state.browseModes.includes(mode));
  const filters = searchable ? state.browseFilters : null;
  const filtered = filters?.applied === true && state.browseMode === "SEARCH";
  /** A source with no listing shows nothing until something is searched for. */
  const waiting = state.browseMode === "SEARCH" && !state.browseQuery && !filtered;

  // A listing that failed is not an empty one: its reason stays here until it loads.
  const [failure, setFailure] = useState<{ listing: string; reason: string } | null>(null);
  const empty = state.novels.length === 0;
  const newError = empty && !state.busy && !waiting ? state.error : null;
  useLayoutEffect(() => {
    if (!newError) return;
    setFailure({ listing, reason: userError(newError) });
    takeError(newError);
  }, [newError, listing]);
  // A run that ends without an error loaded the listing, even an empty one, unless it only read the filter choices.
  const run = useRef<"listing" | "filters" | null>(null);
  const readingFilters = filters?.status === "LOADING";
  useLayoutEffect(() => {
    if (state.busy) {
      run.current = readingFilters ? "filters" : (run.current ?? "listing");
      return;
    }
    if (!empty || (run.current === "listing" && !state.error)) setFailure(null);
    run.current = null;
  }, [state.busy, state.error, readingFilters, empty]);
  const failed = newError ? userError(newError) : !state.busy && failure?.listing === listing ? failure.reason : null;

  useEffect(() => {
    setQueryInput(state.browseQuery);
  }, [state.browseQuery]);

  const setMode = (mode: BrowseMode) => void rpc("setBrowseMode", { mode }).catch(() => {});
  const submitSearch = () => {
    const query = queryInput.trim();
    if (query) void rpc("search", { query }).catch(() => {});
  };
  const changeQuery = (value: string) => {
    setQueryInput(value);
    // Emptying the box goes back to the source's first listing.
    if (!value && state.browseQuery) setMode(listings[0]?.mode ?? "SEARCH");
  };

  return (
    <>
      <HeaderBar
        title={
          <>
            <Button variant="ghost" className="-ms-2 px-2" onClick={() => void rpc("showGlobalSearch").catch(() => {})}>
              <ArrowLeft className="size-4 rtl:-scale-x-100" />
              {t("browse.title")}
            </Button>
            <SourceIcon name={source.name} src={iconFor(source)} />
            <h1 dir="auto" className="min-w-0 text-title font-semibold tracking-[-0.015em]">{source.name}</h1>
          </>
        }
        actions={
          <>
            <SourceWebMenu source={source} offline={state.offline} />
            {source.configurable && (
              <IconButton
                label={t("browse.sourceSettingsNamed", { source: source.name })}
                tooltip={t("browse.sourceSettings")}
                onClick={() => void rpc("openSourceSettings", { sourceId: source.sourceId }).catch(() => {})}
              >
                <Settings2 />
              </IconButton>
            )}
            <IconButton label={pinned ? t("browse.unpin") : t("browse.pin")} data-tour="browse-pin" onClick={togglePin}>
              <Pin className={pinned ? "fill-current" : undefined} />
            </IconButton>
          </>
        }
      />

      {state.offline ? (
        <div className={`flex-1 ${scrollY} animate-view-enter`}>
          <EmptyState
            icon={WifiOff}
            title={t("browse.offlineTitle")}
            subtitle={t("browse.offlineSource")}
            actionLabel={t("browse.goOnline")}
            onAction={() => void rpc("offline", { offline: false }).catch(() => {})}
          />
        </div>
      ) : state.browseModes.length === 0 ? (
        <div className={`flex-1 ${scrollY} animate-view-enter`}>
          <EmptyState icon={Compass} title={t("browse.noCatalog")} subtitle={t("browse.noCatalogHint", { source: source.name })} />
        </div>
      ) : (
        <div className="@container/source flex flex-1 flex-col overflow-hidden animate-view-enter">
          <div className={cn(wideToolbar, "flex-wrap")}>
            {listings.length > 1 && (
              <ToggleGroup
                type="single"
                aria-label={t("browse.listing")}
                value={state.browseMode ?? ""}
                onValueChange={(mode) => mode && setMode(mode as BrowseMode)}
              >
                {listings.map(({ mode, label }) => (
                  <ToggleGroupItem key={mode} value={mode}>
                    {t(label)}
                  </ToggleGroupItem>
                ))}
              </ToggleGroup>
            )}

            {searchable && (
              <SearchPill
                value={queryInput}
                onChange={changeQuery}
                onSubmit={submitSearch}
                placeholder={t("browse.searchPlaceholder", { source: source.name })}
                className="min-w-[140px] max-w-[320px] flex-1"
              />
            )}

            {filters && (
              <div className="flex items-center">
                <FiltersButton
                  label={t("browse.filters")}
                  count={filtered ? Math.max(1, filters.activeCount) : 0}
                  labelClassName="@max-[600px]/source:hidden"
                  onClick={() => setFiltersOpen(true)}
                />
                {/* Keeps its place while no filter is on, so applying one never wraps this row. */}
                <IconButton
                  label={t("common.clearFilters")}
                  className={cn(!filtered && "invisible")}
                  disabled={state.busy}
                  onClick={() => void rpc("clearFilters").catch(() => {})}
                >
                  <X />
                </IconButton>
              </div>
            )}

            <ToggleGroup
              type="single"
              aria-label={t("library.viewMode")}
              value={desktopPrefs.browseView}
              onValueChange={(value) => value && updateDesktopPrefs({ browseView: value as "GRID" | "LIST" })}
              className="ms-auto"
            >
              <ToggleGroupItem value="GRID" aria-label={t("browse.showGrid")}>
                <LayoutGrid />
              </ToggleGroupItem>
              <ToggleGroupItem value="LIST" aria-label={t("browse.showList")}>
                <List />
              </ToggleGroupItem>
            </ToggleGroup>
          </div>

          <div ref={scrollRef} className={`min-h-0 flex-1 ${scrollYAlways}`}>
            <div className="px-6 pt-2 pb-10">
              {showSkeleton ? (
                desktopPrefs.browseView === "LIST" ? <CoverListSkeleton /> : <CoverGridSkeleton />
              ) : failed ? (
                <EmptyState
                  icon={TriangleAlert}
                  title={t("browse.loadFailed", { source: source.name })}
                  subtitle={failed}
                  actionLabel={t("common.tryAgain")}
                  onAction={() => void rpc("browse").catch(() => {})}
                />
              ) : state.novels.length === 0 && !state.busy ? (
                <EmptyState
                  icon={Compass}
                  title={waiting ? t("browse.searchSource", { source: source.name }) : t("browse.noTitles")}
                  subtitle={
                    waiting
                      ? filters
                        ? t("browse.enterTitleOrFilters")
                        : t("browse.enterTitle")
                      : filtered
                        ? t("browse.tryFilters")
                        : state.browseMode === "SEARCH"
                          ? t("browse.tryDifferentTitle")
                          : undefined
                  }
                  actionLabel={state.browseMode !== "SEARCH" || filtered ? t("common.retry") : undefined}
                  onAction={() => void rpc("browse").catch(() => {})}
                />
              ) : (
                <>
                  {desktopPrefs.browseView === "LIST" ? (
                    <div className="-mx-3 flex flex-col">
                      {state.novels.map((novel) => (
                        <div key={novel.url} className="flex items-center gap-2 rounded-control px-3 transition-colors hover:bg-highlight">
                          <button
                            type="button"
                            onClick={() => rpc("details", { novelUrl: novel.url })}
                            onContextMenu={(e) => {
                              e.preventDefault();
                              onQuickView(novel.url);
                            }}
                            className="flex min-w-0 flex-1 cursor-default items-center gap-3 py-1.5 text-start"
                          >
                            <CoverThumb src={coverUrl(coverBaseUrl, novel.thumbnailUrl)} />
                            <span className="min-w-0 flex-1">
                              <span dir="auto" title={novel.title} className="block truncate text-body font-medium text-foreground">{novel.title}</span>
                              {novel.author && (
                                <span dir="auto" className="block truncate text-meta text-muted-foreground">{novel.author}</span>
                              )}
                            </span>
                            {libraryKeys.has(`${source.sourceId}:${novel.url}`) && (
                              <span className="shrink-0 text-meta text-muted-foreground">{t("browse.inLibrary")}</span>
                            )}
                          </button>
                          <IconButton
                            size="sm"
                            label={t("cover.quickViewOf", { title: novel.title })}
                            tooltip={t("cover.quickView")}
                            onClick={() => onQuickView(novel.url)}
                          >
                            <Eye />
                          </IconButton>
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
                          inLibrary={libraryKeys.has(`${source.sourceId}:${novel.url}`)}
                          onClick={() => rpc("details", { novelUrl: novel.url })}
                          onQuickView={() => onQuickView(novel.url)}
                        />
                      ))}
                    </div>
                  )}

                  {state.browseHasMore && (
                    <div className="mt-8 flex justify-center">
                      <Button
                        disabled={state.busy}
                        onClick={() => rpc("loadMore")}
                      >
                        {state.busy ? t("common.loading") : t("browse.loadMore")}
                      </Button>
                    </div>
                  )}
                </>
              )}
            </div>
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
    </>
  );
}
