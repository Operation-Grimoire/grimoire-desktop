import { useState } from "react";
import { Bookmark, BookOpen, Loader2, RotateCw } from "lucide-react";
import type { QuickView } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { novelStatusLabel, uniqueGenres } from "../utils/novelMeta";
import { quickViewActions } from "../utils/quickView";
import { renderRichText } from "../utils/safeHtml";
import { CoverImage } from "./CoverImage";
import { Button } from "@/components/ui/button";
import { Sheet, SheetContent, SheetFooter, SheetHeader, SheetTitle } from "@/components/ui/sheet";
import { cn } from "@/lib/utils";
import { useI18n } from "../i18n";

const CHIP =
  "rounded-full border border-[var(--border-hairline)] bg-[var(--bg-surface)] px-2.5 py-0.5 text-[12px] text-[var(--text-secondary)]";
const GENRES_SHOWN = 10;

/** Android's quick view: previews a Browse result and adds it to the library without leaving the listing. */
export function NovelQuickViewSheet({
  view,
  coverBaseUrl,
  libraryKeys,
  busy,
}: {
  view: QuickView;
  coverBaseUrl: string | null;
  libraryKeys: ReadonlySet<string>;
  busy: boolean;
}) {
  const { t } = useI18n();
  const [expanded, setExpanded] = useState(false);
  const { novel } = view;
  const actions = quickViewActions(view, libraryKeys, busy);
  const status = novelStatusLabel(novel.status);
  const genres = uniqueGenres(novel.genres).slice(0, GENRES_SHOWN);

  const footer = (
    <>
      {/* aria-disabled rather than disabled: a disabled button drops focus out of the sheet. */}
      <Button
        size="lg"
        aria-disabled={!actions.canToggleLibrary}
        onClick={() => {
          if (actions.canToggleLibrary) {
            void rpc("setQuickViewLibrary", { inLibrary: !actions.inLibrary }).catch(() => {});
          }
        }}
        className={cn(
          "rounded-full aria-disabled:opacity-45",
          actions.inLibrary && "border-accent/40 bg-accent-soft text-accent hover:border-accent/40 hover:bg-accent-soft",
        )}
      >
        <Bookmark className={actions.inLibrary ? "fill-current" : undefined} />
        {actions.inLibrary ? t("quickView.removeFromLibrary") : t("quickView.addToLibrary")}
      </Button>
      <Button
        variant="primary"
        size="lg"
        aria-disabled={!actions.canOpen}
        onClick={() => {
          if (actions.canOpen) void rpc("openQuickViewDetails").catch(() => {});
        }}
        className="rounded-full px-5 aria-disabled:opacity-45"
      >
        <BookOpen />
        {t("quickView.openDetails")}
      </Button>
    </>
  );

  return (
    <Sheet open onOpenChange={(open) => !open && void rpc("closeQuickView").catch(() => {})}>
      <SheetContent side="end" aria-describedby={undefined} className="w-[460px] gap-0">
        <SheetHeader>
          <SheetTitle>{t("quickView.title")}</SheetTitle>
        </SheetHeader>
        <div className="flex-1 overflow-y-auto p-5">
          <div className="flex gap-4">
            <div className="h-[168px] w-[112px] shrink-0 overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)]">
              <CoverImage src={coverUrl(coverBaseUrl, novel.thumbnailUrl)} alt="" loading="eager" />
            </div>
            <div className="min-w-0 flex-1">
              <h4 className="line-clamp-3 select-text text-[18px] font-semibold leading-snug tracking-[-0.01em] text-[var(--text-primary)]">
                {novel.title}
              </h4>
              {novel.author && (
                <p className="mt-1 truncate select-text text-[13px] text-[var(--text-secondary)]">{novel.author}</p>
              )}
              <div className="mt-3 flex flex-wrap items-center gap-1.5">
                <span className={CHIP}>{view.sourceName}</span>
                {status && <span className={CHIP}>{status}</span>}
                {actions.chapters && <span className={`${CHIP} tabular-nums`}>{actions.chapters}</span>}
              </div>
              {genres.length > 0 && (
                <p className="mt-3 line-clamp-2 text-[12px] leading-relaxed text-[var(--text-secondary)]">
                  {genres.join(" · ")}
                </p>
              )}
            </div>
          </div>

          <div aria-live="polite">
            {view.error && (
              <div className="mt-4 flex items-center justify-between gap-3 rounded-lg bg-[var(--danger-soft)] px-3 py-2 text-[12.5px] text-[var(--text-primary)]">
                <span className="min-w-0 select-text break-words">{view.error}</span>
                <button
                  type="button"
                  onClick={() =>
                    void rpc("openQuickView", { sourceId: view.sourceId, novelUrl: view.listingUrl }).catch(() => {})
                  }
                  className="inline-flex shrink-0 items-center gap-1.5 font-medium text-[var(--accent)] hover:underline"
                >
                  <RotateCw className="h-3 w-3" />
                  {t("common.tryAgain")}
                </button>
              </div>
            )}
            {view.loading && (
              <p className="mt-4 flex items-center gap-2 text-[12.5px] text-[var(--text-secondary)]">
                <Loader2 className="h-3.5 w-3.5 animate-spin" />
                {novel.description ? t("quickView.loadingChapters") : t("quickView.loadingDetails")}
              </p>
            )}
          </div>

          {novel.description && (
            <div className="mt-4">
              <div
                className={`select-text whitespace-pre-line text-[13.5px] leading-relaxed text-[var(--text-secondary)] ${
                  expanded ? "" : "line-clamp-6"
                }`}
              >
                {renderRichText(novel.description)}
              </div>
              {novel.description.length > 420 && (
                <button
                  type="button"
                  aria-expanded={expanded}
                  onClick={() => setExpanded((v) => !v)}
                  className="mt-2 text-[12px] font-medium text-[var(--accent)] hover:underline"
                >
                  {expanded ? t("quickView.showLess") : t("quickView.readMore")}

                </button>
              )}
            </div>
          )}
        </div>
        <SheetFooter>{footer}</SheetFooter>
      </SheetContent>
    </Sheet>
  );
}
