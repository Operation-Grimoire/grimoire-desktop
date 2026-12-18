import type { MouseEvent } from "react";
import { Bookmark, Check, Cloud, Download, Eye, Lock, Play, Star } from "lucide-react";
import { useI18n } from "../i18n";
import { CoverImage } from "./CoverImage";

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
  cloudOnly?: boolean;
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
      ? Math.min(100, Math.round((readCount / readableTotal) * 100))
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
        className="flex flex-col rounded-xl text-left focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[var(--accent)]"
      >
        <div
          className={`relative aspect-[2/3] w-full overflow-hidden rounded-xl border bg-[var(--bg-surface)] shadow-sm transition-transform duration-150 ease-out group-hover:-translate-y-0.5 group-active:scale-[0.985] ${
            selected
              ? "border-[var(--accent)] ring-2 ring-[var(--accent)]"
              : "border-[var(--border-hairline)] group-hover:border-[var(--border-strong)]"
          }`}
        >
          <CoverImage
            src={imageUrl}
            alt={title}
            className="h-full w-full object-cover transition-transform duration-300 ease-out group-hover:scale-[1.03]"
            iconClassName="h-8 w-8 stroke-[1.35] opacity-40"
          />

          {/* Selection checkbox overlay */}
          {selectable && (
            <span
              aria-hidden="true"
              className={`absolute start-2 top-2 z-10 flex h-5 w-5 items-center justify-center rounded-md border shadow-sm transition-colors ${
                selected
                  ? "border-[var(--accent)] bg-[var(--accent)] text-[var(--accent-fg)]"
                  : "border-white/50 bg-black/55 text-transparent backdrop-blur-sm"
              }`}
            >
              <Check className="h-3.5 w-3.5 stroke-[2.5]" />
            </span>
          )}

          {/* Top-left badges matching Android NovelCoverCard (unread + downloaded + inLibrary) */}
          {!selectable && (
            // Wraps rather than run under the rating or locked badge at the other end.
            <div
              className={`absolute start-2 top-2 flex flex-wrap items-center gap-1 ${
                typeof userRating === "number" || (showLockedBadge && lockedCount > 0) ? "end-12" : "end-2"
              }`}
            >
              {inLibrary && (
                <span className="flex items-center gap-0.5 rounded-md bg-[var(--accent)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--accent-fg)] shadow-xs">
                  <Bookmark className="h-2.5 w-2.5 fill-current" />
                  {t("cover.inLibrary")}
                </span>
              )}
              {typeof unreadCount === "number" && unreadCount > 0 && (
                <span className="rounded-md bg-[var(--accent)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--accent-fg)] shadow-xs tabular-nums">
                  {unreadCount}
                </span>
              )}
              {downloadedCount > 0 && (
                <span className="flex items-center gap-0.5 rounded-md bg-black/72 px-1.5 py-0.5 text-[10px] font-medium text-white backdrop-blur-md tabular-nums">
                  <Download className="h-2.5 w-2.5 text-[var(--accent)]" />
                  {downloadedCount}
                </span>
              )}
              {format && (
                <span className="rounded-md bg-black/72 px-1.5 py-0.5 text-[9.5px] font-semibold uppercase tracking-wide text-white/90 backdrop-blur-md">
                  {format}
                </span>
              )}
              {cloudOnly && (
                <span className="flex items-center gap-0.5 rounded-md bg-black/72 px-1.5 py-0.5 text-[10px] font-medium text-white backdrop-blur-md">
                  <Cloud className="h-2.5 w-2.5 text-white/85" />
                  {t("bookLocker.badge")}
                </span>
              )}
            </div>
          )}

          {/* Top-right stacked badges: rating, locked count (premium gold), or total chapters */}
          <div className="absolute end-2 top-2 flex flex-col items-end gap-1">
            {typeof userRating === "number" ? (
              <span className="flex items-center gap-0.5 rounded-md bg-black/72 px-1.5 py-0.5 text-[10px] font-semibold text-[#f1c75b] backdrop-blur-md tabular-nums">
                <Star className="h-2.5 w-2.5 fill-[#f1c75b]" />
                {userRating}
              </span>
            ) : readableTotal > 0 &&
              downloadedCount === 0 &&
              !unreadCount ? (
              <span className="rounded-md bg-black/65 px-1.5 py-0.5 text-[10px] font-medium text-white/90 backdrop-blur-md tabular-nums">
                {t("cover.chapterShort", { count: readableTotal })}
              </span>
            ) : null}
            {showLockedBadge && lockedCount > 0 && (
              <span className="flex items-center gap-0.5 rounded-md bg-black/72 px-1.5 py-0.5 text-[10px] font-medium text-[#f1c75b] backdrop-blur-md tabular-nums">
                <Lock className="h-2.5 w-2.5" />
                {lockedCount}
              </span>
            )}
          </div>

          {/* Subtle bottom reading progress hairline when started */}
          {readPct > 0 && (
            <div className="pointer-events-none absolute inset-x-0 bottom-0 h-[3px] bg-black/45">
              <div
                className="h-full bg-[var(--accent)] transition-[width] duration-200"
                style={{ width: `${readPct}%` }}
              />
            </div>
          )}
        </div>

        <span className="mt-2 line-clamp-2 text-[12.5px] font-medium leading-[1.35] text-[var(--text-primary)]/90 transition-colors group-hover:text-[var(--text-primary)]">
          {title}
        </span>
      </button>

      {onQuickView && (
        <button
          type="button"
          title={t("cover.quickView")}
          aria-label={t("cover.quickViewOf", { title })}
          onClick={onQuickView}
          className="absolute end-2 top-2 flex h-8 w-8 items-center justify-center rounded-full bg-black/72 text-white opacity-0 shadow-lg backdrop-blur-md transition-opacity duration-150 hover:bg-black/88 focus-visible:opacity-100 group-hover:opacity-100 [@media(hover:none)]:opacity-100"
        >
          <Eye className="h-4 w-4" />
        </button>
      )}

      {/* Hover quick-resume Play button (sibling button so HTML stays valid) */}
      {onQuickPlay && !selectable && (
        <button
          type="button"
          title={t("cover.resume", { title })}
          aria-label={t("cover.resume", { title })}

          onClick={onQuickPlay}
          className="absolute right-2.5 bottom-[46px] flex h-8 w-8 items-center justify-center rounded-full bg-[var(--accent)] text-[var(--accent-fg)] opacity-0 shadow-lg transition-all duration-150 hover:scale-105 focus-visible:opacity-100 group-hover:opacity-100"
        >
          <Play className="h-3.5 w-3.5 fill-current pl-0.5" />
        </button>
      )}
    </div>
  );
}
