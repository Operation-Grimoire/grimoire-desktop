//! The reader's own serif: Newsreader, bundled so that Serif reads as a serif on every computer, with or without
//! serif fonts installed. SIL Open Font License 1.1: see `fonts/OFL.txt`.
use rune::Tx;
use std::sync::atomic::{AtomicBool, Ordering};

/// The Serif choice: Newsreader first, then the serifs systems ship.
pub const SERIF: &str =
    "Newsreader, Iowan Old Style, Georgia, Noto Serif, Liberation Serif, DejaVu Serif, serif";

/// Newsreader Regular and Italic, variable in optical size and weight.
pub static SERIF_FONTS: [&[u8]; 2] = [
    include_bytes!("../fonts/Newsreader-VF.ttf"),
    include_bytes!("../fonts/Newsreader-Italic-VF.ttf"),
];

static REGISTERED: AtomicBool = AtomicBool::new(false);

/// Registers [`SERIF_FONTS`] once for the process. Call from a frame's `poll`.
pub fn register(tx: &mut Tx) {
    if !REGISTERED.swap(true, Ordering::Relaxed) {
        for bytes in SERIF_FONTS {
            tx.add_static_font(bytes);
        }
    }
}
