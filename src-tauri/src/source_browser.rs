//! The source browser: a separate webview window for signing in to a source or passing its
//! Cloudflare check. When it closes, or when the user chooses Done, its cookies for the source's
//! site (HttpOnly included, read through the webview's cookie manager) and its user agent go to
//! the JVM sidecar, which uses them for source requests.
//!
//! A browser check is often shown by another host than the one the app asked for: a mirrored
//! source redirects to another mirror or gateway, and Cloudflare sets its clearance there. A
//! verify visit therefore also saves the cookies the browser would send to each top-level page
//! the window reached during the visit (see [`Scope`]), and nothing for third-party frames.
//!
//! Passing the check ends a verify visit by itself: once a page finished loading with a clearance the
//! visit did not start with, the session is saved and the window closes (see [`check_passed`]). A
//! site can also open without showing a check, for one because the clearance of an earlier visit is
//! still valid. Nothing changes then, so the window stays until the user closes it, and the app
//! repeats its request after every closed verify visit, whatever the visit changed.
//!
//! A sign-in on a mirrored source ends on yet another host (Z-Library sends `z-library.sk` through
//! `singlelogin.re` to the account's own mirror), which sets the session there. A login visit
//! saves recognized top-level mirrors and the final host when it signs in there. It excludes
//! sign-in providers (see [`IDENTITY_PROVIDERS`]), so a Google or Apple account stays in the
//! browser. A browse visit does not: the user may follow any link away from the source, and its
//! end says nothing about the source.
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
/// Maximum top-level hosts followed beyond the declared sites.
const MAX_HOSTS: usize = 16;
/// Sites of single sign-on and OAuth providers. A sign-in may pass through them, but their cookies are
/// the user's account with that provider and never a source's: a final page on one of them (or a
/// subdomain) is never saved. Kept in step with `IDENTITY_PROVIDER_SITES` in the sidecar.
const IDENTITY_PROVIDERS: &[&str] = &[
    "google.com",
    "googleusercontent.com",
    "gstatic.com",
    "youtube.com",
    "apple.com",
    "icloud.com",
    "microsoftonline.com",
    "microsoft.com",
    "live.com",
    "windows.net",
    "office.com",
    "discord.com",
    "discordapp.com",
    "github.com",
    "facebook.com",
    "fb.com",
    "instagram.com",
    "twitter.com",
    "x.com",
    "amazon.com",
    "yahoo.com",
    "yandex.ru",
    "vk.com",
    "okta.com",
    "auth0.com",
    "onelogin.com",
    "patreon.com",
];
/// The cookie Cloudflare sets once a browser passed its check.
const CLEARANCE_COOKIE: &str = "cf_clearance";
/// WKWebView's cookie read gives up after one second; a fresh window can take longer to answer.
const COOKIE_READ_ATTEMPTS: usize = 3;

#[derive(Clone, Debug)]
struct Session {
    /// Registrable domains whose cookies are handed to the sidecar.
    sites: Vec<String>,
    /// Top-level verify hosts or recognized login mirrors reached during this visit.
    hosts: Vec<String>,
    /// A verify visit: follow the window's top-level navigation (see [`Scope`]).
    follow_navigation: bool,
    /// A login visit: also save the cookies of the page the window ends on (see [`Scope`]).
    capture_final_host: bool,
    /// The host of the top-level page the window is on now; None on a page that is not http(s).
    final_host: Option<String>,
    /// Only explicit logins can nominate a mirror, and only after a completed navigation.
    login_source_id: Option<String>,
    login_origin: Option<String>,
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
    /// Cookie values when the visit started (every site, as a later redirect can reach any), to tell whether the visit changed anything (a solved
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
    source_id: Option<String>,
    url: String,
    title: String,
    sites: Vec<String>,
    user_agent: Option<String>,
    success_url: Option<String>,
    /// Save the cookies of the pages the window reaches too (a browser check on a redirected mirror).
    #[serde(default)]
    follow_navigation: bool,
    /// `login`, `verify` or `browse`. A login visit also saves the cookies of the page the window
    /// ends on, such as the mirror a sign-in redirected to.
    #[serde(default)]
    purpose: Option<String>,
}

impl OpenRequest {
    fn captures_final_host(&self) -> bool {
        self.purpose.as_deref() == Some("login")
    }
}

#[derive(Clone, Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ClosedPayload {
    sites: Vec<String>,
    /// Hosts the visit followed beyond `sites` (a redirect to another mirror), for messages.
    hosts: Vec<String>,
    /// Cookies the sidecar stored.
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

/// True when the browser sends a cookie for `domain` to `host` (RFC 6265 domain match): the host
/// itself or a parent domain of it. A parent with no dot (a top-level domain) never matches; the
/// browser refuses such cookies, and the sidecar refuses public suffixes too.
fn sent_to_host(domain: &str, host: &str) -> bool {
    let domain = domain.trim_start_matches('.').to_ascii_lowercase();
    !domain.is_empty() && (host == domain || (domain.contains('.') && host.ends_with(&format!(".{domain}"))))
}

/// True when `host` is a sign-in provider's site or a subdomain of one (see [`IDENTITY_PROVIDERS`]).
fn is_identity_provider(host: &str) -> bool {
    let host = host.trim_end_matches('.').to_ascii_lowercase();
    IDENTITY_PROVIDERS.iter().any(|idp| host == *idp || host.ends_with(&format!(".{idp}")))
}

/// The cookies a visit saves: those of the source's sites and their subdomains, those the browser
/// would send to a top-level page a verify visit reached, and for a login visit those of
/// recognized mirror hops and the final sign-in page. Never other sites' cookies, so a third-party frame,
/// a sign-in provider passed on the way, or a site the profile visited earlier, stays out.
#[derive(Clone, Debug, Default, PartialEq)]
struct Scope {
    sites: Vec<String>,
    hosts: Vec<String>,
    /// The final top-level host of a login visit, when it may be saved.
    final_host: Option<String>,
}

