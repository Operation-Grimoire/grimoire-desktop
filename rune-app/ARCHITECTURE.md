# Grimoire on Rune

This workspace builds independently of Tauri. Use Rust 1.99 or newer and Node 22.18 or newer. The workspace manifest owns the Rune revision and feature set. On Linux, install the ALSA and WebKitGTK 4.1 development packages. The six crates share one lockfile and Rune revision `30b37e7fd39c003c5ee60ae46ae835366ab80976`. Keep the existing client and JVM protocol unchanged.

## Getting started

Build the development JVM distribution with the repository's `npm run sidecar` task. From this directory run the following commands through the host's build gate where required.

```sh
node scripts/export-i18n.mjs
cargo build --workspace
cargo run -p grimoire-app
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
cargo build --release
```

Debug builds search for `sidecar/build/install/{grimoire-sidecar,sidecar}/lib` and can use Java on PATH. Packaged builds look for `jre/bin/java` and `sidecar/lib` under the resources directory or alongside the executable. `GRIMOIRE_JAVA_BIN`, `GRIMOIRE_SIDECAR_LIB` and `GRIMOIRE_DATA_DIR` override these locations. Use a separate data directory when testing alongside a running desktop release.

## Ownership

| Crate | Responsibilities |
| --- | --- |
| `grimoire-core` | `dto` mirrors the JVM state projection. `rpc` owns the line codec and writer. `sidecar` owns the child, startup watchdog, logging, restart and shutdown. `covers` caches proxy bytes. `preview` reads up to 12 visible favorites. No UI dependency. |
| `grimoire-i18n` | `I18n::new(tag)`, `set_locale`, `locale`, `is_rtl`, `t`, `t_args` and `I18n::available_locales()`. Regenerate JSON from the English TS module and translated JSON. The exported aliases for `in`, `pt-BR` and `zh` are `id`, `pt` and `zh-CN`. |
| `grimoire-theme` | `Theme::new(ColorTheme, dark)` supplies `colors` and a Rune `kit`. `components::AppShell` handles navigation, switches, caption insets and subtree direction. Use logical start/end coordinates, `Direction::Auto` for book titles, and `mirror_in_rtl()` on directional icons. |
| `grimoire-platform` | Native dialogs, macOS menus, single-instance forwarding, repository links, signed updates and browser IPC. The default `browser-helper` feature builds the sibling `grimoire-source-browser` executable. The app dependency disables default features. |
| `grimoire-reader` | Parses HTML, XHTML and projected pages. Owns text layout, pagination, selection, find, speech highlighting, reading places and progress timers. Navigation and find labels use the active catalog. The crate has no IPC or window-lifetime responsibilities. |
| `grimoire-app` | Owns `State`, the window, executor, engine subscription and route. `views::view` draws startup or shell. `views::slot` chooses one content element. Only the app wires features together. |

## Feature integration

Use a plain Rune view function. Each view owns its transient state in a separate module. Leave the engine model immutable.

```rust
fn view(s: &grimoire_app::State, model: &grimoire_core::ReaderState,
        theme: &grimoire_theme::Theme) -> rune::El
```

Inside the app import `crate::State`. Add a module below `grimoire-app/src/views/` and register its function in the corresponding `views.rs` match arm. Use `s.i18n` for labels and `theme.colors` for custom elements. Return a bounded content column with `.grow(1.).min_h(0.)` for scrollable panes. Give interactive elements stable, feature-scoped keys. Use `ActionButton::Primary.build(&theme.colors, label, |s: &mut State| ...)` for actions. Kit builders such as `Badge`, `InlineAlert`, `ModalDialog`, `ToastBar` and `SearchInput::field` take `&theme.kit` at build time.

| Owner | Route and data |
| --- | --- |
| Library | `Library` uses `library`, `categories`, `locked_novels` and `s.covers`. Open a saved book with `Command::OpenSaved`. |
| Book detail | `BookDetail(i64)` uses `book`, including `chapters`, and sends `Command::Read`. |
| Browse and Extensions | `Browse` uses `sources`, `novels`, `global_search` and `novel_updates`. `Extensions` uses `extension_rows`, `extension_installs`, `extension_sync` and `repositories`. |
| Updates, History and Downloads | Match the three names directly. Use `updates`, `history`, `downloads` and `download_queue`. |
| Settings | `Settings(SettingsTab)` preserves the tab during state pushes. `model.settings()` groups appearance, reader, library updates and backup. Account and Book Locker are under `model.cloud`. |
| Reader | `Reader { novel_id, chapter_id }` uses `book`, `chapter`, `pages`, `restore_viewport` and `reader_settings`. The immersive reader fills the window. `views::reader` supplies its lens, forwards keys and polls timers. The app drains navigation, checkpoint and settings events. Press C to open a virtualized chapter list, T for typography, R for speech and Escape to go back. Local speech uses espeak-ng or espeak on Linux, say on macOS and System.Speech on Windows. The app passes text on stdin. Word timing is estimated between paragraph completions. |
| Platform | `main` acquires a primary guard for the selected directory before preview or JVM startup. Initial and forwarded repository links require explicit review in Extensions. The helper exchanges browser data over pipes. The JVM decides whether to use a login origin. `State::stop` drains the position queue, cancels speech and browser work, and shuts down Java. |

