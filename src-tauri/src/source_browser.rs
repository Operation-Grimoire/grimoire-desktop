//! The source browser: a separate webview window for signing in to a source or passing its
//! Cloudflare check. When it closes, or when the user chooses Done, its cookies for the source's
//! site (HttpOnly included, read through the webview's cookie manager) and its user agent go to
//! the JVM sidecar, which uses them for source requests.
//!
//! The window loads remote pages, so it has no IPC capability (see `capabilities/`), and it uses
//! its own profile folder on Windows and Linux. macOS cannot choose the folder; there it shares
//! the app's default website data store.

use crate::sidecar::SidecarManager;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex};
use tauri::webview::{Cookie, NewWindowResponse, PageLoadEvent};
use tauri::{AppHandle, Emitter, Manager, Runtime, Url, WebviewUrl, WebviewWindow, WebviewWindowBuilder, Window, WindowEvent};

pub const LABEL: &str = "source-browser";
const CLEANUP_LABEL: &str = "source-browser-cleanup";
const CLOSED_EVENT: &str = "source-browser://closed";
const MAX_SITES: usize = 8;

#[derive(Clone, Debug)]
struct Session {
    /// Registrable domains whose cookies are handed to the sidecar.
    sites: Vec<String>,
    user_agent: Option<String>,
    login_url: String,
    success_url: Option<String>,
    capturing: bool,
    /// Set once the cookies were captured, so the close request may proceed.
    closing: bool,
    /// The last save failed; closing again discards the session instead of trapping the window.
    save_failed: bool,
    /// The app was told this window closed.
    reported: bool,
    /// The browser's cookies for `sites` when the visit started or was last saved. One missing at
    /// the next save was dropped in the browser (a sign-out), so the sidecar drops it too.
    known: HashSet<CookieId>,
    /// Cookie values when the visit started, to tell whether the visit changed anything (a solved
    /// browser check sets a new clearance cookie). None when they could not be read.
    visit_start: Option<HashMap<CookieId, String>>,
}

/// RFC 6265 identity of a cookie: name, domain (lowercase, no leading dot) and path.
type CookieId = (String, String, String);

