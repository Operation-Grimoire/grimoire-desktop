use anyhow::{Result, ensure};
use grimoire_platform::source_browser::{
    BrowserCookie, Purpose, SourceBrowserRequest, SourceBrowserResult,
};
use std::collections::HashMap;
use url::Url;
use wry::cookie::Cookie;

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
fn matches_domain(host: &str, domain: &str) -> bool {
    host == domain
        || (domain.contains('.') && host.strip_suffix(domain).is_some_and(|s| s.ends_with('.')))
}

fn excluded(host: &str) -> bool {
    host.split('.').any(|part| part.ends_with("login"))
        || IDENTITY_PROVIDERS
            .iter()
            .any(|domain| matches_domain(host, domain))
}

fn normalize(site: &str) -> String {
    site.trim().trim_matches('.').to_ascii_lowercase()
}

pub fn web_url(raw: &str) -> Option<Url> {
    let url = Url::parse(raw).ok()?;
    (matches!(url.scheme(), "http" | "https")
        && url.has_host()
        && url.username().is_empty()
        && url.password().is_none())
    .then_some(url)
}

pub fn valid_agent(ua: &str) -> bool {
    !ua.is_empty() && ua.len() <= 512 && ua.chars().all(|c| (' '..='~').contains(&c))
}

fn cookie(c: &Cookie<'_>) -> BrowserCookie {
    let secure = c.secure().unwrap_or_default();
    BrowserCookie {
        name: c.name().to_owned(),
        value: c.value().to_owned(),
        domain: normalize(c.domain().unwrap_or_default()),
        path: c.path().unwrap_or("/").to_owned(),
        // Wry strips the leading dot. Follow the sidecar's __Host- convention.
        host_only: c.name().to_ascii_lowercase().starts_with("__host-"),
        secure,
        http_only: c.http_only().unwrap_or_default(),
        expires: c.expires_datetime().map(|t| t.unix_timestamp()),
        same_site: c
            .same_site()
            .filter(|s| secure || !s.is_none())
            .map(|s| s.to_string()),
    }
}

type CookieId = (String, String, String);

fn id(c: &BrowserCookie) -> CookieId {
    (c.name.clone(), c.domain.clone(), c.path.clone())
}

pub struct Visit {
    pub req: SourceBrowserRequest,
    before: HashMap<CookieId, String>,
    origins: Vec<String>,
    final_url: Option<Url>,
}

