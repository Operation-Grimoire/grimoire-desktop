import { Fragment, useState, type ReactNode } from "react";
import { ExternalLink, Loader2, Search, Star } from "lucide-react";
import type { NuSearchResult, NuSearchState, NuSeries } from "../api/types";
import { coverUrl, openExternalUrl, rpc } from "../api/client";
import { formatRating, isNovelUpdatesUrl, seriesFacts } from "../utils/novelUpdates";
import { CoverImage } from "./CoverImage";
import { ModalDialog } from "./ModalDialog";
import { useI18n } from "../i18n";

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

export function Chips({ items, tone = "plain" }: { items: string[]; tone?: "plain" | "accent" }) {
  if (items.length === 0) return null;
  return (
    <div className="flex flex-wrap gap-1.5">
      {items.map((item) => (
        <span
          key={item}
          className={`rounded-md px-2 py-0.5 text-[11px] ${
            tone === "accent"
              ? "bg-[var(--accent-soft)] text-[var(--accent)]"
              : "bg-[var(--row-hover)] text-[var(--text-secondary)]"
          }`}
        >
          {item}
        </span>
      ))}
    </div>
  );
}

export function RatingBadge({ rating, votes }: { rating: number | null; votes?: number | null }) {
  const text = formatRating(rating, votes);
  if (!text) return null;
  return (
    <span className="inline-flex items-center gap-1 rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 py-0.5 text-[12px] text-[var(--text-secondary)] tabular-nums">
      <Star className="h-3 w-3 fill-current text-[var(--premium-gold)]" />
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
  selectedSlug,
}: {
  results: NuSearchResult[];
  coverBaseUrl: string | null;
  onPick: (result: NuSearchResult) => void;
  actionLabel?: string;
  selectedSlug?: string | null;
}) {
  const { lang } = useI18n();
  return (
    <ul className="flex flex-col gap-1">
      {results.map((r) => (
        <li key={r.slug}>
          <button
            type="button"
            onClick={() => onPick(r)}
            className={`flex w-full items-center gap-3 rounded-lg px-2 py-2 text-left transition-colors hover:bg-[var(--row-hover)] ${
              selectedSlug === r.slug ? "bg-[var(--accent-soft)]" : ""
            }`}
          >
            <div className="h-[60px] w-[42px] shrink-0 overflow-hidden rounded-md border border-[var(--border-hairline)] bg-[var(--bg-surface)]">
              <CoverImage src={coverUrl(coverBaseUrl, r.coverUrl)} alt={r.title} iconClassName="h-4 w-4 opacity-40" />
            </div>
            <div className="min-w-0 flex-1">
              <div className="truncate text-[13px] font-medium text-[var(--text-primary)]">{r.title}</div>
              <div className="mt-0.5 flex flex-wrap items-center gap-x-2 text-[11.5px] text-[var(--text-muted)]">
                {r.rating != null && (
                  <span className="inline-flex items-center gap-0.5 tabular-nums">
                    <Star className="h-3 w-3 fill-current text-[var(--premium-gold)]" />
                    {r.rating.toLocaleString(lang, { minimumFractionDigits: 1, maximumFractionDigits: 1 })}
                  </span>
                )}
                {r.language && <span>{r.language}</span>}
                {r.stats && <span className="truncate">{r.stats}</span>}
              </div>
            </div>
            {actionLabel && <span className="shrink-0 text-[12px] font-medium text-[var(--accent)]">{actionLabel}</span>}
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
      <p role="status" className="flex items-center gap-2 py-3 text-[13px] text-[var(--text-secondary)]">
        <Loader2 className="h-3.5 w-3.5 animate-spin" />
        {t("nu.searching")}
      </p>
    );
  }
  if (search.error) return <p role="alert" className="py-3 text-[13px] text-[var(--danger)]">{search.error}</p>;
  if (search.searched && search.results.length === 0) {
    return <p className="py-3 text-[13px] text-[var(--text-secondary)]">{t("nu.noSearchMatch", { query: search.query })}</p>;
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
          className="h-9 flex-1 rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-3 text-[13px] text-[var(--text-primary)] outline-none focus:border-[var(--accent)]"
        />
        <button
          type="submit"
          disabled={offline || !query.trim()}
          className="inline-flex h-9 items-center gap-1.5 rounded-lg bg-[var(--accent)] px-3 text-[12.5px] font-medium text-white disabled:opacity-40"
        >
          <Search className="h-3.5 w-3.5" />
          {t("common.search")}
        </button>
      </form>
      {offline && <p className="mt-2 text-[12px] text-[var(--warn)]">{t("nu.goOnlineToSearchNu")}</p>}
      <div className="mt-3 max-h-[420px] overflow-y-auto">
        {current && <NuSearchStatus search={current} />}
        <NuResultList results={shown} coverBaseUrl={coverBaseUrl} onPick={onLink} actionLabel={t("nu.link")} />
      </div>
    </ModalDialog>
  );
}

function Section({ title, children }: { title: string; children: ReactNode }) {
  return (
    <section className="mt-5">
      <h3 className="mb-2 text-[12.5px] font-semibold uppercase tracking-[0.04em] text-[var(--text-muted)]">{title}</h3>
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
  const facts = seriesFacts(series);
  const releases = allReleases ? series.releases : series.releases.slice(0, compact ? 5 : 10);
  return (
    <div className="select-text">
      {series.description && (
        <div className="mt-4">
          <p className={`whitespace-pre-line text-[13.5px] leading-relaxed text-[var(--text-secondary)] ${expanded ? "" : "line-clamp-5"}`}>
            {series.description}
          </p>
          {series.description.length > 320 && (
            <button type="button" onClick={() => setExpanded((v) => !v)} className="mt-1.5 text-[12px] font-medium text-[var(--accent)] hover:underline">
              {expanded ? t("nu.showLess") : t("detail.readMore")}
            </button>
          )}
        </div>
      )}
      {series.genres.length > 0 && (
        <Section title={t("nu.genres")}>
          <Chips items={series.genres} tone="accent" />
        </Section>
      )}
      {series.tags.length > 0 && (
        <Section title={t("nu.tags")}>
          <Chips items={compact ? series.tags.slice(0, 16) : series.tags} />
        </Section>
      )}
      {facts.length > 0 && (
        <Section title={t("nu.details")}>
          <dl className="grid grid-cols-[max-content_1fr] gap-x-4 gap-y-1.5 text-[12.5px]">
            {facts.map(([label, value]) => (
              <div key={label} className="contents">
                <dt className="text-[var(--text-muted)]">{label}</dt>
                <dd className="whitespace-pre-line text-[var(--text-primary)]">{value}</dd>
              </div>
            ))}
          </dl>
        </Section>
      )}
      {series.associatedNames.length > 0 && !compact && (
        <Section title={t("nu.alsoKnownAs")}>
          <ul className="flex flex-col gap-0.5 text-[12.5px] text-[var(--text-secondary)]">
            {series.associatedNames.map((name) => (
              <li key={name}>{name}</li>
            ))}
          </ul>
        </Section>
      )}
      {series.releases.length > 0 && (
        <Section title={t("nu.latestReleases")}>
          <table className="w-full text-[12.5px]">
            <thead>
              <tr className="text-left text-[var(--text-muted)]">
                <th className="py-1 pr-3 font-medium">{t("nu.releaseDate")}</th>
                <th className="py-1 pr-3 font-medium">{t("nu.releaseGroup")}</th>
                <th className="py-1 font-medium">{t("nu.release")}</th>
              </tr>
            </thead>
            <tbody>
              {releases.map((r, i) => (
                <tr key={`${r.date}-${r.chapter}-${i}`} className="border-t border-[var(--border-hairline)]">
                  <td className="py-1.5 pr-3 tabular-nums text-[var(--text-muted)]">{r.date}</td>
                  <td className="py-1.5 pr-3">
                    {r.groupUrl && isNovelUpdatesUrl(r.groupUrl) ? (
                      <button type="button" onClick={() => openOnNovelUpdates(r.groupUrl!)} className="text-[var(--accent)] hover:underline">
                        {r.group}
                      </button>
                    ) : (
                      r.group
                    )}
                  </td>
                  <td className="py-1.5 text-[var(--text-primary)]">{r.chapter}</td>
                </tr>
              ))}
            </tbody>
          </table>
          {series.releases.length > releases.length || allReleases ? (
            <button type="button" onClick={() => setAllReleases((v) => !v)} className="mt-1.5 text-[12px] font-medium text-[var(--accent)] hover:underline">
              {allReleases ? t("nu.showLess") : t("nu.showAll", { count: series.releases.length })}
            </button>
          ) : null}
        </Section>
      )}
      {series.recommendations.length > 0 && !compact && (
        <Section title={t("nu.recommended")}>
          <div className="flex flex-wrap gap-1.5">
            {series.recommendations.map((r) => (
              <button
                key={r.url}
                type="button"
                onClick={() => onOpenSeries?.(r.slug)}
                className="rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 py-1 text-[12px] text-[var(--text-secondary)] transition-colors hover:border-[var(--border-strong)] hover:text-[var(--text-primary)]"
              >
                {r.title}
              </button>
            ))}
          </div>
        </Section>
      )}
      {series.reviews.length > 0 && !compact && (
        <Section title={series.reviewCount != null ? t("nu.reviewsCount", { count: series.reviewCount }) : t("nu.reviews")}>
          <ul className="flex flex-col gap-3">
            {series.reviews.map((r) => (
              <li key={r.id} className="rounded-lg border border-[var(--border-hairline)] bg-[var(--bg-surface)]/55 p-3">
                <div className="flex flex-wrap items-center gap-x-2 text-[12px] text-[var(--text-muted)]">
                  <span className="font-medium text-[var(--text-primary)]">{r.author}</span>
                  {r.rating != null && <span>{r.rating}/5</span>}
                  {r.date && <span>{r.date}</span>}
                  {r.progress && <span>{t("nu.reviewProgress", { progress: r.progress })}</span>}
                  {r.likes != null && <span>{t("nu.reviewLikes", { count: r.likes })}</span>}
                </div>
                <p className="mt-1.5 line-clamp-6 whitespace-pre-line text-[12.5px] leading-relaxed text-[var(--text-secondary)]">{r.body}</p>
              </li>
            ))}
          </ul>
          <button
            type="button"
            onClick={() => openOnNovelUpdates(series.url)}
            className="mt-2 inline-flex items-center gap-1 text-[12px] font-medium text-[var(--accent)] hover:underline"
          >
            {t("nu.moreReviews")}
            <ExternalLink className="h-3 w-3" />
          </button>
        </Section>
      )}
    </div>
  );
}
