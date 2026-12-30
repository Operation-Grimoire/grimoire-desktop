//! The channel JSON is untrusted. Only a verified artifact with a matching
//! signed version can cross the install boundary.
use anyhow::{Context, Result, ensure};
use base64::{Engine, engine::general_purpose::STANDARD};
use minisign_verify::{PublicKey, Signature};
use reqwest::{Client, StatusCode, Url};
use semver::Version;
use serde::Deserialize;
use std::{
    collections::HashMap,
    io::{Read, Seek, Write},
    time::Duration,
};
use tempfile::NamedTempFile;

const DOWNLOADS: &str = "https://github.com/Operation-Grimoire/grimoire-desktop/releases/download";
const PUBLIC_KEY: &str = "dW50cnVzdGVkIGNvbW1lbnQ6IG1pbmlzaWduIHB1YmxpYyBrZXk6IDRCRTNGQkQyN0ZDMjQ2MEUKUldRT1JzSi8wdnZqU3g3M1dBOUJ1K29CbEJMdDJ1ZEZiQU5ncEpzeHBzbStrclliVkdwRVB0YWIK";
const MAX_FEED: usize = 1024 * 1024;
const MAX_PACKAGE: u64 = 2 * 1024 * 1024 * 1024;

#[derive(Clone, Copy, Debug, Default, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Channel {
    Stable,
    Beta,
    #[default]
    Alpha,
}

impl Channel {
    pub fn endpoint(self) -> String {
        let name = match self {
            Self::Stable => "stable",
            Self::Beta => "beta",
            Self::Alpha => "alpha",
        };
        format!("{DOWNLOADS}/update-feed/{name}.json")
    }
}

#[derive(Deserialize)]
struct Feed {
    version: String,
    platforms: HashMap<String, Artifact>,
}

#[derive(Clone, Deserialize)]
struct Artifact {
    url: String,
    signature: String,
}

#[derive(Clone)]
pub struct Update {
    version: Version,
    artifact: Artifact,
}

/// Owns the temporary file. Dropping it cancels the pending installation.
pub struct VerifiedUpdate(NamedTempFile);

pub fn target() -> Result<&'static str> {
    match (std::env::consts::OS, std::env::consts::ARCH) {
        ("windows", "x86_64") => Ok("windows-x86_64"),
        ("macos", "aarch64") => Ok("darwin-aarch64"),
        ("linux", "x86_64") => Ok("linux-x86_64"),
        _ => anyhow::bail!("no update target for this machine"),
    }
}

fn version(raw: &str) -> Result<Version> {
    Ok(Version::parse(raw.strip_prefix('v').unwrap_or(raw))?)
}

fn select(
    feed: &[u8],
    platform: &str,
    current: &Version,
    skip: Option<&Version>,
) -> Result<Option<Update>> {
    let mut feed: Feed = serde_json::from_slice(feed)?;
    let version = version(&feed.version)?;
    if !version.cmp_precedence(current).is_gt() || Some(&version) == skip {
        return Ok(None);
    }
    let artifact = feed
        .platforms
        .remove(platform)
        .context("missing update target")?;
    let url = Url::parse(&artifact.url)?;
    ensure!(
        url.scheme() == "https"
            && url.has_host()
            && url.username().is_empty()
            && url.password().is_none(),
        "invalid update URL"
    );
    Ok(Some(Update { version, artifact }))
}

fn client() -> Result<Client> {
    Ok(Client::builder()
        .https_only(true)
        .user_agent("Grimoire-Desktop")
        .connect_timeout(Duration::from_secs(15))
        .read_timeout(Duration::from_secs(30))
        .build()?)
}

/// A channel without a published feed (404) has no offer.
pub async fn check(
    channel: Channel,
    current: &Version,
    skip: Option<&Version>,
) -> Result<Option<Update>> {
    let mut response = client()?.get(channel.endpoint()).send().await?;
    if response.status() == StatusCode::NOT_FOUND {
        return Ok(None);
    }
    response = response.error_for_status()?;
    let mut bytes = Vec::new();
    while let Some(chunk) = response.chunk().await? {
        ensure!(
            bytes.len() + chunk.len() <= MAX_FEED,
            "oversized update feed"
        );
        bytes.extend_from_slice(&chunk);
    }
    select(&bytes, target()?, current, skip)
}

impl Update {
    pub fn version(&self) -> &Version {
        &self.version
    }

