import assert from "node:assert/strict";
import { test } from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { detectPlatform } from "../src/utils/platform.ts";

test("platform hints take priority over UA fallback", () => {
  assert.equal(detectPlatform("MacIntel", "Windows NT"), "macos");
  assert.equal(detectPlatform("Win32", ""), "windows");
  assert.equal(detectPlatform("Linux x86_64", ""), "linux");
  assert.equal(detectPlatform("", "Mozilla/5.0 (Macintosh; Intel Mac OS X)"), "macos");
  assert.equal(detectPlatform("", "Mozilla/5.0 (Windows NT 10.0)"), "windows");
  assert.equal(detectPlatform("", ""), "linux");
});

test("window captions render the platform shape, state and physical Mac inset", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
    plugins: [{
      name: "mac-window-preview",
      transform(code, id) {
        if (id.endsWith("/src/utils/platform.ts")) return 'export const platform = "macos";';
      },
    }],
  });
  t.after(() => server.close());
  const { CaptionButtons, WindowControls, WindowDragBar } =
    await server.ssrLoadModule("/src/components/WindowControls.tsx");
  assert.equal(renderToStaticMarkup(createElement(WindowControls)), "");
  const bar = renderToStaticMarkup(createElement(WindowDragBar));
  assert.match(bar, /padding-left:76px/);
  assert.doesNotMatch(bar, /<button/);

  for (const system of ["windows", "linux"]) {
    const render = (maximized) => renderToStaticMarkup(createElement(CaptionButtons, { system, maximized }));
    const normal = render(false);
    const maximized = render(true);
    assert.match(normal, system === "windows" ? /h-8 w-11/ : /size-7 rounded-full/);
    assert.match(normal, /aria-label="Maximize" title="Maximize"/);
    assert.match(maximized, /aria-label="Restore" title="Restore"/);
    const middlePath = (html) => [...html.matchAll(/<path d="([^"]+)"/g)][1][1];
    assert.notEqual(middlePath(normal), middlePath(maximized));
  }
});
