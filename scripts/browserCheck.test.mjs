import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { createServer } from "vite";
import { BrowserVisits, forgetUnsaved, loginNotice, verifyBrowserOptions, verifyOutcome } from "../src/utils/browserCheck.ts";
import { shouldRetryAfterBrowser } from "../src/utils/chapterListing.ts";
import { en } from "../src/i18n/en.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

test("Verify in browser opens the page that showed the check and follows its redirects", () => {
  // The source asked z-lib.gd; the engine reports the mirror that answered with the check.
  const challenge = { url: "https://z-library.ec/s/dune?extensions%5B%5D=EPUB", site: "z-library.ec", retryable: true };
  const options = verifyBrowserOptions(challenge, "Z-Library", "Verify Z-Library");
  assert.equal(options.url, challenge.url);
  assert.deepEqual(options.sites, ["z-library.ec"]);
  assert.equal(options.purpose, "verify");
  assert.equal(options.followNavigation, true);
});

test("login distinguishes a reused session from an empty save or a new sign-in", () => {
  assert.equal(loginNotice({ imported: 2, changed: 0 }), "sourceBrowser.sessionSaved");
  assert.equal(loginNotice({ imported: 2, changed: null }), "sourceBrowser.sessionSaved");
  assert.equal(loginNotice({ imported: 0, changed: 0 }), "sourceBrowser.nothingSaved");
  assert.equal(loginNotice({ imported: 2, changed: 1 }), "sourceBrowser.signInSaved");
});

test("a closed verify visit always repeats the failed action, whatever it changed", () => {
  assert.equal(verifyOutcome({ imported: 3, changed: 1 }, true), "retry");
  assert.equal(verifyOutcome({ imported: 3, changed: 1 }, false), "solved");
  // The page opened without a check: the browser held a clearance the engine never got, so nothing changed there.
  assert.equal(verifyOutcome({ imported: 3, changed: 0 }, true), "retry");
  // Closed before the check was solved: a check that is still there comes back.
  assert.equal(verifyOutcome({ imported: 0, changed: 0 }, true), "retry");
  // Nothing to repeat: only something new says the check was solved.
  assert.equal(verifyOutcome({ imported: 3, changed: 0 }, false), "unchanged");
  // macOS: the visit's starting cookies could not be read in time. The card used to stay up even after the
  // user passed the check; now any saved cookie counts, and a check that is still there simply comes back.
  assert.equal(verifyOutcome({ imported: 2, changed: null }, true), "retry");
  assert.equal(verifyOutcome({ imported: 2, changed: null }, false), "solved");
  assert.equal(verifyOutcome({ imported: 0, changed: null }, false), "unchanged");
});

test("every source verified in the window is asked again once it closes", () => {
  const visits = new BrowserVisits();
  const asked = [];
  visits.add("1", () => asked.push("1"));
  visits.add("2", () => asked.push("2"));
  visits.add("3", () => asked.push("3"));
  visits.drop("3");
  assert.deepEqual(visits.open, ["1", "2"]);
  assert.deepEqual(visits.finish({ closed: false }), [], "a save on demand, or one that failed, keeps the window open");
  assert.deepEqual(asked, []);
  assert.deepEqual(visits.finish({ closed: true }), ["1", "2"]);
  assert.deepEqual(asked, ["1", "2"]);
  assert.deepEqual(visits.finish({ closed: true }), []);
  assert.deepEqual(asked, ["1", "2"], "once");
});

test("discarding the last visit still retries the source saved before switching", () => {
  const visits = new BrowserVisits();
  const asked = [];
  const saved = visits.add("1", () => asked.push("1"));
  visits.add("2", () => asked.push("2"));
  saved();
  const outcomes = {};
  visits.finish({ closed: true, error: "discarded" }, (id, end) => { outcomes[id] = end; });
  assert.deepEqual(asked, ["1"]);
  assert.deepEqual(outcomes, { 1: "asked", 2: "unsaved" });
});

test("a lost session is forgotten for the sources asked again, and for all of them in a new search", () => {
  const visited = { 1: "unsaved", 2: "unsaved", 3: "asked" };
  assert.deepEqual(forgetUnsaved(visited, ["1", "3", "4"]), { 1: "asked", 2: "unsaved", 3: "asked" });
  assert.deepEqual(forgetUnsaved(visited), { 1: "asked", 2: "asked", 3: "asked" });
  assert.equal(forgetUnsaved(visited, ["3"]), visited, "nothing to forget changes nothing");
});

test("a session discarded after a failed save asks nothing again", () => {
  const visits = new BrowserVisits();
  const asked = [];
  visits.add("1", () => asked.push("1"));
  const discarded = { closed: true, error: "The browser session was not saved." };
  assert.deepEqual(visits.finish(discarded), ["1"], "its source learns that the visit is over");
  assert.deepEqual(asked, []);
  assert.deepEqual(visits.open, []);
  assert.equal(shouldRetryAfterBrowser(discarded, "a", "a"), false);
  assert.equal(shouldRetryAfterBrowser({ closed: true, error: null }, "a", "a"), true);
});

