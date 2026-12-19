import type { MessageKey } from "../i18n/en.ts";
import type { Translate } from "../i18n/runtime.ts";
import type { BookLocker } from "./bookLocker.ts";

export interface CloudAccount {
  email?: string;
  name?: string;
  loading: boolean;
  signingIn: boolean;
  error?: string;
  syncStatus: "off" | "waiting" | "syncing" | "synced" | "failed" | "paused";
  lastSyncedAt?: number;
  rejected?: number;
  syncError?: string;
  syncQuotaCode?: string;
  accountMismatch?: { id: string; novels: number; importedBooks: number };
  /** The account's Book Locker and each imported book's file; absent while signed out. */
  bookLocker?: BookLocker;
}

export function cloudError(reason: string): MessageKey {
  switch (reason) {
    case "expired": return "cloud.expired";
    case "offline": return "nav.offline";
    case "browser": return "cloud.browser";
    case "storage": return "cloud.storage";
    case "restore": return "cloud.restore";
    case "clear": return "cloud.clear";
    case "invalid_grant":
    case "timeout": return "cloud.restart";
    case "access_denied": return "cloud.denied";
    case "rate_limited": return "cloud.limited";
    case "unavailable": return "cloud.unavailable";
    default: return "cloud.failed";
  }
}

/**
 * The main account button. While the library waits for an account choice it asks the sidecar to
 * ask again, with what the library holds now, instead of syncing.
 */
export function cloudSyncLabel(account: CloudAccount): MessageKey {
  return account.accountMismatch ? "cloud.chooseSync" : "cloud.syncNow";
}

export type CloudPlanLimit = "device_limit" | "book_storage";

export function cloudPlanLimit(account: CloudAccount, offline: boolean): CloudPlanLimit | null {
  if (
    account.loading ||
    account.signingIn ||
    !account.email ||
    account.accountMismatch ||
    offline ||
    account.syncStatus !== "failed" ||
    account.syncError !== "QUOTA_EXCEEDED"
  ) {
    return null;
  }
  if (account.syncQuotaCode === "device_limit" || account.syncQuotaCode === "devices") return "device_limit";
  if (account.syncQuotaCode === "book_storage") return "book_storage";
  return null;
}

export function cloudStatus(account: CloudAccount, offline: boolean, lang: string, t: Translate): string {
  if (account.loading) return t("common.loading");
  if (account.signingIn) return t("cloud.waiting");
  if (account.syncError === "ACCOUNT_DELETING") return t("cloud.deleting");
  if (!account.email) return t("cloud.hint");
  if (account.accountMismatch) return t("cloud.mismatch");
  if (offline) return t("nav.offline");
  if (account.syncStatus === "failed") {
    switch (account.syncError) {
      case "SIGNED_OUT": return t("cloud.refused");
      case "QUOTA_EXCEEDED":
        if (account.syncQuotaCode === "device_limit" || account.syncQuotaCode === "devices") return t("cloud.deviceLimit");
        if (account.syncQuotaCode === "book_storage") return t("cloud.bookStorageLimit");
        return t("cloud.quota");
      case "ACCOUNT_UNAVAILABLE": return t("cloud.accountUnavailable");
      case "ACCOUNT_NOT_PROVISIONED": return t("cloud.provisioning");
      default: return t("cloud.syncFailed");
    }
  }
  if (account.rejected) return t("cloud.rejected", { count: account.rejected });
  if (account.syncStatus === "synced" && account.lastSyncedAt != null) {
    const date = new Date(account.lastSyncedAt);
    if (Number.isFinite(date.getTime())) {
      return t("cloud.synced", { time: date.toLocaleString(lang, { dateStyle: "medium", timeStyle: "short" }) });
    }
  }
  // "off" with an account shown: sign-out could not remove the saved sign-in, and nothing syncs.
  if (account.syncStatus === "off") return t("cloud.notSyncing");
  if (account.syncStatus === "waiting") return t("cloud.waitingSync");
  return t("cloud.syncing");
}
