# Grimoire on Rune

This workspace builds independently of Tauri. Use Rust 1.99 or newer and Node 22.18 or newer. The workspace manifest owns the Rune revision and feature set. Add crates under `crates/grimoire-*` and inherit dependencies with `.workspace = true`. Keep the existing client and JVM protocol unchanged.

## Getting started

Build the development JVM distribution with the repository's `npm run sidecar` task. From this directory run the following commands through the host's build gate where required.

```sh
node scripts/export-i18n.mjs
cargo run -p grimoire-app
cargo clippy --workspace --all-targets -- -D warnings
cargo test --workspace
```

Debug builds search for `sidecar/build/install/{grimoire-sidecar,sidecar}/lib` and can use Java on PATH. Packaged builds look for `jre/bin/java` and `sidecar/lib` under the resources directory or alongside the executable. `GRIMOIRE_JAVA_BIN`, `GRIMOIRE_SIDECAR_LIB` and `GRIMOIRE_DATA_DIR` override these locations. Use a separate data directory when testing alongside a running desktop release.

## Ownership

| Crate | Responsibilities |
| --- | --- |
| `grimoire-core` | `dto` mirrors the JVM state projection. `rpc` owns the line codec and writer. `sidecar` owns the child, startup watchdog, logging, restart and shutdown. `covers` caches proxy bytes. `preview` reads up to 12 visible favorites. No UI dependency. |
| `grimoire-i18n` | `I18n::new(tag)`, `set_locale`, `locale`, `is_rtl`, `t`, `t_args` and `I18n::available_locales()`. Regenerate JSON from the English TS module and translated JSON. The exported aliases for `in`, `pt-BR` and `zh` are `id`, `pt` and `zh-CN`. |
| `grimoire-theme` | `Theme::new(ColorTheme, dark)` supplies `colors` and a Rune `kit`. `components::AppShell` handles navigation, switches, caption insets and subtree direction. Use logical start/end coordinates, `Direction::Auto` for book titles, and `mirror_in_rtl()` on directional icons. |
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
| Reader | `Reader { novel_id, chapter_id }` uses `book`, `chapter`, `pages`, `restore_viewport` and `reader_settings`. Keep the reader crate independent of the app. Supply model and theme references plus a command callback from the slot. |
| Platform | Attach platform hooks to `desktop()` before `run()`. Use `AppHandle<State>::update` for external events and `State::dispatch(ShellAction)` for navigation. Coordinate close work with `State::stop`. |

Route integers are session-local keys derived from source and URL identity. Always send the original decimal `source_id`, `novel_url` and `chapter_url` over IPC.

## Data flow

The read-only preview checks the actual `library.sqlite` schema (also accepts `grimoire.db`), skips locked or unknown categories, and disappears on the first state. CLI captures skip disk preview. `App::on_ready` starts one engine after first paint. `SidecarManager::subscribe()` returns a Tokio watch receiver of `StartupState`. Read the current value with `borrow_and_update().clone()`, release the borrow, then await `changed()`. Intermediate snapshots can coalesce. `snapshot()` is the initial-state getter. Slow start at 10 seconds and timeout at 30 seconds permit late recovery. Restart replaces the generation and closes outstanding requests.

The JVM reads one JSON object per line with `id`, `method` and `params`. It sends `ready`, `state` and `response` envelopes. Most responses acknowledge a command. The next state contains the data. For example, `showLibrary` selects the library, `details` opens a catalog item, `read` supplies pages, `syncCloudNow` requests sync and `exportEpub` takes an output path. Getters for these projections are local reads.

Use `s.send(Command)` from Rune handlers. For results, capture `s.rpc()` or clone `s.covers` and call `s.background(async move { ... }, |s, result| ...)`. It applies results on the UI thread only within the same generation. The underlying APIs are `Rpc::call(Command)`, `Rpc::query::<T>(method, params)` and `CoverCache::get(&str) -> Result<Arc<[u8]>, String>`, all asynchronous. Keep callbacks independent of the current view or check route identity before applying a result.

## Headless checks

`rune-headless` supplies control behavior. Rune's debug CLI draws the same app via `--scene`, `--snap` and `--tree`. Tests write PNGs and JSON trees under the system temporary directory in `rune-foundation-shots`. The scenes use synthetic state and skip JVM startup.
