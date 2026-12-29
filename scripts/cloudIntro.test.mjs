import assert from "node:assert/strict";
import { currentHooks, mount, reactShim } from "./componentHarness.mjs";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { en } from "../src/i18n/en.ts";
import { placeholdersOf, formatMessage } from "../src/i18n/format.ts";
import { LOCALES } from "../src/i18n/locales.ts";
import {
  BLOCKING_OVERLAY_SELECTOR,
  CLOUD_INTRO_SETTLE_MS,
  cloudAccountGate,
  hasBlockingOverlay,
  isReadAloudBlocking,
  shouldDeferCloudIntroSession,
  shouldShowCloudIntro,
} from "../src/utils/cloudIntroPolicy.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
const readJson = (path) => JSON.parse(read(path));

const ELIGIBLE = {
  cloudAvailable: true,
  cloudLoading: false,
  signedIn: false,
  signingIn: false,
  restoreFailed: false,
  alreadySeen: false,
  welcomeActiveOrShown: false,
  isOnLandingScreen: true,
  leftLandingBeforeShow: false,
  deferredThisSession: false,
  launchedQuietly: true,
  online: true,
  tourActive: false,
  otherModalOpen: false,
  errorVisible: false,
  readAloudActive: false,
};

test("shouldShowCloudIntro allows a quiet, online, settled signed-out start on Library", () => {
  assert.equal(CLOUD_INTRO_SETTLE_MS, 1200);
  assert.equal(shouldShowCloudIntro(ELIGIBLE), true);
});

test("shouldShowCloudIntro blocks every gating exclusion without exception", () => {
  const blockedCases = [
    ["cloud feature unavailable", { cloudAvailable: false }],
    ["pending cloud auth load", { cloudLoading: true }],
    ["already signed in", { signedIn: true }],
    ["sign-in already in flight", { signingIn: true }],
    ["session restore failed", { restoreFailed: true }],
    ["already shown on this device", { alreadySeen: true }],
    ["welcome setup open or shown this session", { welcomeActiveOrShown: true }],
    ["not on landing screen (e.g. Reader, Book, Settings)", { isOnLandingScreen: false }],
    ["navigated away from landing before settle", { leftLandingBeforeShow: true }],
    ["deferred for this session after an earlier blocker", { deferredThisSession: true }],
    ["launched via deep link or file argument", { launchedQuietly: false }],
    ["offline mode or browser offline", { online: false }],
    ["guided tour active or queued", { tourActive: true }],
    ["another dialog, PIN prompt, migration, or overlay open", { otherModalOpen: true }],
    ["error banner, crash screen, or browser challenge visible", { errorVisible: true }],
    ["read-aloud playback active", { readAloudActive: true }],
  ];
  for (const [label, patch] of blockedCases) {
    assert.equal(shouldShowCloudIntro({ ...ELIGIBLE, ...patch }), false, `expected blocked: ${label}`);
  }
});

test("shouldDeferCloudIntroSession latches every blocker once settled without deferring during initial load", () => {
  // Never defer before startup auth and launch quietness have settled.
  assert.equal(shouldDeferCloudIntroSession({ ...ELIGIBLE, cloudLoading: true }, false), false);
  assert.equal(shouldDeferCloudIntroSession({ ...ELIGIBLE, launchedQuietly: false }, false), false);
  assert.equal(shouldDeferCloudIntroSession(ELIGIBLE, true), false);

  // Once settled, any blocker defers the popup for the rest of this session so clearing it mid-session never pops it up.
  for (const [label, patch] of [
    ["started offline", { online: false }],
    ["started signed in (later expires)", { signedIn: true }],
    ["started with open modal / shortcuts / preview", { otherModalOpen: true }],
    ["started with guided tour", { tourActive: true }],
    ["started with error banner", { errorVisible: true }],
    ["started with read-aloud active", { readAloudActive: true }],
    ["session restore failed", { restoreFailed: true }],
  ]) {
    assert.equal(shouldDeferCloudIntroSession({ ...ELIGIBLE, ...patch }, true), true, `expected defer: ${label}`);
  }
});

