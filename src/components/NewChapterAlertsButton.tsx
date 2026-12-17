import { Bell, BellRing } from "lucide-react";
import type { SavedBook } from "../api/types";
import { rpc } from "../api/client";
import { ToggleSwitch } from "./ToggleSwitch";
import { useI18n, type MessageKey } from "../i18n";
import { IconButton } from "@/components/ui/icon-button";
import { Popover, PopoverContent, PopoverTrigger } from "@/components/ui/popover";
import { cn } from "@/lib/utils";

type AlertKey = "notify" | "notifyLocked" | "autoDownload";

const ROWS: { key: AlertKey; title: MessageKey; hint: MessageKey }[] = [
  { key: "notify", title: "alerts.notify", hint: "alerts.notifyHint" },
  { key: "notifyLocked", title: "alerts.notifyLocked", hint: "alerts.notifyLockedHint" },
  { key: "autoDownload", title: "alerts.autoDownload", hint: "alerts.autoDownloadHint" },
];

/** Android's per-novel "New chapters" settings, behind a bell; library updates act on them. */
export function NewChapterAlertsButton({ book }: { book: SavedBook }) {
  const { t } = useI18n();
  const alerts = book.alerts;
  const on = alerts.notify || alerts.notifyLocked || alerts.autoDownload;
  const Icon = on ? BellRing : Bell;
  return (
    <Popover>
      <PopoverTrigger asChild>
        <IconButton
          size="lg"
          variant="secondary"
          label={t("alerts.title")}
          className={cn("rounded-full", on && "border-accent/40 bg-accent-soft text-accent hover:bg-accent-soft")}
        >
          <Icon />
        </IconButton>
      </PopoverTrigger>
      <PopoverContent align="start" aria-label={t("alerts.title")} className="w-[300px] p-1.5">
        <div className="px-2.5 pt-1.5 pb-1 text-caption font-semibold text-faint">{t("alerts.title")}</div>
        {ROWS.map((row) => (
          <div key={row.key} className="flex items-center justify-between gap-3 rounded-control px-2.5 py-2">
            <div className="min-w-0">
              <div className="text-body font-medium text-foreground">{t(row.title)}</div>
              <div className="text-[11.5px] text-muted-foreground">{t(row.hint)}</div>
            </div>
            <ToggleSwitch
              label={t(row.title)}
              checked={alerts[row.key]}
              onChange={(v) =>
                rpc("setNewChapterAlerts", { sourceId: book.sourceId, novelUrl: book.novelUrl, [row.key]: v })
              }
            />
          </div>
        ))}
      </PopoverContent>
    </Popover>
  );
}
