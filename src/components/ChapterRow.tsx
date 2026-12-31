import { useRef, useState, type CSSProperties, type MouseEvent, type ReactNode } from "react";
import { Check, CheckSquare, ChevronRight, Clock, Download, Eye, EyeOff, Loader2, Lock, Square } from "lucide-react";
import type { Chapter } from "../api/types";
import { useI18n } from "../i18n";
import { chapterTitle } from "../utils/chapterRows";
import { IconButton } from "@/components/ui/icon-button";
import { Tooltip, TooltipContent, TooltipTrigger } from "@/components/ui/tooltip";
import { cn } from "@/lib/utils";

/** Shown on hover, or while a control in the row has keyboard focus. */
const reveal = "opacity-0 group-hover:opacity-100 group-focus-within:opacity-100 focus-visible:opacity-100";

/** One fixed place at the end of the row, kept when it is empty so the columns line up down the list. */
function Slot({ children, interactive = false, wide = false }: { children?: ReactNode; interactive?: boolean; wide?: boolean }) {
  return (
    <span
      className={cn(
        "flex h-7 shrink-0 items-center justify-center",
        // The last slot is as wide as the toolbar's icon button above it, so their icons share one axis.
        wide ? "w-8" : "w-7",
        // A control sits above the row's click area; an icon lets the click through to it.
        interactive ? "relative z-[1]" : "pointer-events-none",
      )}
    >
      {children}
    </span>
  );
}

function StatusIcon({ label, className, children }: { label: string; className?: string; children: ReactNode }) {
  return (
    <span role="img" aria-label={label} className={cn("flex text-faint [&_svg]:size-3.5", className)}>
      {children}
    </span>
  );
}

export interface ChapterRowProps {
  chapter: Chapter;
  /** From [chapterNumbers]; null for an unnumbered chapter. */
  number: number | null;
  /** [number] as shown. */
  numberLabel: string | null;
  /** Characters in the list's longest number, so every title starts on the same axis. */
  numberChars: number;
  percent: string | null;
  date: string | null;
  /** Some chapter in the list has a date, so every row keeps the column. */
  dated: boolean;
  /** Where Continue reading goes. */
  current: boolean;
  /** Can be opened now. */
  readable: boolean;
  /** An imported book: its chapters are always on this computer. */
  local: boolean;
  canDownload: boolean;
  selecting: boolean;
  selected: boolean;
  style: CSSProperties;
  onOpen: () => void;
  onSelect: (range: boolean) => void;
  onToggleRead: () => void;
  onDownload: () => void;
  onDeleteDownload: () => void;
  onContextMenu: (e: MouseEvent) => void;
}

