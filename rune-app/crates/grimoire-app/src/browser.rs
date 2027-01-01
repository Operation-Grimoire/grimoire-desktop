//! Explicit user actions are the only way into the isolated webview process.
use crate::State;
use grimoire_core::{BrowseSource, Command, ReaderState};
use grimoire_platform::{SourceBrowserRequest, SourceBrowserResult, source_browser::Purpose};
use serde_json::{Value, json};
use url::Url;

fn payload(req: &SourceBrowserRequest, res: SourceBrowserResult) -> Option<Value> {
    if res.cancelled {
        return None;
    }
    let mut params =
        json!({"cookies":res.cookies,"removed":res.removed,"userAgent":res.user_agent});
    if req.purpose == Purpose::Login
        && let Some(url) = res.final_url.as_ref().and_then(|s| Url::parse(s).ok())
        && url.scheme() == "https"
        && url.has_host()
    {
        params["loginSourceId"] = json!(req.source_id);
        params["loginOrigin"] = json!(url.origin().ascii_serialization());
    }
    Some(params)
}

pub(crate) fn by_id<'a>(m: &'a ReaderState, id: &str) -> Option<&'a BrowseSource> {
    m.sources.iter().find(|x| x.source_id == id)
}

fn import_error(error: String) -> &'static str {
    let kind = if error.contains("timed out") {
        "timeout"
    } else if error.contains("closed") {
        "closed"
    } else {
        "unconfirmed"
    };
    eprintln!("Browser import: {kind}");
    "sourceBrowser.unknown"
}

#[derive(Debug, PartialEq)]
enum AfterImport {
    Retry,
    Empty,
    Done,
}

fn after_import(
    retry: bool,
    current: Option<&str>,
    visited: Option<&str>,
    accepted: usize,
) -> AfterImport {
    // A normal page may close without changing any cookies.
    if retry && current.is_some() && current == visited {
        AfterImport::Retry
    } else if accepted == 0 && visited.is_none() {
        AfterImport::Empty
    } else {
        AfterImport::Done
    }
}

impl State {
    pub(crate) fn browser_notice(&self) -> Option<&String> {
        self.failure.as_ref().filter(|notice| {
            ["sourceBrowser.notSaved", "sourceBrowser.unknown"]
                .iter()
                .any(|key| **notice == self.i18n.t(key))
        })
    }

