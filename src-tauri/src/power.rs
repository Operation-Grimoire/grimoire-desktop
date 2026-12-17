//! Tells the engine when the computer is about to sleep and when it woke, so that sync's nudge socket
//! closes cleanly before a suspend and opens again, with a catch-up sync, after it.
//!
//! Linux hears it from logind (`PrepareForSleep` on the system bus). Elsewhere the engine notices a wake
//! by itself, from the wall clock jumping ahead, and a socket that died during the sleep is replaced then.

use tauri::AppHandle;

/// The engine's method for `PrepareForSleep(sleeping)`.
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub(crate) fn sleep_method(sleeping: bool) -> &'static str {
    if sleeping {
        "systemSleeping"
    } else {
        "systemResumed"
    }
}

/// Starts listening, on a thread of its own. Without a system bus or logind it does nothing.
#[cfg(target_os = "linux")]
pub fn watch(app: &AppHandle) {
    use crate::sidecar::SidecarManager;
    use std::sync::Arc;
    use tauri::Manager;

    let app = app.clone();
    let _ = std::thread::Builder::new()
        .name("power-events".into())
        .spawn(move || {
            let context = gio::glib::MainContext::new();
            let _ = context.with_thread_default(|| {
                let Ok(bus) = gio::bus_get_sync(gio::BusType::System, gio::Cancellable::NONE)
                else {
                    return;
                };
                let _subscription = bus.signal_subscribe(
                    Some("org.freedesktop.login1"),
                    Some("org.freedesktop.login1.Manager"),
                    Some("PrepareForSleep"),
                    Some("/org/freedesktop/login1"),
                    None,
                    gio::DBusSignalFlags::NONE,
                    move |_, _, _, _, _, parameters| {
                        let Some((sleeping,)) = parameters.get::<(bool,)>() else {
                            return;
                        };
                        if let Some(sidecar) = app.try_state::<Arc<SidecarManager>>() {
                            sidecar.notify(sleep_method(sleeping));
                        }
                    },
                );
                gio::glib::MainLoop::new(Some(&context), false).run();
            });
        });
}

#[cfg(not(target_os = "linux"))]
pub fn watch(_app: &AppHandle) {}

#[cfg(test)]
mod tests {
    use super::sleep_method;

    #[test]
    fn sleep_and_wake_reach_the_engine_by_name() {
        assert_eq!(sleep_method(true), "systemSleeping");
        assert_eq!(sleep_method(false), "systemResumed");
    }
}
