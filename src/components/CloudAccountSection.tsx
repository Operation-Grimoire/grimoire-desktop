import { useState, type ReactNode } from "react";
import { Button } from "@/components/ui/button";
import { openExternalUrl, rpc } from "../api/client";
import { currentLang, useI18n } from "../i18n";
import { cloudError, cloudPlanLimit, cloudStatus, cloudSyncLabel, type CloudAccount } from "../utils/cloudAccount";
import { bookLockerFull, bookLockerUsage, formatBytes } from "../utils/bookLocker";
import { ModalDialog } from "./ModalDialog";
import { ConfirmDialog } from "./ConfirmDialog";
import { SettingsPage } from "./SettingRow";

function Alert({ title, children }: { title: string; children: ReactNode }) {
  return (
    <div role="alert" className="rounded-control bg-destructive-soft px-3 py-2">
      <p className="font-medium text-destructive">{title}</p>
      <p className="text-muted-foreground">{children}</p>
    </div>
  );
}

export function CloudAccountSection({ account, offline }: { account: CloudAccount; offline: boolean }) {
  const { t } = useI18n();
  const [busy, setBusy] = useState(false);
  const [dismissed, setDismissed] = useState<string>();
  const [replacing, setReplacing] = useState<string>();
  const mismatch = account.accountMismatch;
  const lang = currentLang();
  const planLimit = cloudPlanLimit(account, offline);
  const usage = account.email ? bookLockerUsage(account.bookLocker) : null;
  const lockerFull = Boolean(account.email) && bookLockerFull(account.bookLocker);
  const managePrimary =
    planLimit !== null ||
    lockerFull ||
    (!offline &&
      !mismatch &&
      Boolean(account.email) &&
      account.syncStatus === "failed" &&
      account.syncError === "QUOTA_EXCEEDED");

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
      <div className="mt-4 flex flex-col gap-4 text-body">
        {account.email && (
          <div className="break-words">
            {account.name && <bdi className="block font-medium">{account.name}</bdi>}
            <bdi className={account.name ? "block text-muted-foreground" : "block font-medium"}>{account.email}</bdi>
          </div>
        )}
        {(!planLimit || usage) && (
          <div className="text-muted-foreground tabular-nums">
            {!planLimit && <p role="status">{cloudStatus(account, offline, lang, t)}</p>}
            {usage && (
              <p>{t("bookLocker.usage", { used: formatBytes(usage.used, lang), limit: formatBytes(usage.limit, lang) })}</p>
            )}
          </div>
        )}
        {planLimit === "device_limit" && <Alert title={t("cloud.deviceLimit")}>{t("cloud.deviceLimitBody")}</Alert>}
        {planLimit === "book_storage" && !lockerFull && (
          <Alert title={t("cloud.bookStorageLimit")}>{t("cloud.bookStorageLimitBody")}</Alert>
        )}
        {lockerFull && <Alert title={t("bookLocker.full")}>{t("bookLocker.fullHint")}</Alert>}
        {account.error && (
          <p role="alert" className="text-destructive">
            {t(cloudError(account.error))}
          </p>
        )}
        <div className="flex flex-wrap gap-2">
          {account.email ? (
            <>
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
              <Button
                variant={managePrimary ? "primary" : "secondary"}
                onClick={() => void openExternalUrl("https://cloud.grimoireapp.org").catch(() => {})}
              >
                {t("cloud.manage")}
              </Button>
              <Button disabled={busy} onClick={() => void act("signOutCloud")}>
                {t("cloud.signOut")}
              </Button>
            </>
          ) : account.signingIn ? (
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
      </div>
      {mismatch && dismissed !== mismatch.id && (replacing === mismatch.id ? (
        <ConfirmDialog title={t("cloud.replace")} message={t("cloud.warning", { novels: mismatch.novels, imported: mismatch.importedBooks })}
          confirmLabel={t("cloud.replace")} onCancel={() => setReplacing(undefined)}
          onConfirm={() => {
            setReplacing(undefined);
            void act("resolveCloudAccountSwitch", { id: mismatch.id, choice: "REPLACE_LOCAL_LIBRARY" });
          }} />
      ) : (
        <ModalDialog title={t("cloud.mismatch")} onClose={() => setDismissed(mismatch.id)}>
          <p className="mb-4 text-body">{t("cloud.choice")}</p>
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
