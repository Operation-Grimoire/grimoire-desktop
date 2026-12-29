import type { MessageKey } from "../i18n/en.ts";
import { currentLang, type Translate } from "../i18n/runtime.ts";
import { bookLockerFull, type BookFileStatus, type BookLocker } from "./bookLocker.ts";
import { formatDateTime, formatTime } from "./format.ts";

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
  /** Why sync is paused after the service refused it for the plan's devices: the plan ended, this device isn't one that syncs, or unknown. */
  syncPause?: CloudPause;
  /** The service asked for a wait: when what changed here is sent, in epoch milliseconds. It stays queued until then. */
  syncHeldUntil?: number;
  /** The wait is for the whole sync: nothing comes from other devices until then either. */
  syncHeldAll?: boolean;
  /** The connection that says at once what changed elsewhere is down. Sync then looks every minute. */
  liveUpdatesOff?: boolean;
  accountMismatch?: { id: string; novels: number; importedBooks: number; localExtensions?: boolean };
  /** The account's Book Locker and each imported book's file; absent while signed out. */
  bookLocker?: BookLocker;
  /** Local per-device toggle for syncing extension repositories & installed extensions. */
  extensionSyncAvailable?: boolean;
  extensionPromptId?: string;
  syncExtensionsEnabled?: boolean;
  /** One-time prompt for already signed-in devices upgrading to extension sync; uploads nothing until answered. */
  extensionSyncUpgradePrompt?: boolean;
  /** Quiet non-blocking sync limit notice for custom repos or installed extensions (never halts library sync). */
  extensionSyncLimit?: { kind: "repos" | "sources"; limit: number } | null;
}

