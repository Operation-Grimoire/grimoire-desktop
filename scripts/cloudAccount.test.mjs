import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { test } from "node:test";
import { en } from "../src/i18n/en.ts";
import { tEnglish } from "../src/i18n/runtime.ts";
import { cloudStatus, cloudError, cloudSyncLabel } from "../src/utils/cloudAccount.ts";

test("account status distinguishes browser, offline, blocked, failed and successful sync", () => {
  const status = (fields, offline = false) => cloudStatus(fields, offline, "en-US", tEnglish);
  const active = { email: "reader@example.org", syncStatus: "syncing" };
  assert.equal(status({}), en["cloud.hint"]);
  assert.equal(status({ signingIn: true }), en["cloud.waiting"]);
  assert.equal(status(active), en["cloud.syncing"]);
  assert.equal(status(active, true), en["nav.offline"]);
  assert.equal(status({ ...active, accountMismatch: {} }), en["cloud.mismatch"]);
  assert.equal(status({ ...active, syncStatus: "failed", syncError: "QUOTA_EXCEEDED" }), en["cloud.quota"]);
  assert.match(status({ ...active, syncStatus: "synced", lastSyncedAt: Date.UTC(2026, 5, 10) }), /2026/);
  assert.match(status({ ...active, rejected: 4 }), /4/);
  assert.equal(status({ ...active, syncStatus: "off", error: "clear" }), en["cloud.notSyncing"]);
  // The session ends when the account is being deleted, and the status still says why.
  assert.equal(status({ syncStatus: "off", syncError: "ACCOUNT_DELETING" }), en["cloud.deleting"]);
  assert.equal(status({ ...active, syncStatus: "waiting" }), en["cloud.waitingSync"]);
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