#[derive(Default)]
pub struct SourceBrowser {
    session: Mutex<Option<Session>>,
    /// Serializes opening, so two quick requests cannot both build the window.
    open_lock: tokio::sync::Mutex<()>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct OpenRequest {
    url: String,
    title: String,
    sites: Vec<String>,
    user_agent: Option<String>,
    success_url: Option<String>,
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
struct ClosedPayload {
    sites: Vec<String>,
    imported: usize,
    /// Cookies that are new, or have a new value, since the visit started; None when unknown.
    changed: Option<usize>,
    closed: bool,
    error: Option<String>,
}

fn parse_web_url(raw: &str) -> Result<Url, String> {
    let trimmed = raw.trim();
    let url = Url::parse(trimmed).map_err(|_| "That address cannot be opened.".to_string())?;
    if trimmed.len() > 2048 || !matches!(url.scheme(), "http" | "https") || url.host_str().is_none() {
        return Err("Only http(s) addresses can be opened.".into());
    }
    Ok(url)
}

fn valid_site(site: &str) -> bool {
    !site.is_empty()
        && site.len() <= 253
        && !site.starts_with('.')
        && site.chars().all(|c| c.is_ascii_alphanumeric() || c == '.' || c == '-' || c == ':')
}

fn valid_user_agent(ua: &str) -> bool {
    !ua.is_empty() && ua.len() <= 512 && ua.chars().all(|c| (' '..='~').contains(&c))
}

/// True when a cookie for `domain` belongs to one of `sites` (the site itself or a subdomain).
fn in_sites(domain: &str, sites: &[String]) -> bool {
    let domain = domain.trim_start_matches('.').to_ascii_lowercase();
    sites.iter().any(|site| domain == *site || domain.ends_with(&format!(".{site}")))
}

/// The cookie as the sidecar's `importBrowserCookies` reads it. The webview's cookie API strips the
/// leading dot that marks a domain cookie, so cookies count as domain cookies except `__Host-`
/// ones, which are host-only by definition. Cloudflare's `cf_clearance` is a domain cookie.
fn cookie_json(cookie: &Cookie<'_>) -> Value {
    let host_only = cookie.name().to_ascii_lowercase().starts_with("__host-");
    json!({
        "name": cookie.name(),
        "value": cookie.value(),
        "domain": cookie.domain().unwrap_or_default(),
        "path": cookie.path().unwrap_or("/"),
        "hostOnly": host_only,
        "secure": cookie.secure().unwrap_or(false),
        "httpOnly": cookie.http_only().unwrap_or(false),
        "expires": cookie.expires_datetime().map(|at| at.unix_timestamp()),
        "sameSite": cookie.same_site().map(|s| s.to_string()),
    })
}

fn cookie_id(cookie: &Cookie<'_>) -> CookieId {
    (
        cookie.name().to_string(),
        cookie.domain().unwrap_or_default().trim_start_matches('.').to_ascii_lowercase(),
        cookie.path().unwrap_or("/").to_string(),
    )
}

/// The browser's cookies for `sites`. WebView2 deadlocks when cookies are read on the event-loop
/// thread, so this reads them on a blocking thread.
async fn site_cookies(window: WebviewWindow, sites: Vec<String>) -> Result<Vec<Cookie<'static>>, String> {
    tauri::async_runtime::spawn_blocking(move || {
        window
            .cookies()
            .map(|all| all.into_iter().filter(|c| in_sites(c.domain().unwrap_or_default(), &sites)).collect())
            .map_err(|e| format!("Could not read browser cookies: {e}"))
    })
    .await
    .map_err(|e| format!("Could not read browser cookies: {e}"))?
}

/// Starts a visit: records what the browser already holds for `sites`, so a later save can tell
/// what it dropped and what changed. Without it a save only adds cookies, the safe failure.
async fn start_visit(app: &AppHandle, window: WebviewWindow, sites: Vec<String>) {
    let cookies = site_cookies(window, sites).await;
    let state = app.state::<SourceBrowser>();
    if let Ok(mut guard) = state.session.lock() {
        if let Some(session) = guard.as_mut() {
            // A failed read leaves the start unknown rather than empty, so no cookie counts as new.
            session.visit_start = cookies.ok().map(|cookies| {
                session.known.extend(cookies.iter().map(cookie_id));
                cookies.iter().map(|c| (cookie_id(c), c.value().to_string())).collect()
            });
        }
    };
}

/// How many of `cookies` are new or have a new value compared with `start`.
fn changed_since(start: &HashMap<CookieId, String>, cookies: &[Cookie<'_>]) -> usize {
    cookies.iter().filter(|c| start.get(&cookie_id(c)).map(String::as_str) != Some(c.value())).count()
}

/// Cookies the browser held before and no longer does: the sidecar removes its copies.
fn dropped(known: &HashSet<CookieId>, now: &HashSet<CookieId>, sites: &[String]) -> Vec<Value> {
    let mut gone: Vec<&CookieId> = known.difference(now).filter(|(_, domain, _)| in_sites(domain, sites)).collect();
    gone.sort();
    gone.into_iter().map(|(name, domain, path)| json!({ "name": name, "domain": domain, "path": path })).collect()
}

fn strip_query(url: &str) -> &str {
    let end = url.find(['?', '#']).unwrap_or(url.len());
    url[..end].trim_end_matches('/')
}

/// `WebViewLoginSource.loginSuccessUrl` semantics: reaching a URL containing it ends the login,
/// unless that is still the login page itself.
fn is_success_url(url: &str, login_url: &str, success: &str) -> bool {
    !success.is_empty() && url.contains(success) && strip_query(url) != strip_query(login_url)
}

fn profile_dir<R: Runtime>(app: &AppHandle<R>) -> Option<std::path::PathBuf> {
    app.path().app_local_data_dir().ok().map(|dir| dir.join("source-browser"))
}

fn with_profile<'a, R: Runtime, M: Manager<R>>(
    builder: WebviewWindowBuilder<'a, R, M>,
    app: &AppHandle<R>,
) -> WebviewWindowBuilder<'a, R, M> {
    // WKWebView cannot use a custom folder; macOS keeps the default store.
    if cfg!(target_os = "macos") {
        return builder;
    }
    match profile_dir(app) {
        Some(dir) => builder.data_directory(dir),
        None => builder,
    }
}

