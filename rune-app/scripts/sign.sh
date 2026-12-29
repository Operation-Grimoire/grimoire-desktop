#!/usr/bin/env bash
# Run on Linux, on the final native packages downloaded from all three runners.
set -euo pipefail
cd "$(dirname "$0")/../.."
version=${1:?}
dir=${2:?}
node scripts/release.mjs channel "$version" >/dev/null
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
tauri=node_modules/.bin/tauri
case "${PUBLISH:-false}" in
  true)
    : "${TAURI_SIGNING_PRIVATE_KEY:?Missing release signing key}"
    node -p 'require("./src-tauri/tauri.conf.json").plugins.updater.pubkey' > "$work/key.pub"
    ;;
  false)
    "$tauri" signer generate --ci -p test -w "$work/key" >/dev/null
    TAURI_SIGNING_PRIVATE_KEY=$(cat "$work/key")
    export TAURI_SIGNING_PRIVATE_KEY TAURI_SIGNING_PRIVATE_KEY_PASSWORD=test
    ;;
  *) exit 1 ;;
esac
base64 --decode "$work/key.pub" > "$work/minisign.pub"
for suffix in x64-setup.exe aarch64.app.tar.gz amd64.AppImage amd64.deb; do
  package="$dir/Grimoire_${version}_$suffix"
  test -s "$package"
  "$tauri" signer sign --app-version "$version" "$package" >/dev/null
  base64 --decode "$package.sig" > "$work/minisign.sig"
  comment=$(minisign -VQ -m "$package" -p "$work/minisign.pub" -x "$work/minisign.sig")
  printf '%s\n' "$comment" | tr '\t' '\n' | grep -Fx "version:$version"
done
node scripts/release.mjs manifest "$version" "$dir"
