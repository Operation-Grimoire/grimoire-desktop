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
