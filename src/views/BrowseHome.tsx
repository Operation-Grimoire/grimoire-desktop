import { useEffect, useMemo, useRef, useState } from "react";
import { ChevronRight, Puzzle, Search, WifiOff } from "lucide-react";
import type { BrowseSource, Novel, ReaderState } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { BrowseSearchBox } from "../components/BrowseSearchBox";
import { CoverCard } from "../components/CoverCard";
import { CoverRow, CoverRowSkeleton } from "../components/CoverRow";
import { EmptyState } from "../components/EmptyState";
import { FilterChip } from "../components/FilterChip";
import { HeaderBar } from "../components/HeaderBar";
import { PageToolbar } from "../components/PageToolbar";
import { SourceIcon, useSourceIcons } from "../components/SourceIcon";
import { SourceTile } from "../components/SourceTile";
import { pageColumn, pageScroll, scrollY, textAction } from "../components/page";
import { useDelayedLoading } from "../components/Skeletons";
import {
  activePinnedSourceIds,
  filterGlobalSearchResults,
  resolvePinnedResultFilter,
} from "../utils/browseResultFilters";
import { browsingKey, useBrowsingHistory, visibleBrowsingEntries } from "../utils/browsingHistory";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { groupSourcesByLanguage, languageLabel } from "../utils/extensionFilters";
import { useScrollMemory } from "../utils/scrollMemory";
import { useI18n } from "../i18n";

/** Tiles a language shows before "Show more": two lines on a wide window. */
const GROUP_LIMIT = 8;

const sectionTitle = "mb-2 text-body font-semibold text-muted-foreground";

const languageKey = (languages: readonly string[]) =>
  [...new Set(languages.map((code) => code.trim().toLowerCase()))].sort().join(",");

/** Browse's start page: search every source, reopen what was viewed last, or pick a source. */
export function BrowseHome({
  state,
  coverBaseUrl,
  libraryKeys,
  onQuickView,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
  libraryKeys: ReadonlySet<string>;
  onQuickView: (sourceId: string, novelUrl: string) => void;
}) {
  const { t } = useI18n();
  const [{ contentLanguages, pinnedSources }] = useDesktopPrefs();
  const search = state.globalSearch;
  const [pinnedQuery, setPinnedQuery] = useState<string | null>(null);
  const activePinned = useMemo(
    () => activePinnedSourceIds(state.sources, pinnedSources, search.results),
    [state.sources, pinnedSources, search.results],
  );
  const pinnedOnly = resolvePinnedResultFilter(pinnedQuery, search.query, activePinned.size);

  // Reset the Pinned display filter cleanly when the query changes or the last source is unpinned.
  useEffect(() => {
    if (pinnedQuery !== null && (pinnedQuery !== search.query || activePinned.size === 0)) {
      setPinnedQuery(null);
    }
  }, [pinnedQuery, search.query, activePinned.size]);

  const scrollRef = useScrollMemory(`browse:home:${search.query}`);
  const searchAll = (query: string) => void rpc("searchAllSources", { query, languages: contentLanguages }).catch(() => {});

  // Changing content languages on Extensions reruns the last search, so results and the skipped count match them.
  const languagesKey = languageKey(contentLanguages);
  const searchedKey = languageKey(search.languages ?? []);
  const rerunFor = useRef<string | null>(null);
  useEffect(() => {
    if (!search.query || search.pending > 0 || state.busy || state.offline || languagesKey === searchedKey) return;
    // One rerun per query and language set, until the daemon reports it back. contentLanguages is read via languagesKey.
    const request = `${search.query}\n${languagesKey}`;
    if (rerunFor.current === request) return;
    rerunFor.current = request;
    searchAll(search.query);
  }, [languagesKey, searchedKey, search.query, search.pending, state.busy, state.offline]);

  const header = <HeaderBar title={<h1 className="text-title font-semibold tracking-[-0.015em]">{t("browse.title")}</h1>} />;

  if (state.sources.length === 0 || state.offline) {
    return (
      <>
        {header}
        <div className={`flex-1 ${scrollY} animate-view-enter`}>
          {state.sources.length === 0 ? (
            <EmptyState
              icon={Puzzle}
              title={t("browse.noSources")}
              subtitle={t("browse.noSourcesHint")}
              actionLabel={t("browse.manageExtensions")}
              onAction={() => void rpc("showExtensions").catch(() => {})}
            />
          ) : (
            <EmptyState
              icon={WifiOff}
              title={t("browse.offlineTitle")}
              subtitle={t("browse.offlineSearch")}
              actionLabel={t("browse.goOnline")}
              onAction={() => void rpc("offline", { offline: false }).catch(() => {})}
            />
          )}
        </div>
      </>
    );
  }
  return (
    <>
      {header}
      <PageToolbar>
        <BrowseSearchBox
          query={search.query}
          recording={state.historyRecording}
          onSearch={searchAll}
          onClear={() => void rpc("clearGlobalSearch").catch(() => {})}
        />
        {search.query && activePinned.size > 0 && (
          <div className="flex w-full items-center gap-1.5">
            <FilterChip
              label={t("browse.pinned")}
              state={pinnedOnly}
              onClick={() => setPinnedQuery(pinnedOnly ? null : search.query)}
            />
          </div>
        )}
      </PageToolbar>
      <div ref={scrollRef} className={pageScroll}>
        <div className={pageColumn}>
          {search.query ? (
            <SearchResults
              state={state}
              coverBaseUrl={coverBaseUrl}
              libraryKeys={libraryKeys}
              onQuickView={onQuickView}
              pinnedOnly={pinnedOnly}
              pinnedSourceIds={activePinned}
              onShowAll={() => setPinnedQuery(null)}
            />
          ) : (
            <div className="flex flex-col gap-7">
              {state.historyRecording && <RecentlyViewed state={state} coverBaseUrl={coverBaseUrl} />}
              <SourceDirectory state={state} coverBaseUrl={coverBaseUrl} />
            </div>
          )}
        </div>
      </div>
    </>
  );
}

