import assert from "node:assert/strict";
import { test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";

test("Extensions only badges available updates in both sidebar layouts", async (t) => {
  const server = await createServer({ server: { middlewareMode: true, hmr: false, watch: null } });
  t.after(() => server.close());
  const { Sidebar } = await server.ssrLoadModule("/src/components/Sidebar.tsx");
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");

  function row(updates, compact = false) {
    const state = {
      updates: [], updateIssues: [], library: [], history: [],
      globalSearch: { query: "", pending: 0, skipped: 0, languages: [], results: [] },
      extensionRows: Array.from({ length: 11 }, (_, i) => ({ status: i < updates ? "UPDATE" : "INSTALLED" })),
    };
    const html = renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null,
      h(Sidebar, { state, compact, appUpdate: {}, activeSection: "LIBRARY" }))));
    return html.match(/<button[^>]*data-tour="nav-extensions".*?<\/button>/s)[0];
  }

  assert.doesNotMatch(row(0), /tabular-nums/);
  assert.match(row(2), /bg-accent [^"]*tabular-nums">2<\/span>/);
  assert.match(row(0, true), /aria-label="Extensions"/);
  assert.doesNotMatch(row(0, true), /bg-accent/);
  assert.match(row(2, true), /aria-label="Extensions, 2"/);
  assert.match(row(2, true), /bg-accent/);
});

test("active section omits aria-current and keeps hover styling when in a sub-view", async (t) => {
  const server = await createServer({ server: { middlewareMode: true, hmr: false, watch: null } });
  t.after(() => server.close());
  const { Sidebar } = await server.ssrLoadModule("/src/components/Sidebar.tsx");
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");

  const state = {
    updates: [], updateIssues: [], library: [], history: [], extensionRows: [],
    globalSearch: { query: "", pending: 0, skipped: 0, languages: [], results: [] },
  };
  const renderLibraryBtn = (inSubView) => {
    const html = renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null,
      h(Sidebar, { state, compact: false, appUpdate: {}, activeSection: "LIBRARY", inSubView }))));
    return html.match(/<button[^>]*data-tour="nav-library".*?<\/button>/s)[0];
  };

  const topLevel = renderLibraryBtn(false);
  assert.match(topLevel, /aria-current="page"/);
  assert.match(topLevel, /\bbg-selected\b/);
  assert.doesNotMatch(topLevel, /\bhover:bg-selected\b/);

  const subView = renderLibraryBtn(true);
  assert.doesNotMatch(subView, /aria-current="page"/);
  assert.match(subView, /aria-current="true"/);
  assert.match(subView, /\bbg-highlight\b/);
  assert.match(subView, /\bhover:bg-selected\b/);
});

test("Sidebar renders labeled Incognito and Offline switches when expanded, icon switches when collapsed, and Privacy has Incognito", async (t) => {
  const server = await createServer({ server: { middlewareMode: true, hmr: false, watch: null } });
  t.after(() => server.close());
  const { Sidebar } = await server.ssrLoadModule("/src/components/Sidebar.tsx");
  const { IncognitoBanner } = await server.ssrLoadModule("/src/components/IncognitoBanner.tsx");
  const { PrivacySection } = await server.ssrLoadModule("/src/components/SystemSettings.tsx");
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");

  const state = {
    incognito: true,
    offline: false,
    updates: [], updateIssues: [], library: [], history: [], extensionRows: [],
    globalSearch: { query: "", pending: 0, skipped: 0, languages: [], results: [] },
  };

  const expandedHtml = renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null,
    h(Sidebar, { state, compact: false, appUpdate: {}, activeSection: "LIBRARY" }))));
  const expandedIncog = expandedHtml.match(/<button[^>]*data-tour="nav-incognito".*?<\/button>/s)[0];
  assert.match(expandedIncog, /aria-description="Nothing you read is saved or synced\."/);
  assert.equal(expandedIncog.replace(/<[^>]+>/g, ""), "Incognito");
  assert.match(expandedIncog, /role="switch"/);
  assert.match(expandedIncog, /aria-checked="true"/);
  const expandedOffline = expandedHtml.match(/<button[^>]*data-tour="nav-offline".*?<\/button>/s)[0];
  assert.match(expandedOffline, /role="switch"/);
  assert.match(expandedOffline, /aria-checked="false"/);
  assert.ok(expandedOffline.includes(">Offline mode<"), "expanded sidebar should display visible Offline mode label");

  const collapsedHtml = renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null,
    h(Sidebar, { state, compact: true, appUpdate: {}, activeSection: "LIBRARY" }))));
  const collapsedIncog = collapsedHtml.match(/<button[^>]*data-tour="nav-incognito".*?<\/button>/s)[0];
  assert.match(collapsedIncog, /role="switch"/);
  assert.match(collapsedIncog, /aria-label="Incognito"/);
  assert.match(collapsedIncog, /aria-description="Nothing you read is saved or synced\."/);

  const banner = renderToStaticMarkup(h(I18nProvider, null, h(IncognitoBanner)));
  assert.match(banner, /Incognito mode active/);
  assert.match(banner, /Nothing you read is saved or synced\./);
  assert.doesNotMatch(banner, /·/);

  const privacyHtml = renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null,
    h(PrivacySection, { state }))));
  assert.ok(privacyHtml.includes("Incognito"));
  assert.ok(privacyHtml.includes("Nothing you read is saved or synced."));
});
