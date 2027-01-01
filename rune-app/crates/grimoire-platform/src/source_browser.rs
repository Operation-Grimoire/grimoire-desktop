//! Blocking JSON IPC. Never put the URL or the returned credentials on the command line.
use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};
use std::{
    io::{Read, Write},
    process::{Command, Stdio},
    sync::Mutex,
};

#[derive(Clone, Copy, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Purpose {
    Login,
    Verify,
    #[default]
    Browse,
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SourceBrowserRequest {
    /// Stable extension/source ID. This determines the isolated profile, even across mirrors.
    pub source_id: String,
    pub url: String,
    pub title: String,
    pub sites: Vec<String>,
    pub user_agent: Option<String>,
    pub success_url: Option<String>,
    #[serde(default)]
    pub follow_navigation: bool,
    #[serde(default)]
    pub purpose: Purpose,
}

#[derive(Serialize, Deserialize)]
pub struct SourceBrowserResult {
    pub final_url: Option<String>,
    pub visited_origins: Vec<String>,
    pub user_agent: Option<String>,
    pub cookies: Vec<BrowserCookie>,
    #[serde(default)]
    pub removed: Vec<RemovedCookie>,
    pub cancelled: bool,
}

#[derive(Serialize, Deserialize)]
pub struct RemovedCookie {
    pub name: String,
    pub domain: String,
    pub path: String,
}

pub fn supported() -> bool {
    #[cfg(target_os = "macos")]
    {
        objc2::available!(macos = 14.0)
    }
    #[cfg(not(target_os = "macos"))]
    {
        true
    }
}

/// Wire format consumed by the sidecar's importBrowserCookies.
#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BrowserCookie {
    pub name: String,
    pub value: String,
    pub domain: String,
    pub path: String,
    pub host_only: bool,
    pub secure: bool,
    pub http_only: bool,
    pub expires: Option<i64>,
    pub same_site: Option<String>,
}

// Only one explicit visit may be active in a desktop process. The UI can
// interrupt a blocking visit when it closes, without inheriting its pipes.
static ACTIVE: Mutex<Option<std::process::Child>> = Mutex::new(None);
pub fn cancel_visit() {
    if let Some(child) = ACTIVE.lock().unwrap().as_mut() {
        let _ = child.kill();
    }
}

/// Run on a blocking worker. The installed helper lives beside the host executable.
pub fn launch_source_browser(req: SourceBrowserRequest) -> Result<SourceBrowserResult> {
    let helper = std::env::current_exe()?.with_file_name(format!(
        "grimoire-source-browser{}",
        std::env::consts::EXE_SUFFIX
    ));
    let input = serde_json::to_vec(&req)?;
    let mut command = Command::new(helper);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x08000000); // CREATE_NO_WINDOW, keep the standard pipes.
    }
    let mut active = ACTIVE.lock().unwrap();
    ensure!(active.is_none(), "another browser is already open");
    let mut child = command
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .context("starting source browser")?;
    let mut stdout = child.stdout.take().unwrap();
    let stdin = child.stdin.take().unwrap();
    *active = Some(child);
    drop(active);
    let written = {
        let mut pipe = stdin;
        pipe.write_all(&input)
    };
    let mut output = Vec::new();
    let read = stdout.read_to_end(&mut output);
    let mut child = ACTIVE.lock().unwrap().take().unwrap();
    let status = child.wait()?;
    eprintln!("Source browser exited with {status}");
    written?;
    read?;
    ensure!(status.success(), "source browser failed ({status})");
    Ok(serde_json::from_slice(&output)?)
}

#[derive(Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct LegacyUpdates {
    pub update_channel: Option<String>,
    pub skipped_update_version: String,
}

/// Called on a blocking worker on upgrade, before the automatic update check.
pub fn legacy_updates() -> Option<LegacyUpdates> {
    #[cfg(not(target_os = "macos"))]
    let dir = dirs::data_local_dir()?.join("io.grimoire.desktop");
    #[cfg(target_os = "macos")]
    let dir = dirs::home_dir()?.join("Library/WebKit/io.grimoire.desktop");
    if !dir.is_dir() {
        return None;
    }
    let exe = std::env::current_exe().ok()?.with_file_name(format!(
        "grimoire-source-browser{}",
        std::env::consts::EXE_SUFFIX
    ));
    let mut command = Command::new(exe);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x08000000);
    }
    let output = command
        .arg("--upgrade-preferences")
        .stderr(Stdio::null())
        .output()
        .ok()?;
    if !output.status.success() {
        return None;
    }
    serde_json::from_slice(&output.stdout).ok()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn round_trip_login_and_result() {
        let request = json!({"sourceId":"source", "url":"https://example.org", "title":"Login",
          "sites":["example.org"], "purpose":"login", "successUrl":"/home",
          "followNavigation":false, "userAgent":null});
        let req: SourceBrowserRequest = serde_json::from_value(request.clone()).unwrap();
        assert_eq!(serde_json::to_value(req).unwrap(), request);
        let response = json!({"final_url":"https://example.org/home", "visited_origins":["https://example.org"],
            "user_agent":"Test", "cookies":[{"name":"a", "value":"b", "domain":"example.org",
            "path":"/", "hostOnly":false, "httpOnly":true, "secure":true, "expires":null, "sameSite":null}],
            "removed":[], "cancelled":false});
        let res: SourceBrowserResult = serde_json::from_value(response.clone()).unwrap();
        assert_eq!(serde_json::to_value(res).unwrap(), response);
    }
}