test("cloudAccountGate distinguishes unavailable, loading, signed-in, signing-in, restore failure, and settled signed-out", () => {
  assert.deepEqual(cloudAccountGate(undefined), {
    cloudAvailable: false,
    cloudLoading: false,
    signedIn: false,
    signingIn: false,
    restoreFailed: false,
  });
  assert.equal(cloudAccountGate({ loading: true, signingIn: false, syncStatus: "off" }).cloudLoading, true);
  assert.equal(cloudAccountGate({ email: "reader@example.org", loading: false, signingIn: false, syncStatus: "synced" }).signedIn, true);
  assert.equal(cloudAccountGate({ loading: false, signingIn: true, syncStatus: "off" }).signingIn, true);
  assert.equal(cloudAccountGate({ loading: false, signingIn: false, error: "restore", syncStatus: "off" }).restoreFailed, true);
  assert.equal(cloudAccountGate({ loading: false, signingIn: false, error: "clear", syncStatus: "off" }).restoreFailed, true);

  assert.equal(cloudAccountGate({ error: "disconnected", syncStatus: "off" }).restoreFailed, true);
  const settled = cloudAccountGate({ loading: false, signingIn: false, syncStatus: "off" });
  assert.deepEqual(settled, {
    cloudAvailable: true,
    cloudLoading: false,
    signedIn: false,
    signingIn: false,
    restoreFailed: false,
  });
  assert.equal(shouldShowCloudIntro({ ...ELIGIBLE, ...settled }), true);
});

test("isReadAloudBlocking only blocks active playback or loading", () => {
  assert.equal(isReadAloudBlocking("playing"), true);
  assert.equal(isReadAloudBlocking("loading"), true);
  assert.equal(isReadAloudBlocking("paused"), false);
  assert.equal(isReadAloudBlocking("idle"), false);
  assert.equal(isReadAloudBlocking(undefined), false);
});

test("hasBlockingOverlay catches dialogs, menus, popovers, and tours while ignoring CloudIntroDialog itself", () => {
  const selfNode = { closest: (sel) => (sel === "[data-cloud-intro]" ? {} : null) };
  const otherNode = { closest: () => null };
  assert.equal(hasBlockingOverlay(null), false);
  assert.equal(hasBlockingOverlay({ querySelectorAll: () => [] }), false);
  assert.equal(hasBlockingOverlay({ querySelectorAll: () => [selfNode] }), false);
  assert.equal(hasBlockingOverlay({ querySelectorAll: () => [selfNode, otherNode] }), true);
  for (const selector of ['[role="dialog"]', '[role="alertdialog"]', '[data-slot="popover-content"]', "[data-guided-tour]"]) {
    assert.ok(BLOCKING_OVERLAY_SELECTOR.includes(selector), `missing ${selector}`);
  }
});

test("cloudIntroSeen is strictly device-local and excluded from backups and cloud sync", () => {
  const prefsSrc = read("src/utils/desktopPrefs.ts");
  assert.match(prefsSrc, /\bcloudIntroSeen:\s*boolean;/);
  assert.match(prefsSrc, /\bcloudIntroSeen:\s*false,/);
  assert.match(prefsSrc, /\bcloudIntroSeen:\s*rec\.cloudIntroSeen === true,/);
  assert.doesNotMatch(read("sidecar/src/main/kotlin/io/grimoire/desktop/DesktopBackup.kt"), /cloudIntroSeen|cloud_intro/i);
  assert.doesNotMatch(read("sidecar/src/main/kotlin/io/grimoire/desktop/DesktopSync.kt"), /cloudIntroSeen|cloud_intro/i);
});