/** One chapter on the novel page: number, title, progress, date, then its state and actions in fixed places. */
export function ChapterRow({
  chapter: ch,
  number,
  numberLabel,
  numberChars,
  percent,
  date,
  dated,
  current,
  readable,
  local,
  canDownload,
  selecting,
  selected,
  style,
  onOpen,
  onSelect,
  onToggleRead,
  onDownload,
  onDeleteDownload,
  onContextMenu,
}: ChapterRowProps) {
  const { t } = useI18n();
  const titleRef = useRef<HTMLSpanElement>(null);
  const [showName, setShowName] = useState(false);
  const enabled = selecting ? !ch.locked : readable;
  const inQueue = !ch.downloaded && (ch.queueStatus === "DOWNLOADING" || ch.queueStatus === "QUEUED");

  const download = () => {
    if (ch.downloaded) {
      return selecting ? (
        <StatusIcon label={t("detail.savedOffline")}><Check /></StatusIcon>
      ) : (
        <IconButton size="sm" label={t("detail.savedOfflineDelete")} onClick={onDeleteDownload} className="text-faint">
          <Check />
        </IconButton>
      );
    }
    if (ch.queueStatus === "DOWNLOADING") {
      return <StatusIcon label={t("detail.downloading")} className="text-accent"><Loader2 className="animate-spin" /></StatusIcon>;
    }
    if (ch.queueStatus === "QUEUED") {
      return <StatusIcon label={t("detail.queued")}><Clock /></StatusIcon>;
    }
    if (selecting) return null;
    const failed = ch.queueStatus === "FAILED";
    return (
      <IconButton
        size="sm"
        label={failed ? t("detail.downloadFailedRetry") : t("detail.downloadChapter")}
        disabled={!canDownload}
        onClick={onDownload}
        className={failed ? "text-destructive" : reveal}
      >
        <Download />
      </IconButton>
    );
  };

  return (
    <div
      style={style}
      onContextMenu={onContextMenu}
      className={cn(
        // Each row draws the hairline above it: the first one closes off the toolbar, and none is left under the last.
        "group flex items-center gap-3 ps-3 transition-colors before:absolute before:inset-x-0 before:top-0 before:h-px before:bg-border",
        selected ? "bg-accent-soft" : enabled && "hover:bg-highlight focus-within:bg-highlight",
      )}
    >
      <Tooltip
        open={showName}
        onOpenChange={(open) => {
          const title = titleRef.current;
          setShowName(open && title != null && title.scrollWidth > title.clientWidth);
        }}
      >
        <TooltipTrigger asChild>
          <button
            type="button"
            disabled={!enabled}
            aria-current={current ? "true" : undefined}
            aria-pressed={selecting ? selected : undefined}
            aria-label={selecting ? t(selected ? "detail.deselectNamed" : "detail.selectNamed", { name: ch.name }) : undefined}
            onClick={(e) => (selecting ? onSelect(e.shiftKey) : onOpen())}
            className={
              // The click area and the focus ring cover the whole row.
              "flex min-w-0 flex-1 cursor-default items-baseline gap-4 text-start outline-none after:absolute after:inset-0 focus-visible:after:ring-2 focus-visible:after:ring-ring focus-visible:after:ring-inset disabled:cursor-not-allowed"
            }
          >
            <span
              style={{ width: `${numberChars}ch` }}
              className="shrink-0 text-end text-meta whitespace-nowrap text-faint tabular-nums"
            >
              {numberLabel ?? <span aria-hidden>—</span>}
            </span>
            <span
              ref={titleRef}
              dir="auto"
              className={cn(
                "min-w-0 flex-1 truncate text-body",
                !enabled ? "text-faint" : current ? "text-accent" : ch.read ? "text-faint" : "text-foreground",
              )}
            >
              {chapterTitle(ch.name, number)}{ch.withheld && ` · ${t(ch.locked ? "settings.unavailable" : "review.device")}`}
            </span>
            {percent && <span className="shrink-0 text-meta text-muted-foreground tabular-nums">{percent}</span>}
            {dated && (
              <span className="min-w-24 shrink-0 text-end text-meta whitespace-nowrap text-faint tabular-nums">{date}</span>
            )}
          </button>
        </TooltipTrigger>
        <TooltipContent align="start">{ch.name}</TooltipContent>
      </Tooltip>

      <div className="flex shrink-0 items-center">
        <Slot interactive={!selecting}>
          {ch.locked ? null : selecting ? (
            ch.read && <Eye aria-hidden className="size-3.5 text-faint" />
          ) : (
            <IconButton
              size="sm"
              label={ch.read ? t("detail.markUnread") : t("detail.markRead")}
              onClick={onToggleRead}
              className={ch.read ? "text-faint" : reveal}
            >
              {ch.read ? (
                <>
                  <Eye className="group-focus-within:hidden group-hover:hidden" />
                  <EyeOff className="hidden group-focus-within:block group-hover:block" />
                </>
              ) : (
                <Eye />
              )}
            </IconButton>
          )}
        </Slot>
        {/* Every chapter of an imported book is saved, so there is nothing to tell apart. */}
        {!local && <Slot interactive={!selecting && !inQueue}>{ch.locked ? null : download()}</Slot>}
        {/* What a click does: opens the chapter, selects it, or nothing while it is locked. */}
        <Slot wide>
          {ch.locked ? (
            <StatusIcon label={t("detail.filterLocked")}><Lock /></StatusIcon>
          ) : selecting ? (
            selected ? <CheckSquare className="size-4 text-accent" /> : <Square className="size-4 text-faint" />
          ) : (
            readable && (
              <ChevronRight className="size-4 text-faint opacity-60 transition-opacity group-hover:opacity-100 rtl:-scale-x-100" />
            )
          )}
        </Slot>
      </div>
    </div>
  );
}
