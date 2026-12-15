import { useEffect, useState } from "react";
import { ExternalLink, Link2, Link2Off, Loader2, Newspaper, RefreshCw } from "lucide-react";
import type { ReaderState, SavedBook } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { EMPTY_NOVEL_UPDATES, bookInfoFor, linkFor, shouldAutoLoad } from "../utils/novelUpdates";
import { CoverImage } from "./CoverImage";
import { NuLinkDialog, NuSeriesDetails, RatingBadge, Slotted, openOnNovelUpdates } from "./NovelUpdatesParts";
import { useI18n } from "../i18n";

const buttonClass =
  "inline-flex h-8 items-center gap-1.5 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3 text-[12px] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)] disabled:opacity-40";

/** The NovelUpdates section of a novel's page, as Android's `NovelUpdatesSection`. */
export function NovelUpdatesSection({
  state,
  book,
  coverBaseUrl,
}: {
  state: ReaderState;
  book: SavedBook;
  coverBaseUrl: string | null;
}) {
  const { t } = useI18n();
  const nu = state.novelUpdates ?? EMPTY_NOVEL_UPDATES;
  const link = linkFor(nu.links, book.sourceId, book.novelUrl);
  const info = bookInfoFor(nu.book, book.sourceId, book.novelUrl);
  const [linking, setLinking] = useState(false);
  const novel = { sourceId: book.sourceId, novelUrl: book.novelUrl };
  const title = book.novel.title;

  // A linked novel shows its series again without asking, as Android restores a stored link.
  const autoLoad = shouldAutoLoad(link, info, state.offline);
  useEffect(() => {
    if (autoLoad) void rpc("nuLoadBook", { ...novel, title }).catch(() => {});
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [autoLoad, book.sourceId, book.novelUrl]);

  const load = () => void rpc("nuLoadBook", { ...novel, title }).catch(() => {});
  const unlink = () => void rpc("nuUnlink", novel).catch(() => {});
  const series = info?.status === "MATCHED" ? info.series : null;

  return (
    <section aria-labelledby="nu-section-title" className="mt-6 rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)]/55 p-4">
      <div className="flex flex-wrap items-center gap-2">
        <Newspaper className="h-4 w-4 text-[var(--text-muted)]" />
        <h2 id="nu-section-title" className="mr-auto text-[14px] font-semibold text-[var(--text-primary)]">
          {t("nu.title")}
        </h2>
        {series && (
          <>
            <button type="button" className={buttonClass} disabled={state.offline} onClick={() => void rpc("nuOpenSeries", { slug: series.slug }).catch(() => {})}>
              <Newspaper className="h-3.5 w-3.5" />
              {t("nu.openSeries")}
            </button>
            <button type="button" className={buttonClass} title={t("nu.openOnSite")} aria-label={t("nu.openOnSite")} onClick={() => openOnNovelUpdates(series.url)}>
              <ExternalLink className="h-3.5 w-3.5" />
            </button>
          </>
        )}
        {link ? (
          <>
            <button type="button" className={buttonClass} onClick={() => setLinking(true)}>
              <Link2 className="h-3.5 w-3.5" />
              {t("nu.change")}
            </button>
            <button type="button" className={buttonClass} onClick={unlink}>
              <Link2Off className="h-3.5 w-3.5" />
              {t("nu.unlink")}
            </button>
          </>
        ) : (
          info?.status !== "LOADING" && (
            <button type="button" className={buttonClass} onClick={() => setLinking(true)}>
              <Link2 className="h-3.5 w-3.5" />
              {t("nu.linkManually")}
            </button>
          )
        )}
      </div>

      <div className="mt-3">
        {info?.status === "LOADING" ? (
          <p role="status" className="flex items-center gap-2 text-[13px] text-[var(--text-secondary)]">
            <Loader2 className="h-3.5 w-3.5 animate-spin" />
            {t("nu.loadingFrom")}
          </p>
        ) : series ? (
          <div>
            <div className="flex gap-4">
              <div className="h-[96px] w-[66px] shrink-0 overflow-hidden rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
                <CoverImage src={coverUrl(coverBaseUrl, series.coverUrl)} alt={series.title} iconClassName="h-4 w-4 opacity-40" />
              </div>
              <div className="min-w-0 flex-1">
                <div className="text-[14px] font-medium text-[var(--text-primary)]">{series.title}</div>
                <div className="mt-1.5 flex flex-wrap items-center gap-2 text-[12px] text-[var(--text-secondary)]">
                  <RatingBadge rating={series.rating} votes={series.ratingVotes} />
                  {series.type && <span>{series.type}</span>}
                  {series.authors.length > 0 && <span>{series.authors.join(" · ")}</span>}
                </div>
                {series.associatedNames.length > 0 && (
                  <div className="mt-1.5 line-clamp-2 text-[11.5px] text-[var(--text-muted)]">
                    {t("nu.alsoKnownAsNames", { names: series.associatedNames.slice(0, 4).join(" · ") })}
                  </div>
                )}
              </div>
            </div>
            <NuSeriesDetails series={series} compact />
          </div>
        ) : info?.status === "AMBIGUOUS" ? (
          <div className="flex flex-wrap items-center gap-2 text-[13px] text-[var(--text-secondary)]">
            <span className="mr-auto">{t("nu.multipleMatches")}</span>
            <button type="button" className={buttonClass} onClick={() => setLinking(true)}>
              {t("nu.chooseMatch")}
            </button>
          </div>
        ) : info?.status === "NOT_FOUND" ? (
          <p className="text-[13px] text-[var(--text-secondary)]">{t("nu.noMatch")}</p>
        ) : info?.status === "ERROR" ? (
          <div className="flex flex-wrap items-center gap-2 text-[13px]">
            <span role="alert" className="mr-auto text-[var(--danger)]">{info.error}</span>
            <button type="button" className={buttonClass} disabled={state.offline} onClick={load}>
              <RefreshCw className="h-3.5 w-3.5" />
              {t("common.retry")}
            </button>
          </div>
        ) : link ? (
          <div className="flex flex-wrap items-center gap-2 text-[13px] text-[var(--text-secondary)]">
            <span className="mr-auto">
              <Slotted
                render={(marker) => t("nu.linkedTo", { title: marker })}
                slot={<span className="font-medium text-[var(--text-primary)]">{link.title ?? link.slug}</span>}
              />
              {state.offline && ` · ${t("nu.goOnlineToLoad")}`}
            </span>
            <button type="button" className={buttonClass} disabled={state.offline} onClick={load}>
              <RefreshCw className="h-3.5 w-3.5" />
              {t("nu.load")}
            </button>
          </div>
        ) : (
          <div className="flex flex-wrap items-center gap-2 text-[13px] text-[var(--text-secondary)]">
            <span className="mr-auto">{t("nu.loadHint")}</span>
            <button type="button" className={buttonClass} disabled={state.offline || !title.trim()} onClick={load}>
              {t("nu.loadFrom")}
            </button>
          </div>
        )}
      </div>

      {linking && (
        <NuLinkDialog
          title={t("nu.linkDialogTitle")}
          initialQuery={title}
          candidates={info?.status === "AMBIGUOUS" ? info.candidates : []}
          search={nu.linkSearch}
          offline={state.offline}
          coverBaseUrl={coverBaseUrl}
          onClose={() => setLinking(false)}
          onLink={(result) => {
            setLinking(false);
            void rpc("nuLink", { ...novel, slug: result.slug, title: result.title }).catch(() => {});
          }}
        />
      )}
    </section>
  );
}