test("AppShell wires quiet-launch gating, shown-on-mount persistence, Escape/backdrop dismiss, and cancelled sign-in never re-shows", () => {
  const app = read("src/App.tsx");
  const dialog = read("src/components/CloudIntroDialog.tsx");
  // The upgrade dialog counts when mounted, never before gating passes.
  assert.match(dialog, /onShown\?\.\(\)/);
  assert.match(app, /onShown=\{handleCloudIntroShown\}/);
  assert.match(app, /const handleCloudIntroShown = useCallback\(\(\) => \{\s*updateDesktopPrefs\(\{ cloudIntroSeen: true \}\);/);
  // Dismiss via Not now, Escape, or backdrop click all route through onOpenChange -> onDismiss and lock session.
  assert.match(dialog, /<DialogPrimitive\.Root open onOpenChange=\{\(open\) => !open && onDismiss\(\)\}>/);
  assert.match(app, /const handleCloudIntroDismiss = useCallback\(\(\) => \{\s*cloudIntroDecidedRef\.current = true;\s*setCloudIntroVisible\(false\);/);
  // Clicking Sign in starts real Grimoire Cloud sign-in, closes dialog, locks session, and never reopens on cancel/failure.
  assert.match(app, /const handleCloudIntroSignIn = useCallback\(\(\) => \{\s*cloudIntroDecidedRef\.current = true;\s*setCloudIntroVisible\(false\);/);
  assert.match(app, /rpc\("startCloudSignIn"\)/);
  assert.match(app, /!state\.offline && navigatorOnline/);
  assert.match(app, /invoke<boolean>\("is_quiet_launch"\)/);
  assert.match(app, /listen\("launch-interrupted"/);
  assert.match(app, /setWelcomeShownThisSession\(true\)/);
  assert.match(app, /shouldDeferCloudIntroSession\(/);
  assert.match(app, /setCloudIntroDeferred\(true\)/);
  assert.match(app, /state\.view === "LIBRARY"/);
});

test("CloudIntroIllustration renders theme-tokenized SVG with zero hardcoded hex colors and reduced-motion support", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { CloudIntroIllustration } = await server.ssrLoadModule("/src/components/CloudIntroIllustration.tsx");
  const { CloudIntroContent, CloudIntroDialog } = await server.ssrLoadModule("/src/components/CloudIntroDialog.tsx");
  const { Dialog } = await server.ssrLoadModule("/src/components/ui/dialog.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n/index.tsx");
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");

  const svgHtml = renderToStaticMarkup(h(CloudIntroIllustration));
  assert.match(svgHtml, /<svg\b/);
  assert.match(svgHtml, /class="cloud-intro-ghost"/);
  assert.match(svgHtml, /stroke-dasharray="4\.5 5"/);
  assert.match(svgHtml, /var\(--accent\)/);
  assert.match(svgHtml, /var\(--ci-ghost-fill\)/);
  assert.doesNotMatch(svgHtml, /#[0-9a-fA-F]{3,8}\b|rgb\(/, "SVG must use theme CSS variables, not hardcoded colors");

  const staticHtml = renderToStaticMarkup(h(CloudIntroIllustration, { reducedMotion: true }));
  assert.match(staticHtml, /cloud-intro-static/);
  assert.match(staticHtml, /data-reduced-motion="true"/);

  // Check CSS disables all continuous animations cleanly under prefers-reduced-motion.
  const css = read("src/index.css");
  const reduceBlock = css.slice(css.lastIndexOf("@media (prefers-reduced-motion: reduce)"));
  for (const cls of [".cloud-intro-ghost", ".cloud-intro-star", ".cloud-intro-star-delayed"]) {
    assert.ok(reduceBlock.includes(cls), `${cls} must be stopped in @media (prefers-reduced-motion: reduce)`);
  }

  // Check CloudIntroDialog uses logical sides (RTL-safe) and no hardcoded colors.
  const dialogSrc = read("src/components/CloudIntroDialog.tsx");
  const physical = [...dialogSrc.matchAll(/(?<![\w-])-?(?:ml|mr|pl|pr|left|right|border-l|border-r)-(?!1\/2)[\w[]/g)];
  assert.deepEqual(physical.map((m) => m[0]), [], "CloudIntroDialog must use RTL-safe logical utilities");
  assert.doesNotMatch(dialogSrc, /#[0-9a-fA-F]{3,8}\b/);

  // Render full dialog inner content and verify approved copy, buttons, and Desktop menu path.
  const contentHtml = renderToStaticMarkup(
    h(
      I18nProvider,
      null,
      h(UiProviders, null, h(Dialog, { open: true }, h(CloudIntroContent, { onSignIn: () => {}, onDismiss: () => {} }))),
    ),
  );
  assert.ok(contentHtml.includes("Pick up where you left off"));
  assert.ok(contentHtml.includes("Grimoire Cloud keeps your reading in sync on all your devices."));
  assert.ok(contentHtml.includes("Your reading place and read chapters follow you"));
  assert.ok(contentHtml.includes("Your library, categories, and ratings stay in sync"));
  assert.ok(contentHtml.includes("Keep EPUB and TXT books in your Book Locker"));
  assert.ok(contentHtml.includes(">Sign in<"));
  assert.ok(contentHtml.includes(">Not now<"));
  assert.ok(contentHtml.includes("Find this anytime in Settings › Account &amp; sync"));

  // Verify dialog wrapper renders cleanly in SSR.
  const mounted = renderToStaticMarkup(
    h(I18nProvider, null, h(UiProviders, null, h(CloudIntroDialog, { onSignIn: () => {}, onDismiss: () => {} }))),
  );
  assert.equal(typeof mounted, "string");
});

test("all 7 CloudIntro strings are translated across all 19 locales with Desktop menu paths", () => {
  const keys = [
    "cloud.introTitle",
    "cloud.introSubtitle",
    "cloud.introBenefitPlace",
    "cloud.introBenefitLibrary",
    "cloud.introBenefitLocker",
    "cloud.introNotNow",
    "cloud.introFindLater",
  ];
  assert.equal(en["cloud.introTitle"], "Pick up where you left off");
  assert.equal(en["cloud.introSubtitle"], "Grimoire Cloud keeps your reading in sync on all your devices.");
  assert.equal(en["cloud.introBenefitPlace"], "Your reading place and read chapters follow you");
  assert.equal(en["cloud.introBenefitLibrary"], "Your library, categories, and ratings stay in sync");
  assert.equal(en["cloud.introBenefitLocker"], "Keep EPUB and TXT books in your Book Locker");
  assert.equal(en["cloud.introNotNow"], "Not now");
  assert.equal(
    formatMessage(en["cloud.introFindLater"], { settings: en["settings.title"], account: en["cloud.title"] }, "en"),
    "Find this anytime in Settings › Account & sync",
  );

  const androidMap = readJson("src/i18n/sources/android-map.json");
  for (const shared of keys.slice(0, 6).filter((key) => key !== "cloud.introBenefitLocker")) {
    assert.ok(shared in androidMap, `${shared} should be mapped in android-map.json`);
  }
  assert.ok(!("cloud.introFindLater" in androidMap), "cloud.introFindLater is Desktop-specific (2 segments)");

  for (const { code, htmlLang } of LOCALES) {
    const catalog = code === "en" ? en : readJson(`src/i18n/locales/${code}.json`);
    for (const key of keys) {
      assert.equal(typeof catalog[key], "string", `${code} missing ${key}`);
      assert.ok(catalog[key].trim().length > 0, `${code} empty ${key}`);
      assert.deepEqual(placeholdersOf(catalog[key]), placeholdersOf(en[key]), `${code} ${key} placeholders`);
    }
    const renderedPath = formatMessage(
      catalog["cloud.introFindLater"],
      { settings: catalog["settings.title"], account: catalog["cloud.title"] },
      htmlLang,
    );
    const sep = code === "ar" ? " ‹ " : " › ";
    assert.ok(
      renderedPath.includes(`${catalog["settings.title"]}${sep}${catalog["cloud.title"]}`),
      `${code} find-later path should include localized Settings and Account & sync: ${renderedPath}`,
    );
    if (code !== "en") {
      const desktopOnly = readJson(`src/i18n/sources/desktop/${code}.json`);
      assert.equal(desktopOnly["cloud.introBenefitLocker"], catalog["cloud.introBenefitLocker"]);
      assert.equal(desktopOnly["cloud.introFindLater"], catalog["cloud.introFindLater"], `${code} sources/desktop mismatch`);
    }
  }
});

test("an upgrade can mount the one-time dialog, but a Welcome offer suppresses it across launches", async (t) => {
  const app = read("src/App.tsx");
  assert.match(app, /onOfferShown=\{handleCloudIntroShown\}/);
  assert.match(app, /welcomeShownThisSession \|\| \(state.library.length === 0 && state.history.length === 0\)/);
  globalThis.__componentTestHooks = currentHooks;
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true }, plugins: [reactShim],
  });
  t.after(async () => { await server.close(); delete globalThis.__componentTestHooks; });
  const { CloudIntroDialog } = await server.ssrLoadModule("/src/components/CloudIntroDialog.tsx");
  for (const offered of [true, false]) {
    let shown = 0, dismissed = 0;
    const props = () => ({ onShown: () => shown++, onDismiss: () => dismissed++ });
    if (shouldShowCloudIntro({ ...ELIGIBLE, alreadySeen: offered })) {
      const dialog = mount(CloudIntroDialog, props());
      dialog.render(props()).props.onOpenChange(false);
      dialog.unmount();
    }
    assert.equal(shown, offered ? 0 : 1);
    assert.equal(dismissed, shown);
    assert.equal(shouldShowCloudIntro({ ...ELIGIBLE, alreadySeen: offered || shown > 0 }), false);
  }
});

test("What syncs and History render the account scope and remote opens alongside local chapters", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null }, optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { CloudAccountSection } = await server.ssrLoadModule("/src/components/CloudAccountSection.tsx");
  const { HistoryView } = await server.ssrLoadModule("/src/views/HistoryView.tsx");
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const render = (component, props) => renderToStaticMarkup(h(UiProviders, null, h(component, props)));
  for (const email of [undefined, "reader@example.org"]) {
    const html = render(CloudAccountSection, {
      account: { email, syncStatus: "off", extensionSyncAvailable: !!email, syncExtensionsEnabled: true }, offline: false,
    });
    const privacy = "Full repository addresses are saved to your account. Keep this off if an address is secret.";
    assert.equal(html.includes(privacy), Boolean(email));
    assert.equal(html.includes("Repositories and extensions"), Boolean(email));
    for (const word of ["What syncs", "categories and ratings", "PIN", "reading position", "last chapter", "Book Locker"]) {
      assert.ok(html.includes(word), word);
    }
    assert.equal(html.includes("Public extension repositories and installed extensions (each device asks before trusting or installing)"), Boolean(email));
    assert.doesNotMatch(html, /Grimoire Cloud can now sync/);
  }
  for (const available of [undefined, true, false]) {
    const html = render(CloudAccountSection, {
      account: { email: "reader@example.org", syncStatus: "synced", extensionSyncAvailable: available,
        syncExtensionsEnabled: true, extensionSyncUpgradePrompt: true }, offline: false,
    });
    for (const message of ["Repositories and extensions", "Full repository addresses", "Public extension repositories"]) {
      assert.equal(html.includes(message), !!available, message);
    }
  }
  const { ExtensionSyncOffersCard } = await server.ssrLoadModule("/src/components/ExtensionSyncOffers.tsx");
  const custom = { name: "Official", host: "community.example", alreadyEnrolled: true, repoId: "community",
    extensions: [{ name: "Sample", lang: "en", pkg: "sample.app" }] };
  const official = { ...custom, repoId: "official", official: true, host: undefined };
  for (const offers of [[custom], [custom, official], [official]]) {
    const html = render(ExtensionSyncOffersCard, { sync: { offers, hiddenCount: 0 }, coverBaseUrl: null });
    assert.equal(html.includes("community.example"), offers.includes(custom));
    assert.equal(html.includes("lucide-badge-check"), offers.includes(official));
  }
  const { extensionOffersLocked } = await server.ssrLoadModule("/src/utils/extensionFilters.ts");
  const note = "Offers show after you unlock hidden categories.";
  for (const [hasHiddenShelves, hiddenShelfPinConfigured, hiddenShelvesUnlocked, locked] of [
    [false, false, false, false], [true, false, false, true], [false, true, false, true],
    [true, true, false, true], [true, true, true, false],
  ]) {
    const offersLocked = extensionOffersLocked({ hasHiddenShelves, hiddenShelfPinConfigured, hiddenShelvesUnlocked });
    for (const syncExtensionsEnabled of [true, false]) {
      const html = render(CloudAccountSection, {
        account: { email: "reader@example.org", syncStatus: "synced", extensionSyncAvailable: true, syncExtensionsEnabled },
        offline: false, offersLocked,
      });
      assert.equal(html.includes(note), locked);
    }
  }
  const alone = render(ExtensionSyncOffersCard, { sync: { offers: [], hiddenCount: 0, unavailableOnDesktopCount: 1 } });
  assert.match(alone, /Some other extensions have no Desktop version/);
  assert.doesNotMatch(alone, /Dismissed offers|<button/);
  assert.ok(!alone.includes(note));
  const icon = "https://catalog.example.org/icon.png";
  const offered = { ...official, extensions: [{ ...official.extensions[0], iconUrl: icon }] };
  const card = render(ExtensionSyncOffersCard, { sync: { offers: [offered], hiddenCount: 1 }, coverBaseUrl: "https://proxy.example.org" });
  assert.ok(card.includes("https://proxy.example.org/cover?url=" + encodeURIComponent(icon)));
  assert.ok(card.includes("Dismissed offers (1)"));
  assert.ok(!card.includes(note));
  const history = [-1, 2].map((id) => ({
    id, novelTitle: "Story", sourceId: "1", novelUrl: "/n", chapterUrl: String(id),
    chapterTitle: id < 0 ? "On phone" : "On desktop", openedAtMillis: Date.now() - (id < 0 ? 0 : 86400000),
  }));
  const html = render(HistoryView, { state: { history, historyRecording: true, library: [], sources: [], knownSourceNames: {} }, coverBaseUrl: null });
  assert.match(html, /Today.*On phone.*Yesterday.*On desktop/s);
  assert.match(html, /Pause reading &amp; browsing history/);
});

test("upgrade dismissals share Keep off and native close waits for the bound prompt", () => {
  const modal = read("src/components/ModalDialog.tsx");
  assert.match(modal, /onOpenChange=\{\(open\) => !open && onClose\(\)\}/);
  assert.match(modal, /e.key !== "Escape"[\s\S]*onClose\(\)/);
  assert.match(read("src/components/ExtensionSyncUpgradeDialog.tsx"), /onClose=\{onKeepOff\}/);
  assert.match(read("src/App.tsx"), /onKeepOff=.*answerExtensionSyncUpgrade.*enabled: false/);
  const native = read("src-tauri/src/closing.rs");
  assert.match(native, /fn close_window[\s\S]*dismiss_prompt\(&app\).await;[\s\S]*tray::hide/);
  assert.match(native, /pub fn quit[\s\S]*dismiss_prompt\(&app\).await;[\s\S]*finish_quit/);
});
