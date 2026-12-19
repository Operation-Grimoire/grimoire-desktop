import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { detectPlatform } from "../src/utils/platform.ts";
import { APP_MENU_ACTIONS, isAppMenuAction, navViewForMenuAction } from "../src/utils/appMenu.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

function makeEvent({
  button = 0,
  detail = 1,
  clientX = 120,
  clientY = 16,
  interactive = false,
  outsideSurface = false,
  defaultPrevented = false,
} = {}) {
  let prevented = false;
  const target = {
    closest: (selector) => (interactive ? { selector } : null),
  };
  return {
    button,
    detail,
    clientX,
    clientY,
    defaultPrevented,
    target,
    currentTarget: {
      contains: (node) => !outsideSurface && node === target,
    },
    preventDefault() {
      prevented = true;
    },
    get prevented() {
      return prevented;
    },
  };
}

test("platform hints take priority over UA fallback", () => {
  assert.equal(detectPlatform("MacIntel", "Windows NT"), "macos");
  assert.equal(detectPlatform("Win32", ""), "windows");
  assert.equal(detectPlatform("Linux x86_64", ""), "linux");
  assert.equal(detectPlatform("", "Mozilla/5.0 (Macintosh; Intel Mac OS X)"), "macos");
  assert.equal(detectPlatform("", "Mozilla/5.0 (Windows NT 10.0)"), "windows");
  assert.equal(detectPlatform("", ""), "linux");
});

test("macOS uses a dedicated 32px top strip and Windows/Linux keep native-style captions", async (t) => {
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
  const { CaptionButtons, MAC_TITLEBAR_HEIGHT, MacTitleBar, WindowControls, WindowDragBar } =
    await server.ssrLoadModule("/src/components/WindowControls.tsx");

  assert.equal(MAC_TITLEBAR_HEIGHT, 32);
  assert.equal(renderToStaticMarkup(createElement(WindowControls)), "");

  const strip = renderToStaticMarkup(createElement(MacTitleBar));
  assert.match(strip, /data-mac-titlebar="true"/);
  assert.match(strip, /h-\[32px\]/);
  assert.match(strip, /background-color:var\(--bg-sidebar\)/);

  const readerStrip = renderToStaticMarkup(createElement(MacTitleBar, { surface: "#fbf0d9", borderColor: "rgba(74,55,40,0.13)" }));
  assert.match(readerStrip, /background-color:#fbf0d9/);
  assert.match(readerStrip, /border-bottom:1px solid rgba\(74,55,40,0\.13\)/);

  const dragBar = renderToStaticMarkup(createElement(WindowDragBar));
  assert.match(dragBar, /data-mac-titlebar="true"/);
  assert.doesNotMatch(dragBar, /<button/);

  const { HeaderBar } = await server.ssrLoadModule("/src/components/HeaderBar.tsx");
  const header = renderToStaticMarkup(createElement(HeaderBar, { title: "Library" }));
  assert.doesNotMatch(header, /--header-start/);
  assert.doesNotMatch(header, /rtl:pe-\[84px\]/);
  assert.doesNotMatch(header, /data-tauri-drag-region/);

  const sidebar = read("src/components/Sidebar.tsx");
  assert.doesNotMatch(sidebar, /ps-\[72px\]/);
  assert.doesNotMatch(sidebar, /data-tauri-drag-region/);

  const reader = read("src/views/ReaderView.tsx");
  assert.doesNotMatch(reader, /MAC_LIGHTS_CLEARANCE/);
  assert.doesNotMatch(reader, /data-tauri-drag-region/);

  const headerSource = read("src/components/HeaderBar.tsx");
  assert.doesNotMatch(headerSource, /onDoubleClick/);
  assert.doesNotMatch(headerSource, /data-tauri-drag-region/);

  const app = read("src/App.tsx");
  assert.match(app, /<MacTitleBar\b/);
  assert.doesNotMatch(app, /--header-start/);
  assert.doesNotMatch(app, /MAC_LIGHTS_CLEARANCE/);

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

test("MacTitleBar renders nothing on Windows and Linux", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
    plugins: [{
      name: "linux-window-preview",
      transform(code, id) {
        if (id.endsWith("/src/utils/platform.ts")) return 'export const platform = "linux";';
      },
    }],
  });
  t.after(() => server.close());
  const { MacTitleBar, WindowDragBar } = await server.ssrLoadModule("/src/components/WindowControls.tsx");
  assert.equal(renderToStaticMarkup(createElement(MacTitleBar)), "");
  const dragBar = renderToStaticMarkup(createElement(WindowDragBar));
  assert.match(dragBar, /h-\[52px\]/);
  assert.match(dragBar, /aria-label="Maximize"/);
});

