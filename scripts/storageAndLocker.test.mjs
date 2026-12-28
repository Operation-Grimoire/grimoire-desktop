import assert from "node:assert/strict";
import { test } from "node:test";
import { readFileSync } from "node:fs";
import { createServer } from "vite";
import { currentHooks, find, mount, reactShim, textOf } from "./componentHarness.mjs";
import { en } from "../src/i18n/en.ts";
import { LOCALES } from "../src/i18n/locales.ts";
import { GUIDED_TOURS } from "../src/utils/guidedTours.ts";

test("the existing quick tour Settings step and storage controls are localized", () => {
  const steps = GUIDED_TOURS.find((tour) => tour.id === "welcome").steps;
  assert.equal(steps.length, 7);
  const key = steps.find((step) => step.target === "nav-settings").body;
  for (const { code } of LOCALES) {
    const strings = code === "en" ? en : JSON.parse(readFileSync(new URL(`../src/i18n/locales/${code}.json`, import.meta.url)));
    assert.match(strings[key], /Grimoire Cloud/);
    assert.ok(strings[key].includes(strings["cloud.title"]), code);
    for (const name of ["settings.importedBooks", "settings.otherData", "bookLocker.manageFiles"]) {
      assert.ok(strings[name]?.trim(), `${code} ${name}`);
    }
  }
});

test("local storage accounts for originals and other files, and management opens only for a visible locker", async (t) => {
  const calls = [];
  const info = {
    databaseBytes: 1840 * 1024, importedBooksBytes: 392 * 1024, extensionsBytes: 0, coverCacheBytes: 0,
    otherBytes: 0, totalBytes: 2232 * 1024, dataDir: "GrimoireDesktop",
  };
  globalThis.__componentTestHooks = currentHooks;
  globalThis.window = {
    addEventListener() {}, removeEventListener() {},
    __TAURI_INTERNALS__: {
      metadata: { currentWindow: { label: "main" } },
      async invoke(cmd, args) {
        if (cmd === "get_storage_info") return info;
        calls.push([cmd, args]);
      },
    },
  };
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true }, plugins: [reactShim],
  });
  t.after(async () => {
    await server.close();
    delete globalThis.__componentTestHooks;
    delete globalThis.window;
  });
  const { DataStorageSection } = await server.ssrLoadModule("/src/views/SettingsView.tsx");
  const storage = mount(DataStorageSection, {});
  await new Promise((resolve) => setImmediate(resolve));
  const tree = storage.render();
  const size = (label) => textOf(find(tree, (n) => n.props?.title === label));
  assert.equal(size("Library"), "1.8 MB");
  assert.equal(size("Imported books"), "392 KB");
  assert.equal(size("Local storage used"), "2.2 MB");
  assert.equal(size("Other data"), "");
  info.otherBytes = 17;
  info.totalBytes += 17;
  const updated = storage.render();
  const exact = (label) => find(find(updated, (n) => n.props?.title === label), (n) => n.type === "bdi").props.title;
  assert.equal(exact("Other data"), "17 B");
  assert.equal(exact("Local storage used"), "2,285,585 B");
  storage.unmount();

  const { CloudAccountSection } = await server.ssrLoadModule("/src/components/CloudAccountSection.tsx");
  const component = mount(CloudAccountSection, { account: { syncStatus: "off" }, offline: false });
  const bookLocker = { enabled: true, bookBytes: 0, limitBytes: 500000000, files: {} };
  const link = (email, locker) => {
    const account = { email, bookLocker: locker, syncStatus: "synced" };
    const row = find(component.render({ account, offline: false }), (n) => n.props?.title === "Book Locker");
    return find(row?.props?.subtitle, (n) => n.type === "button");
  };
  assert.equal(link(undefined, bookLocker), null);
  assert.equal(link("reader@example.org", { ...bookLocker, enabled: false }), null);
  assert.equal(link("reader@example.org", undefined), null);
  const manage = link("reader@example.org", bookLocker);
  assert.equal(textOf(manage), "Manage Book Locker files");
  manage.props.onClick();
  assert.deepEqual(calls, [["open_external_url", { url: "https://cloud.grimoireapp.org/account" }]]);
  component.unmount();
});