    /// The progress callback receives downloaded and optional total bytes.
    pub async fn download(
        self,
        mut progress: impl FnMut(u64, Option<u64>),
    ) -> Result<VerifiedUpdate> {
        let mut response = client()?
            .get(self.artifact.url)
            .send()
            .await?
            .error_for_status()?;
        let total = response.content_length();
        let mut downloaded = 0;
        let suffix = if cfg!(windows) { ".exe" } else { ".update" };
        let mut file = tempfile::Builder::new()
            .prefix("grimoire-")
            .suffix(suffix)
            .tempfile()?;
        while let Some(chunk) = response.chunk().await? {
            downloaded += chunk.len() as u64;
            ensure!(downloaded <= MAX_PACKAGE, "oversized update package");
            file.write_all(&chunk)?;
            progress(downloaded, total);
        }
        // Hash the exact staged file off the async executor.
        tokio::task::spawn_blocking(move || {
            file.rewind()?;
            verify(
                &mut file,
                &self.artifact.signature,
                PUBLIC_KEY,
                &self.version,
            )?;
            file.rewind()?;
            Ok(VerifiedUpdate(file))
        })
        .await?
    }
}

fn verify(mut input: impl Read, signature: &str, key: &str, announced: &Version) -> Result<()> {
    let decode = |s: &str| -> Result<String> { Ok(String::from_utf8(STANDARD.decode(s.trim())?)?) };
    let key = PublicKey::decode(&decode(key)?)?;
    let signature = Signature::decode(&decode(signature)?)?;
    let mut verifier = key.verify_stream(&signature)?;
    let mut buf = [0; 64 * 1024];
    loop {
        let n = input.read(&mut buf)?;
        if n == 0 {
            break;
        }
        verifier.update(&buf[..n]);
    }
    verifier.finalize()?;
    // Tauri's requireSignedVersion checks this tab-separated field only after
    // the global signature has authenticated the trusted comment.
    let signed = signature
        .trusted_comment()
        .split('\t')
        .find_map(|v| v.strip_prefix("version:"))
        .context("missing signed version")?;
    ensure!(&version(signed)? == announced, "signed version mismatch");
    Ok(())
}

/// Probe the actual staging directory, including mounts and parent ACLs.
#[cfg(any(unix, test))]
fn replaceable(path: &std::path::Path, bundle: bool) -> bool {
    if !path.is_absolute()
        || !path
            .symlink_metadata()
            .is_ok_and(|m| if bundle { m.is_dir() } else { m.is_file() })
    {
        return false;
    }
    path.parent()
        .is_some_and(|parent| NamedTempFile::new_in(parent).is_ok())
}

#[cfg(target_os = "linux")]
pub fn can_install() -> bool {
    std::env::var_os("APPIMAGE").is_some_and(|p| replaceable(std::path::Path::new(&p), false))
}

#[cfg(target_os = "macos")]
pub fn can_install() -> bool {
    std::env::current_exe().is_ok_and(|exe| {
        exe.ancestors().nth(3).is_some_and(|app| {
            app.extension().is_some_and(|ext| ext == "app")
                && exe.starts_with(app.join("Contents/MacOS"))
                && replaceable(app, true)
        })
    })
}

#[cfg(windows)]
pub fn can_install() -> bool {
    true
}

const FAILURE: &str = "update-interrupted";

pub fn take_failure(dir: &std::path::Path) -> bool {
    std::fs::remove_file(dir.join(FAILURE)).is_ok()
}

#[cfg(any(windows, test))]
pub fn clean_installers(dir: &std::path::Path) {
    let cache = dir.join("installers");
    if !cache.symlink_metadata().is_ok_and(|m| m.is_dir()) {
        return;
    }
    let Ok(entries) = std::fs::read_dir(cache) else {
        return;
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        if let Some(id) = name
            .to_str()
            .and_then(|n| n.strip_prefix("grimoire-"))
            .and_then(|n| n.strip_suffix(".exe"))
            && id.len() == 16
            && id.bytes().all(|b| b.is_ascii_alphanumeric())
            && entry.file_type().is_ok_and(|t| t.is_file())
        {
            let _ = std::fs::remove_file(entry.path());
        }
    }
}

impl VerifiedUpdate {
    /// Stop the JVM and save application state first. On success exit promptly.
    pub fn install(self, dir: &std::path::Path) -> Result<()> {
        #[cfg(windows)]
        let outcome = install(self.0, dir);
        #[cfg(not(windows))]
        let outcome = install(self.0);
        if outcome.is_err() {
            // No paths, diagnostics or installer output are persisted.
            let _ = std::fs::File::create_new(dir.join(FAILURE));
        }
        outcome
    }
}