/** Tauri's side of `invoke` and `listen`, as the app's window has it. */
function tauriWindow(previousSave = null) {
  const callbacks = new Map();
  const calls = [];
  let next = 1;
  let listener = null;
  globalThis.window = globalThis;
  globalThis.__TAURI_INTERNALS__ = {
    transformCallback: (callback) => (callbacks.set(next, callback), next++),
    invoke: async (command, args) => {
      calls.push([command, args]);
      if (command === "open_source_browser") return previousSave;
      if (command === "plugin:event|listen") listener = args;
      return 1;
    },
  };
  return { calls, emit: (payload) => callbacks.get(listener.handler)({ event: listener.event, id: 1, payload }), event: () => listener?.event };
}

test("a source opens its browser, and closing it reaches the source with nothing changed", async () => {
  const server = await createServer({ server: { middlewareMode: true, hmr: false, watch: null }, optimizeDeps: { noDiscovery: true } });
  const tauri = tauriWindow();
  try {
    const browser = await server.ssrLoadModule("/src/api/sourceBrowser.ts");
    const visits = new BrowserVisits();
    const asked = [];
    const seen = [];
    browser.onSourceBrowserClosed((event, session) => {
      seen.push(session?.retries);
      visits.finish(event);
    });
    visits.add("7", () => asked.push("7"));
    const challenge = { url: "https://www.foxaholic.com/?s=x", site: "foxaholic.com", retryable: true, error: null };
    await browser.openSourceBrowser({ ...verifyBrowserOptions(challenge, "Foxaholic", "Verify Foxaholic"), retries: true });
    const [, open] = tauri.calls.find(([command]) => command === "open_source_browser");
    assert.equal(open.request.followNavigation, true);
    assert.equal(tauri.event(), "source-browser://closed");
    assert.deepEqual(asked, [], "opening the window asks nothing");

    // What `capture` in source_browser.rs sends for a page that opened without a check.
    const closed = { sites: ["foxaholic.com"], hosts: ["www.foxaholic.com"], imported: 2, changed: 0, closed: true, error: null };
    tauri.emit({ ...closed, imported: 0, closed: false, error: "Could not read browser cookies" });
    assert.deepEqual(asked, []);
    assert.ok(browser.getSourceBrowserSession(), "the window is still open");
    tauri.emit(closed);
    assert.deepEqual(asked, ["7"]);
    assert.deepEqual(seen, [true, true]);
    assert.equal(browser.getSourceBrowserSession(), null);
  } finally {
    delete globalThis.__TAURI_INTERNALS__;
    delete globalThis.window;
    await server.close();
  }
});

test("switching pages reports the previous verification without closing the new visit", async () => {
  const server = await createServer({ server: { middlewareMode: true, hmr: false, watch: null }, optimizeDeps: { noDiscovery: true } });
  const saved = { sites: ["first.example"], imported: 1, changed: 0, closed: false, error: null };
  const tauri = tauriWindow(saved);
  try {
    const browser = await server.ssrLoadModule("/src/api/sourceBrowser.ts");
    const seen = [];
    browser.onSourceBrowserClosed((event, visit) => seen.push([event, visit.label]));
    const verify = verifyBrowserOptions({ url: "https://first.example", site: "first.example" }, "First", "Verify");
    let savedVisits = 0;
    await browser.openSourceBrowser({ ...verify, onHandoff: () => { savedVisits++; } });
    await browser.openSourceBrowser({ url: "https://second.example", sites: ["second.example"], label: "Second", title: "Sign in", purpose: "login" });
    assert.deepEqual(seen, [[saved, "First"]]);
    assert.equal(savedVisits, 1);
    assert.equal(browser.getSourceBrowserSession().label, "Second");
    const invoke = globalThis.window.__TAURI_INTERNALS__.invoke;
    globalThis.window.__TAURI_INTERNALS__.invoke = async (command, args) => {
      if (command !== "open_source_browser") return invoke(command, args);
      tauri.emit({ ...saved, closed: true, error: "discarded" });
      throw new Error("window closed");
    };
    await assert.rejects(browser.openSourceBrowser(verify), /window closed/);
    assert.equal(browser.getSourceBrowserSession(), null);
  } finally {
    delete globalThis.__TAURI_INTERNALS__;
    delete globalThis.window;
    await server.close();
  }
});

test("the panel and the browser bridge use the shared verify rules", () => {
  const panel = read("src/components/SourceBrowserPanel.tsx");
  assert.match(panel, /verifyBrowserOptions\(challenge/);
  assert.match(panel, /verifyOutcome\(event, pending\.retryable\)/);
  // A window opened by a screen that asks again itself is not reported twice, but still settles the notice for a site it covered.
  assert.match(panel, /\(quiet \|\| closed\?\.purpose === "verify"\) && pending && event\.sites\.includes\(pending\.site\)/);
  assert.match(panel, /if \(quiet\) return;/);
  // A discarded session is reported once: by the screen that opened the window, else here.
  assert.match(panel, /else if \(!closed\?\.retries\) showToast\(t\("sourceBrowser\.notSaved"\), "error"\);/);
  assert.doesNotMatch(panel, /sourceBrowser\.savedRetry|sourceBrowser\.savedTryAgain/);
  assert.ok(!("sourceBrowser.savedRetry" in en));
  const bridge = read("src/api/sourceBrowser.ts");
  assert.match(bridge, /followNavigation: options\.followNavigation \?\? false/);
  const rust = read("src-tauri/src/source_browser.rs");
  assert.match(rust, /follow_navigation: bool/);
});
