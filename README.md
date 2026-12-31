# Grimoire Desktop

Native desktop novel reader built with **Tauri v2 (Rust)** + **React / TypeScript / Tailwind CSS v4**, powered by Grimoire's shared headless **JVM extension runtime** (`sidecar/`).

## Install the alpha

Download the installer for your system from [Releases](https://github.com/Operation-Grimoire/grimoire-desktop/releases): Windows 10/11 (x64), macOS (Apple silicon), or Linux (x64, AppImage or `.deb`). Java is included.

The builds are not signed with a Windows or Apple developer certificate, so the first launch shows a warning. Each release explains how to get past it.

Grimoire checks for new versions shortly after launch and every 6 hours. When one is ready, an **Update Grimoire** button appears in the sidebar. Nothing installs until you choose to. You can check by hand or turn automatic checks off in Settings → About.

## Extension repositories

Open **Extensions → ⋯ → Repositories** and enter the desktop JSON index URL. The display name is optional. Use HTTPS and supply the publisher’s base64 Ed25519 public key whenever possible. Choose **Review repository** and compare the fingerprint with one you obtained independently from the publisher before choosing **Trust & add**.

An **Unverified** repository has no signing key. Its extensions run code on your computer. A file hash checks the download against the index, but anyone who can replace an unsigned index can also replace the hashes. Only add repositories you trust.

An installed app can open links such as `grimoire://add-repo?name=Books&url=https%3A%2F%2Fexample.org%2Findex.json`. Publishers can include a URL-encoded `key` parameter. Desktop also accepts `https://grimoireapp.org/add-repo` with the same parameters when passed to the app. Browsers normally open HTTPS links on the web. Links only fill in the form.

## Reading and moving your library

In Rune, press **M** to show or hide the reader controls. **C** opens or closes the chapter list and **T** toggles typography settings. **Ctrl+F** (**Cmd+F** on macOS) searches the chapter. Press **Enter** or **Shift+Enter** to move between matches and **Escape** to return to reading. In continuous mode, **J** and **K** scroll and the arrow keys switch chapters. In paginated mode the arrows turn pages in reading order. **Space** and **Shift+Space** turn forward and back.

- Browse opens on a search across the installed extensions that support search. Results come in one row per source; open a source to see all of its results. Below the search are the novels you viewed last and every installed source, with pinned sources first. Opening Browse does not contact any source.
- To preview a title in a source or in search results, use the eye button on it, or right-click it. You can add it to the library from there.
- **Share card** in book details draws an image of the novel to copy or save as a PNG. You choose whether it shows the synopsis, your rating and your progress.
- **Incognito** in the sidebar pauses reading and browsing history. It is the same setting as **Record history** in History. A banner stays at the top of the window while it is on, and it stays on after a restart. A new install starts with it off (upgraded libraries that never changed the switch keep their previous state). A chapter that is finished in incognito is marked read on this computer only: that mark never syncs, not even after incognito is turned off. Marking the chapter by hand, or finishing it again outside incognito, syncs as usual.
- A source with its own settings (a mirror domain, a login, a content switch) has a settings button on its Extensions row and on its page in Browse. Settings are kept per source in the local library and take effect at once. **Test configuration** checks the saved settings. Passwords and tokens are stored in the local library, not shown again, and are not included in backups.
- The top running task appears above Extensions with its progress. Click it to see all running tasks.
- Library updates can run on a schedule, at a preferred time of day. One that was missed while Grimoire was closed runs shortly after the next launch, or once offline mode ends. Turn on **Keep running in system tray when closed** in Settings → Library updates to keep them and new-chapter notifications going with the window closed. The tray menu opens the window, checks for new chapters, or quits. On GNOME the tray needs the AppIndicator extension; without a tray, closing the window quits as usual.
- The download queue survives a restart. Unpaused downloads resume when Grimoire reopens. The active task menu shows them while they run. Downloads in the sidebar lists every saved, running, queued and failed chapter by novel, where you can filter by state, select several at once, use **Move to top** to make a chapter or a whole novel download next, retry, cancel, or delete saved chapters.
- Import EPUB or TXT from the Library toolbar. Imported books are stored for offline reading. A TXT file whose lines are wrapped at a fixed width flows as whole paragraphs; verse, lists and other lines that were broken on purpose keep their breaks. Book details can export saved chapters as an EPUB with available illustrations.
- Use **Backup & restore** in Settings to move novels, reading progress, and supported reader settings between Desktop and Android. Backups exclude imported files. Keep the original EPUBs and text files and import them on the new device **before restoring** so the restore can match their progress. The restore preview shows how many books can be merged. Android and Desktop use different layouts, so shared positions resume at the matching paragraph.
- Turn on **Show NovelUpdates** in Settings → Appearance to show **NovelUpdates** in the sidebar and on novel pages (off by default). The sidebar tab searches novelupdates.com, opens series pages (rating, genres, tags, other names, release groups and reviews), and keeps saved series, and a novel's page gets a NovelUpdates section that finds its series or links one by hand. Saved series and links work offline and travel in backups the way Android writes them. If NovelUpdates asks for a browser check, use **Verify in browser**.
- Hidden categories stay locked after restore and when Desktop restarts. Set a PIN of 4 to 8 digits using the lock button in Library. When you sync, the same PIN locks hidden categories on every device, and it is always checked on this computer, offline too. Change or remove it in **Settings → Privacy**: removing it keeps hidden categories hidden until a new PIN is set. A PIN from an older version keeps working and is upgraded at its next unlock. Backup files include hidden category contents and should be kept private.
- Choose the app language in Settings → Appearance, or on the first welcome screen. **System default** follows the operating system's preferred languages. Grimoire ships the same 18 translations as Android, and Arabic is laid out right to left. A string with no translation yet shows in English.

## Architecture

- **`src/`** — React 19 + TypeScript + Tailwind v4 UI rendered in the OS WebView (WebView2 on Windows, WKWebView on macOS, WebKitGTK on Linux).
- **`src-tauri/`** — Rust Tauri v2 shell managing the frameless native window and supervising the headless JVM sidecar over NDJSON stdio IPC.
- **`sidecar/`** — Headless Kotlin/JVM engine consuming `io.grimoire:reading-core` and `io.grimoire:extensions-core` to run shared Grimoire JVM `.jar` extensions, SQLite library/checkpoint storage, and an offline-capable cover cache proxy.

## Development

Prerequisites: Rust (`cargo`), Node.js 22.6+ (`npm test` runs TypeScript through `--experimental-strip-types`), and JDK 17+ (`java`).

```bash
# 1. Build the headless JVM sidecar
npm run sidecar

# 2. Install frontend dependencies
npm install

# 3. Run the desktop app in dev mode
npm run tauri dev
```

To change the app icon, edit `src-tauri/icons/icon.svg` and run `npm run icons`. It rebuilds the Windows and Linux icons, the macOS icon with the wider margin macOS expects, and the logo shown inside the app.

## Device security and privacy

In **Settings → Privacy**, unlock hidden categories with the PIN before enabling Windows Hello or Touch ID. Enrollment is local to this library and computer, and so is whether hidden categories are unlocked: a PIN changed on another device locks them here at once. The PIN stays available when the operating system cannot verify you.

On Linux, when the process that shows the window's page crashes or runs out of memory, the page loads again at the place the reader was. After three times within a minute Grimoire asks whether to reload or quit.

The eight most recent crash reports stay in the library data directory. The viewer can copy, save or clear them. Reports omit exception messages, file paths and URLs. Crash uploads and anonymous usage analytics are separate options, both off by default. Enabling uploads only affects future crashes. Usage events cover app launch, opening the reader outside incognito mode and requesting extension installation.

Two optional public settings are read when building the sidecar, either from the environment or Gradle properties. Release builds read the repository variables `GRIMOIRE_GITHUB_OAUTH_CLIENT_ID` and `APTABASE_APP_KEY`.

- `GITHUB_OAUTH_CLIENT_ID` enables **Settings → GitHub account**. Use an OAuth app with device flow enabled. No client secret or extra scopes are needed for public extensions. The token stays in Credential Manager, Keychain or Secret Service. Sign out to remove it locally. To revoke authorization, visit [GitHub applications](https://github.com/settings/applications).
- `APTABASE_APP_KEY` enables the two upload controls for an EU or US Aptabase project. Without a key the local viewer still works.

## Translations

English strings live in `src/i18n/en.ts`; the compiler rejects a `t("key")` that is not there. Each `src/i18n/locales/<code>.json` is generated:

- Strings that Android also shows take Android's translations. `src/i18n/sources/android-map.json` names the Android string for each of those keys.
- Desktop-only strings take translations from `src/i18n/sources/desktop/<code>.json`.
- Anything else falls back to English at runtime.

After changing either source, regenerate the catalogs from a checkout of the Android app:

```bash
npm run i18n:sync -- --android ../grimoire/app/src/main/res
```

The sync refuses a Desktop translation whose shape or `{placeholders}` differ from English, and writes no catalog until every one is valid. `npm test` checks every catalog: keys, plural forms, and placeholders that match English.

## Cloud sign-in

Open **Settings → Account & sync** and choose **Sign in**. Complete sign-in in your system browser. You can cancel in Settings or let the request expire after five minutes. **Manage account** opens the web portal without sending the app’s credentials.

- `CloudSessionStore` keeps the session between starts: in the Keychain on macOS, in the Secret Service (GNOME Keyring, KWallet) on Linux, and in a DPAPI-encrypted file in `%LOCALAPPDATA%\GrimoireDesktop` on Windows. Without a keyring it fails with `Unavailable` and stores nothing.
- `LoopbackAuthServer` waits on a temporary port on `127.0.0.1`. The sidecar exchanges the one-time code with PKCE, verifies the Cognito ID token and renews it as needed. Signing out clears the local session and attempts to revoke its refresh token when online. The browser stays signed in.
- `-Pgrimoire.cloudAuth=true` sets `HostRuntime.cloudAuth`. It is off by default and changes nothing else.

`./gradlew test` leaves your own keyring alone. To run the same tests against it, set `GRIMOIRE_TEST_SECRET_STORAGE=true`; they use an entry of their own and remove it. CI does this on Linux, macOS and Windows.

## Sync

Sync keeps your library, categories and read state up to date across devices. With no saved session, Desktop waits for sign-in before contacting the sync service or installing library triggers.

**Repositories and extensions.** New sign-ins start with this sync option on. When you upgrade a signed-in device, Desktop asks once before uploading its repositories or extensions. Closing the question keeps the option off. You can change it in **Settings → Account & sync**. Full repository addresses are saved to your account. Keep this off if an address is secret.

In **Extensions**, review offers from other devices before trusting a repository or installing anything. An enabled Official repository takes priority when its catalog includes the same package. **Not on this device** hides an offer here until you restore it. Removing a repository or uninstalling an extension leaves other devices’ installations alone.

**Chapter labels and where to resume.** Each chapter's read state goes with its label: the title and number its source gives it, as the service takes them (a title trimmed and cut to 500 characters, a number from 0 to 1,000,000,000; a blank title or a number out of range, such as the -1 of a chapter with none, is left out). The chapter opened last in each novel goes too, as where to resume it. It comes from the reading history, which records nothing in incognito, so what is read then stays on this computer. A place that arrives for the chapter open in the reader is applied when that chapter is left, unless reading went on here. Continue opens the chapter read last, or the next unread one when that is finished, as on Android. A label or a resume that only fills a gap in what sync holds, such as after an update from a version that sent none, waits until a full pull has brought what the account already has.

**EPUBs from a source.** Desktop keeps the original file on this device along with the chapters. Reading progress and marks still sync under the source book. Choose **Upload to Book Locker** on a book, or turn on **Save books from sources automatically** in Settings → Account & sync for new downloads on this device. Earlier downloads stay local. If you downloaded a book before Desktop kept originals, use **Download EPUB again** to get the file.

Each chapter is named by the file’s SHA-256 and the document in it, by one list that Android shares, so both apps show the same chapters and one read state. Earlier versions numbered the chapters instead, and the two apps counted differently. A book from one of those is moved once, from the file kept here, in the background or when you open it. Its marks, places and Continue go to the same chapters. Pages that the old list left out count as read on this device when you had read past them. The old numbers stay stored with the book, so sync with a device that has not been updated, an older backup and an old file still find the right chapter. When it is in doubt which chapter a number means, nothing is sent. A book whose file cannot be read this way keeps its numbers.

On another device, **Continue** or **Start reading** downloads and verifies the Book Locker copy before opening it. If there is no file in the locker, use **Download EPUB** with the source installed. **Delete download** removes only this device’s copy. If the locker holds a different edition, Desktop keeps the one you’re reading until you delete the download. **Remove from Book Locker** leaves device copies in place.

**Imported books and the Book Locker.** An imported EPUB or TXT book syncs as the same novel as on Android: `epub:sha256:<hex>` or `txt:sha256:<hex>` of its original file, with the same chapter ids, so one book imported on both is one novel with one read state. The original file stays in the data folder's `books/` folder. When the account's Book Locker is on, each sync uploads the original of a book in the library that the cloud does not hold yet (up to 100 MB a file), and another device then lists the book with **Download**. A download is checked against the file's SHA-256 before the book takes its chapters, and the read state and resume point that already synced apply to it. **Remove from Book Locker** in the book's menu removes only the cloud copy: the book, its file here and what was read stay, and it is not uploaded again until someone asks. A full Book Locker, a file it refuses, or a Book Locker that is down never holds back the rest of sync; the book says why, and Settings → Account & sync shows the usage when it is known. Books imported before this version keep their place and are uploaded like new ones; a TXT book among them whose chapters an older parser split differently is split again once, by Android's rules, before sync starts, and keeps what was read in chapters with the same title. In the same step a TXT book from an earlier version gets its wrapped lines joined, and keeps its reading places. A book that comes from sync without chapters while its file is already here, such as after an account switch, opens from that file at the next sync, or when the file is imported again.

How it works is described in Android's [account sync](https://github.com/Operation-Grimoire/grimoire/blob/master/docs/sync.md). The engine, the store and the service's HTTP API come from `reading-core`. These parts in `sidecar/` are the desktop's own:

| Part | Role |
| --- | --- |
| `SyncAccounts` | `CloudAuthService` supplies the account and token. A debug build configured for a local service uses `LocalSyncAccount` instead. |
| `DesktopSync` | Sync for the whole install: it runs the scheduler, signs out, and makes the user's choice when another account signs in. |
| `SyncScheduler` | When to sync, for as long as someone is signed in, and where sync stands. |
| `DesktopSyncClient` | Sync for one signed-in account. It has an HTTP client of its own, so no source's cookies or headers reach the service. It sends nothing in offline mode. |
| `DesktopAccountClient` | The account itself, over the same connection: what it holds, its devices, a copy of its data, and its deletion. |
| `DesktopBookLocker` | Imported books' original files in the Book Locker: uploads after each sync, downloads, deletion from the cloud, and what each book's file is doing. |
| `DesktopLibraryMirror` | Notes what changed in the library, and writes what came from other devices to it. |
| `DesktopSyncDatabase` | Makes a sync transaction a transaction of the library. |

**When it syncs.** At the start, when the window gets focus (at most every 30 seconds), and 5 minutes after the last sync. A change here goes out after 5 seconds, and chapters one minute after the first, so that a reading session does not sync for each of them. How far the open chapter was read goes out at most once a minute while reading goes on, and at once when the chapter is left. Closing the window, quitting and hiding to the tray send what still waits, in the background and for 4 seconds at most; signed out, in offline mode and in incognito nothing is sent then. A novel added on another device shows no chapters until its source is refreshed here; its first chapter list is a change of the 5-second kind, so the read state that waited for it arrives soon after. Nothing syncs in offline mode, and the end of it starts a sync at once.

**Where the account lives.** After sign-in Desktop asks `GET /v1/bootstrap` where the account's data is, and keeps the answer's `apiUrl` and `wsUrl` with the session in the system's secret storage. Sync and the account screen then go to `apiUrl`, and the nudge socket to `wsUrl`; no address is ever made from the region's name. A session kept before this, or signed in while offline, syncs with the default service meanwhile and asks again after each sync that goes through. Signing out, or in as someone else, forgets the addresses with the session.

**Changes from other devices.** While someone is signed in, offline mode is off and the window was focused or used in the last half hour, Desktop holds a WebSocket at `wsUrl` that only says when the account changed (`{"type":"sync","seq":N}`). When `N` is past what this computer last pulled, it syncs at once, once for a burst of them. Each socket opens with a fresh single-use ticket from `POST /v1/ws-ticket`, which names this computer's device so its own changes never come back to it; tickets and tokens are never logged or put in an error. The socket answers a ping every 9 minutes, and comes back after a drop with a growing, jittered wait, or at once when someone uses the window and the last failure is a while ago. Every socket that opens syncs once, for what changed while there was none. Half an hour without focus or use, sleep, offline mode, sign-out and quitting close it; focus, use or waking up open it again. On Linux the app hears from logind when the computer is about to sleep; elsewhere it notices the wake. A socket that fails is never a sync failure: while the window is in use and there is none, sync looks every minute instead, focus or use tries the socket again at once, and Settings → Account & sync says that live updates are off. The log says once why a run of attempts failed, by the kind of failure only.

A service that cannot be reached is asked again after 15 seconds, then less and less often, down to every 5 minutes. If the service says how long to wait, nothing here asks sooner. When it takes no edits for a while, they stay queued on disk and go when it does, other devices' changes keep arriving meanwhile, and Settings → Account & sync says when the next try is. When the account is paused, pending edits stay on disk until you can sync again. A refused sign-in is renewed and tried once more. If the service still refuses it, Desktop asks you to sign in again and keeps unsent edits for the same account and device. If the account is being deleted, sync stops at once, the sync state here is cleared and the session ends; the library stays. The log has the name of a failure and nothing else about it.

**Read marks.** When the service supports whole-list marks, Desktop sends a selection together with the time you marked it. A later change to one chapter takes precedence. After marking a whole book unread, **Continue** starts at the first unlocked chapter unless you opened another chapter later. A finished chapter opens at the beginning. An active reread keeps its place.

**Whose library it is.** The library remembers the account it last synced with, also after a sign-out. When another account signs in and local data remains, Desktop asks whether to merge or replace the library before syncing. This also applies when only custom repositories or installed extensions remain. Merge uploads eligible local repositories and extensions. Replace keeps them on this device and skips the initial upload until you turn the option off and back on. Replacing stops updates and downloads and closes the reader first. It removes imported books from the library too, but their original files stay in the data folder.

**Tests.** `./gradlew test` in `sidecar/` needs no service: `DesktopSyncClientTest` answers for it, and `SyncSchedulerTest` runs in virtual time. `DesktopSyncServiceTest` runs two installs against the service itself, once asked to sync and once through their schedulers. `ExtensionSyncServiceTest` exercises trust, installs, account changes, whole-list marks, service pauses and disconnects. These tests are skipped unless `GRIMOIRE_SYNC_SERVICE` names the service's local build:

```bash
cd sidecar
GRIMOIRE_SYNC_SERVICE=/absolute/path/to/the/service ./gradlew test --tests '*DesktopSyncServiceTest'
```

The test starts the service on a free port, with an empty store, and stops it afterwards. Sync accepts plain HTTP only for this computer's own address.

**Trying it in the app.** A debug build (`npm run tauri dev`, or `cargo build` in `src-tauri/`) syncs with a service on this computer when two variables are set where it starts. Release builds remove both before the sidecar starts, so the local override stays off.

```bash
GRIMOIRE_DEV_SYNC_ENDPOINT=http://127.0.0.1:8080 \
GRIMOIRE_DEV_SYNC_TOKEN_FILE=/path/to/token \
GRIMOIRE_DATA_DIR=/tmp/grimoire-a \
npm run tauri dev
```

- The address must be `127.0.0.1`, `localhost` or `[::1]`, with no path. Any other address turns sync off, and the log says why.
- Such a session asks no `GET /v1/bootstrap`. `GRIMOIRE_DEV_SYNC_WS_ENDPOINT` (`ws://` or `wss://`, also to this computer, no path) names its nudge socket; without it there is none.
- The token is read from its file before each request: never from the command line or the environment, and it is never logged. A file that is missing or empty turns sync off.
- Each install with its own `GRIMOIRE_DATA_DIR` is another device of the same account, `local-dev`.
- Settings → Account & sync shows the service's address as the account, with its Book Locker. Sign out there stops sync until the app starts again.
- Without these variables, an install with its own `GRIMOIRE_DATA_DIR` keeps its own Grimoire Cloud sign-in. It never uses, replaces or signs out the installed app's sign-in.

## Releasing

Rune Debian packages use a tilde before a prerelease label, for example `0.2.0~beta.1`. Artifact names and update feeds keep the SemVer hyphen. If a previously installed hyphenated prerelease has the same numeric version as its replacement, APT may label the change a downgrade. Install the verified replacement explicitly with `sudo apt install --allow-downgrades ./Grimoire_VERSION_amd64.deb`, substituting its filename, or wait for a higher numeric release.

Run the **Release Desktop** workflow from `main`:

```bash
gh workflow run release.yml                      # next alpha of the version in tauri.conf.json
gh workflow run release.yml -f version=0.2.0-beta.1
gh workflow run release.yml --ref my-branch -f publish=false   # test installers only
```

It builds and checks every platform, publishes the release (a prerelease unless the version is stable), and then updates the channel feeds on the `update-feed` release, which installed apps read. Each channel has its own manifest (`stable.json`, `beta.json`, `alpha.json`); a release goes to its own channel and every less steady one (a stable release also reaches beta and alpha), and a feed is never moved back to an older version. Apps follow their build's channel until the user picks another in Settings → About; a channel with no feed yet just reports that nothing has been published. If any platform fails, nothing is published. To start a new version line, change `version` in `src-tauri/tauri.conf.json`.

Updates are signed with the `TAURI_SIGNING_PRIVATE_KEY` secret, and the app accepts only that key. It lives in the `release` environment, which only `main` can use. Test builds get a throwaway key instead. **If the key is lost, installed copies can no longer update**, so keep a backup outside GitHub.

To build an installer on your own machine, run `npm run sidecar`, `bash scripts/stage-runtime.sh`, and then `npx tauri build --config src-tauri/tauri.release.conf.json` with a signing key in your environment. On Linux, also run `export LD_LIBRARY_PATH="$PWD/src-tauri/resources/jre/lib/server:$PWD/src-tauri/resources/jre/lib"` before the last step.
