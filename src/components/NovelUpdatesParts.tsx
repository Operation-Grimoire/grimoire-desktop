import { Fragment, type ReactNode, useLayoutEffect, useRef, useState } from "react";
import { Loader2, Star } from "lucide-react";
import type { NuSearchResult, NuSearchState, NuSeries } from "../api/types";
import { coverUrl, openExternalUrl, rpc } from "../api/client";
import { formatRating, isNovelUpdatesUrl, seriesFacts } from "../utils/novelUpdates";
import { CoverImage } from "./CoverImage";
import { ModalDialog } from "./ModalDialog";
import { textAction, textField } from "./page";
import { useI18n } from "../i18n";
import { Button } from "@/components/ui/button";
import { cn } from "@/lib/utils";

const SLOT = "\u0000";

/**
 * A translated sentence with an element in it, such as a link inside "Linked to {title}": [render] gets the
 * message filled with a marker in place of the element, and the element goes where the language put it.
 */
export function Slotted({ render, slot }: { render: (marker: string) => string; slot: ReactNode }) {
  const parts = render(SLOT).split(SLOT);
  return (
    <>
      {parts.map((part, i) => (
        <Fragment key={i}>
          {i > 0 && slot}
          {part}
        </Fragment>
      ))}
    </>
  );
}

/** Opens a NovelUpdates page in the system browser; other addresses a page carried are ignored. */
export function openOnNovelUpdates(url: string) {
  if (isNovelUpdatesUrl(url)) void openExternalUrl(url).catch(() => {});
}

function PlainList({ items }: { items: string[] }) {
  return (
    <div className="flex flex-wrap gap-x-3 gap-y-0.5 text-body text-muted-foreground">
      {items.map((item) => (
        <span key={item}>{item}</span>
      ))}
    </div>
  );
}

export function Rating({ rating, votes }: { rating: number | null; votes?: number | null }) {
  const text = formatRating(rating, votes);
  if (!text) return null;
  return (
    <span className="inline-flex items-center gap-1 tabular-nums">
      <Star className="size-3 fill-current text-gold" />
      {text}
    </span>
  );
}

/** Search hits as rows; [onPick] receives the chosen one. */
export function NuResultList({
  results,
  coverBaseUrl,
  onPick,
  actionLabel,
}: {
  results: NuSearchResult[];
  coverBaseUrl: string | null;
  onPick: (result: NuSearchResult) => void;
  actionLabel?: string;
}) {
  const { lang } = useI18n();
  return (
    <ul className="-mx-3 flex flex-col">
      {results.map((r) => (
        <li key={r.slug}>
          <button
            type="button"
            onClick={() => onPick(r)}
            className="flex w-full cursor-default items-center gap-3 rounded-control px-3 py-1.5 text-start transition-colors hover:bg-highlight"
          >
            <div className="h-[60px] w-[42px] shrink-0 overflow-hidden rounded-control bg-surface">
              <CoverImage src={coverUrl(coverBaseUrl, r.coverUrl)} alt={r.title} iconClassName="h-4 w-4 opacity-40" />
            </div>
            <div className="min-w-0 flex-1">
              <div className="truncate text-body font-medium text-foreground">{r.title}</div>
              <div className="flex flex-wrap items-center gap-x-4 text-meta text-muted-foreground">
                {r.rating != null && (
                  <span className="inline-flex items-center gap-1 tabular-nums">
                    <Star className="h-3 w-3 fill-current text-gold" />
                    {r.rating.toLocaleString(lang, { minimumFractionDigits: 1, maximumFractionDigits: 1 })}
                  </span>
                )}
                {r.language && <span>{r.language}</span>}
                {r.stats && <span className="truncate">{r.stats}</span>}
              </div>
            </div>
            {actionLabel && <span className="shrink-0 text-meta font-medium text-accent">{actionLabel}</span>}
          </button>
        </li>
      ))}
    </ul>
  );
}

