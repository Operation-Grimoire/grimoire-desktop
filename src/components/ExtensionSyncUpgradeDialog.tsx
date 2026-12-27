import { useLayoutEffect } from "react";
import { rpc } from "../api/client";
import { useI18n } from "../i18n";
import { Button } from "@/components/ui/button";
import { ModalDialog } from "./ModalDialog";

export interface ExtensionSyncUpgradeDialogProps {
  promptId: string;
  onTurnOn: () => void;
  onKeepOff: () => void;
}

/**
 * One-time prompt for devices already signed in to Grimoire Cloud when upgrading to extension sync.
 * Nothing is uploaded from this device until the user makes a choice.
 */
export function ExtensionSyncUpgradeDialog({
  promptId,
  onTurnOn,
  onKeepOff,
}: ExtensionSyncUpgradeDialogProps) {
  const { t } = useI18n();
  useLayoutEffect(() => {
    const report = (visible: boolean) => void rpc("extensionPromptVisible", { promptId, visible }).catch(() => {});
    const changed = () => report(document.visibilityState === "visible");
    changed();
    document.addEventListener("visibilitychange", changed);
    return () => {
      document.removeEventListener("visibilitychange", changed);
      report(false);
    };
  }, [promptId]);
  return (
    <ModalDialog
      title={t("extSync.question")}
      onClose={onKeepOff}
      widthClass="w-[448px] max-w-[calc(100vw-32px)]"
      footerClass="grid grid-cols-2 gap-2 pt-2"
      dataAttributes={{ "data-extension-sync-upgrade": "true" }}
      footer={
        <>
          <Button variant="secondary" onClick={onKeepOff}>
            {t("extSync.off")}
          </Button>
          <Button variant="secondary" onClick={onTurnOn}>
            {t("extSync.on")}
          </Button>
        </>
      }
    >
      <div className="flex flex-col gap-3 text-body text-foreground">
        <p>{t("extSync.intro")}</p>
        <p className="text-meta text-muted-foreground">{t("extSync.controls")}</p>
        <p className="text-body">{t("extSync.privacy")}</p>
      </div>
    </ModalDialog>
  );
}
