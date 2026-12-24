import { useEffect, useState, type ReactNode } from "react";
import { ChevronDown, ExternalLink, Loader2, Star } from "lucide-react";
import type { ReaderState, SavedBook } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { EMPTY_NOVEL_UPDATES, bookInfoFor, formatRating, linkFor, nuSummary, shortRating, shouldAutoLoad } from "../utils/novelUpdates";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { CoverImage } from "./CoverImage";
import { NuLinkDialog, NuSeriesDetails, Rating, Slotted, openOnNovelUpdates } from "./NovelUpdatesParts";
import { useI18n } from "../i18n";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import { Collapsible, CollapsibleContent, CollapsibleTrigger } from "@/components/ui/collapsible";

/**
 * The NovelUpdates section of a novel's page, as Android's `NovelUpdatesSection`. It is a one-line bar,
 * collapsed by default so the chapter list stays in view; whether it was left open is remembered.
 */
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
  const [prefs, setPrefs] = useDesktopPrefs();
  const open = prefs.novelUpdatesSectionOpen;
  const nu = state.novelUpdates ?? EMPTY_NOVEL_UPDATES;
  const link = linkFor(nu.links, book.sourceId, book.novelUrl);
  const info = bookInfoFor(nu.book, book.sourceId, book.novelUrl);
  const [linking, setLinking] = useState(false);
  const novel = { sourceId: book.sourceId, novelUrl: book.novelUrl };
  const title = book.novel.title;

  // A linked novel shows its series again without asking, as Android restores a stored link.
  const autoLoad = shouldAutoLoad(link, info, state.offline, prefs.showNovelUpdates);
  useEffect(() => {
    if (autoLoad) void rpc("nuLoadBook", { ...novel, title }).catch(() => {});
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [autoLoad, book.sourceId, book.novelUrl]);

  if (!prefs.showNovelUpdates) return null;

  const load = () => void rpc("nuLoadBook", { ...novel, title }).catch(() => {});
  const unlink = () => void rpc("nuUnlink", novel).catch(() => {});
  const series = info?.status === "MATCHED" ? info.series : null;
  const summary = nuSummary(link, info);

  const openSeries = series && (
    <Button size="sm" variant="ghost" disabled={state.offline} onClick={() => void rpc("nuOpenSeries", { slug: series.slug }).catch(() => {})}>
      {t("nu.openSeries")}
    </Button>
  );
  const openOnSite = series && (
    <IconButton size="sm" label={t("nu.openOnSite")} onClick={() => openOnNovelUpdates(series.url)}>
      <ExternalLink />
    </IconButton>
  );
  const linkManually = (
    <Button size="sm" variant="ghost" onClick={() => setLinking(true)}>
      {t("nu.linkManually")}
    </Button>
  );

  // What the bar says when collapsed, and the one or two actions it keeps.
  let line: ReactNode = null;
  let quick: ReactNode = null;
  switch (summary.kind) {
    case "loading":
      line = (
        <span role="status" className="inline-flex items-center gap-1.5">
          <Loader2 className="size-3 animate-spin" />
          {t("nu.loadingFrom")}
        </span>
      );
      break;
    case "matched": {
      const rating = shortRating(summary.rating);
      line = (
        <>
          <span className="truncate">
            <Slotted
              render={(marker) => t("nu.linkedTo", { title: marker })}
              slot={<span className="text-foreground">{summary.title}</span>}
            />
          </span>
          {rating && (
            <span className="inline-flex shrink-0 items-center gap-1 tabular-nums">
              <Star className="size-3 fill-current text-gold" />
              <span aria-hidden>{rating}</span>
              <span className="sr-only">{t("nu.ratingLabel", { rating: formatRating(summary.rating) ?? rating })}</span>
            </span>
          )}
        </>
      );
      quick = (
        <>
          {openSeries}
          {openOnSite}
        </>
      );
      break;
    }
    case "ambiguous":
      line = <span className="truncate">{t("nu.multipleMatches")}</span>;
      quick = (
        <Button size="sm" variant="ghost" onClick={() => setLinking(true)}>
          {t("nu.chooseMatch")}
        </Button>
      );
      break;
    case "notFound":
      line = <span className="truncate">{t("nu.noMatch")}</span>;
      quick = linkManually;
      break;
    case "error":
      line = <span className="wrap-anywhere text-destructive">{summary.message}</span>;
      quick = (
        <Button size="sm" variant="ghost" disabled={state.offline} onClick={load}>
          {t("common.retry")}
        </Button>
      );
      break;
    case "linked":
      line = (
        <span className="truncate">
          <Slotted
            render={(marker) => t("nu.linkedTo", { title: marker })}
            slot={<span className="text-foreground">{summary.title}</span>}
          />
        </span>
      );
      quick = (
        <Button size="sm" variant="ghost" disabled={state.offline} onClick={load}>
          {t("nu.load")}
        </Button>
      );
      break;
    case "notLinked":
      line = <span className="truncate">{t("nu.notLinked")}</span>;
      quick = (
        <>
          {linkManually}
          <Button size="sm" variant="ghost" disabled={state.offline || !title.trim()} onClick={load}>
            {t("nu.load")}
          </Button>
        </>
      );
      break;
  }

  // Expanded, the bar keeps every series and link action.
  const full = (
    <>
      {openSeries}
      {openOnSite}
      {link ? (
        <>
          <Button size="sm" variant="ghost" onClick={() => setLinking(true)}>
            {t("nu.change")}
          </Button>
          <Button size="sm" variant="ghost" onClick={unlink}>
            {t("nu.unlink")}
          </Button>
        </>
      ) : (
        info?.status !== "LOADING" && linkManually
      )}
    </>
  );

  return (
    <Collapsible
      asChild
      open={open}
      onOpenChange={(next) => setPrefs({ novelUpdatesSectionOpen: next })}
    >
      <section aria-labelledby="nu-section-title" className="mt-5">
        <div className="-mx-2 flex min-h-9 items-center gap-2">
          <CollapsibleTrigger className="group/nu flex min-w-0 flex-1 cursor-default items-center gap-2 rounded-control px-2 py-1.5 text-start text-body text-muted-foreground outline-none transition-colors hover:bg-highlight focus-visible:ring-2 focus-visible:ring-ring">
            <ChevronDown className="size-3.5 shrink-0 text-faint transition-transform group-data-[state=closed]/nu:-rotate-90 rtl:group-data-[state=closed]/nu:rotate-90" />
            <h2 id="nu-section-title" className="shrink-0 text-title font-semibold text-foreground">
              {t("nu.title")}
            </h2>
            {!open && line && (
              <span className="ms-2 flex min-w-0 items-center gap-3">{line}</span>
            )}
          </CollapsibleTrigger>
          <div className="flex shrink-0 items-center gap-0.5">{open ? full : quick}</div>
        </div>

        <CollapsibleContent className="pt-2 pb-2">
          {info?.status === "LOADING" ? (
            <p role="status" className="flex items-center gap-2 text-body text-muted-foreground">
              <Loader2 className="size-3.5 animate-spin" />
              {t("nu.loadingFrom")}
            </p>
          ) : series ? (
            <div>
              <div className="flex gap-4">
                <div className="h-[96px] w-[66px] shrink-0 overflow-hidden rounded-control bg-surface">
                  <CoverImage src={coverUrl(coverBaseUrl, series.coverUrl)} alt={series.title} iconClassName="h-4 w-4 opacity-40" />
                </div>
                <div className="min-w-0 flex-1">
                  <div className="text-body font-medium text-foreground">{series.title}</div>
                  <div className="mt-1 flex flex-wrap items-center gap-x-4 gap-y-1 text-meta text-muted-foreground">
                    <Rating rating={series.rating} votes={series.ratingVotes} />
                    {series.authors.length > 0 && <span>{series.authors.join(", ")}</span>}
                  </div>
                  {series.associatedNames.length > 0 && (
                    <div className="mt-1 line-clamp-2 text-meta text-faint">
                      {t("nu.alsoKnownAsNames", { names: series.associatedNames.slice(0, 4).join(", ") })}
                    </div>
                  )}
                </div>
              </div>
              <NuSeriesDetails series={series} compact />
            </div>
          ) : info?.status === "AMBIGUOUS" ? (
            <div className="flex flex-wrap items-center gap-2 text-body text-muted-foreground">
              <span className="me-auto">{t("nu.multipleMatches")}</span>
              <Button size="sm" onClick={() => setLinking(true)}>
                {t("nu.chooseMatch")}
              </Button>
            </div>
          ) : info?.status === "NOT_FOUND" ? (
            <p className="text-body text-muted-foreground">{t("nu.noMatch")}</p>
          ) : info?.status === "ERROR" ? (
            <div className="flex flex-wrap items-center gap-2 text-body">
              <span role="alert" className="me-auto text-destructive">{info.error}</span>
              <Button size="sm" disabled={state.offline} onClick={load}>
                {t("common.retry")}
              </Button>
            </div>
          ) : link ? (
            <div className="flex flex-wrap items-center gap-2 text-body text-muted-foreground">
              <span className="me-auto">
                <Slotted
                  render={(marker) => t("nu.linkedTo", { title: marker })}
                  slot={<span className="font-medium text-foreground">{link.title ?? link.slug}</span>}
                />
                {state.offline && <span className="block text-meta">{t("nu.goOnlineToLoad")}</span>}
              </span>
              <Button size="sm" disabled={state.offline} onClick={load}>
                {t("nu.load")}
              </Button>
            </div>
          ) : (
            <div className="flex flex-wrap items-center gap-2 text-body text-muted-foreground">
              <span className="me-auto">{t("nu.loadHint")}</span>
              <Button size="sm" disabled={state.offline || !title.trim()} onClick={load}>
                {t("nu.loadFrom")}
              </Button>
            </div>
          )}
        </CollapsibleContent>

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
    </Collapsible>
  );
}