/** Novels opened from Browse that are not in the library, from this computer's own list. */
function RecentlyViewed({ state, coverBaseUrl }: { state: ReaderState; coverBaseUrl: string | null }) {
  const { t } = useI18n();
  const [history] = useBrowsingHistory();
  const entries = useMemo(() => {
    const installed = new Set(state.sources.map((s) => s.sourceId));
    const library = new Set(state.library.filter((b) => b.favorite).map(browsingKey));
    return visibleBrowsingEntries(history, library, new Set(state.lockedNovels)).filter((e) => installed.has(e.sourceId));
  }, [history, state.sources, state.library, state.lockedNovels]);
  if (entries.length === 0) return null;
  return (
    <section>
      <h2 className={sectionTitle}>{t("browse.recentlyViewed")}</h2>
      <CoverRow items={entries}>
        {(e) => (
          <CoverCard
            key={browsingKey(e)}
            title={e.title}
            imageUrl={coverUrl(coverBaseUrl, e.thumbnailUrl)}
            onClick={() =>
              void rpc("openBrowsedNovel", { sourceId: e.sourceId, novelUrl: e.novelUrl, title: e.title }).catch(() => {})
            }
          />
        )}
      </CoverRow>
    </section>
  );
}

/** Languages whose whole list is shown, kept like the scroll position when a source or a novel is opened. */
let shownInFull: ReadonlySet<string> = new Set();

function SourceDirectory({ state, coverBaseUrl }: { state: ReaderState; coverBaseUrl: string | null }) {
  const { t, lang } = useI18n();
  const [openGroups, setOpenGroups] = useState(shownInFull);
  const toggleGroup = (key: string) => {
    const next = new Set(shownInFull);
    if (!next.delete(key)) next.add(key);
    shownInFull = next;
    setOpenGroups(next);
  };
  const [{ contentLanguages, pinnedSources }, updatePrefs] = useDesktopPrefs();
  const iconFor = useSourceIcons(state.extensionRows, coverBaseUrl);
  const { pinned, groups, hiddenCount } = useMemo(
    () => groupSourcesByLanguage(state.sources, contentLanguages, pinnedSources),
    // `lang` renames the language groups when the UI language changes.
    [state.sources, contentLanguages, pinnedSources, lang],
  );
  const pinnedLanguages = new Set(pinned.map((s) => languageLabel(s.lang)));
  const sections = [
    ...(pinned.length > 0 ? [{ key: "pinned", label: t("browse.pinned"), sources: pinned }] : []),
    ...groups.map((g) => ({ key: g.lang, label: g.label, sources: g.sources })),
  ];
  const tile = (source: BrowseSource, section: string) => {
    const isPinned = section === "pinned";
    return (
      <SourceTile
        key={source.sourceId}
        source={source}
        iconSrc={iconFor(source)}
        language={isPinned && pinnedLanguages.size > 1 ? languageLabel(source.lang) : null}
        pinned={isPinned}
        offline={state.offline}
        onTogglePin={() =>
          updatePrefs({
            pinnedSources: isPinned ? pinnedSources.filter((id) => id !== source.sourceId) : [...pinnedSources, source.sourceId],
          })
        }
      />
    );
  };
  return (
    <>
      {sections.map(({ key, label, sources }, index) => {
        const long = key !== "pinned" && sources.length > GROUP_LIMIT;
        const open = openGroups.has(key);
        const shown = long && !open ? sources.slice(0, GROUP_LIMIT) : sources;
        return (
          <section key={key} aria-label={label}>
            <h2 className={sectionTitle}>{label}</h2>
            <div className="grid grid-cols-[repeat(auto-fill,minmax(204px,1fr))] gap-2" data-tour={index === 0 ? "browse-sources" : undefined}>
              {shown.map((source, i) =>
                index === 0 && i === 0 ? (
                  <div key={source.sourceId} data-tour="browse-pin">
                    {tile(source, key)}
                  </div>
                ) : (
                  tile(source, key)
                ),
              )}
            </div>
            {long && (
              <button type="button" aria-expanded={open} onClick={() => toggleGroup(key)} className={`${textAction} mt-2 py-1`}>
                {open ? t("browse.showLess") : t("browse.showAll", { count: sources.length })}
              </button>
            )}
          </section>
        );
      })}
      {hiddenCount > 0 && (
        <p className="text-meta text-muted-foreground">{t("browse.hiddenByLanguage", { count: hiddenCount })}</p>
      )}
    </>
  );
}