impl Scope {
    fn of(session: &Session) -> Self {
        let final_host = session
            .final_host
            .clone()
            .filter(|host| session.capture_final_host && !is_identity_provider(host) && !in_sites(host, &session.sites));
        let hosts = session.hosts.iter().filter(|h| Some(*h) != final_host.as_ref()).cloned().collect();
        Scope { sites: session.sites.clone(), hosts, final_host }
    }

    fn contains(&self, domain: &str) -> bool {
        in_sites(domain, &self.sites)
            || self.hosts.iter().chain(self.final_host.as_ref()).any(|host| sent_to_host(domain, host))
    }

    /// Hosts saved beyond `sites`, for the app's message.
    fn extra_hosts(&self) -> Vec<String> {
        let mut hosts = self.hosts.clone();
        if let Some(host) = &self.final_host {
            if !hosts.contains(host) {
                hosts.push(host.clone());
            }
        }
        hosts
    }
}

// The sidecar uses this same list for the signed-in mark and Clear cookies.
const LOGIN_MIRRORS: &str = include_str!("../../sidecar/src/main/resources/zlibrary-mirrors.txt");

fn sites_to_clear(site: String) -> Vec<String> {
    if LOGIN_MIRRORS.lines().any(|domain| domain == site) {
        LOGIN_MIRRORS.lines().map(str::to_owned).collect()
    } else {
        vec![site]
    }
}

/// Some source versions omit the landing site and personal mirror domain from their declared
/// sites. Only trust these aliases for a login to the same service. Visiting a forum or an ad
/// during sign-in must never import its pre-existing session.
fn login_mirror(sites: &[String], host: &str) -> bool {
    let recognized = |name: &str| LOGIN_MIRRORS.lines().any(|domain| sent_to_host(domain, name));
    sites.iter().any(|site| recognized(site)) && recognized(host)
}

/// A recognized mirror can already be signed in. Elsewhere keep requiring evidence of a
/// sign-in on the final page, just as before. Never log cookie names, values or page URLs.
fn signed_in_scope(mut scope: Scope, start: Option<&HashMap<CookieId, String>>, cookies: &[Cookie<'_>]) -> Scope {
    let include = |host: &str| {
        let mirror = login_mirror(&scope.sites, host);
        let keep = !is_identity_provider(host) && cookies.iter().any(|c| {
            let domain = c.domain().unwrap_or_default();
            sent_to_host(domain, host)
                && !in_sites(domain, &scope.sites)
                && (mirror || start.is_none_or(|start| start.get(&cookie_id(c)).map(String::as_str) != Some(c.value())))
        });
        eprintln!("[SourceBrowser] login host={host} recognized_mirror={mirror} included={keep}");
        keep
    };
    scope.hosts.retain(|host| include(host));
    scope.final_host = scope.final_host.filter(|host| include(host));
    scope
}

/// The host of a top-level page the visit reached, when it is a web page.
fn page_host(url: &Url) -> Option<String> {
    if !matches!(url.scheme(), "http" | "https") {
        return None;
    }
    let host = url.host_str()?.trim_end_matches('.').to_ascii_lowercase();
    valid_site(&host).then_some(host)
}

/// Follow top-level verify pages and recognized mirrors during explicit sign-in.
fn follow_host(session: &mut Session, host: String) -> bool {
    if is_identity_provider(&host)
        || !(session.follow_navigation || session.capture_final_host && login_mirror(&session.sites, &host))
        || in_sites(&host, &session.sites)
        || session.hosts.contains(&host)
        || session.hosts.len() >= MAX_HOSTS
    {
        return false;
    }
    session.hosts.push(host);
    true
}

/// Records the window's top-level page: it is where the visit rests now (a page that is not http(s)
/// leaves nothing to save), and a verify visit follows it wherever a redirect took it.
fn page_loaded(session: &mut Session, url: &Url) {
    let host = page_host(url);
    session.login_origin = None;
    session.final_host = host.clone();
    if let Some(host) = host {
        follow_host(session, host);
    }
}

/// Only forward the origin of a completed source page. Never forward sign-in tokens,
/// gateway URLs, error routes or the previous page while a new navigation is in flight.
/// The sidecar checks the live source and its imported session before changing settings.
fn login_origin(session: &Session, url: &Url) -> Option<String> {
    let host = page_host(url)?;
    let page = url.path().trim_matches('/');
    let book = page.strip_prefix("book/").is_some_and(|path| {
        path.split('/').next().is_some_and(|id| !id.is_empty() && id.bytes().all(|c| c.is_ascii_digit()))
    });
    (session.login_source_id.is_some()
        && url.scheme() == "https"
        && url.username().is_empty()
        && url.password().is_none()
        && url.port().is_none()
        && !is_identity_provider(&host)
        && !host.split('.').any(|label| label == "singlelogin")
        && (in_sites(&host, &session.sites) || login_mirror(&session.sites, &host))
        && (matches!(page, "" | "profile" | "user" | "account") || book || page.starts_with("s/"))
        && !url.query_pairs().any(|(key, _)| key.eq_ignore_ascii_case("error")))
    .then(|| url.origin().ascii_serialization())
}

/// The cookie as the sidecar's `importBrowserCookies` reads it. The webview's cookie API strips the
/// leading dot that marks a domain cookie, so cookies count as domain cookies except `__Host-`
/// ones, which are host-only by definition. Cloudflare's `cf_clearance` is a domain cookie.
///
/// It also reports `SameSite=None` for a cookie that names no policy. Browsers refuse that policy without `Secure`,
/// and so does the sidecar, so on a cookie that is not secure it can only mean that none was named.
fn cookie_json(cookie: &Cookie<'_>) -> Value {
    let host_only = cookie.name().to_ascii_lowercase().starts_with("__host-");
    let secure = cookie.secure().unwrap_or(false);
    let same_site = cookie.same_site().filter(|policy| secure || !policy.is_none());
    json!({
        "name": cookie.name(),
        "value": cookie.value(),
        "domain": cookie.domain().unwrap_or_default(),
        "path": cookie.path().unwrap_or("/"),
        "hostOnly": host_only,
        "secure": secure,
        "httpOnly": cookie.http_only().unwrap_or(false),
        "expires": cookie.expires_datetime().map(|at| at.unix_timestamp()),
        "sameSite": same_site.map(|s| s.to_string()),
    })
}

fn cookie_id(cookie: &Cookie<'_>) -> CookieId {
    (
        cookie.name().to_string(),
        cookie.domain().unwrap_or_default().trim_start_matches('.').to_ascii_lowercase(),
        cookie.path().unwrap_or("/").to_string(),
    )
}

/// Runs `read` until it succeeds, [`COOKIE_READ_ATTEMPTS`] times at most. WKWebView answers a
/// cookie read on the main thread and wry stops waiting after a second; a window that was just
/// built, or a busy main thread, can miss that, and a lost read used to keep the browser check up.
fn read_with_retries<T, E: std::fmt::Display>(mut read: impl FnMut() -> Result<T, E>) -> Result<T, String> {
    let mut last = String::new();
    for attempt in 0..COOKIE_READ_ATTEMPTS {
        match read() {
            Ok(value) => return Ok(value),
            Err(e) => last = e.to_string(),
        }
        if attempt + 1 < COOKIE_READ_ATTEMPTS {
            std::thread::sleep(std::time::Duration::from_millis(250));
        }
    }
    Err(format!("Could not read browser cookies: {last}"))
}

/// All of the browser's cookies. WebView2 deadlocks when cookies are read on the event-loop
/// thread, so this reads them on a blocking thread.
async fn all_cookies(window: WebviewWindow) -> Result<Vec<Cookie<'static>>, String> {
    tauri::async_runtime::spawn_blocking(move || read_with_retries(|| window.cookies()))
        .await
        .map_err(|e| format!("Could not read browser cookies: {e}"))?
}

