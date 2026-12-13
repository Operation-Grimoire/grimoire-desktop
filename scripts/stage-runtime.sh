#!/usr/bin/env bash
# Stages the JVM sidecar and a trimmed Java runtime into src-tauri/resources for `tauri build`.
# Run `npm run sidecar` first. Needs a JDK (21+) with jlink on PATH or in JAVA_HOME.
set -euo pipefail
cd "$(dirname "$0")/.."

lib=sidecar/build/install/grimoire-sidecar/lib
[ -d "$lib" ] || { echo "Missing $lib. Run 'npm run sidecar' first." >&2; exit 1; }

# The first group is what `jdeps` reports for the sidecar. The second is for extension code loaded
# at run time, which jdeps cannot see: legacy charsets (GBK, Big5, Shift_JIS), HTTP and zip access.
modules=java.base,java.desktop,java.logging,java.naming,java.sql,java.xml,jdk.crypto.ec,jdk.httpserver,jdk.unsupported
modules+=,java.management,java.net.http,jdk.charsets,jdk.zipfs

rm -rf src-tauri/resources
mkdir -p src-tauri/resources/sidecar/lib
cp "$lib"/*.jar src-tauri/resources/sidecar/lib/
"${JAVA_HOME:+$JAVA_HOME/bin/}jlink" \
  --add-modules "$modules" \
  --strip-debug --no-man-pages --no-header-files --compress=zip-6 \
  --output src-tauri/resources/jre
