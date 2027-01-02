import { BookOpen, Cloud, ExternalLink, History, Package, Library, LockKeyhole } from "lucide-react";
import { useState } from "react";
import { Button } from "@/components/ui/button";
import { cn } from "@/lib/utils";
import { openExternalUrl, rpc } from "../api/client";
import { currentLang, useI18n } from "../i18n";
import { cloudAlerts, cloudLiveOff, cloudNeedsManaging, cloudStatus, cloudSyncLabel, type CloudAccount } from "../utils/cloudAccount";
import { bookLockerUsage, formatBytes } from "../utils/bookLocker";
import { isolateLtr } from "../utils/format";
import { ModalDialog } from "./ModalDialog";
import { ConfirmDialog } from "./ConfirmDialog";
import { SettingGroup, SettingRow, SettingsPage, SwitchRow } from "./SettingRow";

export function CloudAccountSection({ account, offline }: { account: CloudAccount; offline: boolean }) {
  const { t } = useI18n();
  const [busy, setBusy] = useState(false);
  const [dismissed, setDismissed] = useState<string>();
  const [replacing, setReplacing] = useState<string>();
  const mismatch = account.accountMismatch;
  const lang = currentLang();
  const alerts = cloudAlerts(account, offline, t, lang);
  const managePrimary = cloudNeedsManaging(account, offline);
  const usage = account.email ? bookLockerUsage(account.bookLocker) : null;
  const size = (bytes: number) => isolateLtr(formatBytes(bytes, lang));

  async function act(method: string, params?: Record<string, unknown>) {
    if (busy) return;
    setBusy(true);
    try {
      await rpc(method, params);
    } catch {
      // The RPC bridge already reports transport errors.
    } finally {
      setBusy(false);
    }
  }

  return (
    <SettingsPage title={t("cloud.title")}>
      {alerts.length > 0 && (
        <div className="mt-4 flex flex-col gap-2 text-body">
          {alerts.map(({ title, body, notice }) => (
            <div
              key={title}
              role={notice ? "status" : "alert"}
              className={cn("rounded-control px-3 py-2", notice ? "bg-highlight" : "bg-destructive-soft")}
            >
              <p className={cn("font-medium", notice ? "text-foreground" : "text-destructive")}>{title}</p>
              {body && <p className="text-muted-foreground">{body}</p>}
            </div>
          ))}
        </div>
      )}
      {account.email ? (
        <SettingGroup>
          <SettingRow
            title={<bdi className="wrap-anywhere">{account.name || account.email}</bdi>}
            subtitle={account.name && <bdi className="wrap-anywhere">{account.email}</bdi>}
          >
            <div className="flex flex-wrap gap-2">
              <Button
                variant={managePrimary ? "primary" : "secondary"}
                onClick={() => void openExternalUrl("https://cloud.grimoireapp.org").catch(() => {})}
              >
                {t("cloud.manage")}
              </Button>
              <Button disabled={busy} onClick={() => void act("signOutCloud")}>
                {t("cloud.signOut")}
              </Button>
            </div>
          </SettingRow>
          <SettingRow
            title={t("cloud.sync")}
            subtitle={
              <>
                <span role="status">{cloudStatus(account, offline, lang, t)}</span>
                {cloudLiveOff(account, offline) && <span className="mt-0.5 block">{t("cloud.liveOff")}</span>}
              </>
            }
          >
            <Button
              variant={managePrimary ? "secondary" : "primary"}
              disabled={busy || offline || account.syncStatus === "syncing" || account.syncStatus === "off"}
              onClick={() => {
                // With a choice open, the sidecar asks it again with the counts of now, under a new id.
                setDismissed(undefined);
                void act("syncCloudNow");
              }}
            >
              {t(cloudSyncLabel(account))}
            </Button>
          </SettingRow>
          {usage && (
            <SettingRow
              title={t("bookLocker.title")}
              subtitle={
                <button
                  type="button"
                  className="inline-flex items-center gap-1 rounded-sm text-start text-accent hover:underline"
                  onClick={() => void openExternalUrl("https://cloud.grimoireapp.org/account").catch(() => {})}
                >
                  {t("bookLocker.manageFiles")}
                  <ExternalLink aria-hidden className="size-3 shrink-0" />
                </button>
              }
            >
              <span className="text-body text-muted-foreground tabular-nums">
                {t(account.bookLocker?.trial ? "bookLocker.usageTrial" : "bookLocker.usage", {
                  used: size(usage.used),
                  limit: size(usage.limit),
                })}
              </span>
            </SettingRow>
          )}
          {/* Only where the account takes source books, or while the choice is on: it can always be turned off. */}
          {((usage && usage.limit > 0 && account.bookLocker?.sourceBookFiles) || account.bookLocker?.autoUploadSourceBooks) && (
            <SwitchRow
              title={t("bookLocker.automatic")}
              subtitle={t(account.bookLocker?.autoUploadSourceBooks ? "bookLocker.newOnly" : "bookLocker.choose")}
              checked={Boolean(account.bookLocker?.autoUploadSourceBooks)}
              disabled={busy}
              onChange={(enabled) => void act("setAutoUploadSourceBooks", { enabled })}
            />
          )}
          {account.bookLocker && account.bookLocker.enabled !== false && (
            <>
              <SwitchRow
                title={t("bookLocker.autoDownload")}
                checked={account.bookLocker.autoDownloadBookLocker !== false}
                disabled={busy}
                onChange={(enabled) => void act("setAutoDownloadBookLocker", { enabled })}
              />
              {account.bookLocker.autoDownloadLowSpace && (
                <p role="status" className="px-4 pb-3 text-body text-muted-foreground">{t("bookLocker.lowSpace")}</p>
              )}
            </>
          )}
          {account.extensionSyncAvailable && account.syncExtensionsEnabled !== undefined && (
            <SwitchRow
              title={t("extSync.title")}
              subtitle={
                <>
                  {t("extSync.privacy")}
                </>
              }
              checked={account.syncExtensionsEnabled}
              disabled={busy || !!account.extensionSyncUpgradePrompt}
              onChange={(enabled) => void act("setSyncExtensionsEnabled", { enabled })}
            />
          )}
        </SettingGroup>
      ) : (
        <div className="mt-4 flex flex-col items-start gap-4 text-body">
          {account.error !== "disconnected" && (
            <p role="status" className="text-muted-foreground">{cloudStatus(account, offline, lang, t)}</p>
          )}
          {account.signingIn ? (
            <Button disabled={busy} onClick={() => void act("cancelCloudSignIn")}>
              {t("common.cancel")}
            </Button>
          ) : (
            <Button
              variant="primary"
              disabled={busy || offline || account.loading}
              onClick={() => void act("startCloudSignIn")}
            >
              {t("cloud.signIn")}
            </Button>
          )}
        </div>
      )}
      <SettingGroup title={t("cloud.whatSyncs")}>
        <ul className="space-y-3 pt-2 text-body">
          {([
            [Library, "cloud.syncLibrary"],
            [LockKeyhole, "cloud.syncPin"],
            [BookOpen, "cloud.syncReading"],
            [History, "cloud.syncHistory"],
            [Package, "cloud.syncExtensions"],
            [Cloud, "cloud.syncLocker"],
          ] as const).filter(([, key]) => key !== "cloud.syncExtensions" || account.extensionSyncAvailable).map(([Icon, key]) => (
            <li key={key} className="flex items-start gap-3">
              <Icon aria-hidden className="mt-0.5 size-4 shrink-0 text-muted-foreground" />
              <span>{t(key)}</span>
            </li>
          ))}
        </ul>
      </SettingGroup>
      {mismatch && dismissed !== mismatch.id && (replacing === mismatch.id ? (
        <ConfirmDialog title={t("cloud.replace")} message={t("cloud.warning", { novels: mismatch.novels, imported: mismatch.importedBooks })}
          confirmLabel={t("cloud.replace")} onCancel={() => setReplacing(undefined)}
          onConfirm={() => {
            setReplacing(undefined);
            void act("resolveCloudAccountSwitch", { id: mismatch.id, choice: "REPLACE_LOCAL_LIBRARY" });
          }} />
      ) : (
        <ModalDialog title={t("cloud.mismatch")} onClose={() => setDismissed(mismatch.id)}>
          {mismatch.novels > 0 && <p className="mb-3 text-body">{t("cloud.choice")}</p>}
          {mismatch.novels === 0 && <p className="mb-3 text-body">{t("cloud.emptyChoice")}</p>}
          {mismatch.localExtensions && <p className="mb-4 text-body">{t("extSync.switch")}</p>}
          <div className="flex flex-wrap justify-end gap-2">
            <Button disabled={busy} onClick={() => void act("signOutCloud")}>
              {t("cloud.signOut")}
            </Button>
            <Button disabled={busy} onClick={() => setReplacing(mismatch.id)}>
              {t("cloud.replace")}
            </Button>
            <Button
              variant="primary"
              disabled={busy}
              onClick={() => void act("resolveCloudAccountSwitch", { id: mismatch.id, choice: "MERGE_INTO_NEW_ACCOUNT" })}
            >
              {t("cloud.merge")}
            </Button>
          </div>
        </ModalDialog>
      ))}
    </SettingsPage>
  );
}
