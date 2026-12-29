#!/usr/bin/env bash
set -euo pipefail
stage=${1:?}
version=${2:?}
output=${3:?}
app=$stage/Grimoire.app
prefix=$output/Grimoire_${version}_aarch64
cat > "$app/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
  <key>CFBundleIdentifier</key><string>io.grimoire.desktop</string>
  <key>CFBundleName</key><string>Grimoire</string>
  <key>CFBundleExecutable</key><string>grimoire-app</string>
  <key>CFBundleIconFile</key><string>icon.icns</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>CFBundleShortVersionString</key><string>$version</string>
  <key>CFBundleVersion</key><string>${GITHUB_RUN_NUMBER:-1}</string>
  <key>LSMinimumSystemVersion</key><string>14.0</string>
  <key>NSHighResolutionCapable</key><true/>
  <key>CFBundleURLTypes</key><array><dict>
    <key>CFBundleURLName</key><string>io.grimoire.desktop</string>
    <key>CFBundleURLSchemes</key><array><string>grimoire</string></array>
  </dict></array>
</dict></plist>
PLIST
plutil -lint "$app/Contents/Info.plist"
# Like the current release, use ad-hoc signatures for Apple Silicon.
while IFS= read -r -d '' path; do
  if file -b "$path" | grep -q Mach-O; then
    codesign --force --sign - "$path"
  fi
done < <(find "$app/Contents" -type f -print0)
codesign --force --sign - "$app"
codesign --verify --deep --strict "$app"
COPYFILE_DISABLE=1 tar -czf "$prefix.app.tar.gz" -C "$stage" Grimoire.app
ln -s /Applications "$stage/Applications"
hdiutil create -volname Grimoire -srcfolder "$stage" -format UDZO "$prefix.dmg"
