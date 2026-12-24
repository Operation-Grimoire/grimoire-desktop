import { useState } from "react";
import { MoreHorizontal } from "lucide-react";
import type { BrowseSource } from "../api/types";
import { rpc } from "../api/client";
import { hasSourceSession } from "../utils/sourceSession";
import { useI18n } from "../i18n";
import { PointerMenu } from "./PointerMenu";
import { SourceIcon } from "./SourceIcon";
import { ClearSourceCookiesDialog } from "./SourceSession";
import { SourceWebItems } from "./SourceWebMenu";
import { Badge } from "@/components/ui/badge";
import { IconButton } from "@/components/ui/icon-button";
import { cn } from "@/lib/utils";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";

/** One installed source on Browse's start page. A click opens it; `⋯` or a right-click holds everything else. */
export function SourceTile({
  source,
  iconSrc,
  language,
  pinned,
  offline,
  onTogglePin,
}: {
  source: BrowseSource;
  iconSrc: string | null;
  /** Named only where the group around the tile does not already say it. */
  language: string | null;
  pinned: boolean;
  offline: boolean;
  onTogglePin: () => void;
}) {
  const { t } = useI18n();
  const [menuAt, setMenuAt] = useState<{ x: number; y: number } | null>(null);
  const [confirmClear, setConfirmClear] = useState(false);
  const items = (
    <>
      <DropdownMenuItem onSelect={onTogglePin}>{pinned ? t("browse.unpin") : t("browse.pin")}</DropdownMenuItem>
      {source.configurable && (
        <DropdownMenuItem onSelect={() => void rpc("openSourceSettings", { sourceId: source.sourceId }).catch(() => {})}>
          {t("browse.sourceSettings")}
        </DropdownMenuItem>
      )}
      {source.web && (
        <>
          <DropdownMenuSeparator />
          <SourceWebItems source={source} offline={offline} onClear={() => setConfirmClear(true)} />
        </>
      )}
    </>
  );
  return (
    <div className="group relative">
      <button
        type="button"
        onClick={() => void rpc("selectSource", { sourceId: source.sourceId }).catch(() => {})}
        onContextMenu={(e) => {
          e.preventDefault();
          setMenuAt({ x: e.clientX, y: e.clientY });
        }}
        className="flex h-13 w-full cursor-default items-center gap-2.5 rounded-surface bg-surface px-2.5 text-start transition-colors group-hover:bg-surface-hover"
      >
        <span className="relative shrink-0">
          <SourceIcon name={source.name} src={iconSrc} size="md" />
          {hasSourceSession(source) && (
            <span
              role="img"
              aria-label={t("sourceSession.active")}
              title={t("sourceSession.active")}
              className="absolute -end-0.5 -bottom-0.5 size-2.5 rounded-full bg-accent ring-2 ring-surface group-hover:ring-surface-hover"
            />
          )}
        </span>
        <span className="min-w-0">
          <span
            dir="auto"
            title={source.name}
            className={cn("text-body font-medium text-foreground", language ? "block truncate" : "line-clamp-2 leading-[18px] wrap-anywhere")}
          >
            {source.name}
          </span>
          {language && <span className="block truncate text-meta text-muted-foreground">{language}</span>}
        </span>
        {source.adult && <Badge variant="destructive">18+</Badge>}
      </button>
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <IconButton
            size="sm"
            label={t("common.actionsFor", { name: source.name })}
            className="absolute end-1.5 top-1/2 -translate-y-1/2 bg-surface-hover opacity-0 group-hover:opacity-100 focus-visible:opacity-100 data-[state=open]:opacity-100 [@media(hover:none)]:opacity-100"
          >
            <MoreHorizontal />
          </IconButton>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end" className="w-52">
          {items}
        </DropdownMenuContent>
      </DropdownMenu>
      <PointerMenu at={menuAt} onClose={() => setMenuAt(null)}>
        {items}
      </PointerMenu>
      {confirmClear && (
        <ClearSourceCookiesDialog name={source.name} sources={[source]} onClose={() => setConfirmClear(false)} />
      )}
    </div>
  );
}