/** Loading, error and "nothing found" lines of a NovelUpdates search. */
export function NuSearchStatus({ search }: { search: NuSearchState }) {
  const { t } = useI18n();
  if (search.loading) {
    return (
      <p role="status" className="flex items-center gap-2 py-3 text-body text-muted-foreground">
        <Loader2 className="h-3.5 w-3.5 animate-spin" />
        {t("nu.searching")}
      </p>
    );
  }
  if (search.error) return <p role="alert" className="py-3 text-body text-destructive">{search.error}</p>;
  if (search.searched && search.results.length === 0) {
    return <p className="py-3 text-body text-muted-foreground">{t("nu.noSearchMatch", { query: search.query })}</p>;
  }
  return null;
}

/** Pick the NovelUpdates series of a library novel, as Android's "Link to NovelUpdates" dialog. */
export function NuLinkDialog({
  title,
  initialQuery,
  candidates,
  search,
  offline,
  coverBaseUrl,
  onLink,
  onClose,
}: {
  title: string;
  initialQuery: string;
  candidates: NuSearchResult[];
  search: NuSearchState;
  offline: boolean;
  coverBaseUrl: string | null;
  onLink: (result: NuSearchResult) => void;
  onClose: () => void;
}) {
  const { t } = useI18n();
  const [query, setQuery] = useState(initialQuery);
  const [submitted, setSubmitted] = useState(false);
  const submit = () => {
    if (!query.trim() || offline) return;
    setSubmitted(true);
    void rpc("nuSearchForLink", { query }).catch(() => {});
  };
  // The candidates of an unclear match are shown until the first search here.
  const current = submitted && search.query === query.trim() ? search : null;
  const shown = submitted ? (current?.results ?? []) : candidates;
  return (
    <ModalDialog title={title} onClose={onClose} widthClass="w-[560px] max-w-[calc(100vw-32px)]">
      <form
        className="flex items-center gap-2"
        onSubmit={(e) => {
          e.preventDefault();
          submit();
        }}
      >
        <input
          autoFocus
          value={query}
          onChange={(e) => setQuery(e.target.value)}
          placeholder={t("nu.seriesTitle")}
          aria-label={t("nu.searchLabel")}
          className={cn(textField, "min-w-0 flex-1")}
        />
        <Button type="submit" variant="primary" disabled={offline || !query.trim()}>
          {t("common.search")}
        </Button>
      </form>
      {offline && <p className="mt-2 text-meta text-warn">{t("nu.goOnlineToSearchNu")}</p>}
      <div className="-mx-3 mt-3 max-h-[420px] overflow-x-hidden overflow-y-auto px-3">
        {current && <NuSearchStatus search={current} />}
        <NuResultList results={shown} coverBaseUrl={coverBaseUrl} onPick={onLink} actionLabel={t("nu.link")} />
      </div>
    </ModalDialog>
  );
}

function Section({ title, children }: { title: string; children: ReactNode }) {
  return (
    <section className="mt-6">
      <h3 className="mb-1 text-title font-semibold text-foreground">{title}</h3>
      {children}
    </section>
  );
}

