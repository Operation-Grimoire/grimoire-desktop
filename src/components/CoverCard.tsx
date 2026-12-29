import type { MouseEvent } from "react";
import { Check, Download, Eye, Lock, Play, Star } from "lucide-react";
import { cn } from "@/lib/utils";
import { useI18n } from "../i18n";
import { formatCount, percentRead } from "../utils/format";
import { CoverImage } from "./CoverImage";

/** Every fact over a cover: readable on any artwork, in one shape. */
const overlay = "flex h-5 items-center gap-0.5 rounded-control bg-black/75 px-1.5 text-caption font-medium text-white tabular-nums";

interface CoverCardProps {
  title: string;
  imageUrl: string | null;
  unreadCount?: number;
  downloadedCount?: number;
  lockedCount?: number;
  /** Android's "Locked" badge toggle; the count still shapes progress. */
  showLockedBadge?: boolean;
  /** Count locked chapters in the progress total, as Android's totals setting does. */
  includeLockedInTotals?: boolean;
  totalChapters?: number;
  readCount?: number;
  userRating?: number | null;
  inLibrary?: boolean;
  /** Book format badge (EPUB or TXT). */
  format?: "EPUB" | "TXT" | null;
  /** An imported book whose file is only in the account's Book Locker. */
  cloudOnly?: boolean | "downloading";
  selectable?: boolean;
  selected?: boolean;
  onClick: () => void;
  onQuickPlay?: () => void;
  /** Adds a preview button over the cover; a right-click opens the preview too. */
  onQuickView?: () => void;
  onContextMenu?: (e: MouseEvent) => void;
}

export function CoverCard({
  title,
  imageUrl,
  unreadCount,
  downloadedCount = 0,
  lockedCount = 0,
  showLockedBadge = true,
  includeLockedInTotals = false,
  totalChapters,
  readCount,
  userRating,
  inLibrary = false,
  format = null,
  cloudOnly = false,
  selectable = false,
  selected = false,
  onClick,
  onQuickPlay,
  onQuickView,
  onContextMenu,
}: CoverCardProps) {
  const { t } = useI18n();
  const readableTotal =
    typeof totalChapters === "number"
      ? includeLockedInTotals ? totalChapters : Math.max(0, totalChapters - lockedCount)
      : 0;
  const readPct =
    typeof readCount === "number" && readableTotal > 0 && readCount > 0
      ? percentRead(readCount, readableTotal)
      : 0;

  return (
    <div className="group relative flex flex-col">
      <button
        type="button"
        aria-pressed={selectable ? selected : undefined}
        onClick={onClick}
        onContextMenu={
          onContextMenu ??
          (onQuickView &&
            ((e) => {
              e.preventDefault();
              onQuickView();
            }))
        }
        className="flex cursor-default flex-col rounded-surface text-start focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-accent"
      >
        <div
          className={cn(
            "relative aspect-[2/3] w-full overflow-hidden rounded-surface bg-surface",
            selected && "ring-2 ring-accent",
          )}
        >
          <CoverImage
            src={imageUrl}
            // The title below names the button; repeating it here would have it read out twice.
            alt=""
            className="h-full w-full object-cover transition-[filter] duration-150 group-hover:brightness-110"
            iconClassName="h-8 w-8 stroke-[1.35] opacity-40"
          />

          {selectable ? (
            <span
              aria-hidden="true"
              className={cn(
                "absolute start-2 top-2 z-10 flex size-5 items-center justify-center rounded-control",
                selected ? "bg-accent text-accent-foreground" : "bg-black/55 text-transparent ring-1 ring-white/60",
              )}
            >
              <Check className="size-3.5 stroke-[2.5]" />
            </span>
          ) : (
            // Wraps rather than run under the rating or locked badge at the other end.
            <div
              className={cn(
                "absolute start-2 top-2 flex flex-wrap items-center gap-1",
                typeof userRating === "number" || (showLockedBadge && lockedCount > 0) ? "end-12" : "end-2",
              )}
            >
              {inLibrary && <span className={overlay}>{t("cover.inLibrary")}</span>}
              {typeof unreadCount === "number" && unreadCount > 0 && (
                <span className={cn(overlay, "bg-accent text-accent-foreground")}>{formatCount(unreadCount)}</span>
              )}
              {downloadedCount > 0 && (
                <span className={overlay}>
                  <Download className="size-2.5" />
                  {formatCount(downloadedCount)}
                </span>
              )}
              {format && <span className={overlay}>{format}</span>}
              {cloudOnly && <span className={overlay}>{t(cloudOnly === "downloading" ? "bookLocker.badgeDownloading" : "bookLocker.badge")}</span>}
            </div>
          )}

          <div className="absolute end-2 top-2 flex flex-col items-end gap-1">
            {typeof userRating === "number" && (
              <span className={overlay}>
                <Star className="size-2.5 fill-[#f1c75b] text-[#f1c75b]" />
                {formatCount(userRating)}
              </span>
            )}
            {showLockedBadge && lockedCount > 0 && (
              <span className={overlay}>
                <Lock className="size-2.5 text-[#f1c75b]" />
                {formatCount(lockedCount)}
              </span>
            )}
          </div>

          {readPct > 0 && (
            <div className="pointer-events-none absolute inset-x-0 bottom-0 h-[3px] bg-black/45">
              <div className="h-full bg-accent transition-[width] duration-200" style={{ width: `${readPct}%` }} />
            </div>
          )}
        </div>

        <span dir="auto" title={title} className="mt-2 line-clamp-2 w-full text-meta font-medium wrap-anywhere text-foreground">{title}</span>
      </button>

      {/* Siblings of the card button, laid over its cover, so buttons never nest. */}
      <div className="pointer-events-none absolute inset-x-0 top-0 aspect-[2/3]">
        {onQuickView && (
          <button
            type="button"
            title={t("cover.quickView")}
            aria-label={t("cover.quickViewOf", { title })}
            onClick={onQuickView}
            className={cn(hoverAction, "end-2 top-2 bg-black/75 text-white hover:bg-black/90")}
          >
            <Eye className="size-4" />
          </button>
        )}
        {onQuickPlay && !selectable && (
          <button
            type="button"
            title={t("cover.resume", { title })}
            aria-label={t("cover.resume", { title })}
            onClick={onQuickPlay}
            className={cn(hoverAction, "end-2 bottom-2.5 bg-accent text-accent-foreground hover:bg-accent-strong")}
          >
            <Play className="size-3.5 fill-current ps-0.5" />
          </button>
        )}
      </div>
    </div>
  );
}

const hoverAction =
  "pointer-events-auto absolute flex size-8 cursor-default items-center justify-center rounded-full opacity-0 transition-opacity duration-150 focus-visible:opacity-100 group-hover:opacity-100 [@media(hover:none)]:opacity-100";
