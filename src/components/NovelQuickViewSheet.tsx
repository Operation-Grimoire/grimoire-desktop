import { useState } from "react";
import { Loader2 } from "lucide-react";
import type { QuickView } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { novelStatusLabel, uniqueGenres } from "../utils/novelMeta";
import type { CloudAccount } from "../utils/cloudAccount";
import { removalBook } from "../utils/libraryRemoval";
import { quickViewActions } from "../utils/quickView";
import { renderRichText } from "../utils/safeHtml";
import { CoverImage } from "./CoverImage";
import { textAction } from "./page";
import { useLibraryRemoval } from "./useLibraryRemoval";
import { Button } from "@/components/ui/button";
import { Sheet, SheetContent, SheetFooter, SheetHeader, SheetTitle } from "@/components/ui/sheet";
import { cn } from "@/lib/utils";
import { useI18n } from "../i18n";

const GENRES_SHOWN = 10;

/** Android's quick view: previews a Browse result and adds it to the library without leaving the listing. */
export function NovelQuickViewSheet({
  view,
  coverBaseUrl,
  libraryKeys,
  busy,
  cloud,
}: {
  view: QuickView;
  coverBaseUrl: string | null;
  libraryKeys: ReadonlySet<string>;
  busy: boolean;
  cloud?: CloudAccount;
}) {
  const { t } = useI18n();
  const removal = useLibraryRemoval(cloud);
  const [expanded, setExpanded] = useState(false);
  const { novel } = view;
  const actions = quickViewActions(view, libraryKeys, busy);
  const status = novelStatusLabel(novel.status);
  const genres = uniqueGenres(novel.genres).slice(0, GENRES_SHOWN);

  const footer = (
    <>
      {/* aria-disabled rather than disabled: a disabled button drops focus out of the sheet. */}
      <Button
        aria-disabled={!actions.canToggleLibrary}
        onClick={() => {
          if (!actions.canToggleLibrary) return;
          if (actions.inLibrary) removal.remove([removalBook(view)]);
          else void rpc("setQuickViewLibrary", { inLibrary: true }).catch(() => {});
        }}
        className="aria-disabled:opacity-50"
      >
        {actions.inLibrary ? t("quickView.removeFromLibrary") : t("quickView.addToLibrary")}
      </Button>
      <Button
        variant="primary"
        aria-disabled={!actions.canOpen}
        onClick={() => {
          if (actions.canOpen) void rpc("openQuickViewDetails").catch(() => {});
        }}
        className="aria-disabled:opacity-50"
      >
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
        <div className="flex-1 overflow-y-auto p-4">
          <div className="flex gap-4">
            <div className="h-[168px] w-[112px] shrink-0 overflow-hidden rounded-surface bg-surface">
              <CoverImage src={coverUrl(coverBaseUrl, novel.thumbnailUrl)} alt="" loading="eager" />
            </div>
            <div className="min-w-0 flex-1">
              <h4 className="line-clamp-3 select-text text-title font-semibold text-foreground">
                {novel.title}
              </h4>
              {novel.author && (
                <p className="truncate select-text text-body text-muted-foreground">{novel.author}</p>
              )}
              <div className="mt-2 flex flex-wrap gap-x-4 text-meta text-muted-foreground">
                <span>{view.sourceName}</span>
                {status && <span>{status}</span>}
                {actions.chapters && <span className="tabular-nums">{actions.chapters}</span>}
              </div>
              {genres.length > 0 && (
                <p className="mt-2 line-clamp-2 text-meta text-muted-foreground">{genres.join(", ")}</p>
              )}
            </div>
          </div>

          <div aria-live="polite">
            {view.error && (
              <div className="mt-4 flex items-center justify-between gap-3 rounded-control bg-destructive-soft px-3 py-2 text-meta text-foreground">
                <span className="min-w-0 select-text break-words">{view.error}</span>
                <button
                  type="button"
                  onClick={() =>
                    void rpc("openQuickView", { sourceId: view.sourceId, novelUrl: view.listingUrl }).catch(() => {})
                  }
                  className={cn(textAction, "shrink-0")}
                >
                  {t("common.tryAgain")}
                </button>
              </div>
            )}
            {view.loading && (
              <p className="mt-4 flex items-center gap-2 text-meta text-muted-foreground">
                <Loader2 className="h-3.5 w-3.5 animate-spin" />
                {novel.description ? t("quickView.loadingChapters") : t("quickView.loadingDetails")}
              </p>
            )}
          </div>

          {novel.description && (
            <div className="mt-4">
              <div
                className={`select-text whitespace-pre-line text-body leading-relaxed text-muted-foreground ${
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
                  className={cn(textAction, "mt-1")}
                >
                  {expanded ? t("quickView.showLess") : t("quickView.readMore")}

                </button>
              )}
            </div>
          )}
        </div>
        <SheetFooter>{footer}</SheetFooter>
        {removal.dialog}
      </SheetContent>
    </Sheet>
  );
}
