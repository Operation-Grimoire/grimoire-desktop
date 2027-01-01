//! One process and GUI loop per visit. Remote content has no IPC handler.
#[path = "browser/visit.rs"]
mod visit;

use anyhow::{Context, Result};
use grimoire_platform::source_browser::{SourceBrowserRequest, SourceBrowserResult};
use sha2::{Digest, Sha256};
use std::{fs, io, time::Duration};
use tao::{
    dpi::LogicalSize,
    event::{ElementState, Event, WindowEvent},
    event_loop::{ControlFlow, EventLoopBuilder},
    keyboard::Key,
    platform::run_return::EventLoopExtRunReturn,
    window::WindowBuilder,
};
use visit::{Visit, valid_agent, web_url};
use wry::{NewWindowResponse, PageLoadEvent, WebContext, WebView, WebViewBuilder, cookie::Cookie};

enum Message {
    Page(String, bool),
    Agent(String),
    NormalPage(String),
}

fn cookies(view: &WebView) -> Result<Vec<Cookie<'static>>> {
    // WKWebView can time out while opening the store. Wry pumps native events
    // during this call, so only call it outside native WebView callbacks.
    for attempt in 0..3 {
        match view.cookies() {
            Ok(jar) => return Ok(jar),
            Err(err) if attempt == 2 => return Err(err.into()),
            Err(_) => std::thread::sleep(Duration::from_millis(250)),
        }
    }
    unreachable!()
}

fn run(mut visit: Visit) -> Result<SourceBrowserResult> {
    let hash = Sha256::digest(visit.req.source_id.as_bytes());
    let dir = dirs::data_local_dir()
        .context("no application data directory")?
        .join("io.grimoire.desktop/source-browser")
        .join(format!("{hash:x}"));
    let mut profile = fs::DirBuilder::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        profile.mode(0o700);
    }
    profile.recursive(true).create(&dir)?;
    let lock = fs::File::create(dir.join("visit.lock"))?;
    lock.try_lock().context("source profile in use")?;

    let mut events = EventLoopBuilder::<Message>::with_user_event().build();
    let window = WindowBuilder::new()
        .with_title(&visit.req.title)
        .with_inner_size(LogicalSize::new(1024., 768.))
        .with_min_inner_size(LogicalSize::new(480., 400.))
        .build(&events)?;
    let mut context = WebContext::new(Some(dir));
    let loads = events.create_proxy();
    #[cfg(windows)]
    let navigation = events.create_proxy();
    let mut builder = WebViewBuilder::new_with_web_context(&mut context)
        .with_url("about:blank")
        .with_devtools(false)
        .with_download_started_handler(|_, _| false)
        .with_navigation_handler(move |url| {
            if url == "about:blank" {
                return true;
            }
            if web_url(&url).is_none() {
                return false;
            }
            // WebView2 NavigationStarting is top-level and includes redirects.
            // WebKit navigation policy may also see subframes, so don't record it.
            #[cfg(windows)]
            let _ = navigation.send_event(Message::Page(url, false));
            true
        })
        .with_new_window_req_handler(|url, _| {
            if web_url(&url).is_some() || url == "about:blank" {
                NewWindowResponse::Allow
            } else {
                NewWindowResponse::Deny
            }
        })
        .with_on_page_load_handler(move |event, url| {
            let _ = loads.send_event(Message::Page(url, matches!(event, PageLoadEvent::Finished)));
        });
    if let Some(agent) = &visit.req.user_agent {
        builder = builder.with_user_agent(agent);
    }

    #[cfg(target_os = "macos")]
    let builder = {
        use wry::WebViewBuilderExtDarwin;
        builder.with_data_store_identifier(hash[..16].try_into().unwrap())
    };
    #[cfg(not(target_os = "linux"))]
    let view = builder.build(&window)?;
    #[cfg(target_os = "linux")]
    let view = {
        use tao::platform::unix::WindowExtUnix;
        use webkit2gtk::{LoadEvent, WebViewExt};
        use wry::{WebViewBuilderExtUnix, WebViewExtUnix};
        // GTK owns the native window on Wayland as well as X11.
        let view = builder.build_gtk(window.default_vbox().context("no GTK container")?)?;
        let redirects = events.create_proxy();
        view.webview().connect_load_changed(move |page, event| {
            if event == LoadEvent::Redirected
                && let Some(url) = page.uri()
            {
                let _ = redirects.send_event(Message::Page(url.to_string(), false));
            }
        });
        view
    };
    let mut started = false;
    let mut result = None;
    let agent = events.create_proxy();
    events.run_return(|event, _, flow| {
        if result.is_some() {
            *flow = ControlFlow::Exit;
            return;
        }
        *flow = ControlFlow::Wait;
        let step = || -> Result<Option<SourceBrowserResult>> {
            match event {
                Event::UserEvent(Message::Page(url, finished)) => {
                    if !started {
                        if finished {
                            // Read on our own blank document before loading any remote script.
                            let proxy = agent.clone();
                            view.evaluate_script_with_callback(
                                "navigator.userAgent",
                                move |json| {
                                    let _ = proxy.send_event(Message::Agent(json));
                                },
                            )?;
                        }
                    } else {
                        window.set_title(&visit.req.title);
                        visit.page(&url);
                        if finished && (visit.success() || visit.verifying()) {
                            let session = visit.finish(&cookies(&view)?, false);
                            if visit.success() || visit.passed(&session) {
                                return Ok(Some(session));
                            }
                            let proxy = agent.clone();
                            view.evaluate_script_with_callback(
                                r#"!!document.body && !document.querySelector('#challenge-running, #challenge-form, .cf-turnstile, iframe[src*="challenges.cloudflare.com"], script[src*="/challenge-platform/"]') && !/just a moment|checking your browser|verify you are human/i.test(document.title)"#,
                                move |json| {
                                    if json == "true" {
                                        let _ = proxy.send_event(Message::NormalPage(url.clone()));
                                    }
                                },
                            )?;
                        }
                    }
                }
                Event::UserEvent(Message::NormalPage(url)) if view.url().ok().as_ref()==Some(&url) => {
                    window.set_title("No check needed. Close this window to continue");
                }
                Event::UserEvent(Message::Agent(json)) if !started => {
                    if let Ok(ua) = serde_json::from_str::<String>(&json)
                        && valid_agent(&ua)
                    {
                        visit.req.user_agent = Some(ua);
                    }
                    visit.snapshot(&cookies(&view)?);
                    started = true;
                    visit.page(&visit.req.url.clone());
                    view.load_url(&visit.req.url)?;
                }
                Event::WindowEvent {
                    event: WindowEvent::CloseRequested,
                    ..
                } => {
                    if !started {
                        return Ok(Some(visit.finish(&[], true)));
                    }
                    if let Ok(url) = view.url() {
                        visit.page(&url);
                    }
                    return Ok(Some(visit.finish(&cookies(&view)?, false)));
                }
                Event::WindowEvent {
                    event: WindowEvent::KeyboardInput { event, .. },
                    ..
                } if event.logical_key == Key::Escape && event.state == ElementState::Pressed => {
                    return Ok(Some(visit.finish(&[], true)));
                }
                _ => {}
            }
            Ok(None)
        };
        result = step().transpose();
        if result.is_some() {
            *flow = ControlFlow::Exit;
        }
    });
    result.context("browser exited before completing the visit")?
}

