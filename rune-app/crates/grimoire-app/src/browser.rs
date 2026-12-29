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
    let mut params = json!({"cookies":res.cookies,"userAgent":res.user_agent});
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

impl State {
    pub(crate) fn open_source(&mut self, source: &BrowseSource, verify: Option<&str>, retry: bool) {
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
        self.browser_active = true;
        self.background(
            async move {
                let result = tokio::task::spawn_blocking(move || {
                    let res = grimoire_platform::launch_source_browser(request.clone())
                        .map_err(|_| ())?;
                    Ok::<_, ()>(payload(&request, res))
                })
                .await
                .map_err(|_| ())??;
                if let Some(params) = result {
                    rpc.query::<usize>("importBrowserCookies", params)
                        .await
                        .map_err(|_| ())?;
                    if retry {
                        rpc.call(Command::RetryBrowserChallenge)
                            .await
                            .map_err(|_| ())?;
                    }
                }
                Ok::<_, ()>(())
            },
            |s, result| {
                s.browser_active = false;
                s.error = result.is_err();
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