#[tauri::command]
pub async fn open_source_browser(app: AppHandle, request: OpenRequest) -> Result<(), String> {
    let url = parse_web_url(&request.url)?;
    let mut sites: Vec<String> = request
        .sites
        .iter()
        .map(|s| s.trim().trim_start_matches('.').to_ascii_lowercase())
        .filter(|s| valid_site(s))
        .collect();
    sites.sort();
    sites.dedup();
    if sites.is_empty() || sites.len() > MAX_SITES {
        return Err("This source has no website to open.".into());
    }
    let title: String = request.title.chars().filter(|c| !c.is_control()).take(200).collect();
    let user_agent = request.user_agent.map(|ua| ua.trim().to_string()).filter(|ua| valid_user_agent(ua));
    let success_url = request
        .success_url
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty() && s.len() <= 2048);

    let state = app.state::<SourceBrowser>();
    let _opening = state.open_lock.lock().await;
    let session = Session {
        sites,
        user_agent: user_agent.clone(),
        login_url: url.to_string(),
        success_url,
        capturing: false,
        closing: false,
        save_failed: false,
        reported: false,
        known: HashSet::new(),
        visit_start: None,
    };

    if let Some(window) = app.get_webview_window(LABEL) {
        // Reuse the open window: its user agent and profile stay the same.
        if let Ok(mut guard) = state.session.lock() {
            if let Some(current) = guard.as_mut() {
                if current.capturing || current.closing {
                    return Err("The source browser is saving its session. Try again in a moment.".into());
                }
                // A new visit: an earlier failed save must not let this one close unsaved.
                current.save_failed = false;
                current.reported = false;
                // The newly opened source's sites come first, so the cap never drops them.
                let mut sites = session.sites.clone();
                for site in &current.sites {
                    if !sites.contains(site) {
                        sites.push(site.clone());
                    }
                }
                sites.truncate(MAX_SITES);
                current.sites = sites;
                current.login_url = session.login_url.clone();
                current.success_url = session.success_url.clone();
            } else {
                *guard = Some(session);
            }
        }
        let sites = state.session.lock().ok().and_then(|guard| guard.as_ref().map(|s| s.sites.clone()));
        start_visit(&app, window.clone(), sites.unwrap_or_default()).await;
        let _ = window.set_title(&title);
        window.navigate(url).map_err(|e| format!("Could not open the page: {e}"))?;
        let _ = window.unminimize();
        let _ = window.set_focus();
        return Ok(());
    }

    let session_sites = session.sites.clone();
    if let Ok(mut guard) = state.session.lock() {
        *guard = Some(session);
    }
    // The window starts blank, so the visit's starting cookies are read before the page can set any.
    let blank = Url::parse("about:blank").map_err(|e| e.to_string())?;
    let mut builder = WebviewWindowBuilder::new(&app, LABEL, WebviewUrl::External(blank))
        .title(title)
        .inner_size(1024.0, 768.0)
        .min_inner_size(480.0, 400.0)
        .center()
        // Social sign-in opens its account chooser with window.open; WebView2's own popup window
        // shares this profile, so the session lands in the right cookie store.
        .on_new_window(|_, _| NewWindowResponse::Allow)
        .on_page_load(|window, payload| {
            if payload.event() != PageLoadEvent::Finished || !matches!(payload.url().scheme(), "http" | "https") {
                return;
            }
            let app = window.app_handle().clone();
            let done = app
                .state::<SourceBrowser>()
                .session
                .lock()
                .ok()
                .and_then(|guard| guard.clone())
                .and_then(|session| {
                    let success = session.success_url?;
                    Some(is_success_url(payload.url().as_str(), &session.login_url, &success))
                })
                .unwrap_or(false);
            if done {
                capture(app, true);
            }
        });
    if let Some(ua) = user_agent.as_deref() {
        builder = builder.user_agent(ua);
    }
    builder = with_profile(builder, &app);
    let window = builder.build().map_err(|e| {
        if let Ok(mut guard) = state.session.lock() {
            *guard = None;
        }
        format!("Could not open the source browser: {e}")
    })?;
    start_visit(&app, window.clone(), session_sites).await;
    if let Err(e) = window.navigate(url) {
        let _ = window.destroy();
        return Err(format!("Could not open the page: {e}"));
    }
    Ok(())
}