/** One line of covers per source, in the order the sources answer. */
function SearchResults({
  state,
  coverBaseUrl,
  libraryKeys,
  onQuickView,
  pinnedOnly,
  pinnedSourceIds,
  onShowAll,
}: {
  state: ReaderState;
  coverBaseUrl: string | null;
  libraryKeys: ReadonlySet<string>;
  onQuickView: (sourceId: string, novelUrl: string) => void;
  pinnedOnly: boolean;
  pinnedSourceIds: ReadonlySet<string>;
  onShowAll: () => void;
}) {
  const { t, lang } = useI18n();
  const search = state.globalSearch;
  const iconFor = useSourceIcons(state.extensionRows, coverBaseUrl);
  const { found, allFound, failed } = useMemo(
    () => filterGlobalSearchResults(search.results, { pending: search.pending, pinnedOnly, pinnedSourceIds }),
    [search.results, search.pending, pinnedOnly, pinnedSourceIds],
  );
  const showSkeleton = useDelayedLoading(search.pending > 0 && found.length === 0, 200);
  const failedNames = new Intl.ListFormat(lang).format(failed.map((r) => r.name));
  const failedText = t("browse.searchFailed", { sources: failedNames });
  const retry = () => void rpc("retryGlobalSearch").catch(() => {});

  const footer =
    failed.length > 0 || (search.pending === 0 && search.skipped > 0) ? (
      <div className="flex flex-col gap-1.5 text-meta text-muted-foreground">
        {failed.length > 0 && (
          <div className="flex items-baseline gap-2">
            <p className="min-w-0 truncate" title={failedText}>
              {failedText}
            </p>
            <button type="button" className={`${textAction} shrink-0`} onClick={retry}>
              {t("common.tryAgain")}
            </button>
          </div>
        )}
        {search.skipped > 0 && <p>{t("browse.skipped", { count: search.skipped })}</p>}
      </div>
    ) : null;

  if (search.pending === 0 && found.length === 0) {
    if (pinnedOnly && allFound.length > 0) {
      return (
        <div className="flex flex-col gap-6">
          <EmptyState
            icon={Search}
            title={t("browse.noResults")}
            actionLabel={t("common.all")}
            onAction={onShowAll}
          />
          {footer}
        </div>
      );
    }
    return failed.length > 0 ? (
      <EmptyState
        icon={Search}
        title={t(failed.length === search.results.length ? "browse.searchFailedAll" : "browse.noResults")}
        subtitle={<span title={failedNames}>{t("browse.searchFailedCount", { count: failed.length })}</span>}
        actionLabel={t("common.tryAgain")}
        onAction={retry}
      />
    ) : (
      <EmptyState
        icon={Search}
        title={t("browse.noResults")}
        subtitle={
          search.results.length > 0
            ? t("browse.tryDifferentTitle")
            : search.skipped > 0
              ? t("browse.noSearchableInLanguages")
              : t("browse.installSearchable")
        }
      />
    );
  }
  return (
    <div className="flex flex-col gap-6">
      {found.map((result) => (
        <section key={result.sourceId} aria-label={result.name}>
          <h2 className="-mx-2 mb-1.5">
            <button
              type="button"
              onClick={() => void rpc("selectSource", { sourceId: result.sourceId, query: search.query }).catch(() => {})}
              className="flex h-9 w-full cursor-default items-center gap-2.5 rounded-control px-2 text-start transition-colors hover:bg-highlight"
            >
              <SourceIcon name={result.name} src={iconFor(state.sources.find((s) => s.sourceId === result.sourceId))} />
              <span dir="auto" className="min-w-0 flex-1 truncate text-title font-semibold text-foreground">{result.name}</span>
              <span className="flex shrink-0 items-center gap-0.5 text-meta font-medium text-accent">
                {t("browse.seeAll")}
                <ChevronRight className="size-3.5 rtl:-scale-x-100" />
              </span>
            </button>
          </h2>
          <CoverRow items={result.novels}>
            {(novel: Novel) => (
              <CoverCard
                key={novel.url}
                title={novel.title}
                imageUrl={coverUrl(coverBaseUrl, novel.thumbnailUrl)}
                inLibrary={libraryKeys.has(`${result.sourceId}:${novel.url}`)}
                onClick={() =>
                  void rpc("openSearchResult", { sourceId: result.sourceId, novelUrl: novel.url }).catch(() => {})
                }
                onQuickView={() => onQuickView(result.sourceId, novel.url)}
              />
            )}
          </CoverRow>
        </section>
      ))}
      {showSkeleton && <CoverRowSkeleton />}
      {search.pending > 0 && (
        <p role="status" className="text-body text-muted-foreground">
          {t("browse.searching", { count: search.pending })}
        </p>
      )}
      {footer}
    </div>
  );
}
