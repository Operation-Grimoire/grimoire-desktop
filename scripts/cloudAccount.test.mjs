import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { test } from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { en } from "../src/i18n/en.ts";
import { tEnglish } from "../src/i18n/runtime.ts";
import {
  bookFilePause,
  cloudAlerts,
  cloudLiveOff,
  cloudNeedsManaging,
  cloudPause,
  cloudPlanLimit,
  cloudStatus,
  cloudError,
  cloudSyncLabel,
} from "../src/utils/cloudAccount.ts";

test("account status distinguishes browser, offline, blocked, failed and successful sync", () => {
  const status = (fields, offline = false) => cloudStatus(fields, offline, "en-US", tEnglish);
  const active = { email: "reader@example.org", syncStatus: "syncing" };
  assert.equal(status({}), en["cloud.hint"]);
  assert.equal(status({ signingIn: true }), en["cloud.waiting"]);
  assert.equal(status(active), en["cloud.syncing"]);
  assert.equal(status(active, true), en["nav.offline"]);
  assert.equal(status({ ...active, accountMismatch: {} }), en["cloud.mismatch"]);
  // What went wrong is an alert of its own; the status says when sync last worked, if it ever did.
  assert.equal(status({ ...active, syncStatus: "failed", syncError: "QUOTA_EXCEEDED" }), en["cloud.notSyncing"]);
  assert.match(status({ ...active, syncStatus: "failed", syncError: "QUOTA_EXCEEDED", lastSyncedAt: Date.UTC(2026, 5, 10) }), /2026/);
  assert.match(status({ ...active, syncStatus: "synced", lastSyncedAt: Date.UTC(2026, 5, 10) }), /2026/);
  // Sync succeeded, but local edits still wait and no prior clean sync timestamp exists yet: never "Not syncing".
  assert.equal(status({ ...active, syncStatus: "synced" }), en["cloud.waitingSync"]);
  assert.equal(status({ ...active, syncStatus: "off", error: "clear" }), en["cloud.notSyncing"]);
  assert.equal(status({ ...active, syncStatus: "waiting" }), en["cloud.waitingSync"]);
});

test("each account failure is said once, in an alert", () => {
  const titles = (fields, offline = false) => cloudAlerts(fields, offline, tEnglish).map((alert) => alert.title);
  const active = { email: "reader@example.org", syncStatus: "failed", syncError: "QUOTA_EXCEEDED" };
  assert.deepEqual(titles(active), [en["cloud.quota"]]);
  assert.deepEqual(titles({ ...active, syncQuotaCode: "novels" }), [en["cloud.quota"]]);
  assert.deepEqual(titles({ ...active, syncQuotaCode: "device_limit" }), [en["cloud.deviceLimit"]]);
  assert.deepEqual(titles({ ...active, syncQuotaCode: "devices" }), [en["cloud.deviceLimit"]]);
  assert.deepEqual(titles({ ...active, syncQuotaCode: "book_storage" }), [en["bookLocker.full"]]);
  assert.deepEqual(titles({ ...active, syncError: "SIGNED_OUT" }), [en["cloud.refused"]]);
  assert.match(titles({ email: "reader@example.org", syncStatus: "synced", rejected: 4 })[0], /4/);
  assert.deepEqual(titles(active, true), []);
  // The session ends when the account is being deleted, and the alert still says why.
  assert.deepEqual(titles({ syncStatus: "off", syncError: "ACCOUNT_DELETING" }), [en["cloud.deleting"]]);
});

test("a wait the service asked for is told as one, with nothing lost and nothing to do", () => {
  const until = new Date(2026, 5, 10, 14, 35).getTime();
  const held = { email: "reader@example.org", syncStatus: "synced", lastSyncedAt: until - 60_000, syncHeldUntil: until };
  for (const fields of [held, { ...held, syncStatus: "syncing" }]) {
    const [alert, ...others] = cloudAlerts(fields, false, tEnglish, "en-US");
    assert.deepEqual(others, []);
    assert.equal(alert.title, en["cloud.heldTitle"]);
    assert.equal(alert.notice, true);
    assert.match(alert.body, /saved on this computer and will sync at about 2:35\sPM/);
  }
  // When nothing syncs at all, it does not say that something here was left unsent.
  const all = { ...held, syncHeldAll: true };
  for (const fields of [{ ...all, syncStatus: "syncing" }, { ...all, syncStatus: "failed", syncError: "UNAVAILABLE" }]) {
    const [alert, ...others] = cloudAlerts(fields, false, tEnglish, "en-US");
    assert.deepEqual(others, []);
    assert.equal(alert.title, en["cloud.heldAllTitle"]);
    assert.equal(alert.notice, true);
    assert.match(alert.body, /sync continues at about 2:35\sPM/);
  }
  // Never "Last synced" while something waits.
  assert.equal(cloudStatus(held, false, "en-US", tEnglish), en["cloud.heldStatus"]);
  assert.match(cloudStatus({ ...held, syncHeldUntil: undefined }, false, "en-US", tEnglish), /^Last synced/);
  // A failure the user can do something about is said instead.
  assert.deepEqual(cloudAlerts({ ...held, syncStatus: "failed", syncError: "SIGNED_OUT" }, false, tEnglish), [{ title: en["cloud.refused"] }]);
  assert.deepEqual(cloudAlerts(held, true, tEnglish), []);
});

