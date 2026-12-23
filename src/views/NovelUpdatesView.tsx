import { useMemo, useState } from "react";
import { ArrowLeft, Bookmark, Loader2, Search, Trash2 } from "lucide-react";
import type { NuSeries, NuTab, ReaderState, SavedBook } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { SortTrigger } from "../components/SortTrigger";
import { EmptyState } from "../components/EmptyState";
import { CoverImage } from "../components/CoverImage";
import { ModalDialog } from "../components/ModalDialog";
import { PageToolbar } from "../components/PageToolbar";
import { pageColumn, pageScroll, textField } from "../components/page";
import { NuResultList, NuSearchStatus, NuSeriesDetails, Rating, Slotted, openOnNovelUpdates } from "../components/NovelUpdatesParts";
import { useI18n, type MessageKey } from "../i18n";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuLabel,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import { Tabs, TabsList, TabsTrigger } from "@/components/ui/tabs";
import { cn } from "@/lib/utils";
import {
  EMPTY_NOVEL_UPDATES,
  filterBookmarks,
  isBookmarked,
  linkFor,
  linkedNovels,
  type BookmarkSort,
} from "../utils/novelUpdates";

const SORT_LABEL: Record<BookmarkSort, MessageKey> = {
  ADDED_DESC: "nu.sortNewest",
  ADDED_ASC: "nu.sortOldest",
  TITLE: "library.sortTitle",
};

const openSeries = (slug: string) => void rpc("nuOpenSeries", { slug }).catch(() => {});

/** NovelUpdates search, series pages and saved series, as Android's NovelUpdates screens. */
export function NovelUpdatesView({ state, coverBaseUrl }: { state: ReaderState; coverBaseUrl: string | null }) {
  const { t } = useI18n();
  const nu = state.novelUpdates ?? EMPTY_NOVEL_UPDATES;
  const [query, setQuery] = useState(nu.search.query);
  const [bookmarkQuery, setBookmarkQuery] = useState("");
  const [sort, setSort] = useState<BookmarkSort>("ADDED_DESC");
  const bookmarks = useMemo(() => filterBookmarks(nu.bookmarks, bookmarkQuery, sort), [nu.bookmarks, bookmarkQuery, sort]);
  const page = nu.series;

  const submit = () => {
    if (query.trim() && !state.offline) void rpc("nuSearch", { query }).catch(() => {});
  };
  const showTab = (tab: NuTab) => void rpc("showNovelUpdates", { tab }).catch(() => {});

  return (
    <div className="flex h-full flex-col">
      <HeaderBar
        title={
          page ? (
            <IconButton label={t("common.back")} onClick={() => void rpc("nuCloseSeries").catch(() => {})}>
              <ArrowLeft className="size-4 rtl:-scale-x-100" />
            </IconButton>
          ) : (
            <h1 className="text-title font-semibold tracking-[-0.015em]">{t("nu.title")}</h1>
          )
        }
      />

      {!page && (
        <PageToolbar>
          <Tabs value={nu.tab} onValueChange={(tab) => showTab(tab as NuTab)} className="gap-0">
            <TabsList aria-label={t("nu.title")}>
              <TabsTrigger value="SEARCH">
                {t("common.search")}
              </TabsTrigger>
              <TabsTrigger value="BOOKMARKS">
                {t("nu.saved")}
                <span className="tabular-nums text-faint">{nu.bookmarks.length}</span>
              </TabsTrigger>
            </TabsList>
          </Tabs>
          <div className="ms-auto flex items-center gap-2">
            {nu.tab === "SEARCH" ? (
              <SearchPill
                value={query}
                onChange={setQuery}
                onSubmit={submit}
                placeholder={state.offline ? t("nu.goOnlineToSearch") : t("nu.searchPlaceholder")}
                ariaLabel={t("nu.searchLabel")}
                className="w-[300px] max-w-full"
              />
            ) : nu.bookmarks.length > 0 ? (
              <>
                <SearchPill
                  value={bookmarkQuery}
                  onChange={setBookmarkQuery}
                  placeholder={t("nu.filterSaved")}
                  ariaLabel={t("nu.filterSavedLabel")}
                  className="w-[220px]"
                />
                <DropdownMenu>
                  <DropdownMenuTrigger asChild>
                    <SortTrigger
                      label={t(SORT_LABEL[sort])}
                      ascending={sort !== "ADDED_DESC"}
                      aria-label={`${t("nu.sortSaved")}: ${t(SORT_LABEL[sort])}`}
                    />
                  </DropdownMenuTrigger>
                  <DropdownMenuContent align="end" className="min-w-[180px]">
                    <DropdownMenuLabel>{t("nu.sortSaved")}</DropdownMenuLabel>
                    <DropdownMenuRadioGroup value={sort} onValueChange={(v) => setSort(v as BookmarkSort)}>
                      {(Object.keys(SORT_LABEL) as BookmarkSort[]).map((key) => (
                        <DropdownMenuRadioItem key={key} value={key}>
                          {t(SORT_LABEL[key])}
                        </DropdownMenuRadioItem>
                      ))}
                    </DropdownMenuRadioGroup>
                  </DropdownMenuContent>
                </DropdownMenu>
              </>
            ) : null}
          </div>
        </PageToolbar>
      )}

      <div className={pageScroll}>
        <div className={pageColumn}>
          {page ? (
            <SeriesPage state={state} coverBaseUrl={coverBaseUrl} />
          ) : nu.tab === "SEARCH" ? (
            <>
              <NuSearchStatus search={nu.search} />
              {nu.search.results.length > 0 ? (
                <NuResultList results={nu.search.results} coverBaseUrl={coverBaseUrl} onPick={(r) => openSeries(r.slug)} />
              ) : (
                !nu.search.loading &&
                !nu.search.searched && (
                  <EmptyState
                    icon={Search}
                    title={t("nu.searchLabel")}
                    subtitle={state.offline ? t("nu.searchOfflineHint") : undefined}
                  />
                )
              )}
            </>
          ) : nu.bookmarks.length === 0 ? (
            <EmptyState icon={Bookmark} title={t("nu.nothingSaved")} subtitle={t("nu.nothingSavedHint")} />
          ) : bookmarks.length === 0 ? (
            <p className="py-3 text-body text-muted-foreground">{t("nu.noSavedMatch", { query: bookmarkQuery })}</p>
          ) : (
            <ul className="grid grid-cols-[repeat(auto-fill,minmax(140px,1fr))] gap-4">
              {bookmarks.map((b) => (
                <li key={b.slug} className="group relative">
                  <button
                    type="button"
                    disabled={state.offline}
                    onClick={() => openSeries(b.slug)}
                    title={state.offline ? t("nu.goOnlineToOpen") : b.title}
                    className="block w-full text-start disabled:cursor-default"
                  >
                    <div className="aspect-[2/3] overflow-hidden rounded-surface bg-surface">
                      <CoverImage src={coverUrl(coverBaseUrl, b.coverUrl)} alt={b.title} />
                    </div>
                    <div className="mt-2 line-clamp-2 text-meta font-medium text-foreground">{b.title}</div>
                  </button>
                  <button
                    type="button"
                    title={t("nu.removeFromSaved")}
                    aria-label={t("nu.removeNamedFromSaved", { title: b.title })}
                    onClick={() => void rpc("nuRemoveBookmark", { slug: b.slug }).catch(() => {})}
                    className="absolute end-1.5 top-1.5 flex size-7 items-center justify-center rounded-full bg-black/75 text-white opacity-0 transition-opacity focus:opacity-100 group-hover:opacity-100"
                  >
                    <Trash2 className="h-3.5 w-3.5" />
                  </button>
                </li>
              ))}
            </ul>
          )}
        </div>
      </div>
    </div>
  );
}