#[cfg(windows)]
fn install(mut file: NamedTempFile, dir: &std::path::Path) -> Result<()> {
    let cache = dir.join("installers");
    std::fs::create_dir_all(&cache)?;
    ensure!(
        cache.symlink_metadata()?.is_dir(),
        "invalid installer directory"
    );
    let mut staged = tempfile::Builder::new()
        .prefix("grimoire-")
        .rand_bytes(16)
        .suffix(".exe")
        .tempfile_in(cache)?;
    file.rewind()?;
    std::io::copy(&mut file, &mut staged)?;
    staged.flush()?;
    // Close the writable handle before CreateProcess. NSIS must outlive us.
    let path = staged.into_temp_path();
    std::process::Command::new(&path)
        .args(["/P", "/UPDATE", "/R"])
        .spawn()?;
    path.keep()?;
    Ok(())
}

#[cfg(target_os = "linux")]
fn install(file: NamedTempFile) -> Result<()> {
    let path = std::path::PathBuf::from(
        std::env::var_os("APPIMAGE")
            .context("only AppImage installs support automatic replacement")?,
    );
    ensure!(path.is_absolute(), "invalid AppImage path");
    replace_appimage(file, &path)
}

#[cfg(target_os = "linux")]
fn replace_appimage(mut file: NamedTempFile, path: &std::path::Path) -> Result<()> {
    use std::os::unix::fs::PermissionsExt;
    let meta = path.symlink_metadata()?;
    ensure!(meta.is_file(), "expected a regular AppImage");
    for mut input in [std::fs::File::open(path)?, file.reopen()?] {
        let mut header = [0u8; 11];
        input.read_exact(&mut header)?;
        ensure!(
            header.starts_with(b"\x7fELF") && header[8..] == *b"AI\x02",
            "invalid AppImage"
        );
    }
    let mut staged = NamedTempFile::new_in(path.parent().context("missing AppImage parent")?)?;
    std::io::copy(&mut file, &mut staged)?;
    staged
        .as_file()
        .set_permissions(std::fs::Permissions::from_mode(
            meta.permissions().mode() & 0o777,
        ))?;
    staged.as_file().sync_all()?;
    staged.persist(path)?;
    Ok(())
}

#[cfg(any(target_os = "macos", test))]
pub fn bundle_executable(bundle: &std::path::Path) -> Result<std::path::PathBuf> {
    let macos = bundle.join("Contents/MacOS");
    ["grimoire-app", "grimoire-desktop"]
        .iter()
        .map(|name| macos.join(name))
        .find(|path| path.is_file())
        .context("missing desktop executable")
}

