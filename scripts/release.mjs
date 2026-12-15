// Release helpers used by .github/workflows/release.yml.
//   node scripts/release.mjs version [requested]      tags on stdin, prints the version to build
//   node scripts/release.mjs manifest <version> <dir> writes <dir>/<channel>.json for each feed the version joins
//   node scripts/release.mjs channel <version>        prints the version's channel: stable, beta or alpha
//   node scripts/release.mjs supersedes <new> [old]   exits 0 when <new> should replace a feed holding [old]
import { readFileSync, readdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const DOWNLOADS = "https://github.com/Operation-Grimoire/grimoire-desktop/releases/download";
const VERSION = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(-(alpha|beta|rc)\.(0|[1-9]\d*))?$/;

/** Updater platform keys and the installer each one is served. */
const PLATFORMS = {
  "windows-x86_64": "_x64-setup.exe",
  "darwin-aarch64": "_aarch64.app.tar.gz",
  "linux-x86_64": "_amd64.AppImage",
  "linux-x86_64-deb": "_amd64.deb",
};

/** Feeds a release joins: each channel also receives the releases of the steadier ones. */
const FEEDS = { stable: ["stable", "beta", "alpha"], beta: ["beta", "alpha"], alpha: ["alpha"] };

/** `0.2.0` is stable, `0.2.0-beta.1` and `0.2.0-rc.1` beta, `0.2.0-alpha.1` alpha. */
export function releaseChannel(version) {
  const match = VERSION.exec(version);
  if (!match) throw new Error(`Invalid version: ${version}`);
  if (!match[5]) return "stable";
  return match[5] === "alpha" ? "alpha" : "beta";
}

export function feedsFor(version) {
  return FEEDS[releaseChannel(version)];
}

const PRE_RANK = { alpha: 0, beta: 1, rc: 2 };

/** Semver order for the versions this project publishes. */
export function compareVersions(a, b) {
  const [ma, mb] = [VERSION.exec(a), VERSION.exec(b)];
  if (!ma || !mb) throw new Error(`Invalid version: ${ma ? b : a}`);
  for (const i of [1, 2, 3]) {
    const d = Number(ma[i]) - Number(mb[i]);
    if (d !== 0) return Math.sign(d);
  }
  // A release outranks its own pre-releases.
  if (!ma[5] || !mb[5]) return ma[5] ? -1 : mb[5] ? 1 : 0;
  const d = PRE_RANK[ma[5]] - PRE_RANK[mb[5]] || Number(ma[6]) - Number(mb[6]);
  return Math.sign(d);
}

/** Whether `next` should replace a feed's current version. A missing or unreadable feed is replaced. */
export function supersedes(next, current) {
  if (!current || !VERSION.test(current)) return true;
  return compareVersions(next, current) > 0;
}

/** The requested version, or the next alpha of `base` when none is given. */
export function resolveVersion(requested, base, tags) {
  if (requested) {
    const version = requested.replace(/^v/, "");
    if (!VERSION.test(version)) throw new Error(`Invalid version: ${requested}`);
    return version;
  }
  const prefix = `v${base}-alpha.`;
  const used = tags
    .filter((tag) => tag.startsWith(prefix))
    .map((tag) => Number(tag.slice(prefix.length)))
    .filter(Number.isInteger);
  return `${base}-alpha.${Math.max(0, ...used) + 1}`;
}

/** `read` returns the text of a file in the release. Throws if any platform is missing. */
export function buildManifest(version, files, read, pubDate) {
  const platforms = {};
  for (const [platform, suffix] of Object.entries(PLATFORMS)) {
    const name = `Grimoire_${version}${suffix}`;
    for (const required of [name, `${name}.sig`]) {
      if (!files.includes(required)) throw new Error(`Missing release file: ${required}`);
    }
    platforms[platform] = { signature: read(`${name}.sig`).trim(), url: `${DOWNLOADS}/v${version}/${name}` };
  }
  return { version, pub_date: pubDate, platforms };
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  const [command, ...args] = process.argv.slice(2);
  if (command === "version") {
    const base = JSON.parse(readFileSync("src-tauri/tauri.conf.json", "utf8")).version;
    console.log(resolveVersion(args[0], base, readFileSync(0, "utf8").split(/\s+/)));
  } else if (command === "manifest") {
    const [version, dir] = args;
    const manifest = buildManifest(
      version,
      readdirSync(dir),
      (name) => readFileSync(join(dir, name), "utf8"),
      new Date().toISOString(),
    );
    for (const feed of feedsFor(version)) {
      writeFileSync(join(dir, `${feed}.json`), `${JSON.stringify(manifest, null, 2)}\n`);
    }
  } else if (command === "channel") {
    console.log(releaseChannel(args[0] ?? ""));
  } else if (command === "supersedes") {
    process.exitCode = supersedes(args[0], args[1]) ? 0 : 1;
  } else {
    throw new Error(`Unknown command: ${command}`);
  }
}