// One local page, in a separate invocation with no source visit. The old webview
// owns its storage format. Only the two updater preferences leave this page.
fn upgrade_preferences() -> Result<()> {
    const PAGE: &str = r#"<!doctype html><meta charset="utf-8"><script>
    let p = {};
    try { p = JSON.parse(localStorage.getItem('grimoire.desktop-prefs')) || {}; } catch {}
    window.ipc.postMessage(JSON.stringify({
        updateChannel: ['stable','beta','alpha'].includes(p.updateChannel) ? p.updateChannel : null,
        skippedUpdateVersion: typeof p.skippedUpdateVersion === 'string' ? p.skippedUpdateVersion.slice(0,128) : ''
    }));
    </script>"#;
    let root = dirs::data_local_dir()
        .context("application data")?
        .join("io.grimoire.desktop");
    let mut events = EventLoopBuilder::<String>::with_user_event().build();
    let window = WindowBuilder::new().with_visible(false).build(&events)?;
    let mut context = WebContext::new(Some(root));
    let proxy = events.create_proxy();
    let builder = WebViewBuilder::new_with_web_context(&mut context)
        .with_devtools(false)
        .with_custom_protocol("tauri".into(), |_, _| {
            wry::http::Response::builder()
                .header("Content-Type", "text/html")
                .header(
                    "Content-Security-Policy",
                    "default-src 'none'; script-src 'unsafe-inline'",
                )
                .body(std::borrow::Cow::Borrowed(PAGE.as_bytes()))
                .unwrap()
        })
        .with_new_window_req_handler(|_, _| NewWindowResponse::Deny)
        .with_navigation_handler(|url| {
            matches!(
                url.as_str(),
                "tauri://localhost/" | "http://tauri.localhost/" | "about:blank"
            )
        })
        .with_ipc_handler(move |request| {
            let _ = proxy.send_event(request.into_body());
        })
        .with_url("tauri://localhost/");
    #[cfg(not(target_os = "linux"))]
    let _view = builder.build(&window)?;
    #[cfg(target_os = "linux")]
    let _view = {
        use tao::platform::unix::WindowExtUnix;
        use wry::WebViewBuilderExtUnix;
        builder.build_gtk(window.default_vbox().context("GTK container")?)?
    };
    let deadline = std::time::Instant::now() + Duration::from_secs(5);
    let mut response = None;
    events.run_return(|event, _, flow| {
        if let Event::UserEvent(body) = event {
            response = Some(body);
        }
        *flow = if response.is_some() || std::time::Instant::now() >= deadline {
            ControlFlow::Exit
        } else {
            ControlFlow::WaitUntil(deadline)
        };
    });
    let result: grimoire_platform::source_browser::LegacyUpdates =
        serde_json::from_str(&response.context("preferences unavailable")?)?;
    serde_json::to_writer(io::stdout().lock(), &result)?;
    Ok(())
}

fn main() -> Result<()> {
    if std::env::args().nth(1).as_deref() == Some("--upgrade-preferences") {
        return upgrade_preferences();
    }
    let input: SourceBrowserRequest = serde_json::from_reader(io::stdin().lock())?;
    let visit = Visit::new(input)?;
    #[cfg(target_os = "macos")]
    anyhow::ensure!(
        objc2::available!(macos = 14.0),
        "isolated browser profiles require macOS 14"
    );
    let session = run(visit)?;
    serde_json::to_writer(io::stdout().lock(), &session)?;
    Ok(())
}
