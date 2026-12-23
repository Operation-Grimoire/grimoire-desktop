import { RefreshCw, X } from "lucide-react";
import type { ReaderState } from "../api/types";
import { rpc } from "../api/client";
import { Button } from "@/components/ui/button";
import { IconButton } from "@/components/ui/icon-button";
import { Tooltip, TooltipContent, TooltipTrigger } from "@/components/ui/tooltip";
import { useI18n } from "../i18n";

/** Starts a library refresh, or shows its progress with a cancel control while it runs. */
export function LibraryUpdateButton({
  state,
  categoryId = null,
  label,
}: {
  state: ReaderState;
  categoryId?: number | null;
  label?: string;
}) {
  const { t } = useI18n();
  const progress = state.libraryUpdate;

  if (progress) {
    const detail = progress.downloading
      ? progress.current
        ? t("libraryUpdate.downloadingNewNamed", { title: progress.current })
        : t("libraryUpdate.downloadingNew")
      : progress.current
        ? t("libraryUpdate.checking", { title: progress.current })
        : t("libraryUpdate.updating");
    return (
      <div className="flex h-8 min-w-[88px] items-center justify-end gap-0.5 text-meta max-[1000px]:min-w-0 text-muted-foreground">
        <Tooltip>
          <TooltipTrigger asChild>
            <span role="status" className="flex items-center gap-1.5 tabular-nums">
              <RefreshCw className="size-3.5 animate-spin" />
              {progress.total > 0 ? `${progress.done}/${progress.total}` : t("libraryUpdate.starting")}
            </span>
          </TooltipTrigger>
          <TooltipContent side="bottom">{detail}</TooltipContent>
        </Tooltip>
        <IconButton label={t("libraryUpdate.cancel")} onClick={() => rpc("cancelLibraryUpdate")}>
          <X />
        </IconButton>
      </div>
    );
  }

  return (
    <Tooltip>
      <TooltipTrigger asChild>
        <Button
          aria-label={label ?? t("libraryUpdate.update")}
          aria-disabled={state.offline}
          onClick={() => {
            if (!state.offline) void rpc("updateLibrary", { categoryId });
          }}
          className="aria-disabled:opacity-50"
        >
          <RefreshCw />
          <span className="max-[1000px]:hidden">{label ?? t("libraryUpdate.update")}</span>
        </Button>
      </TooltipTrigger>
      <TooltipContent side="bottom">
        {state.offline ? t("libraryUpdate.goOnline") : t("libraryUpdate.checkSources")}
      </TooltipContent>
    </Tooltip>
  );
}