test("live updates being off is a note, and only while sync works otherwise", () => {
  const account = { email: "reader@example.org", syncStatus: "synced", liveUpdatesOff: true };
  assert.equal(cloudLiveOff(account, false), true);
  assert.equal(cloudLiveOff({ ...account, syncStatus: "syncing" }, false), true);
  for (const [fields, offline] of [
    [{ ...account, liveUpdatesOff: false }, false],
    [account, true],
    [{ ...account, email: undefined }, false],
    [{ ...account, syncStatus: "failed" }, false],
    [{ ...account, syncStatus: "waiting" }, false],
    [{ ...account, accountMismatch: { id: "a", novels: 1, importedBooks: 0 } }, false],
  ]) assert.equal(cloudLiveOff(fields, offline), false);
});

test("cloudPlanLimit recognizes device_limit and book_storage only when online and failed with QUOTA_EXCEEDED", () => {
  const base = { email: "reader@example.org", loading: false, signingIn: false, syncStatus: "failed", syncError: "QUOTA_EXCEEDED" };
  assert.equal(cloudPlanLimit({ ...base, syncQuotaCode: "device_limit" }, false), "device_limit");
  assert.equal(cloudPlanLimit({ ...base, syncQuotaCode: "devices" }, false), "device_limit");
  assert.equal(cloudPlanLimit({ ...base, syncQuotaCode: "book_storage" }, false), "book_storage");
  assert.equal(cloudPlanLimit({ ...base, syncQuotaCode: "novels" }, false), null);
  assert.equal(cloudPlanLimit(base, false), null);
  assert.equal(cloudPlanLimit({ ...base, syncQuotaCode: "device_limit" }, true), null);
  assert.equal(cloudPlanLimit({ ...base, syncQuotaCode: "device_limit", accountMismatch: { id: "a", novels: 1, importedBooks: 0 } }, false), null);
  assert.equal(cloudPlanLimit({ ...base, syncStatus: "synced", syncQuotaCode: "device_limit" }, false), null);
});

