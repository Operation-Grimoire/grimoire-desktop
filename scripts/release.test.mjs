import assert from "node:assert/strict";
import { test } from "node:test";
import { buildManifest, resolveVersion } from "./release.mjs";

test("the next alpha counts numerically and ignores other releases", () => {
  const tags = ["v0.1.0-alpha.9", "v0.1.0-alpha.10", "v0.2.0-alpha.40", "v0.1.0-beta.50", "update-feed", ""];
  assert.equal(resolveVersion("", "0.1.0", tags), "0.1.0-alpha.11");
  assert.equal(resolveVersion("", "0.1.0", []), "0.1.0-alpha.1");
});

test("a requested version is validated", () => {
  assert.equal(resolveVersion("v0.2.0-beta.1", "0.1.0", []), "0.2.0-beta.1");
  assert.throws(() => resolveVersion("0.2", "0.1.0", []), /Invalid version/);
  assert.throws(() => resolveVersion("0.1.0-alpha.01", "0.1.0", []), /Invalid version/);
  assert.throws(() => resolveVersion("0.2.0-alpha.1; rm", "0.1.0", []), /Invalid version/);
});

const version = "0.1.0-alpha.2";
const files = ["_x64-setup.exe", "_aarch64.app.tar.gz", "_amd64.AppImage", "_amd64.deb"].flatMap((suffix) => [
  `Grimoire_${version}${suffix}`,
  `Grimoire_${version}${suffix}.sig`,
]);

test("the manifest pairs every platform with its own signature", () => {
  const manifest = buildManifest(version, files, (name) => `${name}\n`, "2026-01-01T00:00:00.000Z");
  assert.equal(manifest.version, version);
  assert.deepEqual(Object.keys(manifest.platforms).sort(), [
    "darwin-aarch64",
    "linux-x86_64",
    "linux-x86_64-deb",
    "windows-x86_64",
  ]);
  for (const { url, signature } of Object.values(manifest.platforms)) {
    assert.ok(url.includes(`/v${version}/`));
    assert.equal(`${url.split("/").pop()}.sig`, signature);
  }
});

test("a missing signature stops the release", () => {
  assert.throws(
    () => buildManifest(version, files.filter((f) => !f.endsWith(".deb.sig")), () => "", ""),
    /Missing release file: .*\.deb\.sig/,
  );
});

test("each release joins its own feed and every less steady one", async () => {
  const { feedsFor, releaseChannel } = await import("./release.mjs");
  assert.equal(releaseChannel("0.2.0"), "stable");
  assert.equal(releaseChannel("0.2.0-beta.1"), "beta");
  assert.equal(releaseChannel("0.2.0-rc.2"), "beta");
  assert.equal(releaseChannel("0.2.0-alpha.7"), "alpha");
  assert.deepEqual(feedsFor("0.2.0"), ["stable", "beta", "alpha"]);
  assert.deepEqual(feedsFor("0.2.0-rc.1"), ["beta", "alpha"]);
  assert.deepEqual(feedsFor("0.2.0-alpha.1"), ["alpha"]);
  assert.throws(() => releaseChannel("0.2.0-nightly.1"), /Invalid version/);
});

test("a feed only moves forward", async () => {
  const { compareVersions, supersedes } = await import("./release.mjs");
  assert.equal(compareVersions("0.2.0", "0.2.0-rc.1"), 1);
  assert.equal(compareVersions("0.2.0-rc.1", "0.2.0-beta.9"), 1);
  assert.equal(compareVersions("0.2.0-beta.1", "0.2.0-alpha.12"), 1);
  assert.equal(compareVersions("0.1.0-alpha.10", "0.1.0-alpha.9"), 1);
  assert.equal(compareVersions("0.10.0", "0.9.0"), 1);
  assert.equal(compareVersions("0.2.0", "0.2.0"), 0);
  assert.equal(supersedes("0.2.1", "0.3.0-alpha.1"), false);
  assert.equal(supersedes("0.3.0-alpha.2", "0.3.0-alpha.1"), true);
  assert.equal(supersedes("0.3.0-alpha.1", "0.3.0-alpha.1"), false);
  assert.equal(supersedes("0.1.0", ""), true);
  assert.equal(supersedes("0.1.0", "garbage"), true);
});
