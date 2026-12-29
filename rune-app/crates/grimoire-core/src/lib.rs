//! Desktop contracts. No dependency on a windowing toolkit.
pub mod covers;
pub mod dto;
pub mod preview;
pub mod rpc;
pub mod sidecar;

/// The installer, updater and sidecar must agree on the full prerelease version.
pub const APP_VERSION: &str = match option_env!("GRIMOIRE_VERSION") {
    Some(version) => version,
    None => env!("CARGO_PKG_VERSION"),
};

pub use covers::CoverCache;
pub use dto::*;
pub use rpc::{Command, NovelRef, Rpc};
pub use sidecar::{SidecarManager, StartupPhase, StartupState};

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum SettingsTab {
    Account,
    #[default]
    Appearance,
    Reader,
    ReadAloud,
    Library,
    Backup,
    Privacy,
    Github,
    Network,
    Storage,
    Tours,
    About,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub enum Route {
    #[default]
    Library,
    Updates,
    History,
    Browse,
    Extensions,
    NovelUpdates,
    Downloads,
    BookDetail(i64),
    Reader {
        novel_id: i64,
        chapter_id: i64,
    },
    Settings(SettingsTab),
}
