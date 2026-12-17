import assert from "node:assert/strict";
import { test } from "node:test";
import { readFileSync } from "node:fs";
import { hasSourceSession, sessionSitesLabel, sitesToClear, sourceOptionLabel, sourcesOfPackage } from "../src/utils/sourceSession.ts";
import { t } from "../src/i18n/runtime.ts";

const web = (site) => ({ baseUrl: `https://${site}`, site, loginUrl: null, loginSuccessUrl: null });
const source = (sourceId, site, hasSessionCookies, pkg = "io.grimoire.extension.a") => ({
  sourceId,
  name: `Source ${sourceId}`,
  lang: "en",
  adult: false,
  web: site ? web(site) : null,
  hasSessionCookies,
  pkg,
  configurable: false,
});

test("a source is signed in only when the sidecar says its website holds cookies", () => {
  assert.equal(hasSourceSession(source("1", "example.com", true)), true);
  assert.equal(hasSourceSession(source("1", "example.com", false)), false);
  assert.equal(hasSourceSession(source("1", "example.com", undefined)), false, "an older sidecar sends no flag");
  assert.equal(hasSourceSession(source("1", null, true)), false, "no website, nothing to sign in to");
  assert.equal(hasSourceSession(null), false);
  assert.equal(hasSourceSession(undefined), false);
});

test("the source picker marks sources with a live session and leaves the rest alone", () => {
  assert.equal(sourceOptionLabel(source("1", "example.com", true), "Example (EN)"), "Example (EN) · session active");
  assert.equal(sourceOptionLabel(source("1", "example.com", false), "Example"), "Example");
});

test("an extension's sources are found by package", () => {
  const sources = [source("1", "a.com", true, "p.one"), source("2", "b.com", false, "p.two"), source("3", "c.com", true, "p.one")];
  assert.deepEqual(sourcesOfPackage(sources, "p.one").map((s) => s.sourceId), ["1", "3"]);
  assert.deepEqual(sourcesOfPackage(sources, "p.none"), []);
});

test("clearing signs out each site once, and only signed-in sites", () => {
  const sources = [
    source("1", "example.com", true),
    source("2", ".Example.COM", true),
    source("3", "other.org", false),
    source("4", "third.net", true),
    source("5", null, true),
  ];
  assert.deepEqual(sitesToClear(sources).map((s) => s.sourceId), ["1", "4"]);
  assert.equal(sessionSitesLabel(sources), "example.com, third.net");
  assert.deepEqual(sitesToClear([source("3", "other.org", false)]), []);
});

test("the sidecar publishes the flag and the clear RPC the UI calls", () => {
  const daemon = readFileSync(new URL("../sidecar/src/main/kotlin/io/grimoire/desktop/DaemonMain.kt", import.meta.url), "utf8");
  assert.match(daemon, /\.put\("hasSessionCookies",/);
  assert.match(daemon, /"clearSourceCookies" -> clearSourceCookies\(.*params\.sourceId\(\)\)/);
  const client = readFileSync(new URL("../src/api/client.ts", import.meta.url), "utf8");
  assert.match(client, /rpc\("clearSourceCookies", \{ sourceId \}\)/);
});

test("Browse's header shows a session as a dot and a name, with the details in the menu", () => {
  const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), "utf8");
  const browse = read("src/views/BrowseView.tsx");
  assert.doesNotMatch(browse, /SourceSessionBadge/, "no session pill in the header");
  const menu = read("src/components/SourceWebMenu.tsx");
  assert.match(menu, /<DropdownMenuTrigger asChild>\s+<IconButton label=\{signedIn \? t\("sourceSession\.optionLabel", \{ source: title \}\) : title\}/);
  assert.match(menu, /\{signedIn && \(\s+<span\s+aria-hidden\s+data-slot="session-dot"/);
  for (const key of ["sourceSession.active", "sourceSession.signedInHint", "webMenu.logIn", "webMenu.openWindow", "webMenu.clearCookies"]) {
    assert.ok(menu.includes(`t("${key}"`), `the menu lost ${key}`);
  }
  assert.equal(t("sourceSession.optionLabel", { source: t("webMenu.title") }), "Website and sign-in · session active");
});
