import { CircleArrowUp, Loader2 } from "lucide-react";
import { useState } from "react";
import type { AppUpdate } from "../api/appUpdate";
import { shouldOfferUpdate } from "../utils/appUpdateChannel";
import { useDesktopPrefs } from "../utils/desktopPrefs";
import { t as translate, useI18n, type Translate } from "../i18n";
import { ConfirmDialog } from "./ConfirmDialog";

export function updateProgressLabel(update: AppUpdate, t: Translate = translate): string {
  if (update.phase === "installing") return t("appUpdate.installing");
  return update.percent == null ? t("appUpdate.downloading") : t("appUpdate.downloadingPercent", { percent: update.percent });
}

/** Offers a waiting app update. Renders nothing when there is none, or in the sidebar when it was skipped. */
export function AppUpdateButton({
  update,
  variant,
}: {
  update: AppUpdate;
  variant: "sidebar" | "sidebar-compact" | "pill";
}) {
  const { t } = useI18n();
  const [confirming, setConfirming] = useState(false);
  const [prefs, updatePrefs] = useDesktopPrefs();
  const working = update.phase === "downloading" || update.phase === "installing";
  if (!update.availableVersion) return null;
  // A skipped version stays out of the sidebar; Settings still offers it.
  if (variant !== "pill" && !working && !shouldOfferUpdate(update.availableVersion, prefs.skippedUpdateVersion)) {
    return null;
  }
  const skippable = update.availableVersion !== prefs.skippedUpdateVersion;

  const label = working
    ? updateProgressLabel(update, t)
    : variant === "pill"
      ? t("appUpdate.updateTo", { version: update.availableVersion })
      : t("appUpdate.updateGrimoire");
  const Icon = working ? Loader2 : CircleArrowUp;
  const layout = {
    sidebar: "mb-2.5 w-full gap-2 rounded-lg px-2.5 py-2 text-left text-[12px]",
    "sidebar-compact": "mb-2.5 h-9 w-full justify-center rounded-lg",
    pill: "h-8 justify-center gap-1.5 rounded-full px-3.5 text-[12px]",
  }[variant];

  return (
    <>
      <button
        type="button"
        // Not `disabled`: the dialog returns keyboard focus here as the download starts.
        aria-disabled={working}
        title={working ? label : t("appUpdate.updateTo", { version: update.availableVersion })}
        aria-label={variant === "sidebar-compact" ? label : undefined}
        onClick={() => {
          if (!working) setConfirming(true);
        }}
        className={`flex shrink-0 items-center bg-[var(--accent)] font-medium text-[var(--accent-fg)] transition-opacity hover:opacity-90 aria-disabled:cursor-default aria-disabled:opacity-70 ${layout}`}
      >
        <Icon className={`h-3.5 w-3.5 shrink-0 ${working ? "animate-spin" : ""}`} />
        {variant !== "sidebar-compact" && <span className="truncate tabular-nums">{label}</span>}
      </button>
      {confirming && (
        <ConfirmDialog
          title={t("appUpdate.confirmTitle", { version: update.availableVersion })}
          message={t("appUpdate.confirmMessage")}
          confirmLabel={t("appUpdate.confirmAction")}
          tone="accent"
          onCancel={() => setConfirming(false)}
          extraAction={
            skippable
              ? {
                  label: t("appUpdate.skipVersion"),

                  onClick: () => {
                    setConfirming(false);
                    updatePrefs({ skippedUpdateVersion: update.availableVersion ?? "" });
                  },
                }
              : undefined
          }
          onConfirm={() => {
            setConfirming(false);
            void update.install();
          }}
        />
      )}
    </>
  );
}
