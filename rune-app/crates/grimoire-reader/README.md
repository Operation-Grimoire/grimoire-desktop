# grimoire-reader

A native Rune novel reader: Grimoire chapter HTML and EPUB XHTML parsing, the reading-place
engine and a GPU reader view. Standalone crate; every Rune dependency is pinned to one git rev.

| Module | Role |
| --- | --- |
| `parser` | Sanitized `ChapterDocument` AST (blocks, inlines) with deterministic ordinals |
| `progress` | `ReadingCheckpoint` capture/restore (snippet → paragraph → fraction), debounced saves, completion, incognito |
| `theme` | Seven palettes in light and dark, reader themes, settings |
| `flow` | Exact text layout (Rune's own measurer): positions, pagination, find and read-aloud geometry |
| `model` | `ReaderModel`: state, events, scroll/page tracking |
| `view` | `reader_view`: continuous virtualized scroll and paginated modes, chrome, drawer, find bar |

## Hosting

```rust
const LENS: ReaderLens<App> = ReaderLens { get: |s| &s.reader, get_mut: |s| &mut s.reader };
fn view(s: &App, cx: &mut Cx<App>) -> El { reader_view(s, cx, LENS) }
fn poll(s: &mut App, t: f64, tx: &mut Tx) -> bool { s.reader.poll(t, tx); false }
fn on_key(s: &mut App, k: &KeyEvent, tx: &mut Tx) -> bool { handle_key(&mut s.reader, k, tx) }
```

Drain `ReaderModel::take_events()` after input: Back, chapter navigation, lightbox, links,
footnotes, progress saves and settings changes arrive as `ReaderEvent`s. Supply decoded
illustrations with `set_image(src, w, h, rgba)`.

## Behavior notes

- **Selection and copy** use Rune's native `selectable` text inside one `selection_group`: drag,
  double-click word, `Cmd/Ctrl+A` and `Cmd/Ctrl+C` work across paragraphs, including rows that are
  scrolled out of the mounted window (Rune caps copy at 10,000 rows / 4 MiB).
- **Tables** are laid out by this crate (absolutely placed cells), so selection inside a table
  copies cell by cell in reading order, not as a grid.
- **Ruby** has no native typesetter in Rune: the annotation is small raised text after its base and
  does not count as a letter for reading places.
- **Find** is a key-driven query (type, Enter, Shift+Enter, Esc), not a `TextEdit`.

## Headless checks

`cargo test` runs the unit tests, Runtime-driven view tests, a 20,000-word stress benchmark and
renders reference PNGs with `src/bin/shots.rs` (`GRIMOIRE_READER_SHOTS` sets the output folder).