    pub(crate) fn open_source(&mut self, source: &BrowseSource, verify: Option<&str>, retry: bool) {
        self.launch_visit(source, verify, retry, None);
    }
    pub(crate) fn launch_visit(
        &mut self,
        source: &BrowseSource,
        verify: Option<&str>,
        retry: bool,
        visit: Option<crate::views::migrate::Visit>,
    ) {
        if !grimoire_platform::source_browser::supported() {
            self.failure = Some(self.i18n.t("browser.requiresMac14"));
            return;
        }
        let Some(web) = &source.web else {
            self.error = true;
            return;
        };
        let (purpose, url) = if let Some(url) = verify {
            (Purpose::Verify, url)
        } else if let Some(url) = web.login_url.as_deref() {
            (Purpose::Login, url)
        } else {
            (Purpose::Browse, web.base_url.as_str())
        };
        let mut sites = web.mirror_sites.clone().unwrap_or_default();
        sites.push(web.site.clone());
        let request = SourceBrowserRequest {
            source_id: source.source_id.clone(),
            url: url.to_owned(),
            title: source.name.clone(),
            sites,
            user_agent: (!self.settings.prefs.user_agent.is_empty())
                .then(|| self.settings.prefs.user_agent.clone()),
            success_url: web.login_success_url.clone(),
            follow_navigation: purpose == Purpose::Verify,
            purpose,
        };
        let Some(rpc) = self.rpc() else {
            return;
        };
        if self.browser_active || self.startup.state.as_ref().is_none_or(|m| m.offline) {
            return;
        }
        let name = source.name.clone();
        let challenge = verify.map(str::to_owned);
        self.browser_active = true;
        self.background(
            async move {
                let result = tokio::task::spawn_blocking(move || {
                    let res = grimoire_platform::launch_source_browser(request.clone()).map_err(
                        |error| {
                            let kind = if error.is::<std::io::Error>() {
                                "I/O"
                            } else if error.is::<serde_json::Error>() {
                                "invalid reply"
                            } else {
                                "helper failure"
                            };
                            eprintln!("Source browser: {kind}");
                            "sourceBrowser.notSaved"
                        },
                    )?;
                    Ok::<_, &'static str>(payload(&request, res))
                })
                .await
                .map_err(|_| {
                    eprintln!("Source browser worker stopped");
                    "sourceBrowser.unknown"
                })??;
                match result {
                    Some(params) => rpc
                        .query::<usize>("importBrowserCookies", params)
                        .await
                        .map(Some)
                        .map_err(import_error),
                    None => Ok(None),
                }
            },
            move |s, result| {
                s.browser_active = false;
                let accepted = match result {
                    Ok(None) => return,
                    Err(key) => {
                        s.failure = Some(s.i18n.t(key));
                        return;
                    }
                    Ok(Some(count)) => count,
                };
                if s.browser_notice().is_some() {
                    s.failure = None;
                }
                if let Some(visit) = visit {
                    visit.complete(s, accepted);
                    return;
                }
                let current = s
                    .startup
                    .state
                    .as_ref()
                    .filter(|m| !m.offline)
                    .and_then(|m| m.browser_challenge.as_ref())
                    .map(|c| c.url.as_str());
                match after_import(retry, current, challenge.as_deref(), accepted) {
                    AfterImport::Retry => s.send(Command::RetryBrowserChallenge),
                    AfterImport::Empty => {
                        s.failure = Some(
                            s.i18n
                                .t_args("sourceBrowser.nothingSaved", &[("source", &name)]),
                        );
                    }
                    AfterImport::Done => {}
                }
            },
        );
    }
    pub(crate) fn open_source_id(&mut self, id: &str, url: Option<&str>, retry: bool) {
        if let Some(m) = self.startup.state.clone()
            && let Some(src) = by_id(&m, id)
        {
            self.open_source(src, url, retry);
        } else {
            self.error = true;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn uncertain_import_and_normal_page_close() {
        assert_eq!(
            import_error("Request timed out".into()),
            "sourceBrowser.unknown"
        );
        for count in [0, 1] {
            assert_eq!(
                after_import(true, Some("page"), Some("page"), count),
                AfterImport::Retry
            );
            assert_eq!(
                after_import(true, Some("other"), Some("page"), count),
                AfterImport::Done
            );
        }
        assert_eq!(after_import(false, None, None, 0), AfterImport::Empty);
    }

    #[test]
    fn login_uses_only_origin_and_preserves_session_fields() {
        let req = SourceBrowserRequest {
            source_id: "17".into(),
            url: "https://example.org/login".into(),
            title: String::new(),
            sites: vec![],
            user_agent: None,
            success_url: None,
            follow_navigation: false,
            purpose: Purpose::Login,
        };
        let result = || {
            serde_json::from_value::<SourceBrowserResult>(json!({
            "cancelled":false,"visited_origins":[],"user_agent":"Test","final_url":"https://mirror.example.org/home?private",
            "cookies":[{"name":"sample","value":"test","domain":"mirror.example.org","path":"/","secure":true,"httpOnly":true,"hostOnly":true}]
        })).unwrap()
        };
        let p = payload(&req, result()).unwrap();
        assert_eq!(p["loginSourceId"], "17");
        assert_eq!(p["loginOrigin"], "https://mirror.example.org");
        assert_eq!(p["cookies"][0]["httpOnly"], true);
        assert_eq!(p["userAgent"], "Test");
        assert!(
            payload(
                &req,
                SourceBrowserResult {
                    cancelled: true,
                    ..result()
                }
            )
            .is_none()
        );
    }
}
