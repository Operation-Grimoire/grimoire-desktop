import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { verifyBrowserOptions, verifyOutcome } from "../src/utils/browserCheck.ts";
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

test("a saved verify visit repeats the failed action, and only an empty one keeps the card", () => {
  assert.equal(verifyOutcome({ imported: 3, changed: 1 }, true), "retry");
  assert.equal(verifyOutcome({ imported: 3, changed: 1 }, false), "solved");
  assert.equal(verifyOutcome({ imported: 3, changed: 0 }, true), "unchanged");
  assert.equal(verifyOutcome({ imported: 0, changed: 0 }, true), "unchanged");
  // macOS: the visit's starting cookies could not be read in time. The card used to stay up even after the
  // user passed the check; now any saved cookie counts, and a check that is still there simply comes back.
  assert.equal(verifyOutcome({ imported: 2, changed: null }, true), "retry");
  assert.equal(verifyOutcome({ imported: 2, changed: null }, false), "solved");
  assert.equal(verifyOutcome({ imported: 0, changed: null }, true), "unchanged");
});

test("the panel and the browser bridge use the shared verify rules", () => {
  const panel = read("src/components/SourceBrowserPanel.tsx");
  assert.match(panel, /verifyBrowserOptions\(challenge/);
  assert.match(panel, /verifyOutcome\(event, pending\.retryable\)/);
  assert.doesNotMatch(panel, /sourceBrowser\.savedRetry|sourceBrowser\.savedTryAgain/);
  assert.ok(!("sourceBrowser.savedRetry" in en));
  const bridge = read("src/api/sourceBrowser.ts");
  assert.match(bridge, /followNavigation: options\.followNavigation \?\? false/);
  const rust = read("src-tauri/src/source_browser.rs");
  assert.match(rust, /follow_navigation: bool/);
});
