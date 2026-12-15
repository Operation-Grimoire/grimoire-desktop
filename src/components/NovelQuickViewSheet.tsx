import { useState } from "react";
import { Bookmark, BookOpen, Loader2, RotateCw } from "lucide-react";
import type { QuickView } from "../api/types";
import { coverUrl, rpc } from "../api/client";
import { novelStatusLabel, uniqueGenres } from "../utils/novelMeta";
import { quickViewActions } from "../utils/quickView";
import { renderRichText } from "../utils/safeHtml";
import { CoverImage } from "./CoverImage";
import { ModalDialog } from "./ModalDialog";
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

  return (
    <ModalDialog
      title={t("quickView.title")}
      onClose={() => void rpc("closeQuickView").catch(() => {})}
      widthClass="w-[560px] max-w-[calc(100vw-32px)]"
      footer={
        <>
          {/* aria-disabled rather than disabled: a disabled button drops focus, and Escape with it. */}
          <button
            type="button"
            aria-disabled={!actions.canToggleLibrary}
            onClick={() => {
              if (actions.canToggleLibrary) {
                void rpc("setQuickViewLibrary", { inLibrary: !actions.inLibrary }).catch(() => {});
              }
            }}
            className={`inline-flex h-9 items-center gap-2 rounded-full border px-4 text-[13px] font-medium transition-colors aria-disabled:cursor-default aria-disabled:opacity-45 ${
              actions.inLibrary
                ? "border-[var(--accent)]/40 bg-[var(--accent-soft)] text-[var(--accent)]"
                : "border-[var(--border-strong)] bg-[var(--bg-surface)] text-[var(--text-primary)] hover:bg-[var(--bg-surface-hover)]"
            }`}
          >
            <Bookmark className={`h-3.5 w-3.5 ${actions.inLibrary ? "fill-current" : ""}`} />
            {actions.inLibrary ? t("quickView.removeFromLibrary") : t("quickView.addToLibrary")}
          </button>
          <button
            type="button"
            aria-disabled={!actions.canOpen}
            onClick={() => {
              if (actions.canOpen) void rpc("openQuickViewDetails").catch(() => {});
            }}
            className="inline-flex h-9 items-center gap-2 rounded-full bg-[var(--accent)] px-5 text-[13px] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 aria-disabled:cursor-default aria-disabled:opacity-45"
          >
            <BookOpen className="h-3.5 w-3.5" />
            {t("quickView.openDetails")}
          </button>
        </>
      }
    >
      <div className="flex gap-5">
        <div className="h-[186px] w-[124px] shrink-0 overflow-hidden rounded-xl border border-[var(--border-strong)] bg-[var(--bg-surface)]">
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
    </ModalDialog>
  );
}