function SeriesPage({ state, coverBaseUrl }: { state: ReaderState; coverBaseUrl: string | null }) {
  const { t } = useI18n();
  const nu = state.novelUpdates ?? EMPTY_NOVEL_UPDATES;
  const page = nu.series!;
  const [linking, setLinking] = useState(false);
  if (page.loading) {
    return (
      <p role="status" className="flex items-center gap-2 py-6 text-body text-muted-foreground">
        <Loader2 className="h-4 w-4 animate-spin" />
        {t("nu.loadingSeries")}
      </p>
    );
  }
  if (!page.series) {
    return (
      <div className="flex flex-wrap items-center gap-2 py-6 text-body">
        <span role="alert" className="me-auto text-destructive">{page.error}</span>
        <Button disabled={state.offline} onClick={() => openSeries(page.slug)}>
          {t("common.retry")}
        </Button>
      </div>
    );
  }
  const series = page.series;
  const saved = isBookmarked(nu.bookmarks, series.slug);
  const linked = linkedNovels(nu.links, state.library, series.slug);
  return (
    <div>
      <div className="flex flex-col gap-6 sm:flex-row">
        <div className="h-[228px] w-[152px] shrink-0 overflow-hidden rounded-surface bg-surface">
          <CoverImage src={coverUrl(coverBaseUrl, series.coverUrl)} alt={series.title} iconClassName="h-8 w-8 opacity-40" loading="eager" />
        </div>
        <div className="min-w-0 flex-1">
          <h1 className="select-text text-display font-semibold tracking-[-0.015em]">{series.title}</h1>
          <div className="mt-1 flex flex-wrap items-center gap-x-4 gap-y-1 text-body text-muted-foreground">
            <Rating rating={series.rating} votes={series.ratingVotes} />
            {series.authors.length > 0 && <span>{series.authors.join(", ")}</span>}
          </div>
          <div className="mt-4 flex flex-wrap gap-2">
            <Button onClick={() => toggleBookmark(series, saved)}>
              {saved ? t("nu.removeFromSaved") : t("nu.save")}
            </Button>
            <Button onClick={() => setLinking(true)}>
              {t("nu.linkToLibrary")}
            </Button>
            <Button onClick={() => openOnNovelUpdates(series.url)}>
              {t("common.openInBrowser")}
            </Button>
          </div>
          {linked.length > 0 && (
            <div className="mt-3 text-body text-muted-foreground">
              <Slotted
                render={(marker) => t("nu.linkedTo", { title: marker })}
                slot={linked.map((b, i) => (
                  <span key={`${b.sourceId}:${b.novelUrl}`}>
                    {i > 0 && ", "}
                    <button
                      type="button"
                      className="text-accent hover:underline"
                      onClick={() => void rpc("openSaved", { sourceId: b.sourceId, novelUrl: b.novelUrl, origin: "NOVEL_UPDATES" }).catch(() => {})}
                    >
                      {b.novel.title}
                    </button>
                  </span>
                ))}
              />
            </div>
          )}
        </div>
      </div>
      <NuSeriesDetails series={series} onOpenSeries={openSeries} />
      {linking && (
        <LibraryPicker state={state} series={series} coverBaseUrl={coverBaseUrl} onClose={() => setLinking(false)} />
      )}
    </div>
  );
}

