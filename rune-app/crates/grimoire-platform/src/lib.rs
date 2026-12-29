//! Desktop services for Grimoire. Build the host with default features disabled
//! to keep GTK, Tao and Wry in the companion executable.
pub mod deep_link;
pub mod source_browser;
pub use source_browser::{SourceBrowserRequest, SourceBrowserResult, launch_source_browser};
pub mod desktop;
pub mod single_instance;
pub mod updater;