test("repeated macOS double-clicks toggle maximize cleanly without double-firing", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { createWindowDragHandlers } = await server.ssrLoadModule("/src/utils/windowDrag.ts");

  let drags = 0;
  let toggles = 0;
  let maximized = false;
  const handlers = createWindowDragHandlers({
    system: "macos",
    startDragging: () => { drags += 1; },
    toggleMaximize: async () => {
      toggles += 1;
      maximized = !maximized;
    },
  });

  const flush = () => new Promise((r) => setTimeout(r, 0));

  // Cycle 1: normal -> maximized
  handlers.onMouseDown(makeEvent({ detail: 1 }));
  handlers.onMouseUp(makeEvent({ detail: 1 }));
  handlers.onMouseDown(makeEvent({ detail: 2, clientX: 200, clientY: 16 }));
  handlers.onMouseUp(makeEvent({ detail: 2, clientX: 201, clientY: 17 })); // 1.4px trackpad jitter allowed
  await flush();
  assert.equal(drags, 1);
  assert.equal(toggles, 1);
  assert.equal(maximized, true);

  // Cycle 2: maximized -> restored
  handlers.onMouseDown(makeEvent({ detail: 1 }));
  handlers.onMouseUp(makeEvent({ detail: 1 }));
  handlers.onMouseDown(makeEvent({ detail: 2, clientX: 200, clientY: 16 }));
  handlers.onMouseUp(makeEvent({ detail: 2, clientX: 200, clientY: 16 }));
  await flush();
  assert.equal(toggles, 2);
  assert.equal(maximized, false);

  // Cycle 3: restored -> maximized
  handlers.onMouseDown(makeEvent({ detail: 2, clientX: 200, clientY: 16 }));
  handlers.onMouseUp(makeEvent({ detail: 2, clientX: 200, clientY: 16 }));
  await flush();
  assert.equal(toggles, 3);
  assert.equal(maximized, true);

  // Inclusive 4px movement limit on macOS: exactly 4px toggles, 4.5px cancels.
  handlers.onMouseDown(makeEvent({ detail: 2, clientX: 200, clientY: 16 }));
  handlers.onMouseUp(makeEvent({ detail: 2, clientX: 204, clientY: 16 }));
  await flush();
  assert.equal(toggles, 4);
  assert.equal(maximized, false);

  handlers.onMouseDown(makeEvent({ detail: 2, clientX: 200, clientY: 16 }));
  handlers.onMouseUp(makeEvent({ detail: 2, clientX: 204.5, clientY: 16 }));
  await flush();
  assert.equal(toggles, 4);
  assert.equal(maximized, false);

  // Dragging away during click 2 cancels toggle on macOS
  handlers.onMouseDown(makeEvent({ detail: 2, clientX: 200, clientY: 16 }));
  handlers.onMouseUp(makeEvent({ detail: 2, clientX: 240, clientY: 16 }));
  await flush();
  assert.equal(toggles, 4);
  assert.equal(maximized, false);
});

test("macOS window-level mouseup outside drag surfaces clears stale pending double-clicks", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { createWindowDragHandlers } = await server.ssrLoadModule("/src/utils/windowDrag.ts");

  const listeners = new Map();
  const prevWindow = globalThis.window;
  globalThis.window = {
    addEventListener(type, fn) {
      if (!listeners.has(type)) listeners.set(type, new Set());
      listeners.get(type).add(fn);
    },
    removeEventListener(type, fn) {
      listeners.get(type)?.delete(fn);
    },
  };
  t.after(() => {
    if (prevWindow === undefined) delete globalThis.window;
    else globalThis.window = prevWindow;
  });

  let toggles = 0;
  const handlers = createWindowDragHandlers({
    system: "macos",
    startDragging: () => {},
    toggleMaximize: () => { toggles += 1; },
  });

  // Second click mousedown inside title bar arms pending double-click.
  handlers.onMouseDown(makeEvent({ detail: 2, clientX: 200, clientY: 16 }));
  // Releasing outside all drag surfaces fires window's mouseup listener and clears it.
  for (const fn of [...(listeners.get("mouseup") ?? [])]) {
    listeners.get("mouseup")?.delete(fn);
    fn();
  }
  // A later mouseup at the original coordinates without a fresh mousedown must not toggle.
  handlers.onMouseUp(makeEvent({ detail: 2, clientX: 200, clientY: 16 }));
  assert.equal(toggles, 0);
});

test("portal events and Radix menuitemradio controls never trigger window drag or maximize", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { INTERACTIVE_DRAG_SELECTOR, createWindowDragHandlers } =
    await server.ssrLoadModule("/src/utils/windowDrag.ts");

  assert.match(INTERACTIVE_DRAG_SELECTOR, /\[role="menuitemradio"\]/);
  assert.match(INTERACTIVE_DRAG_SELECTOR, /\[role="menu"\]/);

  let drags = 0;
  let toggles = 0;
  const handlers = createWindowDragHandlers({
    system: "linux",
    startDragging: () => { drags += 1; },
    toggleMaximize: () => { toggles += 1; },
  });

  // React portals bubble mouse events into HeaderBar even though target is outside the header DOM.
  const portalClick = makeEvent({ detail: 1, outsideSurface: true });
  handlers.onMouseDown(portalClick);
  assert.equal(drags, 0);
  assert.equal(portalClick.prevented, false);

  const portalDoubleClick = makeEvent({ detail: 2, outsideSurface: true });
  handlers.onMouseDown(portalDoubleClick);
  assert.equal(toggles, 0);
  assert.equal(portalDoubleClick.prevented, false);
});

