// Release helpers used by .github/workflows/release.yml.
//   node scripts/release.mjs version [requested]      tags on stdin, prints the version to build
//   node scripts/release.mjs manifest <version> <dir> writes <dir>/alpha.json for the updater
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
    writeFileSync(join(dir, "alpha.json"), `${JSON.stringify(manifest, null, 2)}\n`);
  } else {
    throw new Error(`Unknown command: ${command}`);
  }
}
