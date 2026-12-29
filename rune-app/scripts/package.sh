#!/usr/bin/env bash
# Native packaging only. Run after scripts/stage-runtime.sh and both release builds.
set -euo pipefail
cd "$(dirname "$0")/../.."
scripts=rune-app/scripts
version=${VERSION:?}
node scripts/release.mjs channel "$version" >/dev/null
output=$PWD/out
release=src-tauri/target/release
stage=$release/rune-stage
mkdir -p "$release" "$output"
rm -rf "$stage"
bash "$scripts/stage.sh" "$RUNNER_OS" rune-app/target/release src-tauri/resources "$stage"

# Use the pinned bundler for its AppRun/WebKitGTK deployment and its upgrade-aware
# NSIS template. Never run tauri build or patch a Rune executable.
bundle() {
  node_modules/.bin/tauri bundle --ci --no-binary-patching --bundles "$1" \
    --config "$scripts/bundle.json" --config "{\"version\":\"$version\"}" "${@:2}"
}

case "$RUNNER_OS" in
  macOS)
    file "$stage/Grimoire.app/Contents/MacOS/grimoire-app" | grep arm64
    bash "$scripts/macos.sh" "$stage" "$version" "$output"
    ;;
  Windows)
    cp "$stage/grimoire-app.exe" "$release/"
    bundle nsis --config '{"bundle":{"resources":{"target/release/rune-stage/grimoire-source-browser.exe":"grimoire-source-browser.exe","target/release/rune-stage/jre/":"jre/","target/release/rune-stage/sidecar/":"sidecar/"}}}'
    cp "$release/bundle/nsis/Grimoire_${version}_x64-setup.exe" "$output/"
    ;;
  Linux)
    bash "$scripts/deb.sh" "$stage" "$version" "$output"
    # The pinned bundler copies the web and network processes and injected
    # bundle. Newer WebKitGTK packages also ship a separate GPU process.
    gpu=/usr/lib/x86_64-linux-gnu/webkit2gtk-4.1/WebKitGPUProcess
    if [[ -x $gpu ]]; then
      install -Dm755 "$gpu" "$stage$gpu"
    fi
    cp "$stage/usr/bin/grimoire-app" "$release/"
    jre=$PWD/$stage/usr/lib/grimoire-desktop/jre
    export LD_LIBRARY_PATH="$jre/lib/server:$jre/lib"
    # Avoid a duplicate, stripped JVM in AppRun's library search path.
    LINUXDEPLOY_EXCLUDED_LIBRARIES=$(find "$jre" -name '*.so*' -printf '%f\n' | sort -u | paste -sd ';' -)
    export LINUXDEPLOY_EXCLUDED_LIBRARIES
    bundle appimage
    cp "$release/bundle/appimage/Grimoire_${version}_amd64.AppImage" "$output/"
    ;;
esac
