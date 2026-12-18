import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { test } from "node:test";
import { chapterFailureAction, chapterListEmpty, shouldRetryAfterBrowser } from "../src/utils/chapterListing.ts";
import { sourcePage, sourceSites } from "../src/utils/sourcePage.ts";
import { mirrorToRemember } from "../src/utils/browserCheck.ts";

const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");

const zlib = {
  name: "Z-Library",
  web: {
    baseUrl: "https://z-lib.gd/",
    site: "z-lib.gd",
    loginUrl: "https://z-lib.gd/login",
    loginSuccessUrl: null,
    mirrorSites: ["z-library.sk", "1lib.sk"],
  },
};
const plain = { name: "Plain", web: { baseUrl: "https://example.com/", site: "example.com", loginUrl: null, loginSuccessUrl: null } };
const listing = (over) => ({ loading: false, error: null, empty: false, unsupported: false, sourceName: null, ...over });
const failed = chapterListEmpty({
  sourceId: "9",
  totalChapters: 0,
  installedSource: "Z-Library",
  offline: false,
  listing: listing({ error: "Network error: Book redirected away. Open Z-Library in the source browser and sign in." }),
});

test("a failed list of a source that signs in offers Sign in beside Try again", () => {
  assert.equal(failed.kind, "failed");
  assert.deepEqual(chapterFailureAction(failed, zlib, "https://z-lib.gd/book/1"), { kind: "signIn" });
});

test("a source without a login opens the novel's page, or the site when there is none", () => {
  assert.deepEqual(chapterFailureAction(failed, plain, "https://example.com/novel/a"), { kind: "openBrowser", url: "https://example.com/novel/a" });
  assert.deepEqual(chapterFailureAction(failed, plain, null), { kind: "openBrowser", url: "https://example.com/" });
  assert.deepEqual(chapterFailureAction(failed, plain, "javascript:alert(1)"), { kind: "openBrowser", url: "https://example.com/" });
});

test("nothing extra for other empty states or a source with no website", () => {
  assert.equal(chapterFailureAction({ kind: "empty" }, zlib, null), null);
  assert.equal(chapterFailureAction({ kind: "offline" }, zlib, null), null);
  assert.equal(chapterFailureAction(null, zlib, null), null);
  assert.equal(chapterFailureAction(failed, { web: null }, "https://example.com/"), null);
  assert.equal(chapterFailureAction(failed, undefined, "https://example.com/"), null);
});

test("a mirrored source's visits cover the mirror it is on now and its other mirrors, capped", () => {
  assert.deepEqual(sourceSites(zlib.web), ["z-lib.gd", "z-library.sk", "1lib.sk"]);
  assert.deepEqual(sourceSites(plain.web), ["example.com"]);
  const many = { site: "a.org", mirrorSites: ["a.org", ...Array.from({ length: 12 }, (_, i) => `m${i}.org`)] };
  assert.equal(sourceSites(many).length, 8);
  assert.equal(sourceSites(many)[0], "a.org");
  assert.deepEqual(sourcePage("https://z-lib.gd/book/1", zlib, "Book")?.browser?.sites, ["z-lib.gd", "z-library.sk", "1lib.sk"]);
});

test("the list is asked again only when the window closed, was opened here, and the same novel is open", () => {
  assert.equal(shouldRetryAfterBrowser({ closed: true }, "9:/book/1", "9:/book/1"), true);
  assert.equal(shouldRetryAfterBrowser({ closed: false }, "9:/book/1", "9:/book/1"), false, "a save on demand keeps the window open");
  assert.equal(shouldRetryAfterBrowser({ closed: true }, null, "9:/book/1"), false, "another screen opened the window");
  assert.equal(shouldRetryAfterBrowser({ closed: true }, "9:/book/1", "9:/book/2"), false, "another novel is open now");
});

test("a visit names its source, so the mirror a sign-in ends on is remembered as that source's", () => {
  assert.equal(sourcePage("https://z-lib.gd/book/1", { ...zlib, sourceId: "9" }, "Book")?.browser?.sourceId, "9");
  const api = read("src/api/sourceBrowser.ts");
  assert.match(api, /sourceId: source\.sourceId/);
  assert.match(api, /rememberSourceSitesRpc\(remember\.sourceId, \[remember\.host\]\)/);
  assert.match(read("src/api/client.ts"), /rpc\("rememberSourceSites", \{ sourceId, hosts \}\)/);
  assert.match(read("sidecar/src/main/kotlin/io/grimoire/desktop/DaemonMain.kt"), /"rememberSourceSites" ->/);
});

test("only a login that saved a cookie teaches the source the mirror it ended on", () => {
  const login = { sourceId: "9", purpose: "login" };
  const ended = { finalHost: "personal-mirror.1lib.sk", changed: 2, imported: 5, error: null };
  assert.deepEqual(mirrorToRemember(ended, login), { sourceId: "9", host: "personal-mirror.1lib.sk" });
  assert.equal(mirrorToRemember(ended, { ...login, purpose: "browse" }), null, "a browse visit may end on any site");
  assert.equal(mirrorToRemember(ended, { ...login, purpose: "verify" }), null);
  assert.equal(mirrorToRemember(ended, { purpose: "login" }), null, "no source named");
  assert.equal(mirrorToRemember(ended, null), null);
  assert.equal(mirrorToRemember({ ...ended, finalHost: null }), null);
  assert.equal(mirrorToRemember({ ...ended, finalHost: null }, login), null, "it ended on a sign-in provider or its own site");
  assert.equal(mirrorToRemember({ ...ended, changed: 0 }, login), null, "nothing was signed in");
  assert.equal(mirrorToRemember({ ...ended, changed: null, imported: 0 }, login), null);
  assert.deepEqual(mirrorToRemember({ ...ended, changed: null }, login), { sourceId: "9", host: "personal-mirror.1lib.sk" });
  assert.equal(mirrorToRemember({ ...ended, error: "failed" }, login), null);
});

test("the novel page renders the action beside Try again and asks again when the window closes", () => {
  const view = read("src/views/BookDetailView.tsx");
  assert.match(view, /chapterFailureAction\(listEmpty, sourceInfo, book\.webUrl\)/);
  assert.match(view, /sourceLoginOptions\(sourceInfo\)/);
  assert.match(view, /"webMenu\.logIn" : "detail\.openInBrowserWindow"/);
  assert.match(view, /onSourceBrowserClosed\(/);
  assert.match(view, /shouldRetryAfterBrowser\(event, pending, latestRetry\.current\.identity\)/);
  // Option A buttons: the shared 8px primary and secondary controls, side by side.
  assert.match(view, /<Button variant="primary" onClick=\{action\.run\}>/);
  assert.match(view, /<Button variant="secondary" onClick=\{secondary\.run\}>/);
});

test("login and browse visits tell the source browser their purpose, so it saves the page they end on", () => {
  const api = read("src/api/sourceBrowser.ts");
  assert.match(api, /purpose: options\.purpose/);
  assert.match(api, /sites: sourceSites\(web\)/);
  const rust = read("src-tauri/src/source_browser.rs");
  assert.match(rust, /self\.purpose\.as_deref\(\) == Some\("login"\)/);
  assert.match(rust, /"accounts\.google\.com"|"google\.com"/);
});