function toggleBookmark(series: NuSeries, saved: boolean) {
  if (saved) {
    void rpc("nuRemoveBookmark", { slug: series.slug }).catch(() => {});
  } else {
    void rpc("nuSaveBookmark", { slug: series.slug, url: series.url, title: series.title, coverUrl: series.coverUrl }).catch(() => {});
  }
}

/** Chooses the library novel a series belongs to; a novel already linked elsewhere moves to this series. */
function LibraryPicker({
  state,
  series,
  coverBaseUrl,
  onClose,
}: {
  state: ReaderState;
  series: NuSeries;
  coverBaseUrl: string | null;
  onClose: () => void;
}) {
  const { t } = useI18n();
  const nu = state.novelUpdates ?? EMPTY_NOVEL_UPDATES;
  const [query, setQuery] = useState(series.title);
  const novels = useMemo(() => {
    const q = query.trim().toLocaleLowerCase();
    const inLibrary = state.library.filter((b) => b.favorite);
    if (!q) return inLibrary;
    const names = [series.title, ...series.associatedNames].map((n) => n.toLocaleLowerCase());
    // The series' own names find the novel a source titled differently.
    return inLibrary.filter((b) => {
      const name = b.novel.title.toLocaleLowerCase();
      return name.includes(q) || (q === series.title.toLocaleLowerCase() && names.some((n) => n.includes(name) || name.includes(n)));
    });
  }, [state.library, query, series]);
  const link = (book: SavedBook) => {
    onClose();
    void rpc("nuLink", { sourceId: book.sourceId, novelUrl: book.novelUrl, slug: series.slug, title: series.title }).catch(() => {});
  };
  return (
    <ModalDialog title={t("nu.linkTitled", { title: series.title })} onClose={onClose} widthClass="w-[520px] max-w-[calc(100vw-32px)]">
      <input
        autoFocus
        value={query}
        onChange={(e) => setQuery(e.target.value)}
        placeholder={t("nu.filterLibrary")}
        aria-label={t("nu.filterLibrary")}
        className={cn(textField, "w-full")}
      />
      <ul className="-mx-3 mt-3 flex max-h-[400px] flex-col overflow-y-auto">
        {novels.length === 0 && <li className="px-3 py-3 text-body text-muted-foreground">{t("nu.noLibraryMatch")}</li>}
        {novels.map((b) => {
          const current = linkFor(nu.links, b.sourceId, b.novelUrl);
          const here = current?.slug === series.slug;
          return (
            <li key={`${b.sourceId}:${b.novelUrl}`}>
              <button
                type="button"
                onClick={() =>
                  here
                    ? void rpc("nuUnlink", { sourceId: b.sourceId, novelUrl: b.novelUrl }).catch(() => {})
                    : link(b)
                }
                className="flex w-full cursor-default items-center gap-3 rounded-control px-3 py-1.5 text-start transition-colors hover:bg-highlight"
              >
                <div className="h-[54px] w-[38px] shrink-0 overflow-hidden rounded-control bg-surface">
                  <CoverImage src={coverUrl(coverBaseUrl, b.novel.thumbnailUrl)} alt={b.novel.title} iconClassName="h-4 w-4 opacity-40" />
                </div>
                <div className="min-w-0 flex-1">
                  <div className="truncate text-body font-medium text-foreground">{b.novel.title}</div>
                  {current && !here && (
                    <div className="truncate text-meta text-muted-foreground">{t("nu.linkedTo", { title: current.title ?? current.slug })}</div>
                  )}
                </div>
                <span className="shrink-0 text-meta font-medium text-accent">{here ? t("nu.unlink") : t("nu.link")}</span>
              </button>
            </li>
          );
        })}
      </ul>
    </ModalDialog>
  );
}
