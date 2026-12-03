# Grimoire Desktop

Native desktop novel reader built with **Tauri v2 (Rust)** + **React / TypeScript / Tailwind CSS v4**, powered by Grimoire's shared headless **JVM extension runtime** (`sidecar/`).

## Reading and moving your library

- Choose **All sources** in Browse to search the installed extensions that support search.
- The top running task appears above Extensions with its progress. Click it to see all running tasks.
- The download queue survives a restart. Unpaused downloads resume when Grimoire reopens. Use the active task menu to manage downloads while they run, or open Downloads in the sidebar to manage the queue at any time.
- Import EPUB or TXT from the Library toolbar. Imported books are stored for offline reading. Book details can export saved chapters as an EPUB with available illustrations.
- Use **Backup & restore** in Settings to move novels, reading progress, and supported reader settings between Desktop and Android. The restore preview shows how many books can be merged. Android and Desktop use different layouts, so shared positions resume at the matching paragraph.
- Hidden shelves stay locked after restore and when Desktop restarts. Set a desktop PIN using the lock button in Library. Backup files include hidden shelf contents and should be kept private.

## Architecture

- **`src/`** — React 19 + TypeScript + Tailwind v4 UI rendered in the OS WebView (WebView2 on Windows, WKWebView on macOS, WebKitGTK on Linux).
- **`src-tauri/`** — Rust Tauri v2 shell managing the frameless native window and supervising the headless JVM sidecar over NDJSON stdio IPC.
- **`sidecar/`** — Headless Kotlin/JVM engine consuming `io.grimoire:reading-core` and `io.grimoire:extensions-core` to run shared Grimoire JVM `.jar` extensions, SQLite library/checkpoint storage, and an offline-capable cover cache proxy.

## Development

Prerequisites: Rust (`cargo`), Node.js 20+, and JDK 17+ (`java`).

```bash
# 1. Build the headless JVM sidecar
npm run sidecar

# 2. Install frontend dependencies
npm install

# 3. Run the desktop app in dev mode
npm run tauri dev
```
