#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

fn main() {
    #[cfg(windows)]
    if std::env::args().nth(1).as_deref() == Some("--refresh-icons") {
        return refresh_icons();
    }
    grimoire_desktop_lib::run()
}

/// Tells Explorer to drop its cached icons. The installer runs this, see `windows/hooks.nsh`.
#[cfg(windows)]
fn refresh_icons() {
    use std::{ffi::c_void, ptr::null};

    const SHCNE_ASSOCCHANGED: i32 = 0x0800_0000;
    /// Returns only once the shell has the notification, so exiting right after is safe.
    const SHCNF_FLUSH: u32 = 0x1000;

    #[link(name = "shell32")]
    extern "system" {
        fn SHChangeNotify(event: i32, flags: u32, item1: *const c_void, item2: *const c_void);
    }
    // SAFETY: this event takes no items, and both must be null.
    unsafe { SHChangeNotify(SHCNE_ASSOCCHANGED, SHCNF_FLUSH, null(), null()) }
}
