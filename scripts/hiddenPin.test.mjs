import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { en } from "../src/i18n/en.ts";
import { LOCALES } from "../src/i18n/locales.ts";
import { ANY_PIN, NEW_PIN } from "../src/utils/system.ts";

const catalog = (code) => JSON.parse(readFileSync(new URL(`../src/i18n/locales/${code}.json`, import.meta.url), "utf8"));
const source = (path) => readFileSync(new URL(`../src/${path}`, import.meta.url), "utf8");

test("a new PIN is 4 to 8 ASCII digits, as reading-core's HiddenPin takes", () => {
  for (const pin of ["0000", "2468", "12345678"]) assert.ok(NEW_PIN.test(pin), pin);
  for (const pin of ["", "123", "123456789", "12a4", " 1234", "١٢٣٤", "１２３４"]) assert.ok(!NEW_PIN.test(pin), pin);
});

test("a PIN from before synced PINs (up to 12 digits) still unlocks", () => {
  for (const pin of ["2468", "123456", "123456789012"]) assert.ok(ANY_PIN.test(pin), pin);
  for (const pin of ["123", "1234567890123", "12a4"]) assert.ok(!ANY_PIN.test(pin), pin);
});

test("removing the PIN says hidden shelves stay hidden, in every language", () => {
  assert.match(en["hidden.removePinMessage"], /stay hidden/);
  assert.match(en["hidden.pinRemoved"], /stay hidden/);
  assert.doesNotMatch(en["hidden.removePin"], /unhide/i);
  const keys = ["hidden.pinRange", "hidden.pinTitle", "hidden.pinSyncedHint", "hidden.pinForgotSynced", "hidden.biometricLockedHint", "hidden.noPinHint",
    "hidden.changePin", "hidden.savePin", "hidden.removePin", "hidden.removePinTitle", "hidden.removePinMessage",
    "hidden.pinChanged", "hidden.pinRemoved", "library.pinDigits", "library.pinCreateHint", "library.pinCreateHintSynced", "library.pinPlaceholder"];
  for (const { code } of LOCALES.filter((l) => l.code !== "en")) {
    const strings = catalog(code);
    for (const key of keys) assert.ok(strings[key]?.trim(), `${code} ${key}`);
    for (const key of ["hidden.pinRange", "library.pinDigits", "library.pinCreateHint", "library.pinCreateHintSynced", "library.pinPlaceholder"]) {
      assert.match(strings[key], /4/, `${code} ${key}`);
      assert.doesNotMatch(strings[key], /12/, `${code} ${key}`);
    }
    for (const key of ["library.pinCreateHintSynced", "hidden.pinForgotSynced"]) {
      assert.ok(strings[key].includes("{site}"), `${code} ${key}`);
    }
  }
  for (const key of ["hidden.pinRange", "library.pinDigits", "library.pinCreateHint", "library.pinCreateHintSynced", "library.pinPlaceholder"]) {
    assert.doesNotMatch(en[key], /6|12/, key);
  }
  assert.equal(en["library.pinCreateHint"], "Choose 4–8 digits and confirm it. If you forget it, it can't be recovered.");
  assert.equal(en["library.pinCreateHintSynced"], "Choose 4–8 digits and confirm it. If you forget it, you can remove it on {site}.");
  assert.equal(en["hidden.pinForgotSynced"], "If you forget it, you can remove it on {site}.");
});

test("the PIN forms take 4 to 8 digits for a new PIN, offer change and removal, and show cloud recovery when signed in", () => {
  const shelves = source("components/HiddenShelves.tsx");
  const library = source("views/LibraryView.tsx");
  assert.doesNotMatch(shelves + library, /\{6,12\}|length < 6/);
  assert.match(shelves, /"changeHiddenShelfPin"/);
  assert.match(shelves, /"removeHiddenShelfPin"/);
  assert.match(shelves, /canRecoverPinInCloud/);
  assert.match(shelves, /PinRecoveryHint/);
  assert.match(shelves, /cloud\.grimoireapp\.org/);
  assert.match(shelves, /openExternalUrl\(CLOUD_URL\)/);
  assert.match(library, /canRecoverPinInCloud\(state\.cloud, state\.hiddenShelfPinSynced, "create"\)/);
  assert.match(library, /canRecoverPinInCloud\(state\.cloud, state\.hiddenShelfPinSynced, "unlock"\)/);
  assert.match(source("components/SystemSettings.tsx"), /<HiddenPinSettings state=\{state\} onUnlock=\{shelves\.toggle\} \/>/);
});

