import assert from "node:assert/strict";
import { test } from "node:test";
import { chapterListEmpty, installableExtensionForSource, keptListIssue, shouldListChapters } from "../src/utils/chapterListing.ts";

const synced = { sourceId: "42", totalChapters: 0, installedSource: "NovelBuddy", offline: false, listing: null };
const listing = (over) => ({ loading: false, error: null, empty: false, unsupported: false, sourceName: null, ...over });

test("a novel with chapters has no empty state and fetches nothing", () => {
  const listed = { ...synced, totalChapters: 12 };
  assert.equal(chapterListEmpty(listed), null);
  assert.equal(shouldListChapters(listed), false);
});

test("a synced novel with its source installed fetches its first list once, then shows it loading", () => {
  assert.deepEqual(chapterListEmpty(synced), { kind: "idle" });
  assert.equal(shouldListChapters(synced), true);
  const loading = { ...synced, listing: listing({ loading: true }) };
  assert.deepEqual(chapterListEmpty(loading), { kind: "loading", source: "NovelBuddy" });
  assert.equal(shouldListChapters(loading), false);
});

test("an empty answer or a failure is shown and not fetched again by itself", () => {
  const empty = { ...synced, listing: listing({ empty: true }) };
  assert.deepEqual(chapterListEmpty(empty), { kind: "empty" });
  assert.equal(shouldListChapters(empty), false);
  const failed = { ...synced, listing: listing({ error: "The source is having problems (HTTP 503)" }) };
  assert.deepEqual(chapterListEmpty(failed), { kind: "failed", message: "The source is having problems (HTTP 503)" });
  assert.equal(shouldListChapters(failed), false);
});

test("without its source it asks once, to learn the source's name from sync, and then names it", () => {
  const opened = { ...synced, installedSource: null };
  assert.deepEqual(chapterListEmpty(opened), { kind: "sourceMissing", source: null });
  assert.equal(shouldListChapters(opened), true);
  const missing = { ...opened, listing: listing({ sourceName: "NovelBuddy" }) };
  assert.deepEqual(chapterListEmpty(missing), { kind: "sourceMissing", source: "NovelBuddy" });
  assert.equal(shouldListChapters(missing), false);
  // Once the source is installed, it fetches.
  assert.equal(shouldListChapters({ ...missing, installedSource: "NovelBuddy" }), true);
  // Missing and offline: installing the source is still the first thing to do.
  assert.equal(chapterListEmpty({ ...missing, offline: true }).kind, "sourceMissing");
  // With knownSource from state (sync snapshot or catalog), the source is named immediately on open before listing runs.
  const immediate = { ...opened, knownSource: "Royal Road" };
  assert.deepEqual(chapterListEmpty(immediate), { kind: "sourceMissing", source: "Royal Road" });
  // Explicit listing.sourceName still takes precedence over knownSource if present.
  assert.deepEqual(
    chapterListEmpty({ ...immediate, listing: listing({ sourceName: "Synced Name" }) }),
    { kind: "sourceMissing", source: "Synced Name" },
  );
});

test("offline it waits, and asks once back online", () => {
  const offline = { ...synced, offline: true, listing: listing({}) };
  assert.deepEqual(chapterListEmpty(offline), { kind: "offline" });
  assert.equal(shouldListChapters(offline), false);
  assert.equal(shouldListChapters({ ...offline, offline: false }), true);
});

test("an answer that starts nothing offers Load chapters, never an endless spinner", () => {
  // The engine answered and did not fetch: its one fetch by itself is used up, or it was cut short.
  const declined = { ...synced, listing: listing({}) };
  assert.deepEqual(chapterListEmpty(declined), { kind: "notFetched" });
  // Asking again is harmless: the engine ignores it, and the answer does not change, so the window does not loop.
  assert.equal(shouldListChapters(declined), true);
  // The ask itself failed: Load chapters, and no ask by itself until the user taps it.
  const failedAsk = { ...synced, askFailed: true };
  assert.deepEqual(chapterListEmpty(failedAsk), { kind: "notFetched" });
  assert.equal(shouldListChapters(failedAsk), false);
});

