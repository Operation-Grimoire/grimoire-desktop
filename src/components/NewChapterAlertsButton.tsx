import { Bell, BellRing } from "lucide-react";
import type { SavedBook } from "../api/types";
import { rpc } from "../api/client";
import { SwitchRow } from "./SettingRow";
import { useI18n, type MessageKey } from "../i18n";
import { IconButton } from "@/components/ui/icon-button";
import { Popover, PopoverContent, PopoverTrigger } from "@/components/ui/popover";

type AlertKey = "notify" | "notifyLocked" | "autoDownload";

const ROWS: { key: AlertKey; title: MessageKey; hint?: MessageKey }[] = [
  { key: "notify", title: "alerts.notify" },
  { key: "notifyLocked", title: "alerts.notifyLocked", hint: "alerts.notifyLockedHint" },
  { key: "autoDownload", title: "alerts.autoDownload" },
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
          className={on ? "text-accent" : undefined}
        >
          <Icon />
        </IconButton>
      </PopoverTrigger>
      <PopoverContent align="start" aria-label={t("alerts.title")} className="w-[300px]">
        <div className="mb-1 text-body font-semibold text-foreground">{t("alerts.title")}</div>
        {ROWS.map((row) => (
          <SwitchRow
            key={row.key}
            title={t(row.title)}
            hint={row.hint && t(row.hint)}
            checked={alerts[row.key]}
            onChange={(v) =>
              rpc("setNewChapterAlerts", { sourceId: book.sourceId, novelUrl: book.novelUrl, [row.key]: v })
            }
          />
        ))}
      </PopoverContent>
    </Popover>
  );
}