Route integers are keys valid for one session derived from source and URL identity. Always send the original decimal `source_id`, `novel_url` and `chapter_url` over IPC.

## Data flow

The read-only preview checks the actual `library.sqlite` schema (also accepts `grimoire.db`), skips locked or unknown categories, and disappears on the first state. CLI captures skip disk preview. `App::on_ready` starts one engine after first paint. `SidecarManager::subscribe()` returns a Tokio watch receiver of `StartupState`. Read the current value with `borrow_and_update().clone()`, release the borrow, then await `changed()`. Intermediate snapshots can coalesce. `snapshot()` is the initial-state getter. Slow start at 10 seconds and timeout at 30 seconds permit late recovery. Restart replaces the generation and closes outstanding requests.

The JVM reads one JSON object per line with `id`, `method` and `params`. It sends `ready`, `state` and `response` envelopes. Most responses acknowledge a command. The next state contains the data. For example, `showLibrary` selects the library, `details` opens a catalog item, `read` supplies pages, `syncCloudNow` requests sync and `exportEpub` takes an output path. Getters for these projections are local reads.

Use `s.send(Command)` from Rune handlers. For results, capture `s.rpc()` or clone `s.covers` and call `s.background(async move { ... }, |s, result| ...)`. It applies results on the UI thread only within the same generation. The underlying APIs are `Rpc::call(Command)`, `Rpc::query::<T>(method, params)` and `CoverCache::get(&str) -> Result<Arc<[u8]>, String>`, all asynchronous. Keep callbacks independent of the current view or check route identity before applying a result.

## Settings and updates

The JVM owns appearance, typography and reading progress. `desktop-preferences.json` in the active data directory owns the UI language, content-language filters, optional NovelUpdates navigation, pagination, width, margins, local font and speech preferences. The reader keeps its document across pushes for the same route and restore sequence. The writer queues commands synchronously and handles their replies asynchronously, so a checkpoint and flush precede navigation.

About and the optional sidebar update action use the platform updater. A stored channel takes precedence over the packaged version’s channel. Automatic checks respect skipped versions, and manual checks show them. Set `GRIMOIRE_VERSION` at build time to the full release version, including the prerelease suffix. Development builds fall back to the workspace package version. Only the user-confirmed artifact passes through signature and signed-version verification. A verified installer runs after the event loop exits. Linux in-place installation requires an AppImage. See [packaging notes](crates/grimoire-platform/PACKAGING.md).

## Reader language and speech

The app builds `ReaderStrings` from its active catalog and refreshes it on language changes. The UI locale controls the chrome direction. Book text and page turns follow the book direction independently. The catalog exporter combines the shared desktop translations with `scripts/reader-translations.json` for Rune-specific labels. Run `node scripts/export-i18n.mjs` after editing translations.

Opening the Reader or Settings discovers installed voices once per engine generation on a blocking worker. Linux uses `espeak-ng --voices` with `espeak` as a fallback, macOS uses `say -v ?`, and Windows uses PowerShell and enabled System.Speech voices. The Reader and Settings share the saved voice. The system default is used until the user chooses a voice. The local engines receive one nonempty text page at a time over standard input. They receive no JVM credentials. The sidecar supplies the text, receives progress and handles chapter navigation. Cloud speech is a separate opt-in in Read aloud settings. The JVM stores the provider key and handles requests. Playback decodes audio in memory.

Press R to start or stop, P to pause or resume, and comma or period to move between spoken paragraphs. The voice button opens the installed list. Resume and live voice changes start near the most recent highlighted word. Navigating while paused preserves the pause. The moving word highlight estimates elapsed speech, while the engine exit signals completion. Settings controls speed and optional chapter advance. Pitch is available on Windows and Linux. macOS `say` uses the selected voice's pitch. Missing engines and unreadable chapters show localized errors.

## Live and release checks

With JDK 21, Python 3 and the development `installDist` present, `cargo test --workspace` includes `live::live_epub_round_trip`. It starts a subprocess with a disposable data directory, imports a synthetic EPUB, checks the projected pages against the original XHTML, writes a checkpoint, changes settings, exercises Browse and Extensions, then relaunches Java to verify the restored position. Without the distribution the conditional test prints a skip message. To see the individual steps use `cargo test -p grimoire-app live_epub_round_trip -- --nocapture`.

For a release run outside a package, supply absolute paths in `GRIMOIRE_JAVA_BIN` and `GRIMOIRE_SIDECAR_LIB`, and a fresh `GRIMOIRE_DATA_DIR`. Set `GRIMOIRE_TIMINGS=1` to report elapsed time from entry into the host to Rune first-frame readiness and the JVM ready envelope. Rune signals readiness after the first frame submission. It does not measure display scanout. Use `cargo test --release -p grimoire-reader --test reader stress_20k -- --nocapture` to measure parsing, layout and reflow.

## Headless checks

`rune-headless` supplies control behavior. Rune's debug CLI draws the same app via `--scene`, `--snap` and `--tree`. Tests write PNGs and JSON trees under the system temporary directory in `rune-foundation-shots`. The scenes use synthetic state and skip JVM startup. The `integrated_gallery` test writes a PNG and warning-checked JSON tree for each major route under `rune-integrated-shots` in the system temporary directory.
