import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { createElement as h } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { appLogos } from "./logo.mjs";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
const iconSvg = read("src-tauri/icons/icon.svg");

test("the in-app logos are up to date with icon.svg", () => {
  for (const [file, source] of Object.entries(appLogos(iconSvg))) {
    assert.equal(read(`src/assets/${file}`), source, `${file} is out of date: run npm run icons`);
    assert.doesNotMatch(source, /<image|base64/, `${file} embeds an image`);
    assert.ok(source.length < 10_000, `${file} is ${source.length} bytes`);
    // Every gradient a shape or another gradient points at is still there.
    const ids = new Set([...source.matchAll(/ id="([^"]+)"/g)].map((m) => m[1]));
    for (const [, id] of source.matchAll(/(?:url\(|href=")#([^")]+)/g)) assert.ok(ids.has(id), `${file} lost #${id}`);
  }
});

test("an icon.svg the logo cannot be made from is an error", () => {
  assert.throws(() => appLogos(iconSvg.replace('rx="69"', 'rx="70"')), /must have one/);
});

test("the app shows its own logo wherever it shows its name", async (t) => {
  const server = await createServer({ server: { middlewareMode: true, hmr: false, watch: null } });
  t.after(() => server.close());
  const { UiProviders } = await server.ssrLoadModule("/src/components/ui/providers.tsx");
  const { I18nProvider } = await server.ssrLoadModule("/src/i18n");
  const { AppLogo } = await server.ssrLoadModule("/src/components/AppLogo.tsx");
  const { Sidebar } = await server.ssrLoadModule("/src/components/Sidebar.tsx");
  const { ErrorBoundary } = await server.ssrLoadModule("/src/components/ErrorBoundary.tsx");
  const { SettingRow } = await server.ssrLoadModule("/src/components/SettingRow.tsx");
  const render = (node) => renderToStaticMarkup(h(I18nProvider, null, h(UiProviders, null, node)));
  const logos = (html) => [...html.matchAll(/<img src="[^"]*\/(logo[^"/]*\.svg)"/g)].map((m) => m[1]);

  await t.test("the closer crop is only for the smallest size", () => {
    assert.deepEqual(["sm", "md", "lg"].flatMap((size) => logos(render(h(AppLogo, { size })))), [
      "logo-small.svg",
      "logo.svg",
      "logo.svg",
    ]);
    // Beside the app's name it is decoration, and dragging it must move the window, not the picture.
    assert.match(render(h(AppLogo, { size: "sm" })), /alt="" draggable="false"/);
  });

  await t.test("the sidebar has it expanded and collapsed", () => {
    const state = {
      updates: [], updateIssues: [], library: [], history: [], extensionRows: [],
      globalSearch: { query: "", pending: 0, skipped: 0, languages: [], results: [] },
    };
    for (const compact of [false, true]) {
      const html = render(h(Sidebar, { state, compact, appUpdate: {}, activeSection: "LIBRARY" }));
      assert.deepEqual(logos(html), ["logo-small.svg"]);
      assert.doesNotMatch(html, /lucide-book-open/);
    }
  });

  await t.test("the crash screen has it", () => {
    const screen = new ErrorBoundary({ children: null });
    screen.state = { error: new Error("Boom") };
    assert.deepEqual(logos(render(screen.render())), ["logo.svg"]);
  });

  await t.test("a setting row puts it before the title", () => {
    const html = render(h(SettingRow, { title: "Grimoire Desktop", leading: h(AppLogo, { size: "md" }) }));
    assert.ok(html.indexOf("logo.svg") > 0 && html.indexOf("logo.svg") < html.indexOf("Grimoire Desktop"));
  });

  await t.test("both startup screens and About have it, and Welcome only on its first step", () => {
    assert.equal(read("src/App.tsx").match(/<AppLogo size="lg"/g).length, 2);
    assert.match(read("src/views/SettingsView.tsx"), /leading=\{<AppLogo size="md" \/>\}\s+title=\{t\("settings\.appName"\)\}/);
    assert.match(read("src/components/WelcomeModal.tsx"), /leading=\{step === "welcome" && <AppLogo size="md" \/>\}/);
  });
});

test("the logo's edge follows the theme: a line on dark, nothing on light", () => {
  const css = read("src/index.css");
  const block = (selector) => css.slice(css.indexOf(selector), css.indexOf("}", css.indexOf(selector)));
  assert.match(block('[data-theme="dark"] {'), /--logo-edge: var\(--border-strong\);/);
  assert.match(block('[data-theme="light"] {'), /--logo-edge: transparent;/);
});