impl Visit {
    pub fn new(mut req: SourceBrowserRequest) -> Result<Self> {
        ensure!(!req.source_id.trim().is_empty(), "missing source ID");
        ensure!(
            req.url.len() <= 2048 && web_url(&req.url).is_some(),
            "invalid source URL"
        );
        req.sites = req
            .sites
            .iter()
            .map(|s| normalize(s))
            .filter(|s| {
                !s.is_empty()
                    && s.len() <= 253
                    && !excluded(s)
                    && s.bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b".-:".contains(&b))
            })
            .collect();
        req.sites.sort();
        req.sites.dedup();
        ensure!(
            (1..=MAX_SITES).contains(&req.sites.len()),
            "invalid source sites"
        );
        req.title = req
            .title
            .chars()
            .filter(|c| !c.is_control())
            .take(200)
            .collect();
        req.user_agent = req.user_agent.filter(|s| valid_agent(s));
        req.success_url = req.success_url.filter(|s| !s.is_empty() && s.len() <= 2048);
        Ok(Self {
            req,
            before: HashMap::new(),
            origins: vec![],
            final_url: None,
        })
    }

    pub fn snapshot(&mut self, cookies: &[Cookie<'_>]) {
        self.before = cookies
            .iter()
            .map(cookie)
            .map(|c| (id(&c), c.value))
            .collect();
    }

    pub fn page(&mut self, raw: &str) {
        self.final_url = web_url(raw).filter(|u| !excluded(&normalize(u.host_str().unwrap())));
        if let Some(url) = &self.final_url {
            let origin = url.origin().ascii_serialization();
            if self.origins.len() < MAX_HOSTS && !self.origins.contains(&origin) {
                self.origins.push(origin);
            }
        }
    }

    pub fn success(&self) -> bool {
        fn path(raw: &str) -> &str {
            raw.split(['?', '#']).next().unwrap().trim_end_matches('/')
        }
        self.final_url.as_ref().is_some_and(|url| {
            self.req.success_url.as_ref().is_some_and(|part| {
                url.as_str().contains(part) && path(url.as_str()) != path(&self.req.url)
            })
        })
    }

    pub fn verifying(&self) -> bool {
        self.req.purpose == Purpose::Verify
            || (self.req.follow_navigation && self.req.purpose != Purpose::Login)
    }

    fn changed(&self, c: &BrowserCookie) -> bool {
        self.before.get(&id(c)) != Some(&c.value)
    }

    pub fn passed(&self, result: &SourceBrowserResult) -> bool {
        self.verifying()
            && result
                .cookies
                .iter()
                .any(|c| c.name == CLEARANCE_COOKIE && self.changed(c))
    }

    pub fn finish(&self, jar: &[Cookie<'_>], cancelled: bool) -> SourceBrowserResult {
        let mut cookies: Vec<_> = jar
            .iter()
            .map(cookie)
            .filter(|c| !c.domain.is_empty() && !excluded(&c.domain))
            .collect();
        let declared = |domain: &str| self.req.sites.iter().any(|s| matches_domain(domain, s));
        let mut hosts: Vec<_> = self
            .origins
            .iter()
            .filter_map(|s| web_url(s))
            .map(|url| normalize(url.host_str().unwrap()))
            .filter(|_| self.verifying())
            .collect();
        if let Some(url) = &self.final_url {
            let last = normalize(url.host_str().unwrap());
            // Unknown login destinations need evidence of a newly established session.
            if self.verifying()
                || self.req.purpose == Purpose::Login
                    && cookies.iter().any(|c| {
                        matches_domain(&last, &c.domain) && !declared(&c.domain) && self.changed(c)
                    })
            {
                hosts.push(last);
            }
        }
        cookies.retain(|c| {
            !cancelled
                && (declared(&c.domain) || hosts.iter().any(|host| matches_domain(host, &c.domain)))
        });
        let removed = self
            .before
            .keys()
            .filter(|key| {
                !cancelled
                    && !excluded(&key.1)
                    && declared(&key.1)
                    && !cookies.iter().any(|c| id(c) == **key)
            })
            .map(
                |(name, domain, path)| grimoire_platform::source_browser::RemovedCookie {
                    name: name.clone(),
                    domain: domain.clone(),
                    path: path.clone(),
                },
            )
            .collect();
        SourceBrowserResult {
            removed,
            final_url: self.final_url.as_ref().map(ToString::to_string),
            visited_origins: self.origins.clone(),
            user_agent: self.req.user_agent.clone(),
            cookies,
            cancelled,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wry::cookie::{SameSite, time::OffsetDateTime};

    fn visit(purpose: Purpose) -> Visit {
        Visit::new(SourceBrowserRequest {
            source_id: "1".into(),
            url: "https://books.example/login".into(),
            sites: vec![
                ".Books.example".into(),
                "mirror.example".into(),
                "read.example".into(),
            ],
            title: "Login".into(),
            user_agent: None,
            success_url: Some("books.example/".into()),
            follow_navigation: false,
            purpose,
        })
        .unwrap()
    }

    #[test]
    fn normalizes_cookie_metadata() {
        let c = Cookie::build(("__Host-id", "a"))
            .domain(".ExAmPle.Org")
            .secure(true)
            .http_only(true)
            .expires(OffsetDateTime::from_unix_timestamp(2_000_000_000).unwrap())
            .build();
        let c = cookie(&c);
        assert_eq!(c.domain, "example.org");
        assert!(c.host_only && c.http_only && c.secure);
        assert_eq!(c.expires, Some(2_000_000_000));
        assert_eq!(c.path, "/");
        let c = cookie(&Cookie::build(("a", "b")).same_site(SameSite::None).build());
        assert!(!c.secure && c.expires.is_none() && c.same_site.is_none());
    }

    #[test]
    fn login_retains_known_mirrors_and_excludes_providers_and_frames() {
        let mut v = visit(Purpose::Login);
        let cookies = [
            "books.example",
            "mirror.example",
            "accountlogin.example",
            "google.com",
            "read.example",
            "frame.org",
            "forum.org",
        ]
        .map(|d| Cookie::build(("a", "b")).domain(d).build());
        v.snapshot(&cookies);
        for url in [
            "https://mirror.example/a",
            "https://accountlogin.example/",
            "https://accounts.google.com/",
            "https://mine.read.example/home",
            "https://forum.org/",
        ] {
            v.page(url);
        }
        let res = v.finish(&cookies, false);
        assert_eq!(
            res.cookies.iter().map(|c| &c.domain).collect::<Vec<_>>(),
            ["books.example", "mirror.example", "read.example"]
        );
        assert_eq!(
            res.visited_origins,
            [
                "https://mirror.example",
                "https://mine.read.example",
                "https://forum.org"
            ]
        );
        assert_eq!(res.final_url.as_deref(), Some("https://forum.org/"));
        assert!(v.finish(&cookies, true).cookies.is_empty());
    }

    #[test]
    fn only_safe_origins_and_changed_login_destinations() {
        let mut v = visit(Purpose::Login);
        for url in [
            "https://accountlogin.example.org",
            "https://a.accountlogin.example./",
            "file:///tmp",
            "data:text/html,test",
            "javascript:void(0)",
            "about:blank",
            "https://login.live.com",
        ] {
            v.page(url);
            assert!(v.final_url.is_none() && v.origins.is_empty());
        }
        v.page("https://signin.example.org:8443/end?x=y");
        let jar = [Cookie::build(("sid", "new")).domain(".example.org").build()];
        assert_eq!(v.finish(&jar, false).cookies.len(), 1);
        v.snapshot(&jar);
        assert!(v.finish(&jar, false).cookies.is_empty());
        assert_eq!(v.origins, ["https://signin.example.org:8443"]);
    }

    #[test]
    fn verify_tracks_redirects_and_requires_new_clearance() {
        let mut v = visit(Purpose::Verify);
        v.page("https://books.example/login?next=x");
        assert!(!v.success());
        v.page("https://books.example/home");
        assert!(v.success());
        v.page("https://mirror.org/");
        v.page("https://other.net/");
        let jar = [Cookie::build((CLEARANCE_COOKIE, "a"))
            .domain("mirror.org")
            .build()];
        assert!(v.passed(&v.finish(&jar, false)));
        v.snapshot(&jar);
        assert!(!v.passed(&v.finish(&jar, false)));
        v.req.purpose = Purpose::Browse;
        assert!(v.finish(&jar, false).cookies.is_empty());
    }
}