/// The browser's cookies within `scope`.
async fn scoped_cookies(window: WebviewWindow, scope: &Scope) -> Result<Vec<Cookie<'static>>, String> {
    let all = all_cookies(window).await?;
    Ok(all.into_iter().filter(|c| scope.contains(c.domain().unwrap_or_default())).collect())
}

/// Starts a visit: records what the browser already holds, so a later save can tell what it
/// dropped and what changed. Every site is recorded, since a redirect can take the visit to any;
/// only the identities and values stay in memory, and only the visit's scope is ever sent. Without
/// it a save only adds cookies, the safe failure.
async fn start_visit(app: &AppHandle, window: WebviewWindow) {
    let cookies = all_cookies(window).await;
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

/// True when a verify visit was given a clearance it did not start with, for a site or page it saves.
/// Without a readable start it is unknown whether a clearance is new, and an old one may be the very
/// one the site no longer accepts, so the window stays for the user to close.
fn check_passed(session: &Session, cookies: &[Cookie<'_>]) -> bool {
    let Some(start) = session.visit_start.as_ref().filter(|_| session.follow_navigation) else { return false };
    let scope = Scope::of(session);
    cookies.iter().any(|c| {
        c.name() == CLEARANCE_COOKIE
            && scope.contains(c.domain().unwrap_or_default())
            && start.get(&cookie_id(c)).map(String::as_str) != Some(c.value())
    })
}

/// Saves the visit and closes the window once its browser check is passed.
fn finish_if_passed(app: AppHandle, window: WebviewWindow) {
    tauri::async_runtime::spawn(async move {
        let Ok(cookies) = all_cookies(window).await else { return };
        let passed = app
            .state::<SourceBrowser>()
            .session
            .lock()
            .is_ok_and(|guard| guard.as_ref().is_some_and(|session| check_passed(session, &cookies)));
        if passed {
            capture(app, true);
        }
    });
}

/// How many of `cookies` are new or have a new value compared with `start`.
fn changed_since(start: &HashMap<CookieId, String>, cookies: &[Cookie<'_>]) -> usize {
    cookies.iter().filter(|c| start.get(&cookie_id(c)).map(String::as_str) != Some(c.value())).count()
}

/// Cookies the browser held before and no longer does: the sidecar removes its copies.
fn dropped(known: &HashSet<CookieId>, now: &HashSet<CookieId>, scope: &Scope) -> Vec<Value> {
    let mut gone: Vec<&CookieId> = known.difference(now).filter(|(_, domain, _)| scope.contains(domain)).collect();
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

fn source_sites(requested: &[String]) -> Vec<String> {
    let mut sites: Vec<String> = requested
        .iter()
        .map(|s| s.trim().trim_start_matches('.').to_ascii_lowercase())
        .filter(|s| valid_site(s) && !is_identity_provider(s))
        .collect();
    sites.sort();
    sites.dedup();
    sites
}

#[tauri::command]
pub async fn open_source_browser(app: AppHandle, request: OpenRequest) -> Result<Option<ClosedPayload>, String> {
    let url = parse_web_url(&request.url)?;
    let capture_final_host = request.captures_final_host();
    let sites = source_sites(&request.sites);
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
    let mut session = Session {
        sites,
        hosts: Vec::new(),
        follow_navigation: request.follow_navigation && !capture_final_host,
        capture_final_host,
        final_host: None,
        login_source_id: request.source_id.filter(|_| capture_final_host),
        login_origin: None,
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
    // The page the check is on may be outside the source's site (another mirror).
    if let Some(host) = page_host(&url) {
        follow_host(&mut session, host);
    }

    if let Some(window) = app.get_webview_window(LABEL) {
        // Finish the previous visit under its own scope before navigating. Several sources may
        // be waiting for this window to close, and merging sites would also mix login scopes.
        let previous = {
            let mut guard = state.session.lock().map_err(|_| "The source browser is unavailable.")?;
            if let Some(current) = guard.as_mut() {
                if current.capturing || current.closing {
                    return Err("The source browser is saving its session. Try again in a moment.".into());
                }
                current.capturing = true;
                session.user_agent.clone_from(&current.user_agent);
            }
            guard.clone()
        };
        let prior_save = if let Some(previous) = previous {
            let saved = import(&app, window.clone(), &previous).await;
            let mut guard = state.session.lock().map_err(|_| "The source browser is unavailable.")?;
            let current = guard.as_mut().ok_or("The source browser closed.")?;
            current.capturing = false;
            let (imported, changed, _, scope) = saved.map_err(|error| {
                format!("Could not save the previous visit. The new page did not open. Choose Done on the source browser card in Grimoire’s main window, then try again. {error}")
            })?;
            *current = session;
            // Report the previous scope separately so its pending check can retry without
            // attributing any of this visit's cookies to it.
            Some(ClosedPayload {
                sites: previous.sites,
                hosts: scope.extra_hosts(),
                imported,
                changed,
                closed: false,
                error: None,
            })
        } else {
            *state.session.lock().map_err(|_| "The source browser is unavailable.")? = Some(session);
            None
        };
        start_visit(&app, window.clone()).await;
        let _ = window.set_title(&title);
        window.navigate(url).map_err(|e| format!("Could not open the page: {e}"))?;
        let _ = window.unminimize();
        let _ = window.set_focus();
        return Ok(prior_save);
    }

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
            let app = window.app_handle().clone();
            if let Ok(mut guard) = app.state::<SourceBrowser>().session.lock() {
                if let Some(session) = guard.as_mut() {
                    page_loaded(session, payload.url());
                    if payload.event() == PageLoadEvent::Finished {
                        session.login_origin = login_origin(session, payload.url());
                    }
                }
            }
            if !matches!(payload.url().scheme(), "http" | "https") {
                return;
            }
            if payload.event() != PageLoadEvent::Finished {
                return;
            }
            let session = app.state::<SourceBrowser>().session.lock().ok().and_then(|guard| guard.clone());
            let Some(session) = session else { return };
            let signed_in = session
                .success_url
                .is_some_and(|success| is_success_url(payload.url().as_str(), &session.login_url, &success));
            if signed_in {
                capture(app, true);
            } else if session.follow_navigation {
                finish_if_passed(app, window);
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
    start_visit(&app, window.clone()).await;
    if let Err(e) = window.navigate(url) {
        let _ = window.destroy();
        return Err(format!("Could not open the page: {e}"));
    }
    Ok(None)
}

/// Saves the session now. With `close`, the window closes afterwards (the app's Done button).
#[tauri::command]
pub async fn capture_source_browser(app: AppHandle, close: bool) -> Result<(), String> {
    if app.get_webview_window(LABEL).is_none() {
        return Err("The source browser is not open.".into());
    }
    // A handoff saves the old visit without a window-close event. Reject Done during
    // that transition so the main window can re-enable it instead of waiting forever.
    let state = app.state::<SourceBrowser>();
    let _opening = state.open_lock.try_lock().map_err(|_| "The source browser is opening a page. Try again in a moment.")?;
    capture(app.clone(), close);
    Ok(())
}

/// Clears the site and its recognized login aliases from the browser profile, including
/// mirrors omitted by the extension. Uses a hidden window when the browser is closed.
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
    let sites = sites_to_clear(site);
    let target = window.clone();
    // WebView2 deadlocks when cookies are read on the event-loop thread.
    let removed = tauri::async_runtime::spawn_blocking(move || -> Result<usize, String> {
        let cookies = read_with_retries(|| target.cookies())?;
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
            if let Some(session) = unreported {
                let _ = app.emit_to("main", CLOSED_EVENT, discarded(session));
            }
        }
        _ => {}
    }
    true
}

/// What the app is told when the window closed without a save (after a failed one): it drops its Done card, and the
/// error keeps the visit from passing for one whose session was saved.
fn discarded(session: Session) -> ClosedPayload {
    ClosedPayload {
        sites: session.sites,
        hosts: session.hosts,
        imported: 0,
        changed: Some(0),
        closed: true,
        error: Some("The browser session was not saved.".into()),
    }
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
        let mut saved = None;
        let result = result.map(|(count, changed, now, scope)| {
            if let Ok(mut guard) = state.session.lock() {
                if let Some(current) = guard.as_mut() {
                    // The saved state is the new starting point; sites added meanwhile keep theirs.
                    current.known.retain(|(_, domain, _)| !scope.contains(domain));
                    current.known.extend(now);
                }
            }
            saved = Some(scope);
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
        let hosts = saved.as_ref().map_or_else(|| session.hosts.clone(), Scope::extra_hosts);
        let _ = app.emit_to(
            "main",
            CLOSED_EVENT,
            ClosedPayload {
                sites: session.sites.clone(),
                hosts,
                imported,
                changed,
                closed,
                error,
            },
        );
        if closed {
            if let Some(window) = window {
                let _ = window.destroy();
            }
        }
    });
}

/// Saves the browser's cookies for the session's scope; returns how many the sidecar stored, how many
/// changed during the visit (none when it stored none), the cookies the browser now holds within that
/// scope, and the scope.
async fn import(
    app: &AppHandle,
    window: WebviewWindow,
    session: &Session,
) -> Result<(usize, Option<usize>, HashSet<CookieId>, Scope), String> {
    let wide = Scope::of(session);
    let cookies = scoped_cookies(window, &wide).await?;
    let scope = if session.capture_final_host {
        signed_in_scope(wide, session.visit_start.as_ref(), &cookies)
    } else {
        wide
    };
    let cookies: Vec<Cookie<'static>> = cookies.into_iter().filter(|c| scope.contains(c.domain().unwrap_or_default())).collect();
    let now: HashSet<CookieId> = cookies.iter().map(cookie_id).collect();
    let removed = dropped(&session.known, &now, &scope);
    let json: Vec<Value> = cookies.iter().map(cookie_json).collect();
    let sidecar = app
        .try_state::<Arc<SidecarManager>>()
        .ok_or("The Grimoire engine is not running.")?;
    // A merge: cookies the engine set through its own requests never reached the browser, so only
    // the ones the browser dropped are removed.
    let stored = sidecar
        .query(
            "importBrowserCookies",
            json!({
                "cookies": json, "userAgent": session.user_agent, "removed": removed,
                "loginSourceId": session.login_source_id, "loginOrigin": session.login_origin,
            }),
        )
        .await?
        .as_u64()
        .and_then(|count| usize::try_from(count).ok())
        .ok_or("Grimoire's engine did not say what it saved.")?;
    Ok((stored, saved_changes(stored, session.visit_start.as_ref(), &cookies), now, scope))
}

/// How many cookies the visit changed, for the app's message; None when unknown. A change the sidecar stored nothing of
/// was not saved.
fn saved_changes(stored: usize, start: Option<&HashMap<CookieId, String>>, cookies: &[Cookie<'_>]) -> Option<usize> {
    if stored == 0 {
        return Some(0);
    }
    start.map(|start| changed_since(start, cookies))
}

#[cfg(test)]
mod tests {
    use super::*;
    use tauri::webview::cookie::SameSite;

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

    fn session(sites: &[&str], follow_navigation: bool) -> Session {
        Session {
            sites: sites.iter().map(|s| s.to_string()).collect(),
            hosts: Vec::new(),
            follow_navigation,
            capture_final_host: !follow_navigation,
            final_host: None,
            login_source_id: (!follow_navigation).then(|| "123".into()),
            login_origin: None,
            user_agent: None,
            login_url: String::new(),
            success_url: None,
            capturing: false,
            closing: false,
            save_failed: false,
            reported: false,
            known: HashSet::new(),
            visit_start: None,
        }
    }

    /// The Z-Library loop: the source asked mirror A, was redirected to mirror B and the check was on
    /// B. The visit opened with A's site only, so B's clearance was never saved and the check came back.
    #[test]
    fn a_verify_visit_saves_the_clearance_of_the_mirror_it_was_redirected_to() {
        let mut visit = session(&["z-lib.gd"], true);
        let clearance = Cookie::build(("cf_clearance", "v")).domain(".z-library.ec").path("/").build();
        assert!(!Scope::of(&visit).contains(clearance.domain().unwrap()));
        assert!(follow_host(&mut visit, page_host(&Url::parse("https://z-library.ec/s/x").unwrap()).unwrap()));
        let scope = Scope::of(&visit);
        assert!(scope.contains(clearance.domain().unwrap()));
        // A host-only cookie of a subdomain the page is on, and the parent's domain cookie.
        assert!(follow_host(&mut visit, "www.z-lib.fm".into()));
        let scope = Scope::of(&visit);
        assert!(scope.contains("www.z-lib.fm"));
        assert!(scope.contains("z-lib.fm"));
        // Not a sibling subdomain, another site, or a top-level domain.
        assert!(!scope.contains("dl.z-lib.fm"));
        assert!(!scope.contains("google.com"));
        assert!(!scope.contains("fm"));
        assert!(!scope.contains("ec"));
        assert!(!scope.contains(""));
    }

    /// The window closes by itself once the check is passed, also on the mirror the visit was redirected
    /// to. A clearance the browser already had proves nothing: a page that opens with it shows no check,
    /// and one the site stopped accepting is still there while the check waits to be solved.
    #[test]
    fn a_verify_visit_ends_with_a_clearance_it_did_not_start_with() {
        let cookie = |name: &str, value: &str, domain: &str| Cookie::build((name.to_string(), value.to_string())).domain(domain.to_string()).path("/").build();
        let start = |cookies: &[Cookie<'_>]| Some(cookies.iter().map(|c| (cookie_id(c), c.value().to_string())).collect::<HashMap<_, _>>());
        let old = cookie(CLEARANCE_COOKIE, "old", ".foxaholic.com");
        let mut visit = session(&["foxaholic.com"], true);
        visit.visit_start = start(std::slice::from_ref(&old));
        // Still on the check, or opened without one.
        assert!(!check_passed(&visit, std::slice::from_ref(&old)));
        assert!(!check_passed(&visit, &[old.clone(), cookie("__cf_bm", "x", ".foxaholic.com")]));
        assert!(check_passed(&visit, &[cookie(CLEARANCE_COOKIE, "new", ".foxaholic.com")]));
        // Another site's clearance is not this visit's, until a redirect leads there.
        let elsewhere = [cookie(CLEARANCE_COOKIE, "new", ".mirror.example")];
        assert!(!check_passed(&visit, &elsewhere));
        page_loaded(&mut visit, &Url::parse("https://mirror.example/s").unwrap());
        assert!(check_passed(&visit, &elsewhere));
        // The start could not be read, or the visit is a sign-in: only the user ends it.
        visit.visit_start = None;
        assert!(!check_passed(&visit, &elsewhere));
        let mut login = session(&["foxaholic.com"], false);
        login.visit_start = start(&[]);
        assert!(!check_passed(&login, &[cookie(CLEARANCE_COOKIE, "new", ".foxaholic.com")]));
    }

    #[test]
    fn verify_excludes_identity_providers_from_declared_sites_and_redirects() {
        let sites = source_sites(&["example.com".into(), ".Accounts.Google.com".into(), "apple.com".into()]);
        assert_eq!(sites, ["example.com"]);
        let mut verify = session(&["example.com"], true);
        assert!(!follow_host(&mut verify, "accounts.google.com".into()));
        page_loaded(&mut verify, &Url::parse("https://appleid.apple.com/auth").unwrap());
        assert!(!Scope::of(&verify).contains(".apple.com"));
        assert!(verify.hosts.is_empty());
    }

    #[test]
    fn only_verify_visits_follow_arbitrary_navigation() {
        // Signing in may pass through an identity provider; its cookies stay in the browser.
        let mut login = session(&["example.com"], false);
        assert!(!follow_host(&mut login, "accounts.google.com".into()));
        assert!(Scope::of(&login).hosts.is_empty());
        let mut verify = session(&["example.com"], true);
        // The source's own site is covered already; a host is followed once; the list is capped.
        assert!(!follow_host(&mut verify, "www.example.com".into()));
        assert!(follow_host(&mut verify, "mirror.example.org".into()));
        assert!(!follow_host(&mut verify, "mirror.example.org".into()));
        for n in 1..MAX_HOSTS {
            assert!(follow_host(&mut verify, format!("m{n}.example.net")));
        }
        assert!(!follow_host(&mut verify, "over.example.net".into()));
        assert_eq!(verify.hosts.len(), MAX_HOSTS);
    }

    /// Z-Library's sign-in: `z-library.sk` sends the window through `singlelogin.re` (and here a
    /// Google account chooser) to the account's own mirror, which sets `remix_userid` and
    /// `remix_userkey`. The visit opened with `z-library.sk` only; the final host's cookies must still
    /// be saved.
    #[test]
    fn a_login_excludes_unrelated_gateways_and_providers() {
        let mut login = session(&["z-library.sk"], false);
        for url in [
            "https://z-library.sk/login",
            "https://singlelogin.re/rpc.php",
            "https://accounts.google.com/o/oauth2/v2/auth?client_id=x",
            "https://personal-mirror.1lib.sk/?remix_userkey=x",
        ] {
            page_loaded(&mut login, &Url::parse(url).unwrap());
        }
        let scope = Scope::of(&login);
        assert_eq!(scope.final_host.as_deref(), Some("personal-mirror.1lib.sk"));
        // The mirror's session, host-only or for its parent domain, is saved.
        assert!(scope.contains("personal-mirror.1lib.sk"));
        assert!(scope.contains(".1lib.sk"));
        assert!(scope.contains("z-library.sk"));
        // Never the identity provider or the gateway passed on the way, nor a sibling or a TLD.
        assert!(!scope.contains("accounts.google.com"));
        assert!(!scope.contains(".google.com"));
        assert!(!scope.contains("singlelogin.re"));
        assert!(!scope.contains("other.1lib.sk"));
        assert!(!scope.contains("sk"));
        assert!(scope.hosts.is_empty(), "a login does not follow every hop");
        assert_eq!(scope.extra_hosts(), vec!["personal-mirror.1lib.sk".to_string()]);

        // The cookies actually sent: the mirror's are, Google's are not.
        let jar = [
            Cookie::build(("remix_userid", "1")).domain(".1lib.sk").path("/").build(),
            Cookie::build(("remix_userkey", "k")).domain("personal-mirror.1lib.sk").path("/").build(),
            Cookie::build(("SID", "g")).domain(".google.com").path("/").build(),
            Cookie::build(("__Host-GAPS", "g")).domain("accounts.google.com").path("/").build(),
            Cookie::build(("session", "s")).domain("singlelogin.re").path("/").build(),
        ];
        let saved: Vec<&str> = jar.iter().filter(|c| scope.contains(c.domain().unwrap_or_default())).map(|c| c.name()).collect();
        assert_eq!(saved, vec!["remix_userid", "remix_userkey"]);
    }

    #[test]
    fn login_keeps_persistent_mirrors_but_excludes_providers_frames_and_unrelated_pages() {
        let mut login = session(&["z-lib.gd"], false);
        for host in ["z-library.sk", "accounts.google.com", "forum.example", "personal.1lib.sk"] {
            page_loaded(&mut login, &Url::parse(&format!("https://{host}/")).unwrap());
        }
        let cookies = ["z-library.sk", "google.com", "forum.example", "1lib.sk", "frame.example"]
            .map(|domain| Cookie::build(("sid", "existing")).domain(domain).build());
        let start = cookies.iter().map(|c| (cookie_id(c), c.value().to_owned())).collect();
        let scope = signed_in_scope(Scope::of(&login), Some(&start), &cookies);
        assert_eq!(scope.extra_hosts(), ["z-library.sk", "personal.1lib.sk"]);
        assert!(scope.contains(".1lib.sk"));
        assert!(!scope.contains("google.com"));
        assert!(!scope.contains("forum.example"));
        assert!(!scope.contains("frame.example"));
        assert!(!login_mirror(&login.sites, "z-library.sk.example"));
        assert!(!login_mirror(&["forum.example".into()], "z-library.sk"));
    }

    #[test]
    fn clearing_a_source_includes_its_login_aliases_only() {
        let sites = sites_to_clear("z-lib.gd".into());
        assert!(in_sites("personal.1lib.sk", &sites));
        assert!(in_sites("z-library.sk", &sites));
        assert!(!in_sites("example.com", &sites));
        assert_eq!(sites_to_clear("example.com".into()), ["example.com"]);
    }

    #[test]
    fn an_unknown_login_destination_still_needs_a_new_or_changed_session() {
        let mut login = session(&["example.com"], false);
        page_loaded(&mut login, &Url::parse("https://account.example.net/").unwrap());
        let cookies = [Cookie::build(("sid", "current")).domain("account.example.net").build()];
        let start = HashMap::from([(cookie_id(&cookies[0]), "previous".to_string())]);
        for before in [Some(&start), Some(&HashMap::new()), None] {
            assert!(signed_in_scope(Scope::of(&login), before, &cookies).contains("account.example.net"));
        }
    }

    /// After signing in, the user followed a link to a forum and pressed Done there. The forum set
    /// nothing during the visit, so its cookies are not the source's, even though the sign-in
    /// changed a cookie on the source's own site.
    #[test]
    fn a_login_saves_the_final_host_only_when_it_signed_in_there() {
        let mut login = session(&["z-library.sk"], false);
        page_loaded(&mut login, &Url::parse("https://www.forum.example/thread/1").unwrap());
        let cookie = |name: &str, value: &str, domain: &str| Cookie::build((name.to_string(), value.to_string())).domain(domain.to_string()).path("/").build();
        let start: HashMap<CookieId, String> =
            [cookie("forum_sid", "old", ".forum.example")].iter().map(|c| (cookie_id(c), c.value().to_string())).collect();
        let now = [cookie("forum_sid", "old", ".forum.example"), cookie("remix_userid", "1", "z-library.sk")];
        let scope = signed_in_scope(Scope::of(&login), Some(&start), &now);
        assert_eq!(scope.final_host, None);
        assert!(!scope.contains(".forum.example"));
        assert!(scope.contains("z-library.sk"));

        // The account's mirror set its session during the visit: it is saved.
        let mut login = session(&["z-library.sk"], false);
        page_loaded(&mut login, &Url::parse("https://personal-mirror.1lib.sk/").unwrap());
        let now = [cookie("remix_userkey", "k", ".1lib.sk")];
        let scope = signed_in_scope(Scope::of(&login), Some(&HashMap::new()), &now);
        assert_eq!(scope.final_host.as_deref(), Some("personal-mirror.1lib.sk"));
        // An unreadable start counts every cookie as new, so a lost read does not lose the sign-in.
        assert!(signed_in_scope(Scope::of(&login), None, &now).final_host.is_some());
        // Nothing for the mirror at all: nothing of it is saved.
        assert_eq!(signed_in_scope(Scope::of(&login), None, &[]).final_host, None);
    }

    #[test]
    fn a_login_that_ends_on_a_sign_in_provider_or_a_blank_page_saves_only_its_sites() {
        for last in [
            "https://accounts.google.com/signin",
            "https://appleid.apple.com/auth/authorize",
            "https://login.microsoftonline.com/common/oauth2",
            "https://discord.com/oauth2/authorize",
            "https://github.com/login/oauth/authorize",
            "https://www.facebook.com/dialog/oauth",
            "about:blank",
        ] {
            let mut login = session(&["z-library.sk"], false);
            page_loaded(&mut login, &Url::parse("https://personal-mirror.1lib.sk/").unwrap());
            page_loaded(&mut login, &Url::parse(last).unwrap());
            let provider = Cookie::build(("sid", "existing")).domain("accounts.google.com").build();
            let scope = signed_in_scope(Scope::of(&login), None, &[provider]);
            assert_eq!(scope.final_host, None, "{last}");
            assert!(!scope.contains("personal-mirror.1lib.sk"), "{last}: the earlier mirror has no cookies");
            assert!(scope.contains("z-library.sk"));
        }
        assert!(is_identity_provider("Accounts.Google.com."));
        assert!(!is_identity_provider("notgoogle.com"));
        assert!(!is_identity_provider("google.com.evil.org"));
    }

    #[test]
    fn only_login_visits_save_the_final_host() {
        let request = |purpose: Option<&str>| -> OpenRequest {
            serde_json::from_value(json!({ "url": "https://z-library.sk/login", "title": "t", "sites": ["z-library.sk"], "purpose": purpose }))
                .unwrap()
        };
        assert!(request(Some("login")).captures_final_host());
        // A browse visit may end on any site the user followed a link to.
        assert!(!request(Some("browse")).captures_final_host());
        assert!(!request(Some("verify")).captures_final_host());
        assert!(!request(None).captures_final_host());
        // A verify visit follows its hops instead; a session that does not capture ignores the final host.
        let mut visit = session(&["z-library.sk"], false);
        visit.capture_final_host = false;
        page_loaded(&mut visit, &Url::parse("https://personal-mirror.1lib.sk/").unwrap());
        assert_eq!(Scope::of(&visit).final_host, None);
        // A final page on the source's own site adds nothing beyond it.
        let mut login = session(&["z-library.sk"], false);
        page_loaded(&mut login, &Url::parse("https://www.z-library.sk/").unwrap());
        assert_eq!(Scope::of(&login).final_host, None);
    }

    #[test]
    fn only_completed_login_landings_can_nominate_a_mirror_without_leaking_the_url() {
        let mut login = session(&["z-lib.gd", "z-library.sk", "singlelogin.re"], false);
        for host in ["z-library.sk", "reader.1lib.sk"] {
            let page = Url::parse(&format!("https://{host}/?token=private#fragment")).unwrap();
            assert_eq!(login_origin(&login, &page), Some(format!("https://{host}")));
            assert_eq!(login_origin(&session(&["z-lib.gd"], true), &page), None);
        }
        for url in [
            "https://z-library.sk/login.php", "https://z-library.sk/login/return",
            "https://z-library.sk/error", "https://z-library.sk/404", "https://z-library.sk/?error=1",
            "https://z-library.sk/account/error", "https://z-library.sk/book/login",
            "https://singlelogin.re/", "https://z-library.sk.example/", "https://accounts.google.com/",
            "http://z-library.sk/", "https://z-library.sk:8080/", "https://user@z-library.sk/",
        ] {
            assert_eq!(login_origin(&login, &Url::parse(url).unwrap()), None, "{url}");
        }
        login.login_origin = Some("https://z-library.sk".into());
        page_loaded(&mut login, &Url::parse("about:blank").unwrap());
        assert_eq!(login.login_origin, None);
    }

    #[test]
    fn only_web_pages_are_followed() {
        assert_eq!(page_host(&Url::parse("https://Mirror.Example.org./x").unwrap()), Some("mirror.example.org".into()));
        assert_eq!(page_host(&Url::parse("about:blank").unwrap()), None);
        assert_eq!(page_host(&Url::parse("file:///etc/passwd").unwrap()), None);
        assert_eq!(page_host(&Url::parse("http://127.0.0.1:8080/").unwrap()), Some("127.0.0.1".into()));
    }

    #[test]
    fn a_dropped_cookie_of_a_followed_host_is_removed_too() {
        let id = |name: &str, domain: &str| (name.to_string(), domain.to_string(), "/".to_string());
        let mut visit = session(&["z-lib.gd"], true);
        follow_host(&mut visit, "z-library.ec".into());
        let known: HashSet<CookieId> = [id("old", "z-library.ec"), id("other", "unrelated.org")].into();
        let removed = dropped(&known, &HashSet::new(), &Scope::of(&visit));
        assert_eq!(removed, vec![json!({ "name": "old", "domain": "z-library.ec", "path": "/" })]);
    }

    /// WKWebView's read can time out once while the main thread is busy or the store is still opening.
    #[test]
    fn a_cookie_read_that_times_out_once_is_retried() {
        let mut calls = 0;
        let read = read_with_retries(|| {
            calls += 1;
            if calls == 1 { Err("timed out waiting for cookies response") } else { Ok(calls) }
        });
        assert_eq!(read, Ok(2));
        let mut calls = 0;
        let read: Result<(), String> = read_with_retries(|| {
            calls += 1;
            Err("down")
        });
        assert_eq!(calls, COOKIE_READ_ATTEMPTS);
        assert_eq!(read, Err("Could not read browser cookies: down".into()));
    }

    #[test]
    fn a_verify_request_asks_to_follow_navigation() {
        let request: OpenRequest = serde_json::from_value(json!({
            "url": "https://z-library.ec/s/x", "title": "Verify", "sites": ["z-library.ec"], "followNavigation": true,
        }))
        .unwrap();
        assert!(request.follow_navigation);
        let request: OpenRequest =
            serde_json::from_value(json!({ "url": "https://example.com", "title": "Log in", "sites": ["example.com"] })).unwrap();
        assert!(!request.follow_navigation);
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
        let scope = Scope { sites: vec!["example.com".to_string()], hosts: Vec::new(), final_host: None };
        let known: HashSet<CookieId> = [id("session", "example.com"), id("kept", "www.example.com"), id("other", "other.org")].into();
        let now: HashSet<CookieId> = [id("kept", "www.example.com"), id("new", "example.com")].into();
        let removed = dropped(&known, &now, &scope);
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

    /// Z-Library's own check sets a cookie that is neither `Secure` nor names a SameSite policy. wry reports that as
    /// `SameSite=None`, and the sidecar refuses it without `Secure`, so the passed check was lost. The sidecar's
    /// `SourceCookiesTest` stores these very cookies.
    #[test]
    fn a_cookie_without_a_same_site_policy_is_sent_without_one() {
        let cookie = |name: &'static str, domain: &'static str| Cookie::build((name, "v")).domain(domain).path("/");
        let sent: Vec<Value> = [
            cookie("bsrv", "z-lib.gd").secure(false).same_site(SameSite::None).build(),
            cookie("lang", "z-lib.gd").secure(false).same_site(SameSite::Lax).build(),
            cookie(CLEARANCE_COOKIE, ".foxaholic.com").secure(true).http_only(true).same_site(SameSite::None).build(),
        ]
        .iter()
        .map(cookie_json)
        .collect();
        let shared: Value = serde_json::from_str(include_str!("../../sidecar/src/test/resources/browser-cookies.json")).unwrap();
        assert_eq!(Value::Array(sent), shared);
    }

    #[test]
    fn a_window_closed_after_a_failed_save_says_nothing_was_saved() {
        let mut visit = session(&["foxaholic.com"], true);
        visit.hosts = vec!["www.foxaholic.com".into()];
        visit.save_failed = true;
        let told = serde_json::to_value(discarded(visit)).unwrap();
        assert_eq!(told["closed"], true);
        assert_eq!(told["imported"], 0);
        assert_eq!(told["sites"], json!(["foxaholic.com"]));
        assert!(told["error"].as_str().is_some_and(|error| !error.is_empty()));
    }

    #[test]
    fn a_change_the_engine_stored_nothing_of_was_not_saved() {
        let cookies = [Cookie::build(("login", "me")).domain("example.com").path("/").build()];
        assert_eq!(saved_changes(1, Some(&HashMap::new()), &cookies), Some(1));
        assert_eq!(saved_changes(0, Some(&HashMap::new()), &cookies), Some(0));
        assert_eq!(saved_changes(0, None, &cookies), Some(0));
        assert_eq!(saved_changes(1, None, &cookies), None);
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
