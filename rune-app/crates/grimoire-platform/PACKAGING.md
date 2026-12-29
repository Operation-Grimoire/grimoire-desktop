# Grimoire desktop integration and release plan

## Running the Rune workflows

The Rune CI workflow runs on manual dispatch and on pull requests changing Rune or either Rune workflow. The original Tauri workflows remain independent. Dispatch Rune Release with `publish=false` for trial installers. A blank version uses the repository's next alpha. A publishing run requires main, the protected release environment and the existing updater key. Publish only after the installed-client checks below and approval for cutover.

From the repository root, run `npm ci`, build the sidecar and stage the runtime as described below. Set `GRIMOIRE_VERSION` for the Rust builds and set `VERSION` to the same value for packaging. From `rune-app`, build the host with `cargo build --locked --release -p grimoire-app --bin grimoire-app` and the companion with the command below. From the repository root, run `RUNNER_OS=Linux bash rune-app/scripts/package.sh` or use the corresponding native runner name `Windows` or `macOS`. The script writes installers to `out/` and recreates its staging tree in the ignored Tauri release directory. The pinned CLI's bundle command supplies linuxdeploy, WebKitGTK and the NSIS template. It packages already built Rune executables with binary patching disabled. The current builds use ad-hoc macOS signing and do not apply Authenticode.

For a local Linux check, install `minisign` and `dpkg-deb`, run `npm ci --ignore-scripts`, then run `bash rune-app/scripts/test-packaging.sh`. This checks all three directory layouts using fixtures, builds and extracts a real Debian archive, signs four test payloads and verifies the alpha feed. Native release jobs check the installed version and run the JVM smoke test from the packaged location. A separate Linux job signs the four final downloads, verifies them with minisign against the matching public key, and checks the trusted version before generating manifests. Trial keys are temporary. The release key is only supplied to the signing step.

## Workspace integration

The platform crate belongs to the Rune workspace. The host uses

```toml
grimoire-platform = { workspace = true, default-features = false }
```

Build the companion separately with `cargo build --release -p grimoire-platform --features browser-helper --bin grimoire-source-browser`. No Tauri or Rune dependency is required. Keep both executables in the same physical directory. The host launches its sibling by absolute path.

1. Start the Tokio runtime with I/O and time enabled. Before opening the library or launching Java, call `single_instance::acquire_or_forward(&data_dir, &argv, dispatch).await` with the complete argument list including argv[0]. Keep the returned primary guard for the app lifetime. Exit on `None`. Use the actual library path, including a configured `GRIMOIRE_DATA_DIR` override, so separate development libraries run independently.
2. Feed initial and forwarded arguments to `deep_link::from_args`. Queue the latest valid request until the UI and engine are ready. On macOS also route every URL from the application's open-URLs event to `deep_link::parse`. Raise the main window for forwarded launches and ask the user to confirm the repository before adding it. A parsed key is a 32-byte base64 Ed25519 public key, with an empty string indicating an unsigned repository.
3. On the UI thread use `desktop` for file dialogs and `open_external`. On macOS retain the result of `desktop::install_menu` and forward its existing action IDs to Rune. Route both check-update IDs to the same action. Handle `app.quit` through the normal save and shutdown path.
4. Use a blocking worker for `launch_source_browser`. Populate `sourceId` with a stable source identifier and `sites` with the extension's allowed domains. Login captures known mirrors and a changed final session. Verify follows top-level hosts and finishes on a new clearance. Closing saves, Escape cancels when delivered by the window. On success send `cookies` and `userAgent` to the sidecar's `importBrowserCookies` and retry the pending request. Never log the request, result, cookies or final URL. Use only the origin portion for display. The profile key is derived from the source ID. WKWebView's named persistent stores require macOS 14 or newer.
5. Call `updater::check(channel, &running_version, skipped_version.as_ref()).await` on startup. Pass `None` for the skipped version during a manual check. Use the packaged release version, including the prerelease suffix. Keep the offered `Update` with the confirmation UI. Call `offer.download(progress).await` after consent. Drop stale offers when the channel changes. Save reader state, close browser helpers and shut down the JVM before calling `verified.install()` on a blocking thread. On failure restore the session and restart the JVM. On success exit promptly for NSIS or release the instance guard and relaunch the updated bundle or AppImage. Disable in-place install for bare binaries and Debian packages.

## Staging

Resolve the release version once with `scripts/release.mjs version` and use it in the host, installer metadata, signing command and manifest. Build both executables in release mode for each native target. With JDK 21 run the sidecar's `test installDist`, then run `scripts/stage-runtime.sh` and `node scripts/smoke-runtime.mjs` from the repository root. Copy both staged trees, preserving executable bits and symlinks. Launch the bundled `jre/bin/java` with classpath `sidecar/lib/*` and main class `io.grimoire.desktop.DaemonMainKt`. Preserve the existing JVM options, IPC protocol and library directory (`GrimoireDesktop` in the home directory or Windows roaming application data).

