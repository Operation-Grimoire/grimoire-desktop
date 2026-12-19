import { useState } from "react";
import { openExternalUrl, rpc } from "../api/client";
import { currentLang, useI18n } from "../i18n";
import { cloudError, cloudPlanLimit, cloudStatus, cloudSyncLabel, type CloudAccount } from "../utils/cloudAccount";
import { bookLockerFull, bookLockerUsage, formatBytes } from "../utils/bookLocker";
import { ModalDialog } from "./ModalDialog";
import { ConfirmDialog } from "./ConfirmDialog";

const button = "min-h-9 rounded-full px-4 py-1 text-[13px] font-medium disabled:opacity-50";
const primary = button + " bg-[var(--accent)] text-[var(--accent-fg)] hover:opacity-90";
const secondary = button + " border border-[var(--border-strong)] hover:bg-[var(--row-hover)]";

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
    <section className="text-[13px] text-[var(--text-primary)]">
      <h2 className="text-[11.5px] font-semibold uppercase tracking-wider text-[var(--accent)]">
        {t("cloud.title")}
      </h2>
      {account.email && (
        <div className="mt-3 break-words font-medium">
          {account.name && <bdi>{account.name} · </bdi>}<bdi>{account.email}</bdi>
        </div>
      )}
      {!planLimit && (
        <p role="status" className="mt-1 text-[var(--text-secondary)]">
          {cloudStatus(account, offline, lang, t)}
        </p>
      )}
      {planLimit === "device_limit" && (
        <div role="alert" className="mt-2 rounded-lg border border-[var(--danger)]/40 bg-[var(--danger)]/10 px-3 py-2">
          <p className="font-medium text-[var(--danger)]">{t("cloud.deviceLimit")}</p>
          <p className="mt-0.5 text-[var(--text-secondary)]">{t("cloud.deviceLimitBody")}</p>
        </div>
      )}
      {planLimit === "book_storage" && !lockerFull && (
        <div role="alert" className="mt-2 rounded-lg border border-[var(--danger)]/40 bg-[var(--danger)]/10 px-3 py-2">
          <p className="font-medium text-[var(--danger)]">{t("cloud.bookStorageLimit")}</p>
          <p className="mt-0.5 text-[var(--text-secondary)]">{t("cloud.bookStorageLimitBody")}</p>
        </div>
      )}
      {usage && (
        <p className="mt-1 tabular-nums text-[var(--text-secondary)]">
          {t("bookLocker.usage", { used: formatBytes(usage.used, lang), limit: formatBytes(usage.limit, lang) })}
        </p>
      )}
      {lockerFull && (
        <div role="alert" className="mt-2 rounded-lg border border-[var(--danger)]/40 bg-[var(--danger)]/10 px-3 py-2">
          <p className="font-medium text-[var(--danger)]">{t("bookLocker.full")}</p>
          <p className="mt-0.5 text-[var(--text-secondary)]">{t("bookLocker.fullHint")}</p>
        </div>
      )}
      {account.error && <p role="alert" className="mt-1 text-[var(--danger)]">{t(cloudError(account.error))}</p>}
      <div className="mt-3 flex flex-wrap gap-2">
        {account.email ? (
          <>
            <button className={managePrimary ? secondary : primary} disabled={busy || offline || account.syncStatus === "syncing" || account.syncStatus === "off"}
              onClick={() => {
                // With a choice open, the sidecar asks it again with the counts of now, under a new id.
                setDismissed(undefined);
                void act("syncCloudNow");
              }}>
              {t(cloudSyncLabel(account))}
            </button>
            <button className={managePrimary ? primary : secondary} onClick={() => void openExternalUrl("https://cloud.grimoireapp.org").catch(() => {})}>
              {t("cloud.manage")}
            </button>
            <button className={secondary} disabled={busy} onClick={() => void act("signOutCloud")}>
              {t("cloud.signOut")}
            </button>
          </>
        ) : account.signingIn ? (
          <button className={secondary} disabled={busy} onClick={() => void act("cancelCloudSignIn")}>
            {t("common.cancel")}
          </button>
        ) : (
          <button className={primary} disabled={busy || offline || account.loading} onClick={() => void act("startCloudSignIn")}>
            {t("cloud.signIn")}
          </button>
        )}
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
          <p className="mb-4 text-[13px] leading-relaxed">{t("cloud.choice")}</p>
          <div className="flex flex-wrap gap-2">
            <button className={secondary} disabled={busy} onClick={() => void act("signOutCloud")}>{t("cloud.signOut")}</button>
            <button className={secondary} disabled={busy} onClick={() => setReplacing(mismatch.id)}>{t("cloud.replace")}</button>
            <button className={primary} disabled={busy}
              onClick={() => void act("resolveCloudAccountSwitch", { id: mismatch.id, choice: "MERGE_INTO_NEW_ACCOUNT" })}>
              {t("cloud.merge")}
            </button>
          </div>
        </ModalDialog>
      ))}
    </section>
  );
}
