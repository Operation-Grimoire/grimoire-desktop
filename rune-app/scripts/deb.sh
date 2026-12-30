#!/usr/bin/env bash
# Keep the original Debian package name and relative compatibility symlink.
set -euo pipefail
stage=${1:?}
version=${2:?}
output=${3:?}
mkdir "$stage/DEBIAN"
cat > "$stage/DEBIAN/control" <<CONTROL
Package: grimoire
Version: ${version/-/\~}
Architecture: amd64
Maintainer: Operation Grimoire <noreply@github.com>
Section: text
Priority: optional
Depends: libasound2 | libasound2t64, libgtk-3-0, libwebkit2gtk-4.1-0, libxkbcommon0, libwayland-client0, libx11-6
Recommends: espeak-ng, xdg-desktop-portal
Description: Grimoire desktop novel reader
CONTROL
dpkg-deb --root-owner-group --build "$stage" "$output/Grimoire_${version}_amd64.deb"