test("toggleWindowMaximize deduplicates overlapping IPC calls with its shared single-flight guard", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { toggleWindowMaximize } = await server.ssrLoadModule("/src/utils/windowDrag.ts");

  let ipcCalls = 0;
  let release;
  const prevWindow = globalThis.window;
  globalThis.window = {
    __TAURI_INTERNALS__: {
      invoke(cmd) {
        assert.equal(cmd, "toggle_window_maximize");
        ipcCalls += 1;
        return new Promise((resolve) => {
          release = () => resolve(true);
        });
      },
    },
  };
  t.after(() => {
    if (prevWindow === undefined) delete globalThis.window;
    else globalThis.window = prevWindow;
  });

  const first = toggleWindowMaximize();
  const second = toggleWindowMaximize();
  assert.equal(ipcCalls, 1);
  assert.strictEqual(first, second);

  release();
  assert.equal(await first, true);

  // Once settled, a subsequent call sends a fresh IPC request.
  const third = toggleWindowMaximize();
  assert.equal(ipcCalls, 2);
  release();
  assert.equal(await third, true);
});

test("SettingsView menu section requests are one-shot and do not override lastSection on remount", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { resolveRequestedSettingsSection } = await server.ssrLoadModule("/src/views/SettingsView.tsx");

  // Menu opens Settings -> About (seq 1).
  const first = resolveRequestedSettingsSection({ section: "about", seq: 1 }, "appearance", 0);
  assert.deepEqual(first, { section: "about", nextConsumedSeq: 1, consumed: true });

  // User switches to Appearance, leaves Settings, and reopens ordinary Settings even if seq 1 is still passed.
  const remount = resolveRequestedSettingsSection({ section: "about", seq: 1 }, "appearance", first.nextConsumedSeq);
  assert.deepEqual(remount, { section: "appearance", nextConsumedSeq: 1, consumed: false });

  // A new menu click (seq 2) for Guided tours is honored once.
  const second = resolveRequestedSettingsSection({ section: "tours", seq: 2 }, "appearance", remount.nextConsumedSeq);
  assert.deepEqual(second, { section: "tours", nextConsumedSeq: 2, consumed: true });
});

test("in-flight toggle guards prevent overlapping double-fire races and ignore controls", async (t) => {
  const server = await createServer({
    server: { middlewareMode: true, hmr: false, watch: null },
    optimizeDeps: { noDiscovery: true },
  });
  t.after(() => server.close());
  const { createWindowDragHandlers } = await server.ssrLoadModule("/src/utils/windowDrag.ts");

  let toggles = 0;
  let release;
  const handlers = createWindowDragHandlers({
    system: "linux",
    startDragging: () => {},
    toggleMaximize: () => new Promise((resolve) => {
      toggles += 1;
      release = resolve;
    }),
  });

  handlers.onMouseDown(makeEvent({ detail: 2 }));
  // Duplicate event while first toggle is still in flight is dropped.
  handlers.onMouseDown(makeEvent({ detail: 2 }));
  handlers.onMouseUp(makeEvent({ detail: 2 }));
  assert.equal(toggles, 1);

  release();
  await new Promise((r) => setTimeout(r, 0));

  // Subsequent double-click after completion toggles cleanly.
  handlers.onMouseDown(makeEvent({ detail: 2 }));
  assert.equal(toggles, 2);
  release();
  await new Promise((r) => setTimeout(r, 0));

  // Interactive elements inside the bar never trigger drag or maximize.
  handlers.onMouseDown(makeEvent({ detail: 2, interactive: true }));
  assert.equal(toggles, 2);
});

test("app menu action allowlist matches Rust menu routing", () => {
  const rustMenu = read("src-tauri/src/app_menu.rs");
  for (const action of APP_MENU_ACTIONS) {
    assert.equal(isAppMenuAction(action), true);
    assert.match(rustMenu, new RegExp(`FrontendAction\\("${action}"\\)`));
  }
  assert.equal(isAppMenuAction("unknown-action"), false);
  assert.equal(isAppMenuAction(42), false);
  assert.equal(navViewForMenuAction("nav-library"), "LIBRARY");
  assert.equal(navViewForMenuAction("nav-downloads"), "DOWNLOADS");
  assert.equal(navViewForMenuAction("about"), null);
});
