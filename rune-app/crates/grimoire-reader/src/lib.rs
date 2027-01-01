//! Native Rune novel reader: Grimoire chapter HTML and EPUB XHTML parsing, the reading-place
//! engine and the GPU reader view.

pub mod flow;
pub mod fonts;
pub mod model;
pub mod parser;
pub mod progress;
pub mod samples;
mod strings;
pub mod theme;
pub mod view;

pub use model::{ChapterInfo, FindMatch, ReaderEvent, ReaderModel, SpokenRange};
pub use parser::{Block, ChapterDocument, Inline, ParseOptions, WhitespaceMode};
pub use progress::{ProgressEvent, ProgressTracker, ReadingCheckpoint, TopOfPage};
pub use theme::{Palette, ReaderColorTheme, ReaderFont, ReaderSettings, ReaderWidth, ReadingMode, TextAlign, ThemeColors};
pub use strings::ReaderStrings;
pub use view::{ReaderLens, handle_key, reader_view, reader_view_sized};