test("a source with no chapter list here says so", () => {
  const unsupported = { ...synced, listing: listing({ unsupported: true }) };
  assert.deepEqual(chapterListEmpty(unsupported), { kind: "unsupported", source: "NovelBuddy" });
  assert.equal(shouldListChapters(unsupported), false);
});

test("an imported book with no chapters asks for its file, never for a source", () => {
  const imported = { ...synced, sourceId: "0", installedSource: null };
  assert.deepEqual(chapterListEmpty(imported), { kind: "localFile" });
  assert.equal(shouldListChapters(imported), false);
});

test("an imported book whose file is only in the Book Locker offers it from the cloud, never asks a source", () => {
  const imported = { ...synced, sourceId: "0", installedSource: null };
  const cloudOnly = { ...imported, bookFile: { status: { kind: "cloudOnly" }, inCloud: true, local: false } };
  assert.deepEqual(chapterListEmpty(cloudOnly), { kind: "cloudFile", status: { kind: "cloudOnly" } });
  assert.equal(shouldListChapters(cloudOnly), false);
  const downloading = { ...imported, bookFile: { status: { kind: "downloading" }, inCloud: true, local: false } };
  assert.equal(chapterListEmpty(downloading).kind, "cloudFile");
  // Nothing in the cloud: only importing the file again helps.
  const gone = { ...imported, bookFile: { status: { kind: "missing" }, inCloud: false, local: false } };
  assert.deepEqual(chapterListEmpty(gone), { kind: "localFile" });
});

test("an imported book with no chapters whose file is here offers to open it, never to import it again", () => {
  const imported = { ...synced, sourceId: "0", installedSource: null };
  const kept = { ...imported, bookFile: { status: { kind: "saved" }, inCloud: true, local: true } };
  assert.deepEqual(chapterListEmpty(kept), { kind: "keptFile", status: { kind: "saved" } });
  assert.equal(shouldListChapters(kept), false);
  const keptOnly = { ...imported, bookFile: { status: { kind: "keptLocal" }, inCloud: false, local: true } };
  assert.equal(chapterListEmpty(keptOnly).kind, "keptFile");
});

test("a novel's page mentions a refused refresh of that novel, and no other issue", () => {
  const issue = (over) => ({ sourceId: "42", novelUrl: "/a", listKept: true, message: "Kept", ...over });
  const book = { sourceId: "42", novelUrl: "/a" };
  const mine = issue({});
  assert.equal(keptListIssue([issue({ novelUrl: "/b" }), issue({ sourceId: "7" }), mine], book), mine);
  assert.equal(keptListIssue([issue({ listKept: false })], book), null);
  assert.equal(keptListIssue([mine], null), null);
});

test("installableExtensionForSource matches AVAILABLE or UPDATE catalog rows by sourceId", () => {
  const row = (over) => ({
    pkg: "io.grimoire.ext.rr",
    sourceId: "42",
    name: "Royal Road",
    lang: "en",
    repository: "official",
    status: "AVAILABLE",
    adult: false,
    ...over,
  });
  const available = row({});
  const update = row({ status: "UPDATE", pkg: "io.grimoire.ext.rr2" });
  const installed = row({ status: "INSTALLED" });
  const incompatible = row({ status: "INCOMPATIBLE" });

  assert.equal(installableExtensionForSource([incompatible, available], "42"), available);
  assert.equal(installableExtensionForSource([update, available], "42"), available);
  assert.equal(installableExtensionForSource([installed, update], "42"), update);
  assert.equal(installableExtensionForSource([installed, incompatible], "42"), null);
  assert.equal(installableExtensionForSource([available], "99"), null);
  assert.equal(installableExtensionForSource([row({ sourceId: "0" })], "0"), null);
});
