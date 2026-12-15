import { useMemo, useState } from "react";
import { ArrowLeft, Bookmark, BookmarkCheck, ExternalLink, Link2, Link2Off, Loader2, Newspaper, RefreshCw, Search, Trash2 } from "lucide-react";
import type { NuSeries, ReaderState, SavedBook } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { HeaderBar } from "../components/HeaderBar";
import { SearchPill } from "../components/SearchPill";
import { EmptyState } from "../components/EmptyState";
import { CoverImage } from "../components/CoverImage";
import { ModalDialog } from "../components/ModalDialog";
import { Chips, NuResultList, NuSearchStatus, NuSeriesDetails, RatingBadge, openOnNovelUpdates } from "../components/NovelUpdatesParts";
import {
  EMPTY_NOVEL_UPDATES,
  filterBookmarks,
  isBookmarked,
  linkFor,
  linkedNovels,
  type BookmarkSort,
} from "../utils/novelUpdates";

const pillClass =
  "inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3 text-[12px] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)] disabled:opacity-40";

const openSeries = (slug: string) => void rpc("nuOpenSeries", { slug }).catch(() => {});

/** NovelUpdates search, series pages and saved series, as Android's NovelUpdates screens. */
export function NovelUpdatesView({ state, coverBaseUrl }: { state: ReaderState; coverBaseUrl: string | null }) {
  const nu = state.novelUpdates ?? EMPTY_NOVEL_UPDATES;
  const [query, setQuery] = useState(nu.search.query);
  const [bookmarkQuery, setBookmarkQuery] = useState("");
  const [sort, setSort] = useState<BookmarkSort>("ADDED_DESC");
  const bookmarks = useMemo(() => filterBookmarks(nu.bookmarks, bookmarkQuery, sort), [nu.bookmarks, bookmarkQuery, sort]);
  const page = nu.series;

  const submit = () => {
    if (query.trim() && !state.offline) void rpc("nuSearch", { query }).catch(() => {});
  };
  const showTab = (tab: "SEARCH" | "BOOKMARKS") => void rpc("showNovelUpdates", { tab }).catch(() => {});

  return (
    <div className="flex h-full flex-col">
      <HeaderBar
        left={
          page ? (
            <button
              type="button"
              onClick={() => void rpc("nuCloseSeries").catch(() => {})}
              className="inline-flex h-8 items-center gap-1.5 rounded-full px-2 text-[13px] text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
            >
              <ArrowLeft className="h-4 w-4" />
              {nu.tab === "BOOKMARKS" ? "Saved" : "Search"}
            </button>
          ) : (
            <h1 className="text-[15px] font-semibold tracking-[-0.015em]" data-tauri-drag-region>
              NovelUpdates
            </h1>
          )
        }
        right={
          !page && nu.tab === "SEARCH" ? (
            <SearchPill
              value={query}
              onChange={setQuery}
              onSubmit={submit}
              placeholder={state.offline ? "Go online to search" : "Search NovelUpdates…"}
              ariaLabel="Search NovelUpdates"
              className="w-[260px]"
            />
          ) : !page && nu.bookmarks.length > 0 ? (
            <div className="flex items-center gap-2">
              <select
                aria-label="Sort saved series"
                value={sort}
                onChange={(e) => setSort(e.target.value as BookmarkSort)}
                className="h-8 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3 text-[12px] text-[var(--text-secondary)]"
              >
                <option value="ADDED_DESC">Newest first</option>
                <option value="ADDED_ASC">Oldest first</option>
                <option value="TITLE">Title</option>
              </select>
              <SearchPill value={bookmarkQuery} onChange={setBookmarkQuery} placeholder="Filter saved…" ariaLabel="Filter saved series" className="w-[200px]" />
            </div>
          ) : null
        }
      />

      {!page && (
        <div role="tablist" aria-label="NovelUpdates" className="flex items-center gap-1.5 border-b border-[var(--border-hairline)] px-6 py-2">
          {([
            ["SEARCH", "Search", null],
            ["BOOKMARKS", "Saved", nu.bookmarks.length],
          ] as const).map(([key, label, count]) => (
            <button
              key={key}
              type="button"
              role="tab"
              aria-selected={nu.tab === key}
              onClick={() => showTab(key)}
              className={`inline-flex h-7 shrink-0 items-center gap-1.5 rounded-full px-3 text-[12px] font-medium transition-colors ${
                nu.tab === key
                  ? "bg-[var(--accent-soft)] text-[var(--accent)]"
                  : "text-[var(--text-secondary)] hover:bg-[var(--row-hover)] hover:text-[var(--text-primary)]"
              }`}
            >
              <span>{label}</span>
              {count != null && <span className="text-[10.5px] tabular-nums opacity-70">{count}</span>}
            </button>
          ))}
        </div>
      )}

      <div className="flex-1 overflow-y-auto animate-view-enter">
        <div className="mx-auto max-w-[860px] px-6 py-5">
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
                    title="Search NovelUpdates"
                    subtitle={
                      state.offline
                        ? "Go online to search NovelUpdates. Saved series stay available offline."
                        : "Find a series to see its rating, tags, release groups and reviews, save it for later, or link it to a novel in your library."
                    }
                  />
                )
              )}
            </>
          ) : nu.bookmarks.length === 0 ? (
            <EmptyState icon={Bookmark} title="No saved series" subtitle="Save a NovelUpdates series from its page to keep it here." />
          ) : bookmarks.length === 0 ? (
            <p className="py-3 text-[13px] text-[var(--text-secondary)]">No saved series match “{bookmarkQuery}”.</p>
          ) : (
            <ul className="grid grid-cols-[repeat(auto-fill,minmax(140px,1fr))] gap-4">
              {bookmarks.map((b) => (
                <li key={b.slug} className="group relative">
                  <button
                    type="button"
                    disabled={state.offline}
                    onClick={() => openSeries(b.slug)}
                    title={state.offline ? "Go online to open this series" : b.title}
                    className="block w-full text-left disabled:cursor-default"
                  >
                    <div className="aspect-[2/3] overflow-hidden rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
                      <CoverImage src={coverUrl(coverBaseUrl, b.coverUrl)} alt={b.title} />
                    </div>
                    <div className="mt-1.5 line-clamp-2 text-[12.5px] font-medium text-[var(--text-primary)]">{b.title}</div>
                    <div className="text-[11px] text-[var(--text-muted)]">Saved {new Date(b.addedAt).toLocaleDateString()}</div>
                  </button>
                  <button
                    type="button"
                    title="Remove from saved"
                    aria-label={`Remove ${b.title} from saved`}
                    onClick={() => void rpc("nuRemoveBookmark", { slug: b.slug }).catch(() => {})}
                    className="absolute right-1.5 top-1.5 flex h-7 w-7 items-center justify-center rounded-full bg-black/55 text-white opacity-0 transition-opacity focus:opacity-100 group-hover:opacity-100"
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
  const nu = state.novelUpdates ?? EMPTY_NOVEL_UPDATES;
  const page = nu.series!;
  const [linking, setLinking] = useState(false);
  if (page.loading) {
    return (
      <p role="status" className="flex items-center gap-2 py-6 text-[13px] text-[var(--text-secondary)]">
        <Loader2 className="h-4 w-4 animate-spin" />
        Loading series…
      </p>
    );
  }
  if (!page.series) {
    return (
      <div className="flex flex-wrap items-center gap-2 py-6 text-[13px]">
        <span role="alert" className="mr-auto text-[var(--danger)]">Could not load this series: {page.error}</span>
        <button type="button" className={pillClass} disabled={state.offline} onClick={() => openSeries(page.slug)}>
          <RefreshCw className="h-3.5 w-3.5" />
          Retry
        </button>
      </div>
    );
  }
  const series = page.series;
  const saved = isBookmarked(nu.bookmarks, series.slug);
  const linked = linkedNovels(nu.links, state.library, series.slug);
  return (
    <div>
      <div className="flex flex-col gap-6 sm:flex-row">
        <div className="h-[228px] w-[152px] shrink-0 overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)] shadow-md">
          <CoverImage src={coverUrl(coverBaseUrl, series.coverUrl)} alt={series.title} iconClassName="h-8 w-8 opacity-40" loading="eager" />
        </div>
        <div className="min-w-0 flex-1">
          <h1 className="select-text text-[22px] font-semibold leading-tight tracking-[-0.02em] text-[var(--text-primary)]">{series.title}</h1>
          <div className="mt-2.5 flex flex-wrap items-center gap-2 text-[12px] text-[var(--text-secondary)]">
            <RatingBadge rating={series.rating} votes={series.ratingVotes} />
            {series.authors.length > 0 && <span>{series.authors.join(" · ")}</span>}
            {series.type && <span>{series.type}</span>}
          </div>
          {series.genres.length > 0 && (
            <div className="mt-3">
              <Chips items={series.genres} tone="accent" />
            </div>
          )}
          <div className="mt-4 flex flex-wrap gap-2">
            <button type="button" className={pillClass} onClick={() => toggleBookmark(series, saved)}>
              {saved ? <BookmarkCheck className="h-3.5 w-3.5 text-[var(--accent)]" /> : <Bookmark className="h-3.5 w-3.5" />}
              {saved ? "Saved" : "Save"}
            </button>
            <button type="button" className={pillClass} onClick={() => setLinking(true)}>
              <Link2 className="h-3.5 w-3.5" />
              Link to a library novel
            </button>
            <button type="button" className={pillClass} onClick={() => openOnNovelUpdates(series.url)}>
              <ExternalLink className="h-3.5 w-3.5" />
              Open in browser
            </button>
          </div>
          {linked.length > 0 && (
            <div className="mt-3 text-[12px] text-[var(--text-secondary)]">
              Linked to{" "}
              {linked.map((b, i) => (
                <span key={`${b.sourceId}:${b.novelUrl}`}>
                  {i > 0 && ", "}
                  <button
                    type="button"
                    className="font-medium text-[var(--accent)] hover:underline"
                    onClick={() => void rpc("openSaved", { sourceId: b.sourceId, novelUrl: b.novelUrl, origin: "NOVEL_UPDATES" }).catch(() => {})}
                  >
                    {b.novel.title}
                  </button>
                </span>
              ))}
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
  const nu = state.novelUpdates ?? EMPTY_NOVEL_UPDATES;
  const [query, setQuery] = useState(series.title);
  const novels = useMemo(() => {
    const q = query.trim().toLocaleLowerCase();
    const inLibrary = state.library.filter((b) => b.favorite);
    if (!q) return inLibrary;
    const names = [series.title, ...series.associatedNames].map((n) => n.toLocaleLowerCase());
    // The series' own names find the novel a source titled differently.
    return inLibrary.filter((b) => {
      const t = b.novel.title.toLocaleLowerCase();
      return t.includes(q) || (q === series.title.toLocaleLowerCase() && names.some((n) => n.includes(t) || t.includes(n)));
    });
  }, [state.library, query, series]);
  const link = (book: SavedBook) => {
    onClose();
    void rpc("nuLink", { sourceId: book.sourceId, novelUrl: book.novelUrl, slug: series.slug, title: series.title }).catch(() => {});
  };
  return (
    <ModalDialog title={`Link “${series.title}”`} onClose={onClose} widthClass="w-[520px] max-w-[calc(100vw-32px)]">
      <input
        autoFocus
        value={query}
        onChange={(e) => setQuery(e.target.value)}
        placeholder="Filter your library"
        aria-label="Filter your library"
        className="h-9 w-full rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3 text-[13px] text-[var(--text-primary)] outline-none focus:border-[var(--accent)]"
      />
      <ul className="mt-3 flex max-h-[400px] flex-col gap-1 overflow-y-auto">
        {novels.length === 0 && <li className="py-3 text-[13px] text-[var(--text-secondary)]">No library novel matches.</li>}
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
                className="flex w-full items-center gap-3 rounded-lg px-2 py-2 text-left transition-colors hover:bg-[var(--row-hover)]"
              >
                <div className="h-[54px] w-[38px] shrink-0 overflow-hidden rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
                  <CoverImage src={coverUrl(coverBaseUrl, b.novel.thumbnailUrl)} alt={b.novel.title} iconClassName="h-4 w-4 opacity-40" />
                </div>
                <div className="min-w-0 flex-1">
                  <div className="truncate text-[13px] font-medium text-[var(--text-primary)]">{b.novel.title}</div>
                  {current && !here && (
                    <div className="truncate text-[11.5px] text-[var(--text-muted)]">Linked to {current.title ?? current.slug}</div>
                  )}
                </div>
                <span className="inline-flex shrink-0 items-center gap-1 text-[12px] font-medium text-[var(--accent)]">
                  {here ? (
                    <>
                      <Link2Off className="h-3.5 w-3.5" /> Unlink
                    </>
                  ) : (
                    <>
                      <Newspaper className="h-3.5 w-3.5" /> Link
                    </>
                  )}
                </span>
              </button>
            </li>
          );
        })}
      </ul>
    </ModalDialog>
  );
}