/** The body of a series page: facts, synopsis, genres, tags, releases, names, recommendations and reviews. */
export function NuSeriesDetails({
  series,
  onOpenSeries,
  compact = false,
}: {
  series: NuSeries;
  onOpenSeries?: (slug: string) => void;
  compact?: boolean;
}) {
  const { t } = useI18n();
  const [allReleases, setAllReleases] = useState(false);
  const [expanded, setExpanded] = useState(false);
  const [clamped, setClamped] = useState(false);
  const description = useRef<HTMLParagraphElement>(null);
  useLayoutEffect(() => {
    const el = description.current;
    if (el && !expanded) setClamped(el.scrollHeight > el.clientHeight + 1);
  }, [series.description, expanded]);
  const facts = seriesFacts(series);
  const releases = allReleases ? series.releases : series.releases.slice(0, compact ? 5 : 10);
  return (
    <div className="select-text">
      {series.description && (
        <div className="mt-4">
          <p ref={description} className={`text-body text-muted-foreground ${expanded ? "whitespace-pre-line" : "line-clamp-5"}`}>
            {series.description}
          </p>
          {(clamped || expanded) && (
            <button type="button" onClick={() => setExpanded((v) => !v)} className={cn(textAction, "mt-1")}>
              {expanded ? t("nu.showLess") : t("detail.readMore")}
            </button>
          )}
        </div>
      )}
      {series.genres.length > 0 && (
        <Section title={t("nu.genres")}>
          <PlainList items={series.genres} />
        </Section>
      )}
      {series.tags.length > 0 && (
        <Section title={t("nu.tags")}>
          <PlainList items={compact ? series.tags.slice(0, 16) : series.tags} />
        </Section>
      )}
      {facts.length > 0 && (
        <Section title={t("nu.details")}>
          <dl className="grid grid-cols-[max-content_1fr] gap-x-6 gap-y-1 text-body">
            {facts.map(([label, value]) => (
              <div key={label} className="contents">
                <dt className="text-muted-foreground">{label}</dt>
                <dd className="whitespace-pre-line text-foreground">{value}</dd>
              </div>
            ))}
          </dl>
        </Section>
      )}
      {series.associatedNames.length > 0 && !compact && (
        <Section title={t("nu.alsoKnownAs")}>
          <ul className="flex flex-col gap-0.5 text-body text-muted-foreground">
            {series.associatedNames.map((name) => (
              <li key={name}>{name}</li>
            ))}
          </ul>
        </Section>
      )}
      {series.releases.length > 0 && (
        <Section title={t("nu.latestReleases")}>
          <table className="w-full text-body">
            <thead>
              <tr className="text-start text-muted-foreground *:text-start">
                <th className="py-1 pe-6 font-medium">{t("nu.releaseDate")}</th>
                <th className="py-1 pe-6 font-medium">{t("nu.releaseGroup")}</th>
                <th className="py-1 font-medium">{t("nu.release")}</th>
              </tr>
            </thead>
            <tbody>
              {releases.map((r, i) => (
                <tr key={`${r.date}-${r.chapter}-${i}`}>
                  <td className="py-1 pe-6 whitespace-nowrap tabular-nums text-muted-foreground">{r.date}</td>
                  <td className="py-1 pe-6">
                    {r.groupUrl && isNovelUpdatesUrl(r.groupUrl) ? (
                      <button type="button" onClick={() => openOnNovelUpdates(r.groupUrl!)} className="text-accent hover:underline">
                        {r.group}
                      </button>
                    ) : (
                      r.group
                    )}
                  </td>
                  <td className="py-1">{r.chapter}</td>
                </tr>
              ))}
            </tbody>
          </table>
          {series.releases.length > releases.length || allReleases ? (
            <button type="button" onClick={() => setAllReleases((v) => !v)} className={cn(textAction, "mt-1")}>
              {allReleases ? t("nu.showLess") : t("nu.showAll", { count: series.releases.length })}
            </button>
          ) : null}
        </Section>
      )}
      {series.recommendations.length > 0 && !compact && (
        <Section title={t("nu.recommended")}>
          <div className="flex flex-wrap gap-2">
            {series.recommendations.map((r) => (
              <Button key={r.url} onClick={() => onOpenSeries?.(r.slug)}>
                {r.title}
              </Button>
            ))}
          </div>
        </Section>
      )}
      {series.reviews.length > 0 && !compact && (
        <Section title={series.reviewCount != null ? t("nu.reviewsCount", { count: series.reviewCount }) : t("nu.reviews")}>
          <ul className="flex flex-col gap-5">
            {series.reviews.map((r) => (
              <li key={r.id}>
                <div className="flex flex-wrap items-center gap-x-4 text-meta text-muted-foreground">
                  <span className="font-medium text-foreground">{r.author}</span>
                  {r.rating != null && <span>{r.rating}/5</span>}
                  {r.date && <span>{r.date}</span>}
                  {r.progress && <span>{t("nu.reviewProgress", { progress: r.progress })}</span>}
                  {r.likes != null && <span>{t("nu.reviewLikes", { count: r.likes })}</span>}
                </div>
                <p className="mt-1 line-clamp-6 whitespace-pre-line text-body text-muted-foreground">{r.body}</p>
              </li>
            ))}
          </ul>
          <button
            type="button"
            onClick={() => openOnNovelUpdates(series.url)}
            className={cn(textAction, "mt-2")}
          >
            {t("nu.moreReviews")}
          </button>
        </Section>
      )}
    </div>
  );
}