/// Saves the session now. With `close`, the window closes afterwards (the app's Done button).
#[tauri::command]
pub async fn capture_source_browser(app: AppHandle, close: bool) -> Result<(), String> {
    if app.get_webview_window(LABEL).is_none() {
        return Err("The source browser is not open.".into());
    }
    capture(app, close);
    Ok(())
}

/// Deletes the site's cookies from the source browser's profile too, so the next visit starts
/// signed out. Opens a hidden window on that profile when the browser is closed.
#[tauri::command]
pub async fn clear_source_browser_site(app: AppHandle, site: String) -> Result<usize, String> {
    let site = site.trim().trim_start_matches('.').to_ascii_lowercase();
    if !valid_site(&site) {
        return Err("Invalid site.".into());
    }
    let (window, temporary) = match app.get_webview_window(LABEL) {
        Some(window) => (window, false),
        None => {
            let blank = Url::parse("about:blank").map_err(|e| e.to_string())?;
            let builder = WebviewWindowBuilder::new(&app, CLEANUP_LABEL, WebviewUrl::External(blank))
                .visible(false)
                .skip_taskbar(true);
            let window = with_profile(builder, &app)
                .build()
                .map_err(|e| format!("Could not open the browser profile: {e}"))?;
            (window, true)
        }
    };
    let sites = vec![site];
    let target = window.clone();
    // WebView2 deadlocks when cookies are read on the event-loop thread.
    let removed = tauri::async_runtime::spawn_blocking(move || -> Result<usize, String> {
        let cookies = target.cookies().map_err(|e| format!("Could not read browser cookies: {e}"))?;
        let mut removed = 0;
        for cookie in cookies {
            if in_sites(cookie.domain().unwrap_or_default(), &sites) && target.delete_cookie(cookie).is_ok() {
                removed += 1;
            }
        }
        Ok(removed)
    })
    .await
    .map_err(|e| format!("Could not clear browser cookies: {e}"));
    if temporary {
        let _ = window.destroy();
    }
    removed?
}

/// Handles the source browser's window events; returns true when the event belonged to it.
pub fn on_window_event(window: &Window, event: &WindowEvent) -> bool {
    match window.label() {
        LABEL => {}
        CLEANUP_LABEL => return true,
        _ => return false,
    }
    let app = window.app_handle().clone();
    match event {
        WindowEvent::CloseRequested { api, .. } => {
            let may_close = app
                .state::<SourceBrowser>()
                .session
                .lock()
                .ok()
                .and_then(|guard| guard.as_ref().map(|s| s.closing || s.save_failed))
                .unwrap_or(true);
            if !may_close {
                api.prevent_close();
                capture(app, true);
            }
        }
        WindowEvent::Destroyed => {
            let unreported = app
                .state::<SourceBrowser>()
                .session
                .lock()
                .ok()
                .and_then(|mut guard| guard.take())
                .filter(|session| !session.reported);
            // Closed without a save (after a failed one): the app still has to drop its Done card.
            if let Some(session) = unreported {
                let _ = app.emit_to(
                    "main",
                    CLOSED_EVENT,
                    ClosedPayload { sites: session.sites, imported: 0, changed: Some(0), closed: true, error: None },
                );
            }
        }
        _ => {}
    }
    true
}