export function cloudError(reason: string): MessageKey {
  switch (reason) {
    case "expired": return "cloud.expired";
    case "disconnected": return "cloud.refused";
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

/** What the account says about a refusal that pauses sync. The sign-in stays and what waits here stays queued. */
export type CloudPause = "PLAN_ENDED" | "DEVICE" | "UNKNOWN";

/** Why sync is paused now, or null: the account is not in the state where a refusal says so. */
export function cloudPause(account: CloudAccount, offline: boolean): CloudPause | null {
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
  const pause = account.syncPause;
  return pause === "PLAN_ENDED" || pause === "DEVICE" || pause === "UNKNOWN" ? pause : null;
}

/**
 * Whether a book's Book Locker line shows a pause in place of its own status: its upload waits, or the
 * refused upload said the plan ended. A book kept on this device by choice keeps its usual actions.
 */
export function bookFilePause(status: BookFileStatus, pause: CloudPause | null): CloudPause | null {
  if (status.kind === "failed" && status.problem === "planEnded") return pause ?? "PLAN_ENDED";
  return status.kind === "waiting" ? pause : null;
}

/** The headline and the line under it for a pause. An unknown reason has no line: it must not guess. */
export function cloudPauseText(pause: CloudPause): { title: MessageKey; body?: MessageKey } {
  switch (pause) {
    case "PLAN_ENDED": return { title: "cloud.pausedTitle", body: "cloud.pausedBody" };
    case "DEVICE": return { title: "cloud.deviceOffTitle", body: "cloud.deviceOffBody" };
    case "UNKNOWN": return { title: "cloud.pausedTitle" };
  }
}

export function cloudPlanLimit(account: CloudAccount, offline: boolean): CloudPlanLimit | null {
  // A pause says why sync stopped. A limit of the devices or of the Book Locker is only what a refusal without one means.
  if (cloudPause(account, offline)) return null;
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

export interface CloudAlert {
  title: string;
  body?: string;
  /** Nothing is wrong and nothing has to be done. */
  notice?: boolean;
}

/** Everything that stops this account from syncing or storing books, each said once. */
export function cloudAlerts(account: CloudAccount, offline: boolean, t: Translate, lang = currentLang()): CloudAlert[] {
  if (account.error === "disconnected") return [{ title: t("cloud.refused"), notice: true }];
  const alerts: CloudAlert[] = account.error ? [{ title: t(cloudError(account.error)) }] : [];
  if (account.loading || account.signingIn) return alerts;
  // The session ends when the account is being deleted, and this still says why.
  if (account.syncError === "ACCOUNT_DELETING") return [...alerts, { title: t("cloud.deleting") }];
  if (!account.email) return alerts;
  const pause = cloudPause(account, offline);
  if (pause) {
    const text = cloudPauseText(pause);
    alerts.push({ title: t(text.title), body: text.body && t(text.body) });
    return alerts;
  }
  const planLimit = cloudPlanLimit(account, offline);
  if (planLimit === "device_limit") {
    alerts.push({ title: t("cloud.deviceLimit"), body: t("cloud.deviceLimitBody") });
  } else if (!planLimit && !offline && !account.accountMismatch) {
    const failure = account.syncStatus === "failed" ? syncFailure(account.syncError) : null;
    // A wait the service asked for ends by itself, and nothing is lost meanwhile.
    if (account.syncHeldUntil != null && (failure === null || failure === "cloud.syncFailed")) {
      alerts.push({
        title: t(account.syncHeldAll ? "cloud.heldAllTitle" : "cloud.heldTitle"),
        body: t(account.syncHeldAll ? "cloud.heldAllBody" : "cloud.heldBody", { time: formatTime(account.syncHeldUntil, lang) }),
        notice: true,
      });
    } else if (failure) alerts.push({ title: t(failure) });
    if (failure === null && account.rejected) alerts.push({ title: t("cloud.rejected", { count: account.rejected }) });
  }
  if (planLimit === "book_storage" || bookLockerFull(account.bookLocker)) {
    alerts.push({ title: t("bookLocker.full"), body: t("bookLocker.fullHint") });
  }
  return alerts;
}

function syncFailure(syncError: string | undefined): MessageKey {
  switch (syncError) {
    case "SIGNED_OUT": return "cloud.refused";
    case "QUOTA_EXCEEDED": return "cloud.quota";
    case "ACCOUNT_UNAVAILABLE": return "cloud.accountUnavailable";
    case "ACCOUNT_NOT_PROVISIONED": return "cloud.provisioning";
    default: return "cloud.syncFailed";
  }
}

/** Whether only Manage account can help: the plan or the Book Locker is full. */
export function cloudNeedsManaging(account: CloudAccount, offline: boolean): boolean {
  if (!account.email) return false;
  if (cloudPause(account, offline)) return true;
  return (
    bookLockerFull(account.bookLocker) ||
    (!offline && !account.accountMismatch && account.syncStatus === "failed" && account.syncError === "QUOTA_EXCEEDED")
  );
}

/** What sync is doing, or when it last worked. What went wrong is in [cloudAlerts]. */
export function cloudStatus(account: CloudAccount, offline: boolean, lang: string, t: Translate): string {
  if (account.loading) return t("common.loading");
  if (account.signingIn) return t("cloud.waiting");
  if (!account.email) return t("cloud.hint");
  if (account.accountMismatch) return t("cloud.mismatch");
  if (offline) return t("nav.offline");
  if (account.syncStatus === "waiting") return t("cloud.waitingSync");
  if (account.syncStatus === "syncing") return t("cloud.syncing");
  // Not "Last synced": that would say that what changed here went too.
  if (account.syncStatus === "synced" && account.syncHeldUntil != null) return t("cloud.heldStatus");
  // "off" with an account shown: sign-out could not remove the saved sign-in, and nothing syncs.
  if (account.syncStatus !== "off" && account.lastSyncedAt != null && Number.isFinite(account.lastSyncedAt)) {
    return t("cloud.synced", { time: formatDateTime(account.lastSyncedAt, lang) });
  }
  // Sync succeeded, but local edits are still waiting to go out and no prior clean sync timestamp exists yet.
  if (account.syncStatus === "synced") return t("cloud.waitingSync");
  return t("cloud.notSyncing");
}

/** Whether to say that other devices' changes take longer to arrive: only while sync works otherwise. */
export function cloudLiveOff(account: CloudAccount, offline: boolean): boolean {
  return (
    Boolean(account.email && account.liveUpdatesOff) &&
    !offline &&
    !account.loading &&
    !account.signingIn &&
    !account.accountMismatch &&
    (account.syncStatus === "synced" || account.syncStatus === "syncing")
  );
}
