import type { MouseEvent } from "react";
import { Bookmark, Download, Lock, Star } from "lucide-react";
import { CoverImage } from "./CoverImage";

interface CoverCardProps {
  title: string;
  imageUrl: string | null;
  unreadCount?: number;
  downloadedCount?: number;
  lockedCount?: number;
  totalChapters?: number;
  readCount?: number;
  userRating?: number | null;
  inLibrary?: boolean;
  isLocal?: boolean;
  onClick: () => void;
  onContextMenu?: (e: MouseEvent) => void;
}

export function CoverCard({
  title,
  imageUrl,
  unreadCount,
  downloadedCount = 0,
  lockedCount = 0,
  totalChapters,
  readCount,
  userRating,
  inLibrary = false,
  isLocal = false,
  onClick,
  onContextMenu,
}: CoverCardProps) {
  const readableTotal =
    typeof totalChapters === "number" ? Math.max(0, totalChapters - lockedCount) : 0;
  const readPct =
    typeof readCount === "number" && readableTotal > 0 && readCount > 0
      ? Math.min(100, Math.round((readCount / readableTotal) * 100))
      : 0;

  return (
    <button
      type="button"
      onClick={onClick}
      onContextMenu={onContextMenu}
      className="group flex flex-col rounded-xl text-left focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[var(--accent)]"
    >
      <div className="relative aspect-[2/3] w-full overflow-hidden rounded-xl border border-[var(--border-hairline)] bg-[var(--bg-surface)] shadow-sm transition-transform duration-150 ease-out group-hover:-translate-y-0.5 group-hover:border-[var(--border-strong)] group-active:scale-[0.985]">
        <CoverImage
          src={imageUrl}
          alt={title}
          className="h-full w-full object-cover transition-transform duration-300 ease-out group-hover:scale-[1.03]"
          iconClassName="h-8 w-8 stroke-[1.35] opacity-40"
        />

        {/* Top-left badges matching Android NovelCoverCard (unread + downloaded + inLibrary) */}
        <div className="absolute left-2 top-2 flex flex-wrap items-center gap-1">
          {inLibrary && (
            <span className="flex items-center gap-0.5 rounded-md bg-[var(--accent)] px-1.5 py-0.5 text-[10px] font-semibold text-[var(--accent-fg)] shadow-xs">
              <Bookmark className="h-2.5 w-2.5 fill-current" />
              In library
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
          {isLocal && (
            <span className="rounded-md bg-black/72 px-1.5 py-0.5 text-[9.5px] font-semibold uppercase tracking-wide text-white/90 backdrop-blur-md">
              Local
            </span>
          )}
        </div>

        {/* Top-right stacked badges: rating, locked count (premium gold), or total chapters */}
        <div className="absolute right-2 top-2 flex flex-col items-end gap-1">
          {typeof userRating === "number" ? (
            <span className="flex items-center gap-0.5 rounded-md bg-black/72 px-1.5 py-0.5 text-[10px] font-semibold text-[#f1c75b] backdrop-blur-md tabular-nums">
              <Star className="h-2.5 w-2.5 fill-[#f1c75b]" />
              {userRating}
            </span>
          ) : typeof totalChapters === "number" &&
            totalChapters > 0 &&
            downloadedCount === 0 &&
            !unreadCount ? (
            <span className="rounded-md bg-black/65 px-1.5 py-0.5 text-[10px] font-medium text-white/90 backdrop-blur-md tabular-nums">
              {totalChapters} ch
            </span>
          ) : null}
          {lockedCount > 0 && (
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
  );
}
