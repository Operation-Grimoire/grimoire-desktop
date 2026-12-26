import assert from "node:assert/strict";
import { test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import {
  filterUpdateEntries,
  groupUpdatesByDay,
  isSubscribedBook,
  markableUnreadIds,
  resolveSubscribedFilter,
  subscribedNovelKeys,
  updateNovelKey,
} from "../src/utils/updateFilters.ts";

const SOURCE_A = "9007199254740993"; // Exceeds Number.MAX_SAFE_INTEGER
const SOURCE_B = "9007199254740994"; // Collides with SOURCE_A if coerced to JS Number
const SOURCE_C = "9007199254740995";

const book = (sourceId, novelUrl, alerts = {}, extra = {}) => ({
  sourceId,
  novelUrl,
  favorite: true,
  alerts: { notify: false, notifyLocked: false, autoDownload: false, ...alerts },
  ...extra,
});

const entry = (id, sourceId, novelUrl, extra = {}) => ({
  id,
  sourceId,
  novelUrl,
  chapterUrl: `/ch/${id}`,
  novelTitle: `Novel ${sourceId.slice(-1)}`,
  thumbnailUrl: null,
  chapterName: `Chapter ${id}`,
  chapterNumber: id,
  foundAt: 1_700_000_000_000,
  locked: false,
  unlocked: false,
  read: false,
  downloaded: false,
  ...extra,
});

test("subscription follows notify or notifyLocked, never autoDownload alone", () => {
  assert.equal(isSubscribedBook(book(SOURCE_A, "/a", { notify: true })), true);
  assert.equal(isSubscribedBook(book(SOURCE_A, "/a", { notifyLocked: true })), true);
  assert.equal(isSubscribedBook(book(SOURCE_A, "/a", { notify: true, notifyLocked: true })), true);
  assert.equal(isSubscribedBook(book(SOURCE_A, "/a", { autoDownload: true })), false);
  assert.equal(isSubscribedBook(book(SOURCE_A, "/a", {})), false);
});

test("duplicate novel URLs across distinct 64-bit source IDs stay isolated", () => {
  const keys = subscribedNovelKeys([
    book(SOURCE_A, "/shared-slug", { notify: true }),
    book(SOURCE_B, "/shared-slug", { autoDownload: true }),
  ]);
  assert.equal(keys.has(updateNovelKey(SOURCE_A, "/shared-slug")), true);
  assert.equal(keys.has(updateNovelKey(SOURCE_B, "/shared-slug")), false);

  const entries = [
    entry(1, SOURCE_A, "/shared-slug", { novelTitle: "Alpha Copy" }),
    entry(2, SOURCE_B, "/shared-slug", { novelTitle: "Beta Copy" }),
  ];
  const filtered = filterUpdateEntries(entries, {
    unreadOnly: false,
    subscribedOnly: true,
    subscribedKeys: keys,
  });
  assert.deepEqual(filtered.map((e) => e.id), [1]);
  // Mark-all must only receive the visible filtered entry, never the filtered-out duplicate URL.
  assert.deepEqual(markableUnreadIds(filtered), [1]);
});

test("removed, non-favorite, hidden, and auto-only books are excluded from subscribed keys", () => {
  const keys = subscribedNovelKeys([
    book(SOURCE_A, "/visible-notify", { notify: true }),
    book(SOURCE_A, "/locked-only", { notifyLocked: true }),
    book(SOURCE_A, "/auto-only", { autoDownload: true }),
    book(SOURCE_A, "/removed-not-fav", { notify: true }, { favorite: false }),
    // Hidden-category books are omitted from state.library while locked; absent entries never match.
  ]);
  assert.deepEqual(
    [...keys].sort(),
    [updateNovelKey(SOURCE_A, "/locked-only"), updateNovelKey(SOURCE_A, "/visible-notify")].sort(),
  );

  const entries = [
    entry(10, SOURCE_A, "/visible-notify"),
    entry(11, SOURCE_A, "/locked-only", { locked: true }),
    entry(12, SOURCE_A, "/auto-only"),
    entry(13, SOURCE_A, "/removed-not-fav"),
    entry(14, SOURCE_C, "/hidden-book"),
  ];
  const filtered = filterUpdateEntries(entries, {
    unreadOnly: false,
    subscribedOnly: true,
    subscribedKeys: keys,
  });
  assert.deepEqual(filtered.map((e) => e.id), [10, 11]);
  // Locked chapter stays visible in subscribed feed, but mark-all only marks unlocked unread IDs.
  assert.deepEqual(markableUnreadIds(filtered), [10]);
});

test("unread and subscribed filters intersect before day grouping and never leak hidden IDs to mark-all", () => {
  const keys = subscribedNovelKeys([
    book(SOURCE_A, "/sub-1", { notify: true }),
    book(SOURCE_B, "/sub-2", { notifyLocked: true }),
  ]);
  const day1 = 1_700_100_000_000;
  const day2 = 1_700_000_000_000;
  const entries = [
    entry(1, SOURCE_A, "/sub-1", { foundAt: day1, read: true }),
    entry(2, SOURCE_A, "/sub-1", { foundAt: day1, read: false }),
    entry(3, SOURCE_A, "/unsub", { foundAt: day1, read: false }),
    entry(4, SOURCE_B, "/sub-2", { foundAt: day2, read: false, locked: true }),
    entry(5, SOURCE_B, "/sub-2", { foundAt: day2, read: false, locked: false }),
    entry(6, SOURCE_C, "/other", { foundAt: day2, read: false }),
  ];

  const both = filterUpdateEntries(entries, {
    unreadOnly: true,
    subscribedOnly: true,
    subscribedKeys: keys,
  });
  assert.deepEqual(both.map((e) => e.id), [2, 4, 5]);
  assert.deepEqual(markableUnreadIds(both), [2, 5]);

  const grouped = groupUpdatesByDay(both, (ts) => (ts === day1 ? "Today" : "Yesterday"));
  assert.equal(grouped.length, 2);
  assert.equal(grouped[0].label, "Today");
  assert.deepEqual(grouped[0].groups.map((g) => [g.key, g.entries.map((e) => e.id)]), [
    [updateNovelKey(SOURCE_A, "/sub-1"), [2]],
  ]);
  assert.equal(grouped[1].label, "Yesterday");
  assert.deepEqual(grouped[1].groups.map((g) => [g.key, g.entries.map((e) => e.id)]), [
    [updateNovelKey(SOURCE_B, "/sub-2"), [4, 5]],
  ]);
});

test("zero matches and disappearance of the last subscription reset cleanly", () => {
  const keys = subscribedNovelKeys([book(SOURCE_A, "/quiet-book", { notify: true })]);
  const entries = [entry(1, SOURCE_B, "/noisy-unsub", { read: false })];
  const zero = filterUpdateEntries(entries, {
    unreadOnly: false,
    subscribedOnly: true,
    subscribedKeys: keys,
  });
  assert.deepEqual(zero, []);
  assert.deepEqual(markableUnreadIds(zero), []);
  assert.equal(resolveSubscribedFilter(true, keys.size), true);

  // When the last subscribed book turns off notifications or disappears, reset immediately.
  assert.equal(resolveSubscribedFilter(true, 0), false);
  assert.equal(resolveSubscribedFilter(false, 2), false);
});

test("UpdatesView renders the Notifications on filter chip only when subscribed books exist and preserves refresh and Issues", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, ws: false, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { UpdatesView } = await server.ssrLoadModule("/src/views/UpdatesView.tsx");
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");

  const render = (overrides = {}) => {
    const state = {
      view: "UPDATES",
      busy: false,
      offline: false,
      library: [],
      updates: [entry(1, SOURCE_A, "/a", { novelTitle: "Subscribed Novel" })],
      updateIssues: [],
      libraryUpdate: null,
      lastLibraryUpdate: null,
      ...overrides,
    };
    return renderToStaticMarkup(
      h(I18nProvider, null, h(UiProviders, null, h(UpdatesView, { state, coverBaseUrl: null }))),
    );
  };

  // No subscribed books (only autoDownload): chip is hidden, Unread chip stays.
  const noSubs = render({ library: [book(SOURCE_A, "/a", { autoDownload: true })] });
  assert.ok(noSubs.includes("Unread"));
  assert.ok(!noSubs.includes("Notifications on"));

  // With a subscribed book and an ongoing refresh: both chips render and default to All (aria-pressed="false").
  const withSubDuringRefresh = render({
    library: [book(SOURCE_A, "/a", { notifyLocked: true })],
    libraryUpdate: { done: 2, total: 10, current: "Subscribed Novel", categoryId: null, downloading: false },
    updateIssues: [
      {
        sourceId: SOURCE_B,
        novelUrl: "/broken",
        novelTitle: "Broken Novel",
        severity: "ERROR",
        message: "Timed out",
        listKept: true,
        occurredAt: 1_700_000_000_000,
        retrying: false,
      },
    ],
  });
  assert.ok(withSubDuringRefresh.includes("Unread"));
  assert.ok(withSubDuringRefresh.includes("Notifications on"));
  assert.ok(withSubDuringRefresh.includes("Issues"));
  assert.ok(withSubDuringRefresh.includes("Subscribed Novel"));
  assert.match(withSubDuringRefresh, /aria-pressed="false"[^>]*>Notifications on</);
});
