#!/usr/bin/env bash
# stage.sh <Linux|Windows|macOS> <bin dir> <jlink/sidecar dir> <new staging dir>
set -euo pipefail
platform=${1:?}
bin=${2:?}
runtime=${3:?}
stage=${4:?}
icons=$(dirname "$0")/../../src-tauri/icons
mkdir "$stage"
suffix=
case "$platform" in
  Linux)
    executables=$stage/usr/bin
    resources=$stage/usr/lib/grimoire-desktop
    install -Dm644 "$icons/128x128@2x.png" "$stage/usr/share/icons/hicolor/256x256/apps/Grimoire.png"
    install -Dm644 "$(dirname "$0")/Grimoire.desktop" "$stage/usr/share/applications/Grimoire.desktop"
    ;;
  Windows)
    executables=$stage
    resources=$stage
    suffix=.exe
    ;;
  macOS)
    executables=$stage/Grimoire.app/Contents/MacOS
    resources=$stage/Grimoire.app/Contents/Resources
    mkdir -p "$resources"
    cp "$icons/icon.icns" "$resources/"
    ;;
  *) echo "Unknown platform $platform" >&2; exit 1 ;;
esac

mkdir -p "$executables" "$resources"
for name in grimoire-app grimoire-source-browser; do
  cp -p "$bin/$name$suffix" "$executables/"
  test -x "$executables/$name$suffix"
done
if [[ $platform != Windows ]]; then
  ln -s grimoire-app "$executables/grimoire-desktop"
fi
cp -a "$runtime/jre" "$runtime/sidecar" "$resources/"
test -x "$resources/jre/bin/java$suffix"
compgen -G "$resources/sidecar/lib/*.jar" >/dev/null