/// Closes the source browser without saving, for app shutdown.
pub fn close_without_saving<R: Runtime>(app: &AppHandle<R>) {
    for label in [LABEL, CLEANUP_LABEL] {
        if let Some(window) = app.get_webview_window(label) {
            let _ = window.destroy();
        }
    }
}

fn capture(app: AppHandle, close: bool) {
    let session = {
        let state = app.state::<SourceBrowser>();
        let Ok(mut guard) = state.session.lock() else { return };
        let Some(session) = guard.as_mut() else { return };
        if session.capturing {
            return;
        }
        session.capturing = true;
        session.clone()
    };
    tauri::async_runtime::spawn(async move {
        let window = app.get_webview_window(LABEL);
        let result = match window.clone() {
            Some(window) => import(&app, window, &session).await,
            None => Err("The source browser closed before its session was saved.".into()),
        };
        // A failed save keeps the window open, so the session is not lost to a passing error.
        let closed = close && result.is_ok();
        let state = app.state::<SourceBrowser>();
        let result = result.map(|(count, changed, now)| {
            if let Ok(mut guard) = state.session.lock() {
                if let Some(current) = guard.as_mut() {
                    // The saved state is the new starting point; sites added meanwhile keep theirs.
                    current.known.retain(|(_, domain, _)| !in_sites(domain, &session.sites));
                    current.known.extend(now);
                }
            }
            (count, changed)
        });
        if let Ok(mut guard) = state.session.lock() {
            if let Some(current) = guard.as_mut() {
                current.capturing = false;
                current.closing = closed;
                current.save_failed = result.is_err();
                current.reported = closed;
            }
        }
        let (imported, changed, error) = match result {
            Ok((count, changed)) => (count, changed, None),
            Err(err) if close => (
                0,
                Some(0),
                Some(format!("{err} The browser window stays open: try Done again, or close it to discard the session.")),
            ),
            Err(err) => (0, Some(0), Some(err)),
        };
        let _ = app.emit_to(
            "main",
            CLOSED_EVENT,
            ClosedPayload { sites: session.sites.clone(), imported, changed, closed, error },
        );
        if closed {
            if let Some(window) = window {
                let _ = window.destroy();
            }
        }
    });
}