#[cfg(target_os = "macos")]
fn install(file: NamedTempFile) -> Result<()> {
    use std::{ffi::CString, os::unix::ffi::OsStrExt};
    let exe = std::env::current_exe()?;
    let app = exe.ancestors().nth(3).context("missing bundle")?;
    ensure!(
        app.extension().is_some_and(|ext| ext == "app")
            && exe.starts_with(app.join("Contents/MacOS")),
        "not running inside an app bundle"
    );
    let staging = tempfile::tempdir_in(app.parent().context("missing bundle parent")?)?;
    tar::Archive::new(flate2::read::GzDecoder::new(file)).unpack(staging.path())?;
    let next = staging.path().join("Grimoire.app");
    ensure!(
        next.symlink_metadata()?.is_dir()
            && next.join("Contents/Info.plist").is_file()
            && bundle_executable(&next).is_ok(),
        "invalid app bundle"
    );
    let current = CString::new(app.as_os_str().as_bytes())?;
    let replacement = CString::new(next.as_os_str().as_bytes())?;
    // SAFETY: both pointers are valid, NUL-terminated paths for this syscall.
    // The old app moves into the temporary directory in the same atomic step.
    if unsafe { libc::renamex_np(current.as_ptr(), replacement.as_ptr(), libc::RENAME_SWAP) } != 0 {
        return Err(std::io::Error::last_os_error().into());
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    // Public fixtures from tauri-plugin-updater 2.14.1 offline_tests, including
    // the CLI signature of b"test" made with --app-version 2.0.0.
    const TEST_KEY: &str = "untrusted comment: minisign public key: A49EF4746FA6E6D7\nRWTX5qZvdPSepDGWg2bz8n6ArQnBMwgQK1geVosorcbLzcunD+KJ+cYe";
    const SIGNATURE: &str = "untrusted comment: signature from tauri secret key\nRUTX5qZvdPSepPF2zsjvP/L/TQtBLRnWRvaq+4omK1UEugtQp/USrGiI1v762sDy3id3aor7bRC9ETyeot6lMHHrWoZ5hjUM1Qc=\ntrusted comment: timestamp:1791649051\tfile:payload\tversion:2.0.0\nDDq2CLOEl5cQmC2eJRHlnZPVViOZsu1CjpPKQoei4A/XBfkDqGO0B+QMrcrHgEQ5qV3mne75tdFWhJpqUXh9AA==";
    // The public `test` payload vector from minisign-verify, signed without a version.
    const UNVERSIONED_PUBLIC_KEY: &str = "untrusted comment: minisign public key E7620F1842B4E81F\nRWQf6LRCGA9i53mlYecO4IzT51TGPpvWucNSCh1CBM0QTaLn73Y7GFO3";
    const UNVERSIONED_SIGNATURE: &str = "untrusted comment: signature from minisign secret key\nRUQf6LRCGA9i559r3g7V1qNyJDApGip8MfqcadIgT9CuhV3EMhHoN1mGTkUidF/z7SrlQgXdy8ofjb7bNJJylDOocrCo8KLzZwo=\ntrusted comment: timestamp:1633700835\tfile:test\tprehashed\nwLMDjy9FLAuxZ3q4NlEvkgtyhrr0gtTu6KC4KBJdITbbOeAi1zBIYo0v4iTgt8jJpIidRJnp94ABQkJAgAooBQ==";

    #[test]
    fn staging_and_cleanup_are_confined_to_owned_files() {
        let tmp = tempfile::tempdir().unwrap();
        let dir = tmp.path();
        let file = dir.join("reader");
        std::fs::write(&file, b"reader").unwrap();
        assert!(replaceable(&file, false));
        assert!(!replaceable(&file, true));
        assert!(!replaceable(std::path::Path::new("relative"), false));
        #[cfg(unix)]
        {
            let link = dir.join("alias");
            std::os::unix::fs::symlink(&file, &link).unwrap();
            assert!(!replaceable(&link, false));
        }
        let cache = dir.join("installers");
        std::fs::create_dir(&cache).unwrap();
        let owned = cache.join("grimoire-0123456789abcdef.exe");
        let other = cache.join("another.exe");
        for p in [&owned, &other, &dir.join(FAILURE)] {
            std::fs::write(p, b"").unwrap();
        }
        clean_installers(dir);
        assert!(other.exists() && !owned.exists());
        assert!(take_failure(dir));
        assert!(!take_failure(dir));
    }

    #[test]
    fn mac_bundle_accepts_both_desktop_generations() {
        let tmp = tempfile::tempdir().unwrap();
        let bin = tmp.path().join("Contents/MacOS");
        std::fs::create_dir_all(&bin).unwrap();
        assert!(bundle_executable(tmp.path()).is_err());
        for name in ["grimoire-desktop", "grimoire-app"] {
            let path = bin.join(name);
            std::fs::write(&path, b"fixture").unwrap();
            assert_eq!(bundle_executable(tmp.path()).unwrap(), path);
        }
    }

    #[test]
    fn alpha_manifest_respects_platform_and_skip() {
        let bytes = serde_json::to_vec(&json!({
            "version":"0.1.0-alpha.30","pub_date":"2026-01-01T00:00:00Z",
            "platforms":{
                "linux-x86_64":{"url":"https://example.org/pkg.AppImage","signature":"linux"},
                "linux-x86_64-deb":{"url":"https://example.org/pkg.deb","signature":"deb"},
                "windows-x86_64":{"url":"https://example.org/pkg.exe","signature":"windows"},
                "darwin-aarch64":{"url":"https://example.org/pkg.app.tar.gz","signature":"darwin"}
            }
        }))
        .unwrap();
        let old = version("v0.1.0-alpha.29").unwrap();
        let new = version("0.1.0-alpha.30").unwrap();
        for platform in ["windows-x86_64", "linux-x86_64", "darwin-aarch64"] {
            let offer = select(&bytes, platform, &old, None).unwrap().unwrap();
            assert_eq!(offer.version(), &new);
            let mut next: serde_json::Value = serde_json::from_slice(&bytes).unwrap();
            next["version"] = json!("0.1.0-alpha.31");
            let second = select(
                &serde_json::to_vec(&next).unwrap(),
                platform,
                offer.version(),
                None,
            )
            .unwrap()
            .unwrap();
            assert_eq!(second.version(), &version("0.1.0-alpha.31").unwrap());
            assert!(platform.starts_with(&offer.artifact.signature));
            assert!(
                select(&bytes, platform, &old, Some(&new))
                    .unwrap()
                    .is_none()
            );
            assert!(select(&bytes, platform, &new, None).unwrap().is_none());
            assert!(
                select(&bytes, platform, &Version::new(0, 1, 0), None)
                    .unwrap()
                    .is_none()
            );
        }
        assert!(select(&bytes, "unknown", &old, None).is_err());
        assert!(
            Channel::default()
                .endpoint()
                .ends_with("/update-feed/alpha.json")
        );
    }

    #[test]
    fn channel_names_are_closed_and_insecure_artifact_urls_are_rejected() {
        for channel in ["stable", "beta", "alpha"] {
            let parsed: Channel = serde_json::from_value(json!(channel)).unwrap();
            assert_eq!(
                parsed.endpoint(),
                format!("{DOWNLOADS}/update-feed/{channel}.json")
            );
        }
        assert!(serde_json::from_value::<Channel>(json!("../other")).is_err());
        for url in [
            "http://example.org/setup",
            "file:///package",
            "https://user@host/package",
        ] {
            let bytes = serde_json::to_vec(&json!({
                "version":"2.0.0", "platforms": {"test": {"url":url, "signature":"x"}}
            }))
            .unwrap();
            assert!(select(&bytes, "test", &Version::new(1, 0, 0), None).is_err());
        }
    }

    #[test]
    fn tauri_signature_passes() {
        verify(
            &b"test"[..],
            &STANDARD.encode(SIGNATURE),
            &STANDARD.encode(TEST_KEY),
            &Version::new(2, 0, 0),
        )
        .unwrap();
    }

    #[test]
    fn rejects_tampered_byte() {
        assert!(
            verify(
                &b"tesu"[..],
                &STANDARD.encode(SIGNATURE),
                &STANDARD.encode(TEST_KEY),
                &Version::new(2, 0, 0)
            )
            .is_err()
        );
    }

    #[test]
    fn rejects_wrong_key() {
        PublicKey::decode(&String::from_utf8(STANDARD.decode(super::PUBLIC_KEY).unwrap()).unwrap())
            .unwrap();
        assert!(
            verify(
                &b"test"[..],
                &STANDARD.encode(SIGNATURE),
                super::PUBLIC_KEY,
                &Version::new(2, 0, 0)
            )
            .is_err()
        );
    }

    #[test]
    fn requires_matching_signed_version() {
        assert!(
            verify(
                &b"test"[..],
                &STANDARD.encode(SIGNATURE),
                &STANDARD.encode(TEST_KEY),
                &Version::new(3, 0, 0)
            )
            .is_err()
        );
        let err = verify(
            &b"test"[..],
            &STANDARD.encode(UNVERSIONED_SIGNATURE),
            &STANDARD.encode(UNVERSIONED_PUBLIC_KEY),
            &Version::new(2, 0, 0),
        )
        .unwrap_err();
        assert_eq!(err.to_string(), "missing signed version");
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn appimage_swap_preserves_mode_and_rejects_invalid_payload() {
        use std::{fs, os::unix::fs::PermissionsExt};
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("Grimoire.AppImage");
        let header = b"\x7fELF1234AI\x02";
        fs::write(&path, header).unwrap();
        fs::set_permissions(&path, fs::Permissions::from_mode(0o755)).unwrap();
        let mut invalid = NamedTempFile::new().unwrap();
        invalid.write_all(b"wrong format").unwrap();
        invalid.rewind().unwrap();
        let err = replace_appimage(invalid, &path).unwrap_err();
        assert_eq!(err.to_string(), "invalid AppImage");
        assert_eq!(fs::read(&path).unwrap(), header);
        let mut next = NamedTempFile::new().unwrap();
        next.write_all(header).unwrap();
        next.write_all(b"new").unwrap();
        next.rewind().unwrap();
        replace_appimage(next, &path).unwrap();
        assert!(fs::read(&path).unwrap().ends_with(b"new"));
        assert_eq!(path.metadata().unwrap().permissions().mode() & 0o777, 0o755);
    }
}
