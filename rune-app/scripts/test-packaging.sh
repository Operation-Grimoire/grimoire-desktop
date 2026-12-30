#!/usr/bin/env bash
# Linux smoke test with fixture binaries. Requires npm ci, dpkg-deb and minisign.
set -euo pipefail
cd "$(dirname "$0")/../.."
scripts=rune-app/scripts
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
version=0.2.0-alpha.1
mkdir -p "$work/bin" "$work/jre/bin" "$work/sidecar/lib" "$work/out"
for suffix in '' .exe; do
  for file in bin/grimoire-app bin/grimoire-source-browser jre/bin/java; do
    cp /bin/true "$work/$file$suffix"
  done
done
echo fixture > "$work/sidecar/lib/sidecar.jar"
ln -s java "$work/jre/bin/java-link"
for os in Linux macOS Windows; do
  bash "$scripts/stage.sh" "$os" "$work/bin" "$work" "$work/$os"
done
grep -Fq 'ie4uinit.exe" -show' "$scripts/windows.nsh"
grep -Fq 'LSMinimumSystemVersion' "$scripts/macos.sh"
mac=$work/macOS/Grimoire.app/Contents
test -x "$mac/MacOS/grimoire-desktop"
test -x "$mac/MacOS/grimoire-source-browser"
test -x "$mac/Resources/jre/bin/java-link"
test -s "$mac/Resources/sidecar/lib/sidecar.jar"
for file in grimoire-app.exe grimoire-source-browser.exe jre/bin/java.exe sidecar/lib/sidecar.jar; do
  test -s "$work/Windows/$file"
done
bash "$scripts/deb.sh" "$work/Linux" "$version" "$work/out"
actual=$(dpkg-deb -f "$work/out/"*.deb Version)
test "$actual" = '0.2.0~alpha.1'
for v in 0.2.0-alpha.2 0.2.0-beta.1 0.2.0-rc.1 0.2.0; do
  mkdir "$work/test-$v"
  bash "$scripts/deb.sh" "$work/test-$v" "$v" "$work"
  next=$(dpkg-deb -f "$work/Grimoire_${v}_amd64.deb" Version)
  dpkg --compare-versions "$actual" lt "$next"
  actual=$next
done
test "$actual" = '0.2.0'
dpkg-deb -x "$work/out/"*.deb "$work/unpacked"
usr=$work/unpacked/usr
test -x "$usr/bin/grimoire-app"
test -x "$usr/bin/grimoire-source-browser"
test "$(readlink "$usr/bin/grimoire-desktop")" = grimoire-app
test -x "$usr/lib/grimoire-desktop/jre/bin/java-link"
test -s "$usr/lib/grimoire-desktop/sidecar/lib/sidecar.jar"
grep -Fx 'Exec=grimoire-app %u' "$usr/share/applications/Grimoire.desktop"
for suffix in x64-setup.exe aarch64.app.tar.gz amd64.AppImage; do
  echo "$suffix" > "$work/out/Grimoire_${version}_$suffix"
done
PUBLISH=false bash "$scripts/sign.sh" "$version" "$work/out"
node --input-type=module - "$work/out" "$version" <<'JS'
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
const [dir, version] = process.argv.slice(2);
const feed = JSON.parse(readFileSync(dir + "/alpha.json"));
assert.equal(feed.version, version);
assert.ok(Date.parse(feed.pub_date));
const suffixes = {
  "darwin-aarch64": "aarch64.app.tar.gz",
  "windows-x86_64": "x64-setup.exe",
  "linux-x86_64": "amd64.AppImage",
  "linux-x86_64-deb": "amd64.deb",
};
assert.deepEqual(Object.keys(feed.platforms).sort(), Object.keys(suffixes).sort());
for (const [platform, suffix] of Object.entries(suffixes)) {
  const name = `Grimoire_${version}_${suffix}`;
  assert.deepEqual(feed.platforms[platform], {
    url: `https://github.com/Operation-Grimoire/grimoire-desktop/releases/download/v${version}/${name}`,
    signature: readFileSync(`${dir}/${name}.sig`, "utf8").trim(),
  });
}
JS