/// Saves the browser's cookies for the session's sites; returns how many were sent, how many
/// changed during the visit, and the cookies the browser now holds.
async fn import(
    app: &AppHandle,
    window: WebviewWindow,
    session: &Session,
) -> Result<(usize, Option<usize>, HashSet<CookieId>), String> {
    let cookies = site_cookies(window, session.sites.clone()).await?;
    let now: HashSet<CookieId> = cookies.iter().map(cookie_id).collect();
    let removed = dropped(&session.known, &now, &session.sites);
    let json: Vec<Value> = cookies.iter().map(cookie_json).collect();
    let sidecar = app
        .try_state::<Arc<SidecarManager>>()
        .ok_or("The Grimoire engine is not running.")?;
    // A merge: cookies the engine set through its own requests never reached the browser, so only
    // the ones the browser dropped are removed.
    sidecar
        .call(
            "importBrowserCookies",
            json!({ "cookies": json, "userAgent": session.user_agent, "removed": removed }),
        )
        .await?;
    let changed = session.visit_start.as_ref().map(|start| changed_since(start, &cookies));
    Ok((json.len(), changed, now))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cookies_match_the_site_and_its_subdomains_only() {
        let sites = vec!["example.com".to_string()];
        assert!(in_sites("example.com", &sites));
        assert!(in_sites(".example.com", &sites));
        assert!(in_sites("www.Example.com", &sites));
        assert!(!in_sites("notexample.com", &sites));
        assert!(!in_sites("example.com.evil.org", &sites));
        assert!(!in_sites("", &sites));
    }

    #[test]
    fn success_url_ignores_the_login_page() {
        let login = "https://example.com/login?next=/";
        assert!(!is_success_url("https://example.com/login", login, "example.com/"));
        assert!(is_success_url("https://example.com/account", login, "example.com/"));
        assert!(!is_success_url("https://example.com/account", login, ""));
        // A fragment or trailing slash is still the login page.
        assert!(!is_success_url("https://example.com/login/#form", "https://example.com/login", "example.com/"));
        assert!(!is_success_url("https://example.com/login#x", "https://example.com/login/", "example.com/"));
    }

    #[test]
    fn only_cookies_the_browser_dropped_are_removed() {
        let id = |name: &str, domain: &str| (name.to_string(), domain.to_string(), "/".to_string());
        let sites = vec!["example.com".to_string()];
        let known: HashSet<CookieId> = [id("session", "example.com"), id("kept", "www.example.com"), id("other", "other.org")].into();
        let now: HashSet<CookieId> = [id("kept", "www.example.com"), id("new", "example.com")].into();
        let removed = dropped(&known, &now, &sites);
        assert_eq!(removed, vec![json!({ "name": "session", "domain": "example.com", "path": "/" })]);
        let cookie = Cookie::build(("sid", "1")).domain(".Example.com").build();
        assert_eq!(cookie_id(&cookie), id("sid", "example.com"));
    }

    #[test]
    fn a_visit_changed_only_new_or_rewritten_cookies() {
        let cookie = |name: &str, value: &str| Cookie::build((name.to_string(), value.to_string())).domain("example.com").path("/").build();
        let start: HashMap<CookieId, String> =
            [cookie("same", "1"), cookie("cf_clearance", "old")].iter().map(|c| (cookie_id(c), c.value().to_string())).collect();
        assert_eq!(changed_since(&start, &[cookie("same", "1")]), 0);
        assert_eq!(changed_since(&start, &[cookie("same", "1"), cookie("cf_clearance", "new")]), 1);
        assert_eq!(changed_since(&start, &[cookie("login", "me")]), 1);
    }

    #[test]
    fn only_web_urls_open() {
        assert!(parse_web_url("https://example.com/novel/1").is_ok());
        assert!(parse_web_url("http://example.com").is_ok());
        assert!(parse_web_url("file:///etc/passwd").is_err());
        assert!(parse_web_url("tauri://localhost").is_err());
        assert!(parse_web_url("javascript:alert(1)").is_err());
    }

    #[test]
    fn cookie_json_marks_domain_and_host_cookies() {
        let cookie = Cookie::build(("cf_clearance", "v"))
            .domain(".example.com")
            .path("/")
            .secure(true)
            .http_only(true)
            .build();
        let json = cookie_json(&cookie);
        assert_eq!(json["domain"], "example.com");
        assert_eq!(json["hostOnly"], false);
        assert_eq!(json["httpOnly"], true);
        let host = Cookie::build(("__Host-id", "v")).domain("example.com").path("/").secure(true).build();
        assert_eq!(cookie_json(&host)["hostOnly"], true);
    }

    #[test]
    fn user_agents_and_sites_are_validated() {
        assert!(valid_user_agent("Mozilla/5.0 (Windows NT 10.0; Win64; x64)"));
        assert!(!valid_user_agent("bad\nagent"));
        assert!(valid_site("example.co.uk"));
        assert!(!valid_site(".example.com"));
        assert!(!valid_site("exa mple.com"));
        assert!(!valid_site(""));
        assert!(valid_site("localhost:8080"));
        assert!(valid_site(&"a".repeat(253)));
        assert!(!valid_site(&"a".repeat(254)));
        assert!(!valid_user_agent(""));
        assert!(valid_user_agent(&"a".repeat(512)));
        assert!(!valid_user_agent(&"a".repeat(513)));
    }
}
