//! Composable Grimoire shared components built on the single theme token set.
//! Give siblings distinct keys and mount overlays at the root.

mod controls;
mod data;
mod overlays;
mod shell;
mod surfaces;

pub use controls::*;
pub use data::*;
pub use overlays::*;
pub use shell::*;
pub use surfaces::*;

// Kit components whose tokens and metrics are configured by `Theme::new`.
pub use rune_kit::{
    Callout as InlineAlert, CalloutVariant as AlertKind, Dialog, Dialog as ModalDialog, Menu,
    MenuItem, Placement, Select, Toast as ToastBar,
};