test("CloudAccountSection renders dedicated alerts and Manage account CTA for device_limit, generic quota, and book_storage", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { CloudAccountSection } = await server.ssrLoadModule("/src/components/CloudAccountSection.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n/index.tsx");
  const render = (account, offline = false) =>
    renderToStaticMarkup(createElement(I18nProvider, null, createElement(CloudAccountSection, { account, offline })));

  const disconnected = { error: "disconnected", loading: false, signingIn: false, syncStatus: "off" };
  const disconnectedHtml = render(disconnected);
  assert.equal(cloudError("disconnected"), "cloud.refused");
  assert.ok(disconnectedHtml.includes(en["cloud.refused"]));
  assert.match(disconnectedHtml, /role="status"/);
  assert.match(disconnectedHtml, /<button[^>]*>Sign in<\/button>/);
  assert.doesNotMatch(disconnectedHtml, /Sync now|Sign out|Manage account|disabled=""/);
  assert.match(render(disconnected, true), /<button[^>]*disabled=""[^>]*>Sign in<\/button>/);

  const deviceLimitHtml = render({
    email: "reader@example.org",
    name: "Reader",
    loading: false,
    signingIn: false,
    syncStatus: "failed",
    syncError: "QUOTA_EXCEEDED",
    syncQuotaCode: "device_limit",
  });
  assert.match(deviceLimitHtml, /role="alert"/);
  assert.ok(deviceLimitHtml.includes(en["cloud.deviceLimit"]));
  assert.ok(deviceLimitHtml.includes(en["cloud.deviceLimitBody"].replace(/'/g, "&#x27;")));
  assert.ok(deviceLimitHtml.includes(en["cloud.manage"]));

  const waitingHtml = render({
    email: "reader@example.org",
    loading: false,
    signingIn: false,
    syncStatus: "synced",
    lastSyncedAt: Date.UTC(2026, 5, 10),
    syncHeldUntil: Date.UTC(2026, 5, 11),
    liveUpdatesOff: true,
  });
  assert.doesNotMatch(waitingHtml, /role="alert"|destructive/);
  for (const key of ["cloud.heldTitle", "cloud.heldStatus", "cloud.liveOff"]) assert.ok(waitingHtml.includes(en[key]), key);

  const genericQuotaHtml = render({
    email: "reader@example.org",
    loading: false,
    signingIn: false,
    syncStatus: "failed",
    syncError: "QUOTA_EXCEEDED",
  });
  assert.match(genericQuotaHtml, /role="alert"/);
  assert.ok(genericQuotaHtml.includes(en["cloud.quota"]));
  assert.ok(genericQuotaHtml.includes(en["cloud.manage"]));

  const bookStorageFullHtml = render({
    email: "reader@example.org",
    loading: false,
    signingIn: false,
    syncStatus: "synced",
    lastSyncedAt: Date.UTC(2026, 5, 10),
    bookLocker: {
      enabled: true,
      bookBytes: 98_500_000,
      limitBytes: 100_000_000,
      maxFileBytes: 104_857_600,
      files: {
        "epub:sha256:aaa": { local: true, inCloud: false, keptLocal: false, problem: "storageFull", upload: true },
      },
    },
  });
  assert.match(bookStorageFullHtml, /role="alert"/);
  assert.ok(bookStorageFullHtml.includes(en["bookLocker.full"]));
  assert.ok(bookStorageFullHtml.includes(en["bookLocker.fullHint"]));
  assert.ok(bookStorageFullHtml.includes(en["cloud.manage"]));

  // When both syncQuotaCode=book_storage and lockerFull are true, render a single storage-full alert.
  const combinedBookStorageHtml = render({
    email: "reader@example.org",
    loading: false,
    signingIn: false,
    syncStatus: "failed",
    syncError: "QUOTA_EXCEEDED",
    syncQuotaCode: "book_storage",
    bookLocker: {
      enabled: true,
      bookBytes: 100_000_000,
      limitBytes: 100_000_000,
      maxFileBytes: 104_857_600,
      files: {},
    },
  });
  assert.equal([...combinedBookStorageHtml.matchAll(/role="alert"/g)].length, 1);
  assert.ok(combinedBookStorageHtml.includes(en["bookLocker.full"]));

  // Book Locker storage shows a Trial qualifier only when trial is true.
  const plain = (html) => html.replace(/[\u2066\u2069]/g, "");
  const trialLockerHtml = plain(render({
    email: "reader@example.org",
    loading: false,
    signingIn: false,
    syncStatus: "synced",
    lastSyncedAt: Date.UTC(2026, 5, 10),
    bookLocker: {
      enabled: true,
      bookBytes: 0,
      limitBytes: 500_000_000,
      maxFileBytes: 100_000_000,
      trial: true,
      files: {},
    },
  }));
  assert.ok(trialLockerHtml.includes("0 B of 500 MB (Trial)"), trialLockerHtml);

  const paidLockerHtml = plain(render({
    email: "reader@example.org",
    loading: false,
    signingIn: false,
    syncStatus: "synced",
    lastSyncedAt: Date.UTC(2026, 5, 10),
    bookLocker: {
      enabled: true,
      bookBytes: 0,
      limitBytes: 500_000_000,
      maxFileBytes: 100_000_000,
      trial: false,
      files: {},
    },
  }));
  assert.ok(paidLockerHtml.includes("0 B of 500 MB"), paidLockerHtml);
  assert.ok(!paidLockerHtml.includes("(Trial)"), paidLockerHtml);
});

test("the sync button names the choice while one is open", () => {
  assert.equal(cloudSyncLabel({ email: "reader@example.org", syncStatus: "synced" }), "cloud.syncNow");
  assert.equal(cloudSyncLabel({ email: "reader@example.org", syncStatus: "paused", accountMismatch: { id: "a", novels: 1, importedBooks: 0 } }), "cloud.chooseSync");
});

test("expired grants prompt restart and unknown server errors stay private", () => {
  assert.equal(cloudError("invalid_grant"), "cloud.restart");
  assert.equal(cloudError("invalid_request"), "cloud.failed");
  assert.equal(cloudError("access_denied"), "cloud.denied");
  assert.equal(cloudError("rate_limited"), "cloud.limited");
  assert.equal(cloudError("unavailable"), "cloud.unavailable");
  assert.equal(cloudError("private details"), "cloud.failed");
  const sidecarReasons = { timeout: "cloud.restart", expired: "cloud.expired", offline: "nav.offline", browser: "cloud.browser",
    storage: "cloud.storage", restore: "cloud.restore", clear: "cloud.clear" };
  for (const [reason, key] of Object.entries(sidecarReasons)) assert.equal(cloudError(reason), key, reason);
});

test("each shipped translation covers every account action and error", () => {
  const dir = new URL("../src/i18n/locales/", import.meta.url);
  for (const file of readdirSync(dir)) {
    const catalog = JSON.parse(readFileSync(new URL(file, dir), "utf8"));
    for (const key of Object.keys(en).filter(k => k.startsWith("cloud."))) assert.ok(catalog[key], file + " " + key);
  }
});

test("account switch text matches the offered actions and mentions local extensions only when present", () => {
  const section = readFileSync(new URL("../src/components/CloudAccountSection.tsx", import.meta.url), "utf8");
  assert.match(section, /mismatch\.novels === 0 && <p[^>]*>\{t\("cloud\.emptyChoice"\)\}/);
  assert.match(section, /mismatch\.localExtensions && <p[^>]*>\{t\("extSync\.switch"\)\}/);
  assert.doesNotMatch(section, /account\.extensionSyncAvailable \?/);
  assert.match(en["cloud.emptyChoice"], /Replacing removes the local library, categories and reading history/);
  assert.match(en["extSync.switch"], /Replacing keeps them on this computer without uploading them/);
});

test("a refusal that pauses sync says why, with the exact words of the Android app", () => {
  const paused = { email: "reader@example.org", syncStatus: "failed", syncError: "QUOTA_EXCEEDED", syncQuotaCode: "devices" };
  assert.equal(en["cloud.pausedTitle"], "Sync is paused");
  assert.equal(en["cloud.pausedBody"], "Your trial or plan has ended. Choose a plan to sync again.");
  assert.equal(en["cloud.deviceOffTitle"], "This device isn't syncing");
  assert.equal(en["cloud.deviceOffBody"], "Choose which devices sync in your account.");
  assert.equal(en["cloud.manage"], "Manage account");
  const alerts = (fields, offline = false) => cloudAlerts({ ...paused, ...fields }, offline, tEnglish);
  assert.deepEqual(alerts({ syncPause: "PLAN_ENDED" }), [{ title: "Sync is paused", body: en["cloud.pausedBody"] }]);
  assert.deepEqual(alerts({ syncPause: "DEVICE" }), [{ title: "This device isn't syncing", body: en["cloud.deviceOffBody"] }]);
  // An unknown reason is never guessed: no device to remove and no plan to choose, only the account.
  assert.deepEqual(alerts({ syncPause: "UNKNOWN" }), [{ title: "Sync is paused", body: undefined }]);
  // Nothing says "Device limit reached" or "full" for a pause, whatever the refusal was named.
  for (const syncQuotaCode of ["devices", "device_limit", "book_storage"]) {
    for (const syncPause of ["PLAN_ENDED", "DEVICE", "UNKNOWN"]) {
      const shown = alerts({ syncQuotaCode, syncPause }).map((alert) => alert.title);
      assert.ok(!shown.includes(en["cloud.deviceLimit"]) && !shown.includes(en["bookLocker.full"]) && !shown.includes(en["cloud.quota"]), `${syncQuotaCode} ${syncPause}`);
      assert.equal(cloudPlanLimit({ ...paused, syncQuotaCode, syncPause }, false), null);
      assert.equal(cloudNeedsManaging({ ...paused, syncQuotaCode, syncPause }, false), true);
    }
  }
  // Without a pause a refusal for the devices of the plan still reads as the limit it is.
  assert.deepEqual(alerts({}).map((alert) => alert.title), [en["cloud.deviceLimit"]]);
  // A pause is a refusal of this account now: not offline, not while a choice is open, not after sync works again.
  assert.equal(cloudPause({ ...paused, syncPause: "PLAN_ENDED" }, true), null);
  assert.equal(cloudPause({ ...paused, syncPause: "PLAN_ENDED", accountMismatch: {} }, false), null);
  assert.equal(cloudPause({ ...paused, syncPause: "PLAN_ENDED", syncStatus: "synced" }, false), null);
  assert.equal(cloudPause({ ...paused, syncPause: "PLAN_ENDED", syncStatus: "syncing" }, false), null);
  assert.equal(cloudPause({ ...paused, syncPause: "SOMETHING_ELSE" }, false), null);
});

test("a book waiting for upload shows the pause on its line, and a book kept here keeps its actions", () => {
  assert.equal(bookFilePause({ kind: "waiting" }, "PLAN_ENDED"), "PLAN_ENDED");
  assert.equal(bookFilePause({ kind: "waiting" }, "DEVICE"), "DEVICE");
  assert.equal(bookFilePause({ kind: "waiting" }, null), null);
  assert.equal(bookFilePause({ kind: "keptLocal" }, "PLAN_ENDED"), null);
  assert.equal(bookFilePause({ kind: "saved" }, "PLAN_ENDED"), null);
  assert.equal(bookFilePause({ kind: "failed", problem: "planEnded", upload: true }, null), "PLAN_ENDED");
  assert.equal(bookFilePause({ kind: "failed", problem: "storageFull", upload: true }, "PLAN_ENDED"), null);
});