### macOS 14 or newer on arm64

Build `Grimoire.app` with identifier `io.grimoire.desktop`, `CFBundleExecutable=grimoire-app`, the existing icon and a `CFBundleURLTypes` entry for `grimoire`. Put both executables in `Contents/MacOS` and the runtime trees in `Contents/Resources`. Keep a relative `grimoire-desktop` symlink to the new host so the old updater's restart path works. Sign nested code including the JRE and helper before signing the outer bundle. Verify with `codesign --verify --deep --strict`. For Developer ID distribution notarize and staple before archiving.

Use `hdiutil create` for the fresh-install DMG. From the bundle's parent run `tar -czf "Grimoire_${VERSION}_aarch64.app.tar.gz" Grimoire.app`. The top-level directory must be the app itself. The Rune installer unpacks a verified archive beside the running app and exchanges the directories with `RENAME_SWAP`. A read-only or non-writable location requires a manual install to Applications.

### Windows x86-64

Build a per-user NSIS installer named `Grimoire_${VERSION}_x64-setup.exe` using the existing Grimoire install location, uninstall registration and shortcuts. Put both EXEs, `jre` and `sidecar` at the install root. Include the WebView2 Evergreen bootstrapper for machines without the runtime. Register the `grimoire` URL protocol under the user's Software/Classes with the quoted command `"…\grimoire-app.exe" "%1"`. Update shortcuts, pin targets and icon caches. Handle upgrades from `grimoire-desktop.exe` as well as subsequent Rune installations. Accept Tauri's `/P /UPDATE /R` arguments, wait for the old app to exit before replacing files, and launch the new host once on restart. Finish Authenticode signing before updater signing.

### Linux x86-64

Build on Ubuntu 22.04 with GTK 3 and WebKitGTK 4.1. Put both executables under `usr/bin`, with a `grimoire-desktop` compatibility link. Put the runtime under `usr/lib/grimoire-desktop/{jre,sidecar}` and resolve it relative to the executable directory. Include icons and a desktop entry with `Exec=grimoire-app %u` and `MimeType=x-scheme-handler/grimoire;`. Register the desktop file on installation or AppImage desktop integration. Use the XDG file chooser portal for Wayland.

Build `Grimoire_${VERSION}_amd64.AppImage` with AppRun launching the host. Include WebKitGTK's subprocesses and resources, following the existing linuxdeploy JRE library exclusions in the release workflow. Clear AppImage library overrides for Java as in the current sidecar launcher. Keep `APPIMAGE` available to the host. The updater stages the verified type-2 image next to the original and renames it atomically. Also build `Grimoire_${VERSION}_amd64.deb` with the existing package identity and GTK/WebKit runtime dependencies. Retain the separate deb feed entry for Tauri clients. Rune deb installations use the package manager.

## Upgrade bridge from Tauri v0.1.0-alpha.x

Publish a higher SemVer than every alpha being migrated, using the existing release environment and signing key. Preserve the public key in `src-tauri/tauri.conf.json`, the repository, bundle ID, application data, channel settings and update-feed release. An installed Tauri client already understands the installer formats, so the first signed Rune release needs no separate bootstrap update.

1. Sign each final NSIS EXE, app tarball, AppImage and deb with the existing Tauri CLI using `tauri signer sign --app-version "$VERSION" "$artifact"` and the protected release signing environment. Keep the adjacent base64 `.sig` files. Verify the trusted comment contains the matching tab-delimited `version` field. Never sign a modified or repacked artifact without regenerating the signature. Use a disposable key for unpublished CI trials only.
2. Run `node scripts/release.mjs manifest "$VERSION" dist`. Its keys are `windows-x86_64`, `darwin-aarch64`, `linux-x86_64` and `linux-x86_64-deb`. The JSON carries the installer signatures. Each signature authenticates the artifact bytes and signed version. Treat JSON metadata as untrusted.
3. Upload immutable installers to release `v${VERSION}` before updating feeds. Use the workflow's `supersedes` check on each channel. An alpha updates only [alpha.json](https://github.com/Operation-Grimoire/grimoire-desktop/releases/download/update-feed/alpha.json), beta also updates alpha, and stable reaches all three. Existing channel and skip preferences still apply.
4. Before promotion, test an installed Tauri build against a staging feed using matching test keys. Verify restart, library retention, the packaged Java engine, helper login and deep links on each OS. Exercise Linux on Wayland and X11. Repeat from Rune to a second signed build. Confirm a damaged installer or mismatched feed version leaves the running installation untouched.
