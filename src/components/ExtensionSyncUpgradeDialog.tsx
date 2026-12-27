import { useI18n } from "../i18n";
import { Button } from "@/components/ui/button";
import { ModalDialog } from "./ModalDialog";

export interface ExtensionSyncUpgradeDialogProps {
  onTurnOn: () => void;
  onKeepOff: () => void;
}

/**
 * One-time prompt for devices already signed in to Grimoire Cloud when upgrading to extension sync.
 * Nothing is uploaded from this device until the user makes a choice.
 */
export function ExtensionSyncUpgradeDialog({
  onTurnOn,
  onKeepOff,
}: ExtensionSyncUpgradeDialogProps) {
  const { t } = useI18n();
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