test("cloud PIN recovery guidance is shown only when sync is active and (on unlock) the PIN is synced", async (t) => {
  const { createServer } = await import("vite");
  const server = await createServer({ server: { middlewareMode: true, hmr: false, watch: null } });
  t.after(() => server.close());
  const { canRecoverPinInCloud } = await server.ssrLoadModule("/src/components/HiddenShelves.tsx");

  const active = { email: "reader@example.org", syncStatus: "synced" };
  assert.equal(canRecoverPinInCloud(undefined, true, "create"), false);
  assert.equal(canRecoverPinInCloud(undefined, true, "unlock"), false);
  assert.equal(canRecoverPinInCloud({ syncStatus: "off" }, true, "create"), false);
  assert.equal(canRecoverPinInCloud({ ...active, syncStatus: "off" }, true, "create"), false);
  assert.equal(canRecoverPinInCloud({ ...active, syncStatus: "off" }, true, "unlock"), false);
  assert.equal(canRecoverPinInCloud({ ...active, accountMismatch: { id: "a", novels: 1, importedBooks: 0 } }, true, "create"), false);
  assert.equal(canRecoverPinInCloud({ ...active, accountMismatch: { id: "a", novels: 1, importedBooks: 0 } }, true, "unlock"), false);
  // Creating a new 4–8 digit PIN while signed in with active sync is always synced.
  assert.equal(canRecoverPinInCloud(active, false, "create"), true);
  // Unlocking only offers cloud recovery when the configured PIN is in synced format (not a legacy local-only PIN).
  assert.equal(canRecoverPinInCloud(active, false, "unlock"), false);
  assert.equal(canRecoverPinInCloud(active, undefined, "unlock"), false);
  assert.equal(canRecoverPinInCloud(active, true, "unlock"), true);
});

test("Library toolbar shows a dedicated lock/unlock padlock button whenever hidden categories are active", async (t) => {
  const { createElement: h } = await import("react");
  const { renderToStaticMarkup } = await import("react-dom/server");
  const { createServer } = await import("vite");
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { LibraryView } = await server.ssrLoadModule("/src/views/LibraryView.tsx");
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");

  const baseState = {
    view: "LIBRARY",
    busy: false,
    offline: false,
    sources: [],
    library: [],
    categories: [{ id: 1, name: "Secret", sortOrder: 0, isDefault: false, isHidden: true }],
    hasHiddenShelves: true,
    hasHiddenShelfPin: true,
    hiddenShelvesUnlocked: false,
    updates: [],
    updateIssues: [],
    history: [],
    extensionRows: [],
    globalSearch: { query: "", pending: 0, skipped: 0, languages: [], results: [] },
  };
  const renderLibrary = (state, hiddenShelves) =>
    renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null, h(LibraryView, { state, hiddenShelves }))));

  const lockedHtml = renderLibrary(baseState, { available: true, unlocked: false, toggle: () => {} });
  assert.match(lockedHtml, /data-hidden-lock="locked"/);
  assert.match(lockedHtml, /aria-label="Unlock hidden categories"/);

  const unlockedHtml = renderLibrary(
    { ...baseState, hiddenShelvesUnlocked: true },
    { available: true, unlocked: true, toggle: () => {} },
  );
  assert.match(unlockedHtml, /data-hidden-lock="unlocked"/);
  assert.match(unlockedHtml, /aria-label="Lock hidden categories"/);

  const noneHtml = renderLibrary(
    { ...baseState, hasHiddenShelves: false, hasHiddenShelfPin: false, categories: [] },
    { available: false, unlocked: false, toggle: () => {} },
  );
  assert.doesNotMatch(noneHtml, /data-hidden-lock=/);
});
