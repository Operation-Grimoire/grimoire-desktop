package io.grimoire.desktop

import com.sun.net.httpserver.HttpServer
import io.grimoire.api.model.novel.Chapter
import io.grimoire.api.model.novel.Novel
import io.grimoire.api.model.novel.NovelStatus
import io.grimoire.api.model.novel.NovelPage
import io.grimoire.api.model.novel.PageContent
import io.grimoire.api.network.SourceNetwork
import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.ChapterKey
import io.grimoire.reading.NovelKey
import io.grimoire.reading.place.TopOfPage
import io.grimoire.reading.place.effectivePlace
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Headless JVM sidecar daemon for Grimoire Desktop (Tauri v2).
 *
 * Speaks NDJSON over stdin/stdout:
 * - Outbound: `{"type":"ready","coverBaseUrl":"http://127.0.0.1:<port>"}`
 * - Outbound: `{"type":"state","state":{...}}` whenever [ReaderModel.state] changes
 * - Outbound: `{"type":"response","id":<id>,"ok":true|false,"error":"..."}`
 * - Inbound:  `{"id":<id>,"method":"<name>","params":{...}}`
 * - Inbound:  `{"method":"windowFocused"}` from the shell, with no id and no response
 * - Inbound:  `{"method":"pageLost"}` from the shell, the same way, before it loads the page again
 * - Inbound:  `{"id":<id>,"method":"readingPaused"}` from the reader once it has stood still a while
 */
fun main(args: Array<String>) {
    // Reserve stdout exclusively for framed NDJSON; redirect any library/extension println to stderr.
    // The bridge reads UTF-8. The default stream uses the Windows code page and turns CJK text into '?'.
    val rpcOut = PrintStream(FileOutputStream(FileDescriptor.out), false, StandardCharsets.UTF_8)
    System.setOut(System.err)

    try {
        require(args.size % 2 == 0) { "Use --extension MANIFEST --data DIRECTORY --app-version VERSION" }
        val options = args.toList().chunked(2).associate { it[0] to it[1] }
        require(options.keys.all { it == "--extension" || it == "--data" || it == "--app-version" || it == "--chapter-protocol" }) { "Unknown desktop argument" }
        require(options["--chapter-protocol"] == "1") { "Incompatible desktop client. Update the app and sidecar together." }

        val account = cloudSessionAccount(options["--data"]?.let(Paths::get))
        val reader = BufferedReader(InputStreamReader(System.`in`, StandardCharsets.UTF_8))
        runDaemon(
            options,
            reader::readLine,
            { rpcOut.println(it); rpcOut.flush() },
            cloudSessionStore(account),
            cloudSessionStore(account, service = "io.grimoire.desktop.elevenlabs", label = "Grimoire ElevenLabs"),
            onFatal = {
                System.err.flush()
                exitProcess(1)
            },
        )
        // Ensure no stray non-daemon thread from a library or extension keeps the JVM alive after clean shutdown.
        exitProcess(0)
    } catch (failure: Throwable) {
        System.err.println(formatRedactedJvmFailure(failure))
        System.err.flush()
        exitProcess(1)
    }
}

internal fun runDaemon(
    options: Map<String, String>,
    readLine: () -> String?,
    writeLine: (String) -> Unit,
    sessionStore: CloudSessionStore,
    speechStore: CloudSessionStore,
    githubCredentials: CloudSessionStore = githubStore(options["--data"]?.let(Paths::get)),
    cookieKeys: CloudSessionStore = sourceCookieKeyStore(options["--data"]?.let(Paths::get)),
    installProcessHooks: Boolean = true,
    stderr: PrintStream = System.err,
    onFatal: (Throwable) -> Unit = {},
    afterCoverProxyStarted: () -> Unit = {},
    stateTransformer: (JSONObject) -> JSONObject = { it },
    resplitTxt: ((LocalLibrary, () -> NovelKey?) -> Int)? = null,
) {
    val data = options["--data"]?.let(Paths::get) ?: Paths.get(
        System.getenv("APPDATA") ?: System.getProperty("user.home"),
        "GrimoireDesktop",
    )
    Files.createDirectories(data)
    if (installProcessHooks) SystemProxies.install()

    val hostApi = HostRuntime.apiVersion
    val networkEnabled = AtomicBoolean(true)
    val daemonScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val diagnostics = Diagnostics(data, HostRuntime.aptabaseKey, options["--app-version"] ?: "dev", online = networkEnabled::get)
    if (installProcessHooks) diagnostics.install()

    var cookieStore: DesktopCookieStore? = null
    var coverProxy: CoverProxyServer? = null
    var library: LocalLibrary? = null
    var model: ReaderModel? = null
    var nudgeConnector: OkHttpNudgeConnector? = null
    var speech: ElevenLabs? = null
    var positionFlushes: Channel<Unit>? = null
    var flushJob: Job? = null
    var cloudJob: Job? = null
    var stateJob: Job? = null
    var rewrapJob: Job? = null
    var syncJob: Job? = null
    var suspendsJob: Job? = null
    var openedJob: Job? = null
    var leftJob: Job? = null
    var stopSyncFn: (() -> Unit)? = null
    val cleanedUp = AtomicBoolean(false)

    fun cleanup() {
        if (!cleanedUp.compareAndSet(false, true)) return
        runCatching { speech?.close() }
        runCatching { positionFlushes?.close() }
        flushJob?.cancel()
        stateJob?.cancel()
        openedJob?.cancel()
        leftJob?.cancel()
        rewrapJob?.cancel()
        suspendsJob?.cancel()
        runCatching { stopSyncFn?.invoke() }
        runCatching { nudgeConnector?.close() }
        val activeModel = model
        if (activeModel != null) {
            runBlocking { runCatching { activeModel.close() } }
        } else {
            runCatching { library?.close() }
        }
        daemonScope.cancel()
        runCatching { coverProxy?.stop() }
        runCatching { cookieStore?.close() }
    }

    try {
        val github = GitHubDevice(daemonScope, githubCredentials, networkEnabled::get)
        // The cookie key has a keyring entry of its own, per library folder like the sign-in (GRIMOIRE_DATA_DIR).
        val activeCookieStore = DesktopCookieStore(data.resolve(DesktopCookieStore.FILE_NAME), cookieKeys)
        cookieStore = activeCookieStore
        val platform = DesktopHttpPlatform(networkEnabled, activeCookieStore)
        if (installProcessHooks) SourceNetwork.install(platform)

        // The HTTP endpoint answers any local caller, so only the engine's own chapter-image caching uses source cookies.
        // Do not bind or start the non-daemon HTTP-Dispatcher thread until LocalLibrary, extensions, and ReaderModel succeed.
        val activeCoverProxy = CoverProxyServer(data.resolve("cover-cache"), networkEnabled, platform.cookieJar, platform::userAgent)
        coverProxy = activeCoverProxy

        // An app that was just closed still sends its last changes: opened again at once, this one waits for it to let go.
        val activeLibrary = LocalLibrary(data, leaseWait = LIBRARY_WAIT_MS) {}
        library = activeLibrary
        // What an import or a download from the Book Locker left half written.
        runCatching { activeLibrary.sweepOriginals() }.onFailure { stderr.println("Sweeping imported book files failed (${it.javaClass.simpleName})") }
        runCatching { activeLibrary.sweepSourceOriginals() }.onFailure { stderr.println("Sweeping kept source files failed (${it.javaClass.simpleName})") }
        val verification = ShelfVerification(data.resolve("biometric"), activeLibrary::hiddenShelfPin)
        val fetcher = HttpArtifactFetcher(networkEnabled, github)
        fun configureNetwork(params: JSONObject) {
            val transport = platform.configure(params)
            activeCoverProxy.configure(transport)
            fetcher.configure(transport)
        }
        initialNetwork(data)?.let(::configureNetwork)
        val extensions = ExtensionManager(activeLibrary, hostApi, fetcher, listOf(OFFICIAL_REPOSITORY))
        val activeModel = desktopReaderModel(
            activeLibrary, hostApi, networkEnabled, extensions, startScheduler = true,
            cacheImages = activeCoverProxy::cacheChapterImages, cachedImage = activeCoverProxy::cachedEpubImage,
            removeImages = activeCoverProxy::removeImages,
            challenges = platform.challenges,
        )
        model = activeModel
        // Biometric unlock follows the PIN here when it is re-hashed or replaced, and goes when it is removed.
        activeModel.hiddenLock.pinChanged = verification::rebind
        options["--extension"]?.let { activeModel.load(Paths.get(it)) }

        val coverBaseUrl = activeCoverProxy.start()
        afterCoverProxyStarted()

        val writeLock = Any()
        fun emit(json: JSONObject) {
            synchronized(writeLock) {
                writeLine(json.toString())
            }
        }

        val activePositionFlushes = Channel<Unit>(Channel.CONFLATED)
        positionFlushes = activePositionFlushes
        flushJob = daemonScope.launch {
            for (signal in activePositionFlushes) {
                activeModel.flushPosition()
            }
        }

        val local = syncAccounts(System.getenv())
        val auth = if (System.getenv(LocalSyncAccount.ENDPOINT).isNullOrBlank()) {
            // A library in a folder of its own (GRIMOIRE_DATA_DIR) never shares the installed app's session.
            CloudAuthService(daemonScope, sessionStore, CloudAuthClient(online = networkEnabled::get), networkEnabled::get,
                maySync = { id -> DesktopSyncDatabase(activeLibrary).transaction { LibraryAccount(it).switchTo(id) == null } },
                signOutPending = data.resolve(CloudAuthService.SIGN_OUT_PENDING))
        } else null
        val activeNudgeConnector = OkHttpNudgeConnector()
        nudgeConnector = activeNudgeConnector
        val sync = DesktopSync(auth ?: local, activeLibrary, activeModel, networkEnabled, options["--app-version"] ?: "dev",
            connector = activeNudgeConnector)
        // A local service shows as an account too, so that its sync and Book Locker can be tried in the window.
        val cloud = when {
            auth != null -> CloudAccountRpc(auth, sync, activeLibrary.writes)
            local is LocalSyncAccount -> CloudAccountRpc(null, sync, activeLibrary.writes, localSyncIdentity(local))
            else -> null
        }
        val commands = CloudCommands()
        val activeSpeech = ElevenLabs(speechStore, networkEnabled::get)
        speech = activeSpeech

        // Only emit "ready" once every synchronous startup dependency has initialized cleanly.
        emit(JSONObject()
            .put("type", "ready")
            .put("coverBaseUrl", coverBaseUrl)
            .put("hostApi", hostApi)
            .put("dataDir", data.toAbsolutePath().toString()))

        cloudJob = daemonScope.launch {
            auth?.restore()
            commands.run()
        }
        diagnostics.track(Usage.APP_OPENED)
        var reading = false
        var lastStatePayload: String? = null
        val firstStateEmitted = CompletableDeferred<Unit>()
        stateJob = daemonScope.launch {
            try {
                // Session domains are only a trigger: clearing or importing cookies republishes each source's signed-in mark.
                val snapshots = combine(activeModel.state, platform.challenges.state, activeModel.novelUpdates.state, activeCookieStore.sessionDomains) { state, challenge, nu, _ ->
                    Triple(state, challenge, nu)
                }
                combine(snapshots, cloud?.state ?: flowOf(null), ::Pair).collectLatest { (snapshot, account) ->
                    val (state, challenge, nu) = snapshot
                    val client = activeModel.clientState(state)
                    if (!reading && client.view == View.READER && client.historyRecording) diagnostics.track(Usage.READER_OPENED)
                    reading = client.view == View.READER
                    val json = stateTransformer(
                        client.toJson(activeCookieStore::hasSessionCookies)
                            .put("browserChallenge", challenge?.toJson() ?: JSONObject.NULL)
                            .put("novelUpdates", nu.toJson(client.lockedNovels))
                            .put("cloud", account)
                            .put("extensionSync", if (client.view == View.EXTENSIONS && account?.has("email") == true)
                                sync.extensions.offers.json() else null),
                    )
                    val payload = JSONObject().put("type", "state").put("state", json).toString()
                    if (payload != lastStatePayload) {
                        lastStatePayload = payload
                        synchronized(writeLock) {
                            writeLine(payload)
                        }
                        firstStateEmitted.complete(Unit)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                runCatching { diagnostics.recordJvmCrash(failure) }
                stderr.println(formatRedactedJvmFailure(failure))
                stderr.flush()
                cleanup()
                onFatal(failure)
            }
        }

        // Reads every imported EPUB again, once: too long to hold up the start.
        rewrapJob = daemonScope.launch {
            firstStateEmitted.await()
            runCatching { activeLibrary.rewrapEpubBooks { openChapter(activeModel.state.value)?.novel } }
                .onFailure { stderr.println("Reading EPUBs again failed (${it.javaClass.simpleName})") }
            runCatching { activeModel.moveSourceBooks() }
                .onFailure { if (it is CancellationException) throw it else stderr.println("Moving source books failed (${it.javaClass.simpleName})") }
        }
        syncJob = daemonScope.launch {
            firstStateEmitted.await()
            // Before sync starts, so no read state goes out under an old TXT split, without blocking startup.
            val openBook: () -> NovelKey? = { activeModel.state.value.book?.key }
            runCatching {
                resplitTxt?.invoke(activeLibrary, openBook) ?: activeLibrary.resplitTxtBooks(open = openBook)
            }.onFailure { stderr.println("Splitting TXT books again failed (${it.javaClass.simpleName})") }
            sync.run()
        }
        // A wake from sleep that the shell could not report: the nudge socket is likely dead.
        suspendsJob = daemonScope.launch { watchSuspends(sync::woke) }
        // Opening a novel of the library takes what other devices read of it. The scheduler keeps it from syncing too often.
        openedJob = daemonScope.launch { watchOpenedNovels(activeModel.state, OPENED_SETTLE_MS, sync::opened) }
        // Leaving a chapter sends how far it was read at once. Incognito pauses history, so it hurries nothing either.
        leftJob = daemonScope.launch {
            watchLeftChapters(activeModel.state) {
                activeModel.flushPosition()
                runCatching { sync.leftChapter() }.onFailure { stderr.println("Leaving a chapter failed (${it.javaClass.simpleName})") }
            }
        }
        // Saves how far the open chapter was read, then sends what waits, for [DesktopSync.FINISH_MS] at most.
        suspend fun sendLast() {
            runCatching { activeModel.flushPosition() }
            runCatching { sync.finish() }.onFailure { stderr.println("The last sync failed (${it.javaClass.simpleName})") }
        }
        // Before the model closes the library. A sync that is cut short loses nothing. The shell waits longer than all of the shutdown takes.
        fun stopSync() = runBlocking {
            withTimeoutOrNull(SYNC_SHUTDOWN_MS) {
                cloudJob?.cancel()
                syncJob?.cancelAndJoin()
                cloudJob?.join()
            }
        }
        stopSyncFn = ::stopSync

        val sourceCommands = SourceCommands(daemonScope)
        while (true) {
            val line = readLine()
            if (line == null) {
                runBlocking { sourceCommands.shutdown {} }
                break
            }
            if (line.isBlank()) continue
            val req = runCatching { JSONObject(line) }.getOrNull() ?: continue
            val id = if (req.has("id") && !req.isNull("id")) req.get("id") else null
            val method = req.optString("method", "")
            val params = req.optJSONObject("params") ?: JSONObject()

            fun result(action: () -> Any?) {
                val response = JSONObject().put("type", "response").put("id", id)
                try {
                    response.put("result", action()).put("ok", true)
                } catch (_: Exception) {
                    response.put("ok", false).put("error", "Settings operation failed")
                }
                if (id != null) emit(response)
            }
            if (method.startsWith("elevenLabs")) {
                val run = activeSpeech.prepare(method, params)
                daemonScope.launch {
                    val reply = run()
                    result { reply }
                }
                continue
            }
            when (method) {
                "githubStatus", "githubStart", "githubCancel", "githubSignOut" -> {
                    daemonScope.launch { result { github.dispatch(method) } }
                    continue
                }
                "privacyStatus", "privacySet", "uiCrash", "clearReports" -> {
                    result { diagnostics.dispatch(method, params) }
                    continue
                }
                "shelfChallenge" -> { result { verification.challenge() }; continue }
                "biometricStatus", "biometricSet" -> {
                    result {
                        if (method == "biometricSet") {
                            verification.configure(params.getBoolean("enabled"), activeModel.state.value.hiddenShelvesUnlocked)
                        }
                        verification.enabled()
                    }
                    continue
                }
                "verifiedShelfUnlock" -> {
                    result { activeModel.verifiedShelfUnlock(verification, params.getString("challenge")); null }
                    continue
                }
                "installExtension" -> diagnostics.track(Usage.EXTENSION_INSTALL_REQUESTED)
            }
            if (method == "windowFocused") {
                sync.focused()
                continue
            }

            if (method == "pageLost") {
                activeModel.pageLost()
                continue
            }

            if (method == "extensionPromptVisible" || method == "windowClosing") {
                try {
                    runBlocking {
                        if (method == "windowClosing") sync.extensions.closePrompt()
                        else sync.extensions.promptVisible(params.getString("promptId"), params.getBoolean("visible"))
                    }
                    if (id != null) emit(JSONObject().put("type", "response").put("id", id).put("ok", true))
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (id != null) emit(JSONObject().put("type", "response").put("id", id).put("ok", false)
                        .put("error", "Settings operation failed"))
                }
                continue
            }

            if (method == "windowHidden") {
                // The window went to the tray: what was read there goes to the other devices now.
                daemonScope.launch { sendLast() }
                if (id != null) emit(JSONObject().put("type", "response").put("id", id).put("ok", true))
                continue
            }

            // What the shell and the window know of the person and the computer, for the nudge socket.
            when (method) {
                "userActive" -> sync.active()
                "systemSleeping" -> sync.sleeping()
                "systemResumed" -> sync.woke()
                "networkReturned" -> sync.networkReturned()
            }
            if (method == "userActive" || method == "systemSleeping" || method == "systemResumed" || method == "networkReturned") {
                if (id != null) emit(JSONObject().put("type", "response").put("id", id).put("ok", true))
                continue
            }

            if (method == "readingPaused") {
                // Incognito pauses history, so it hurries no reading to other devices either.
                if (activeModel.state.value.historyRecording) sync.readingPaused()
                if (id != null) emit(JSONObject().put("type", "response").put("id", id).put("ok", true))
                continue
            }

            if (method == "shutdown") {
                runBlocking { sourceCommands.shutdown { sendLast() } }
                stopSync()
                runBlocking {
                    runCatching { activeModel.close() }
                }
                if (id != null) emit(JSONObject().put("type", "response").put("id", id).put("ok", true))
                break
            }

            fun answer(action: () -> Any?) {
                try {
                    val result = action()
                    // org.json leaves out a null result.
                    if (id != null) emit(JSONObject().put("type", "response").put("id", id).put("ok", true).put("result", result))
                } catch (failure: Exception) {
                    if (id != null) {
                        emit(
                            JSONObject()
                                .put("type", "response")
                                .put("id", id)
                                .put("ok", false)
                                .put("error", failure.message ?: failure.javaClass.simpleName),
                        )
                    }
                }
            }
            fun respond(action: () -> Unit) = answer { action(); null }
            if (method == "bulkDownloadBooks" && cloud != null) {
                respond {
                    val keys = params.novelKeys("books")
                    val files = sync.books.prepareBulk(keys)
                    activeModel.bulkDownloadBooks(keys - files.toSet())
                    daemonScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { sync.books.bulk(files) }
                }
                continue
            }
            if (method == "deleteSourceDownload") {
                daemonScope.launch {
                    val done = runCatching {
                        val key = io.grimoire.reading.NovelKey(params.getLong("sourceId"), params.getString("novelUrl"))
                        // The file the person was warned about, when they were: nothing else is deleted.
                        val expected = params.optString("localSha256").takeIf { it.isNotEmpty() }?.let { it to params.getLong("localSize") }
                        sync.books.deleteDownload(key, expected)
                    }.getOrDefault(false)
                    if (id != null) emit(JSONObject().put("type", "response").put("id", id).put("ok", true).put("result", done))
                }
                continue
            }
            if (method == "sourceLastCopy") {
                daemonScope.launch {
                    val answer = runCatching {
                        val key = io.grimoire.reading.NovelKey(params.getLong("sourceId"), params.getString("novelUrl"))
                        sync.books.lastCopy(key)
                    }.getOrNull()
                    val result = JSONObject().put("kind", answer?.first?.wire ?: "unknown")
                        .put("sha256", answer?.second?.first).put("size", answer?.second?.second)
                    if (id != null) emit(JSONObject().put("type", "response").put("id", id).put("ok", true).put("result", result))
                }
                continue
            }
            if (cloud != null && method in CloudAccountRpc.bookMethods) {
                val tap = if (method == "bookLockerDownload" && params.optBoolean("open")) activeModel.lockerTap() else null
                // Capture the session before yielding to another sign-in or sign-out command.
                daemonScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    val done = try {
                        cloud.book(method, params, tap)
                    } catch (_: DesktopBookLocker.DismissedDownload) {
                        JSONObject.NULL
                    } catch (_: Exception) {
                        false
                    }
                    if (id != null) emit(JSONObject().put("type", "response").put("id", id).put("ok", true).put("result", done))
                }
                continue
            }
            if (cloud != null && method in CloudAccountRpc.methods) {
                fun reply(ok: Boolean, error: String) {
                    if (id != null) emit(JSONObject().put("type", "response").put("id", id).put("ok", ok)
                        .put("error", if (ok) null else error))
                }
                when (commands.submit(method) { reply(runCatching { cloud.dispatch(method, params) }.isSuccess, "Unknown sidecar error") }) {
                    CloudCommands.Submitted.QUEUED -> {}
                    CloudCommands.Submitted.MERGED -> reply(true, "")
                    CloudCommands.Submitted.BUSY -> reply(false, "busy")
                }
                continue
            }
            if (method == "saveImage") {
                // It may download the image again or write to a slow drive, and other requests must not wait for that.
                daemonScope.launch {
                    respond { saveImage(Paths.get(params.getString("path")), params.getString("url"), activeCoverProxy::image) }
                }
                continue
            }
            sourceCommands.ordered(method, req.optLong("deadlineMs", Long.MAX_VALUE),
                expired = { answer { error("Source request expired") } }) {
                if (method == "importBrowserCookies") {
                    answer {
                        try {
                            importBrowserCookies(params, activeCookieStore, activeModel)
                        } catch (failure: Exception) {
                            System.err.println("Browser import failed (${failure.javaClass.simpleName})")
                            error("Browser import failed")
                        }
                    }
                } else respond {
                    if (method == "setNetworkSettings") {
                        configureNetwork(params)
                    } else if (!dispatchSourceSession(method, params, activeModel, platform) && !dispatchNovelUpdates(method, params, activeModel)) {
                        dispatchMethod(method, params, activeModel, activePositionFlushes, activeCoverProxy, activeLibrary)
                    }
                }
            }
        }
    } catch (failure: Throwable) {
        runCatching { diagnostics.recordJvmCrash(failure) }
        throw failure
    } finally {
        cleanup()
    }
}

/** Only work that can use the browser session waits for an import. Local edits and
 * position reports must reach the model immediately, including just before shutdown. */
internal class SourceCommands(parent: CoroutineScope, private val waitMillis: Long = 2_000L) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
    private var tail: Job? = null

    fun ordered(method: String, deadlineMs: Long, expired: () -> Unit, action: () -> Unit) {
        val importing = method == "importBrowserCookies"
        if (!importing && method !in sessionMethods) {
            action()
            return
        }
        if (System.currentTimeMillis() >= deadlineMs) {
            expired()
            return
        }
        val previous = tail
        if (!importing && previous?.isCompleted != false) {
            action()
            return
        }
        tail = scope.launch {
            if (previous != null) {
                val budget = minOf(waitMillis, deadlineMs - System.currentTimeMillis())
                if (withTimeoutOrNull(budget) { previous.join() } == null) {
                    expired()
                    // A later request must still wait for the import, even if this one gave up.
                    previous.join()
                    return@launch
                }
            }
            ensureActive()
            if (System.currentTimeMillis() >= deadlineMs) expired() else action()
        }
    }

    private companion object {
        val sessionMethods = setOf(
            "clearSourceCookies", "retryBrowserChallenge", "validateSourceSettings",
            "selectSource", "browse", "loadMore", "search", "setBrowseMode", "loadFilterOptions",
            "applyFilters", "clearFilters", "searchAllSources", "retryGlobalSearch", "openSearchResult",
            "openBrowsedNovel", "details", "openQuickView", "openQuickViewDetails", "refreshBook", "listChapters",
            "read", "readNext", "readPrevious", "readHistory", "readUpdate", "resumeSaved",
            "updateLibrary", "retryUpdateIssue", "retryAllUpdateIssues",
            "searchMigrationSources", "previewMigration", "downloadMigrationTarget",
            "nuSearch", "nuOpenSeries", "nuLoadBook", "nuSearchForLink",
        )
    }

    suspend fun shutdown(sendLast: suspend () -> Unit) {
        // Leave time for position persistence, the final sync and model close within the shell deadline.
        withTimeoutOrNull(250L) { tail?.join() }
        // A blocking import may still be finishing. Do not let its followers touch the closing model.
        scope.cancel()
        sendLast()
    }
}

private const val SYNC_SHUTDOWN_MS = 500L

/** How long a start waits for the library: longer than the shell lets a shutdown take. */
private const val LIBRARY_WAIT_MS = 10_000L

/** How long a novel stays open before sync asks for it: passing through on the way elsewhere asks nothing. */
internal const val OPENED_SETTLE_MS = 1_000L

/** The novel of the library open in its page or in the reader, or null. */
internal fun openedNovel(state: ReaderState): NovelKey? =
    state.book?.takeIf { it.favorite && (state.view == View.BOOK || state.view == View.READER) }?.key

/**
 * Calls [opened] when a novel of the library has stayed open for [settle] milliseconds. Going from its
 * page to its reader, or from chapter to chapter, is the same novel and asks nothing more.
 */
internal suspend fun watchOpenedNovels(states: Flow<ReaderState>, settle: Long, opened: () -> Unit) {
    states.map(::openedNovel).distinctUntilChanged().collectLatest { key ->
        if (key != null) {
            delay(settle)
            opened()
        }
    }
}

/** Calls [left] each time the reader leaves a chapter, for another one or for another page. */
internal suspend fun watchLeftChapters(states: Flow<ReaderState>, left: suspend () -> Unit) {
    var open: ChapterKey? = null
    states.map(::openChapter).distinctUntilChanged().collect { key ->
        val before = open
        open = key
        if (before != null) left()
    }
}

/** The chapter open in the reader, or null. */
internal fun openChapter(state: ReaderState): ChapterKey? =
    if (state.view != View.READER || state.recoveryOpen) null else state.book?.let { book -> state.chapter?.let { ChapterKey(book.key, it.url) } }

/** [LocalSyncAccount] when the environment names a service on this computer, and [NoSyncAccount] otherwise. */
internal fun syncAccounts(environment: Map<String, String>, log: (String) -> Unit = System.err::println): SyncAccounts =
    try {
        LocalSyncAccount.from(environment).also { accounts ->
            if (accounts is LocalSyncAccount) log("Local sync is on: ${accounts.session.value?.endpoint}")
        }
    } catch (refused: IllegalArgumentException) {
        log("Local sync is off: ${refused.message}")
        NoSyncAccount
    }

/**
 * Stores the cookies the Tauri source browser hands over and returns how many. One line says what was stored and what
 * could not be, by name and reason, never by value.
 */
internal fun importBrowserCookies(params: JSONObject, store: DesktopCookieStore, model: ReaderModel? = null): Int {
    val list = params.optJSONArray("cookies") ?: JSONArray()
    val dropped = params.optJSONArray("removed") ?: JSONArray()
    require(list.length() <= DesktopCookieStore.MAX_COOKIES && dropped.length() <= DesktopCookieStore.MAX_COOKIES) {
        "Too many cookies"
    }
    val sent = (0 until list.length()).mapNotNull(list::optJSONObject)
    val rejected = LinkedHashMap<String, MutableList<String>>()
    // Cookies OkHttp cannot represent (partitioned, malformed) are skipped.
    val cookies = sent.mapNotNull { json ->
        DesktopCookieStore.browserCookie(json) { reason -> rejected.getOrPut(reason) { mutableListOf() } += json.optString("name", "") }
    }
    val removed = (0 until dropped.length()).mapNotNull(dropped::optJSONObject).map {
        BrowserCookieKey(it.optString("name", ""), it.optString("domain", ""), it.optString("path", "/"))
    }
    val stored = store.importBrowserCookies(cookies, params.optString("userAgent", "").takeIf { it.isNotBlank() }, removed)
    params.optString("loginSourceId").toLongOrNull()?.let { id ->
        // The cookies are committed. A source refusing the mirror must not turn this
        // into a failed save or prevent the browser from closing or opening another page.
        SourceSettings.extensionCall {
            val origin = params.optString("loginOrigin", "")
            // Evidence must be both from this visit and live in the store after import.
            val accepted = origin.toHttpUrlOrNull()?.let { store.snapshot(it).intersect(cookies.toSet()) }.orEmpty()
            model?.finishSourceLogin(id, origin, accepted)
        }.onFailure {
            System.getLogger("Cookies").log(System.Logger.Level.WARNING, "Could not refresh the source mirror after sign-in")
        }
    }
    val refusals = rejected.entries.joinToString("") { (reason, names) -> "; rejected ${names.size} (${reason}): ${loggedNames(names)}" }
    System.getLogger("Cookies").log(
        if (rejected.isEmpty()) System.Logger.Level.INFO else System.Logger.Level.WARNING,
        "Browser session: stored $stored of ${sent.size} cookies, clearance ${if (cookies.any { it.name == CLEARANCE_COOKIE }) "included" else "not included"}$refusals",
    )
    return stored
}

/** Source browser support: per-source clearing and browser checks. */
private fun dispatchSourceSession(method: String, params: JSONObject, model: ReaderModel, platform: DesktopHttpPlatform): Boolean {
    when (method) {
        "clearSourceCookies" -> clearSourceCookies(model.liveSources(), platform.store, params.sourceId())
        "retryBrowserChallenge" -> platform.challenges.retry()
        "dismissBrowserChallenge" -> platform.challenges.dismiss()
        else -> return false
    }
    return true
}

/**
 * Signs out [sourceId] on all [SourceWeb.sessionSites] and their subdomains, including recognized
 * login aliases omitted by the extension. A source sharing one of those sites loses its
 * session there too, as the browser would. The store's [DesktopCookieStore.sessionDomains]
 * changes with it, which republishes the window's state. Returns how many cookies were removed.
 */
internal fun clearSourceCookies(sources: List<BrowseSource>, store: DesktopCookieStore, sourceId: Long): Int {
    val source = sources.firstOrNull { it.sourceId == sourceId } ?: error("Source not found")
    val web = source.web ?: error("This source has no website")
    // Its mirrors' sign-ins too, or the signed-in mark would stay.
    return store.clearSite(web.site) + web.sessionSites.drop(1).sumOf { site -> store.clearSite(site) }
}

/**
 * The window's source list. `hasSessionCookies` says whether the source's site holds live cookies (a sign-in or a
 * passed browser check); only that flag leaves the sidecar, never a cookie's name or value.
 */
internal fun sourcesJson(sources: List<BrowseSource>, hasSessionCookies: (String) -> Boolean): JSONArray =
    JSONArray(sources.map { s ->
        JSONObject().put("sourceId", s.sourceId.toString()).put("name", s.name).put("lang", s.lang).put("adult", s.adult)
            .put("web", s.web?.toJson() ?: JSONObject.NULL)
            // Signed in on the mirror the source is on now, or on another of its mirrors.
            .put("hasSessionCookies", s.web?.sessionSites?.any(hasSessionCookies) ?: false)
            .put("pkg", s.pkg ?: JSONObject.NULL).put("configurable", s.configurable)
            .put("epub", s.epub)
    })

private fun BrowserChallenge.toJson(): JSONObject = JSONObject()
    .put("url", url)
    .put("site", site)
    .put("retryable", retryable)
    .put("error", error?.let { "browser_check" } ?: JSONObject.NULL)

private fun SourceFailure.toJson(): JSONObject = JSONObject()
    .put("kind", kind.name)
    .put("url", url ?: JSONObject.NULL)
    .put("site", siteOf(url) ?: JSONObject.NULL)
    .put("detail", detail ?: JSONObject.NULL)

private fun SourceWeb.toJson(): JSONObject = JSONObject()
    .put("baseUrl", baseUrl)
    .put("site", site)
    .put("loginUrl", loginUrl ?: JSONObject.NULL)
    .put("loginSuccessUrl", loginSuccessUrl ?: JSONObject.NULL)
    .put("mirrorSites", JSONArray(mirrorSites))

private fun dispatchMethod(
    method: String,
    params: JSONObject,
    model: ReaderModel,
    positionFlushes: Channel<Unit>,
    coverProxy: CoverProxyServer,
    library: LocalLibrary,
) {
    val state = model.state.value
    if (!state.accepts(method, params.optString("chapterSession"))) {
        // The page reports these two by itself as it closes. Anything else was asked for, so say that it was not done.
        if (method == "position" || method == "markCurrentChapterRead") return
        error("The chapter list changed. Try again.")
    }
    when (method) {
        "openSavedCopy", "deleteSavedCopy" -> model.reviewCopy(params.getLong("id"), state.chapterSession, method == "deleteSavedCopy")
        "exportUpgrade" -> model.manageRecovery(Paths.get(params.getString("path")))
        "deleteUpgrade" -> model.manageRecovery(null)
        "unlockHiddenShelves" -> model.unlockHiddenShelves(
            params.getString("pin"),
            params.optBoolean("create"),
            categoryId = if (params.has("categoryId") && !params.isNull("categoryId")) params.getLong("categoryId") else null,
            categoryHidden = if (params.has("categoryHidden") && !params.isNull("categoryHidden")) params.getBoolean("categoryHidden") else null,
        )
        "lockHiddenShelves" -> model.lockHiddenShelves()
        "changeHiddenShelfPin" -> model.changeHiddenShelfPin(params.getString("pin"))
        "removeHiddenShelfPin" -> model.removeHiddenShelfPin()
        "prepareRestore" -> model.prepareRestore(Paths.get(params.getString("path")))
        "confirmRestore" -> model.confirmRestore()
        "cancelRestore" -> model.cancelRestore()
        "prepareBookImport" -> model.prepareBookImport(Paths.get(params.getString("path")))
        "confirmBookImport" -> model.confirmBookImport()
        "cancelBookImport" -> model.cancelBookImport()
        "exportEpub" -> model.exportEpub(Paths.get(params.getString("path")))
        "showLibrary" -> model.showLibrary()
        "acknowledgeOmissions" -> model.acknowledgeOmissions()
        "confirmPartial", "cancelPartial" -> model.answerPartial(method == "confirmPartial")
        "createBackup" -> model.createBackup(Paths.get(params.getString("path")))
        "restoreBackup" -> model.restoreBackup(Paths.get(params.getString("path")))
        "showUpdates" -> model.showUpdates()
        "showDownloads" -> model.showDownloads()
        "openDownloadChapters" -> model.openDownloadChapters(params.novelKeys("books").toSet())
        "openDownloadedBook" -> model.openDownloadedBook(NovelKey(params.sourceId(), params.getString("novelUrl")))
        "readDownload" -> model.readDownload(
            ChapterKey(NovelKey(params.sourceId(), params.getString("novelUrl")), params.getString("chapterUrl")),
        )
        "cancelDownloads" -> {
            val states = params.getJSONArray("states").map { DownloadState.valueOf(it.toString()) }.toSet()
            model.cancelDownloads(params.downloadTargets(), states)
        }
        "retryDownloads" -> model.retryDownloads(params.downloadTargets())
        "moveDownloadsToTop" -> model.moveDownloadsToTop(params.downloadTargets())
        "deleteDownloaded" -> model.deleteDownloaded(params.downloadTargets())
        "pauseDownloads" -> model.pauseDownloads(params.getBoolean("paused"))
        "setDownloadConcurrency" -> model.setDownloadConcurrency(params.getInt("count"))
        "cancelQueuedDownload" -> model.cancelQueuedDownload(params.getLong("id"))
        "retryQueuedDownload" -> model.retryQueuedDownload(params.getLong("id"))
        "retryAllFailedDownloads" -> model.retryAllFailedDownloads()
        "clearFailedDownloads" -> model.clearFailedDownloads()
        "cancelAllDownloads" -> model.cancelAllDownloads()
        "updateLibrary" -> model.updateLibrary(
            if (params.has("categoryId") && !params.isNull("categoryId")) params.getLong("categoryId") else null,
        )
        "cancelLibraryUpdate" -> model.cancelLibraryUpdate()
        "readUpdate" -> model.readUpdate(params.getLong("id"))
        "markUpdatesRead" -> model.markUpdatesRead(params.longs("ids"), params.getBoolean("read"))
        "downloadUpdates" -> model.downloadUpdates(params.longs("ids"))
        "removeUpdates" -> model.removeUpdates(params.longs("ids"))
        "clearUpdates" -> model.clearUpdates()
        "retryUpdateIssue" -> model.retryUpdateIssue(NovelKey(params.sourceId(), params.getString("novelUrl")))
        "retryAllUpdateIssues" -> model.retryAllUpdateIssues()
        "dismissUpdateIssue" -> model.dismissUpdateIssue(NovelKey(params.sourceId(), params.getString("novelUrl")))
        "clearUpdateIssues" -> model.clearUpdateIssues()
        // A partial patch, merged against the latest settings inside the model.
        "setLibraryUpdateSettings" -> model.changeLibraryUpdateSettings { current ->
            current.copy(
                updateOnLaunch = params.optBoolean("updateOnLaunch", current.updateOnLaunch),
                autoUpdate = params.optBoolean("autoUpdate", current.autoUpdate),
                intervalHours = params.optInt("intervalHours", current.intervalHours),
                concurrency = params.optInt("concurrency", current.concurrency),
                skipCompleted = params.optBoolean("skipCompleted", current.skipCompleted),
                skipUnread = params.optBoolean("skipUnread", current.skipUnread),
                skipStarted = params.optBoolean("skipStarted", current.skipStarted),
                updateCategories = if (params.has("updateCategories")) {
                    current.editScope(model.state.value.categories, params.categoryFilter()).updateCategories
                } else current.updateCategories,
                // An explicit null clears the time; a patch without it keeps it.
                preferredMinutes = if (params.has("preferredMinutes")) params.optionalInt("preferredMinutes") else current.preferredMinutes,
            )
        }
        "setAutoBackupSettings" -> model.changeAutoBackupSettings { current ->
            current.copy(
                enabled = params.optBoolean("enabled", current.enabled),
                folder = params.optString("folder", current.folder),
                intervalHours = params.optInt("intervalHours", current.intervalHours),
            )
        }
        "backUpNow" -> model.backUpNow()
        "showBrowse" -> model.showBrowse(params.optBoolean("home"))
        "showHistory" -> model.showHistory()
        "showExtensions" -> model.showExtensions()
        "showSettings" -> model.showSettings()
        "back" -> model.back()
        "browse" -> model.browse()
        "loadMore" -> model.loadMore()
        "favorite" -> model.favorite()
        "download" -> model.download()
        "readPrevious" -> model.readPrevious()
        "readNext" -> model.readNext()
        "refreshRepositories" -> model.refreshRepositories()
        "confirmRepository" -> model.confirmRepository(params.optBoolean("acceptUnsigned", false))
        "cancelRepository" -> model.cancelRepository()
        "clearHistory" -> model.clearHistory()
        "refreshBook" -> model.refreshBook()
        "listChapters" -> model.listChapters(NovelKey(params.sourceId(), params.getString("novelUrl")), params.optBoolean("retry"))
        "markCurrentChapterRead" -> {
            val current = model.state.value
            if (params.matchesCurrentChapter(current)) model.markCurrentChapterRead(params.optBoolean("afterScroll", false))
        }

        "markChaptersRead" -> {
            val arr = params.getJSONArray("chapterUrls")
            val urls = (0 until arr.length()).map(arr::getString)
            val asked = params.optJSONArray("askedUrls")?.let { (0 until it.length()).map(it::getString) }
            model.markChaptersRead(urls, params.getBoolean("read"), asked ?: urls)
        }

        "downloadChapters" -> {
            val arr = params.getJSONArray("chapterUrls")
            val urls = (0 until arr.length()).map(arr::getString)
            model.downloadChapters(urls)
        }

        "deleteDownloads" -> {
            val arr = params.getJSONArray("chapterUrls")
            val urls = (0 until arr.length()).map(arr::getString)
            model.deleteDownloads(urls)
        }

        "removeFromLibrary" -> model.removeFromLibrary(params.novelKeys("books"))
        "restoreToLibrary" -> model.restoreToLibrary(params.novelKeys("books"))

        "createCategory" -> model.createCategory(params.getString("name"))
        "renameCategory" -> model.renameCategory(params.getLong("id"), params.getString("name"))
        "deleteCategory" -> model.deleteCategory(params.getLong("id"))
        "setCategoryHidden" -> model.setCategoryHidden(params.getLong("id"), params.getBoolean("hidden"))
        "setDefaultCategory" -> model.setDefaultCategory(
            if (params.has("id") && !params.isNull("id")) params.getLong("id") else null,
        )
        "reorderCategories" -> model.reorderCategories(params.longs("ids"))

        "bulkSetBookCategory" -> {
            val catId = if (params.has("categoryId") && !params.isNull("categoryId")) params.getLong("categoryId") else null
            model.bulkSetBookCategory(params.novelKeys("books"), catId)
        }
        "bulkMarkBooksRead" -> model.bulkMarkBooksRead(params.novelKeys("books"), params.getBoolean("read"))
        "bulkDownloadBooks" -> model.bulkDownloadBooks(params.novelKeys("books"))

        "setBookCategory" -> model.setBookCategory(
            NovelKey(params.sourceId(), params.getString("novelUrl")),
            if (params.has("categoryId") && !params.isNull("categoryId")) params.getLong("categoryId") else null,
        )

        "setNewChapterAlerts" -> model.setNewChapterAlerts(NovelKey(params.sourceId(), params.getString("novelUrl"))) { current ->
            current.copy(
                notify = params.optBoolean("notify", current.notify),
                notifyLocked = params.optBoolean("notifyLocked", current.notifyLocked),
                autoDownload = params.optBoolean("autoDownload", current.autoDownload),
            )
        }
        "ackChapterAlerts" -> model.acknowledgeChapterAlerts(params.longs("ids"))

        "setBookRating" -> model.setBookRating(
            NovelKey(params.sourceId(), params.getString("novelUrl")),
            if (params.has("rating") && !params.isNull("rating")) params.getInt("rating") else null,
        )

        "setBookChapterSort" -> model.setBookChapterSort(
            NovelKey(params.sourceId(), params.getString("novelUrl")),
            ChapterSort.valueOf(params.getString("sort")),
        )

        "setBookTextAlign" -> model.setBookTextAlign(
            NovelKey(params.sourceId(), params.getString("novelUrl")),
            ReaderTextAlign.valueOf(params.getString("textAlign")),
        )

        "setBookOverrides" -> {
            val key = NovelKey(params.sourceId(), params.getString("novelUrl"))
            val ov = params.optJSONObject("overrides") ?: JSONObject()
            fun optStr(k: String): String? =
                if (ov.has(k) && !ov.isNull(k)) ov.getString(k).trim().takeIf { it.isNotEmpty() } else null
            val genres = if (ov.has("genres") && !ov.isNull("genres")) {
                ov.getJSONArray("genres").let { a -> (0 until a.length()).map { a.getString(it).trim() }.filter { it.isNotEmpty() } }
            } else null
            val status = optStr("status")?.let { s -> NovelStatus.entries.firstOrNull { it.name == s } }
            model.setBookOverrides(
                key,
                NovelOverrides(
                    title = optStr("title"),
                    author = optStr("author"),
                    description = optStr("description"),
                    status = status,
                    genres = genres,
                    customCoverUrl = optStr("customCoverUrl"),
                ),
            )
        }

        "setCustomCoverFromFile" -> model.setCustomCoverFromFile(
            NovelKey(params.sourceId(), params.getString("novelUrl")),
            Paths.get(params.getString("path")),
        )

        "selectSource" -> model.selectSource(params.sourceId(), params.optString("query", ""))
        "showGlobalSearch" -> model.showGlobalSearch()
        "searchAllSources" -> model.searchAllSources(
            params.getString("query"),
            params.languages(),
        )
        "retryGlobalSearch" -> model.retryGlobalSearch()
        "clearGlobalSearch" -> model.clearGlobalSearch()
        "openSearchResult" -> model.openSearchResult(params.sourceId(), params.getString("novelUrl"))
        "openBrowsedNovel" -> model.openBrowsedNovel(
            NovelKey(params.sourceId(), params.getString("novelUrl")),
            params.optString("title", ""),
        )
        "openQuickView" -> model.openQuickView(params.sourceId(), params.getString("novelUrl"))
        "closeQuickView" -> model.closeQuickView()
        "setQuickViewLibrary" -> model.setQuickViewLibrary(params.getBoolean("inLibrary"))
        "openQuickViewDetails" -> model.openQuickViewDetails()
        "setBrowseMode" -> model.setBrowseMode(BrowseMode.valueOf(params.getString("mode")))
        "search" -> model.search(params.getString("query"))
        "loadFilterOptions" -> model.loadFilterOptions()
        "clearFilters" -> model.clearFilters()
        "applyFilters" -> model.applyFilters(filterInputs(params.getJSONArray("filters")), params.optString("query", ""))
        "offline" -> model.offline(params.getBoolean("offline"))
        "setHistoryRecording" -> model.setHistoryRecording(params.getBoolean("enabled"))
        "removeHistory" -> model.removeHistory(params.getLong("id"))
        "setThemeMode" -> model.setThemeMode(ThemeMode.valueOf(params.getString("themeMode")))
        "setColorTheme" -> model.setColorTheme(ColorTheme.valueOf(params.getString("colorTheme")))

        "setReaderSettings" -> model.changeReaderSettings { current ->
            current.copy(
                desktopOptions = params.optJSONObject("desktopOptions")?.let(::readerOptions) ?: current.desktopOptions,
                fontSize = params.optInt("fontSize", current.fontSize),
                lineHeightTimes10 = params.optInt("lineHeightTimes10", current.lineHeightTimes10),
                paragraphSpacing = params.optInt("paragraphSpacing", current.paragraphSpacing),
                font = params.optString("font", "").takeIf { it.isNotEmpty() }?.let(ReaderFont::valueOf) ?: current.font,
                colorTheme = if (params.has("colorTheme")) {
                    params.optString("colorTheme", "").takeIf { it.isNotEmpty() }?.let(ReaderColorTheme::valueOf)
                } else current.colorTheme,
                textAlign = params.optString("textAlign", "").takeIf { it.isNotEmpty() }?.let(ReaderTextAlign::valueOf) ?: current.textAlign,
                showChapterPercent = if (params.has("showChapterPercent")) params.getBoolean("showChapterPercent") else current.showChapterPercent,
                showBookPercent = if (params.has("showBookPercent")) params.getBoolean("showBookPercent") else current.showBookPercent,
                grimoireEasterEgg = if (params.has("grimoireEasterEgg")) params.getBoolean("grimoireEasterEgg") else current.grimoireEasterEgg,
                markAsReadStrategy = params.optString("markAsReadStrategy", "").takeIf { it.isNotEmpty() }
                    ?.let(MarkAsReadStrategy::valueOf) ?: current.markAsReadStrategy,
                markAsReadThreshold = params.optInt("markAsReadThreshold", current.markAsReadThreshold),
                markAsReadParagraphsFromEnd = params.optInt("markAsReadParagraphsFromEnd", current.markAsReadParagraphsFromEnd),
                hideInlineImages = params.optBoolean("hideInlineImages", current.hideInlineImages),
            )
        }
        "startMigration" -> model.startMigration(
            params.getString("query"),
            params.languages(),
            params.optJSONArray("sourceIds")?.longs()?.toSet(),
        )
        "searchMigrationSources" -> model.searchMigrationSources(params.getJSONArray("sourceIds").longs())
        "previewMigration" -> model.previewMigration(params.sourceId(), params.getString("novelUrl"))
        "downloadMigrationTarget" -> model.downloadMigrationTarget()
        "clearMigrationPreview" -> model.clearMigrationPreview()
        "confirmMigration" -> model.confirmMigration(
            migrateChapters = params.optBoolean("migrateChapters", true),
            migrateCategory = params.optBoolean("migrateCategory", true),
            migrateRating = params.optBoolean("migrateRating", true),
            deleteOld = params.optBoolean("deleteOld", true),
            deleteDownloads = params.optBoolean("deleteDownloads", false),
        )
        "cancelMigration" -> model.cancelMigration()
        "clearError" -> model.clearError()
        "clearCoverCache" -> {
            val cutoff = java.time.Instant.now().minusSeconds(2)
            coverProxy.clearCoverCache(library.protectedIllustrationUrls(), cutoff)
        }
        "flushPosition" -> {
            runBlocking { model.flushPosition() }
        }

        "details" -> {
            val url = params.getString("novelUrl")
            val novel = model.state.value.novels.firstOrNull { it.url == url }
                ?: error("Novel is no longer in the current catalog")
            model.details(novel)
        }

        "openSaved" -> {
            val key = NovelKey(params.sourceId(), params.getString("novelUrl"))
            val book = model.clientState().library.firstOrNull { it.key == key }
                ?: error("Book not found in library")
            val origin = when (params.optString("origin")) {
                "UPDATES" -> View.UPDATES
                "HISTORY" -> View.HISTORY
                "NOVEL_UPDATES" -> View.NOVEL_UPDATES
                else -> View.LIBRARY
            }
            model.openSaved(book, origin)
        }

        "resumeSaved" -> {
            val key = NovelKey(params.sourceId(), params.getString("novelUrl"))
            model.resumeSaved(key)
        }

        "openHistoryBook" -> {
            val id = params.getLong("id")
            val entry = model.clientState().history.firstOrNull { it.id == id }
                ?: error("History entry not found")
            model.openHistoryBook(entry)
        }

        "read" -> {
            val chapterUrl = params.getString("chapterUrl")
            val chapter = model.state.value.book?.chapters?.firstOrNull { it.url == chapterUrl }
                ?: error("Chapter not found")
            model.read(chapter, fromContinue = params.optBoolean("fromContinue", false))
        }

        "dismissPlaceOffer" -> model.dismissPlaceOffer()
        "acceptPlaceOffer" -> model.acceptPlaceOffer()

        "readHistory" -> {
            val id = params.getLong("id")
            val entry = model.clientState().history.firstOrNull { it.id == id }
                ?: error("History entry not found")
            model.readHistory(entry)
        }

        "position" -> {
            val current = model.state.value
            val book = current.book ?: return
            val chapter = current.chapter ?: return
            val projection = current.projection ?: return
            val top = params.optJSONObject("top")?.let(::decodeTopOfPage)
            val paragraph = when {
                params.has("paragraph") && !params.isNull("paragraph") -> params.getInt("paragraph")
                top is TopOfPage.Text -> top.ordinal
                top is TopOfPage.Image -> top.ordinal
                top is TopOfPage.End -> (projection.itemCount - 1).coerceAtLeast(0)
                else -> 0
            }.coerceIn(0, (projection.itemCount - 1).coerceAtLeast(0))
            val offset = params.optInt("offset", 0)
            val userInitiated = params.optBoolean("userInitiated", true)
            if (!params.matchesCurrentChapter(current)) return
            model.position(
                ChapterKey(book.key, chapter.url),
                paragraph,
                offset,
                projection,
                userInitiated,
                params.optDouble("progress").takeIf(Double::isFinite),
                params.optBoolean("recording", true),
                top = top,
                final = params.optBoolean("final", false),
            )
            positionFlushes.trySend(Unit)
        }

        "restoreSyncedOffers", "reviewSyncedOffer", "dismissSyncedOffer", "acceptSyncedOffer" -> {
            val pkgs = params.optJSONArray("pkgs") ?: JSONArray()
            model.syncedOffer(method, params.getString("token"), (0 until pkgs.length()).mapTo(linkedSetOf(), pkgs::getString))
        }
        "installExtension" -> {
            val pkg = params.getString("pkg")
            val repo = params.optString("repository", "")
            val row = model.state.value.extensionRows.firstOrNull { it.pkg == pkg && (repo.isEmpty() || it.repository == repo) }
                ?: error("Extension not found")
            model.installExtension(row)
        }

        "updateAllExtensions" -> model.updateAllExtensions()
        "removeExtension" -> {
            val pkg = params.getString("pkg")
            val row = model.state.value.extensionRows.firstOrNull { it.pkg == pkg }
                ?: error("Extension not found")
            model.removeExtension(row)
        }

        "checkRepository" -> model.checkRepository(params.getString("indexUrl"),
            params.optString("publicKey", ""), params.optString("name", ""), params.optString("offerToken").ifEmpty { null })
        "setRepositoryEnabled" -> model.setRepositoryEnabled(params.getString("repository"), params.getBoolean("enabled"))
        "removeRepository" -> model.removeRepository(params.getString("repository"))
        "loadLocalExtension" -> model.load(Paths.get(params.getString("manifestPath")))
        "openSourceSettings" -> model.openSourceSettings(params.sourceId())
        "closeSourceSettings" -> model.closeSourceSettings()
        "setSourcePreference" -> model.setSourcePreference(params.sourceId(), params.getString("key"),
            if (params.has("value")) params.get("value").takeUnless { it == JSONObject.NULL } else null)
        "resetSourcePreferences" -> model.resetSourcePreferences(params.sourceId(), params.optString("key").takeIf { it.isNotEmpty() })
        "validateSourceSettings" -> model.validateSourceSettings(params.sourceId())

        else -> error("Unknown method: $method")
    }
}

private fun SourceSettingsPanel.toJson(): JSONObject = JSONObject()
    .put("sourceId", sourceId.toString())
    .put("pkg", pkg)
    .put("name", name)
    .put("canValidate", canValidate)
    .put("problem", problem ?: JSONObject.NULL)
    .put("validation", validation?.let { v ->
        JSONObject().put("running", v.running).put("success", v.success).put("message", v.message ?: JSONObject.NULL)
    } ?: JSONObject.NULL)
    .put("fields", JSONArray(fields.map { f ->
        JSONObject().put("key", f.key).put("type", f.type.name).put("title", f.title)
            .put("summary", f.summary ?: JSONObject.NULL).put("default", f.default).put("value", f.value)
            .put("isDefault", f.isDefault).put("hasValue", f.hasValue)
    }))

private fun QuickView.toJson(): JSONObject = JSONObject()
    .put("id", id)
    .put("sourceId", key.sourceId.toString())
    .put("novelUrl", key.url)
    .put("listingUrl", listing.url)
    .put("sourceName", sourceName)
    .put("novel", novel.toJson())
    .put("chapterCount", chapters?.size ?: JSONObject.NULL)
    .put("loading", loading)
    .put("error", error ?: JSONObject.NULL)

internal fun ReaderState.toJson(hasSessionCookies: (String) -> Boolean): JSONObject = JSONObject()
    .put("chapterSession", chapterToken())
    .put("openingSession", chapterSession)
    .put("recoveryOpen", recoveryOpen)
    .put("upgradeAvailable", upgradeAvailable)
    .put("omissions", omissions)
    .put("reviewed", reviewed)
    .put("backupReview", backupReview)
    .put("keptComplete", keptComplete)
    .put("partialOmissions", partialOmissions)
    .put("omissionWarning", omissionWarning)
    .put("partialExport", partialExport)
    .put("view", view.name)
    .put("bookOrigin", bookOrigin.name)
    .put("busy", busy)
    .put("offline", offline)
    .put("error", error?.let { message ->
        when (message) {
            "Incorrect hidden categories PIN", "The hidden categories PIN changed on another device. Enter the new PIN" -> message
            "Repository is already added" -> "repo_added"
            "This index URL is already used" -> "repo_used"
            "Expected an HTTP(S) JSON index URL" -> "repo_url"
            "Invalid repository address" -> "repo_url"
            "Repository URL cannot contain a query or fragment" -> "repo_url"
            "Use the built-in official repository" -> "repo_official"
            "Go online to add a repository" -> "offline"
            "Unsigned repository requires confirmation" -> "repo_unsigned"
            "The repository key must be a base64 Ed25519 public key" -> "repo_key"
            "The index signature does not match the repository key" -> "repo_signature"
            "The index signature is not valid base64" -> "repo_signature"
            "The index signature is too large" -> "repo_signature"
            "epub_save", "invalid_epub", "source_missing", "browser_check", "timeout", "connection", "offline", "source_unavailable" -> message
            else -> if (HTTP_STATUS.containsMatchIn(message)) "source_unavailable" else "action_failed"
        }
    } ?: JSONObject.NULL)
    .put("sourceName", sourceName ?: JSONObject.NULL)
    .put("historyRecording", historyRecording && !recoveryOpen)
    .put("hasHiddenShelves", hasHiddenShelves)
    .put("lockedNovels", JSONArray(lockedNovels.map { "${it.sourceId}:${it.url}" }))
    .put("migration", migration?.let { m ->
        JSONObject()
            .put("sourceId", m.sourceKey.sourceId.toString())
            .put("novelUrl", m.sourceKey.url)
            .put("query", m.query)
            .put("candidates", JSONArray(m.candidates.map { it.sourceId.toString() }))
            .put("optional", JSONArray(m.optional.map(Long::toString)))
            .put("searching", JSONArray(m.searching.map(Long::toString)))
            .put("results", JSONArray(m.results.map { result ->
                JSONObject()
                    .put("sourceId", result.source.sourceId.toString())
                    .put("name", result.source.name)
                    .put("failure", result.failure?.toJson() ?: JSONObject.NULL)
                    .put("novels", JSONArray(result.novels.map { it.toJson() }))
            }))
            .put("previewLoading", m.previewLoading)
            .put("previewFailure", m.previewFailure?.toJson() ?: JSONObject.NULL)
            .put("preview", m.preview?.let { p ->
                JSONObject()
                    .put("targetSourceId", p.targetSourceId.toString())
                    .put("targetSourceName", p.targetSourceName)
                    .put("targetNovel", p.targetNovel.toJson())
                    .put("targetChapterCount", p.targetChapters.size)
                    .put("sourceReadCount", p.sourceReadCount)
                    .put("matchedReadCount", p.matchedReadCount)
                    .put("sourceUpdatedAt", p.sourceUpdatedAt ?: JSONObject.NULL)
                    .put("targetUpdatedAt", p.targetUpdatedAt ?: JSONObject.NULL)
                    .put("sourceNextChapter", p.sourceNextChapter ?: JSONObject.NULL)
                    .put("targetNextChapter", p.targetNextChapter ?: JSONObject.NULL)
                    .put("targetFirstChapter", p.targetFirstChapter ?: JSONObject.NULL)
                    .put("namesDiffer", p.namesDiffer)
                    .put("needsDownload", p.toDownload != null)
            } ?: JSONObject.NULL)
    } ?: JSONObject.NULL)
    .put("hiddenShelvesUnlocked", hiddenShelvesUnlocked)
    .put("hiddenShelfPinConfigured", hiddenShelfPinConfigured)
    .put("hiddenShelfPinSynced", hiddenShelfPinSynced)
    .put("browseSource", browseSource?.toString() ?: JSONObject.NULL)
    .put("browseMode", browseMode?.name ?: JSONObject.NULL)
    .put("browseModes", JSONArray(browseModes.map { it.name }))
    .put("browseQuery", browseQuery)
    .put("browsePage", browsePage)
    .put("browseHasMore", browseHasMore)
    .put("globalSearch", globalSearch.let { search ->
        JSONObject().put("query", search.query).put("pending", search.pending).put("skipped", search.skipped)
            .put("languages", JSONArray(search.languages))
            .put("results", JSONArray(search.results.map { result ->
                JSONObject().put("sourceId", result.source.sourceId.toString()).put("name", result.source.name)
                    .put("error", result.error ?: JSONObject.NULL).put("novels", JSONArray(result.novels.map { it.toJson() }))
            }))
    })
    .put("browseFilters", browseFilters?.let { panel ->
        JSONObject()
            .put("status", panel.status.name)
            .put("error", panel.error ?: JSONObject.NULL)
            .put("applied", panel.applied)
            .put("activeCount", activeFilterCount(panel.entries))
            .put("searchWithFilters", panel.searchWithFilters)
            .put("entries", filterEntriesJson(panel.entries))
    } ?: JSONObject.NULL)
    .put("extensionNotice", extensionNotice ?: JSONObject.NULL)
    .put("localExtension", localExtension ?: JSONObject.NULL)
    .put("accountEpoch", accountEpoch)
    .put("backupMergeable", backupMergeable)
    .put("backupImports", backupImports)
    .put("backupNotice", backupNotice ?: JSONObject.NULL)
    .put("backupPreview", backupPreview?.let { preview ->
        JSONObject().put("fileName", preview.fileName).put("novels", preview.novels)
            .put("hiddenShelves", preview.hiddenShelves).put("localBooks", preview.localBooks)
            .put("readerPreferences", preview.readerPreferences)
    } ?: JSONObject.NULL)
    .put("bookImportPreview", bookImportPreview?.let { preview ->
        JSONObject().put("title", preview.title).put("author", preview.author ?: JSONObject.NULL)
            .put("chapterCount", preview.chapterCount).put("inLibrary", preview.inLibrary)
    } ?: JSONObject.NULL)
    .put("exportNotice", exportNotice ?: JSONObject.NULL)
    .put("positionNotice", positionNotice ?: JSONObject.NULL)
    .put("sources", sourcesJson(sources, hasSessionCookies))
    .put("knownSourceNames", JSONObject(knownSourceNames.mapKeys { it.key.toString() }))
    .put("sourceSettings", sourceSettings?.toJson() ?: JSONObject.NULL)
    .put("quickView", quickView?.toJson() ?: JSONObject.NULL)
    .put("library", JSONArray(library.map { it.toJson(includeChapters = false) }))
    .put("novels", JSONArray(novels.map { it.toJson() }))
    .put("book", book?.toJson(
        includeChapters = true,
        downloadStatuses = bookDownloadStatuses,
        activeChapterKeys = if (downloadQueue.paused || offline) emptySet() else downloadQueue.actives.mapTo(HashSet()) { it.key },
    )?.put("chapterListing", chapterListing[book.key]?.toJson() ?: JSONObject.NULL)
        ?.put("sourceName", bookSourceName ?: knownSourceNames[book.key.sourceId] ?: JSONObject.NULL)
        ?.put("webUrl", bookWebUrl() ?: JSONObject.NULL) ?: JSONObject.NULL)
    .put("chapter", chapter?.toJson()?.put("webUrl", if (recoveryOpen) JSONObject.NULL else chapterWebUrl() ?: JSONObject.NULL) ?: JSONObject.NULL)
    .put("pages", JSONArray((projection?.body ?: emptyList()).map { mapped ->
        val obj = JSONObject().put("ordinal", mapped.canonicalOrdinal)
        when (val c = mapped.page.content) {
            is PageContent.Text -> obj.put("kind", "text").put("text", c.text).put("html", c.html ?: JSONObject.NULL)
            is PageContent.Image -> obj.put("kind", "image").put("url", c.url)
            is PageContent.Separator -> obj.put("kind", "separator")
        }
    }))
    .put("placeOffer", placeOffer?.toJson() ?: JSONObject.NULL)
    .put("restoreViewport", reopenedAt?.takeIf { it.opening === checkpointLoad }?.let {
        JSONObject().put("index", it.paragraph).put("offset", it.offset).put("end", it.top is TopOfPage.End)
            .apply { it.top?.let { t -> put("top", t.toJson()) } }
    } ?: checkpointLoad?.restore?.let { restore ->
        val vp = restore.viewport
        val resetToStart = restoreTarget?.top == TopOfPage.Start && restoreTarget.place == 0.0
        val openRead = chapter != null && book != null && chapter.url in book.readChapters
        val exactOffset = if (resetToStart) 0 else book?.position?.takeIf {
            restore.logical is io.grimoire.reading.anchor.AnchorResolution.Exact &&
                !vp.end && it.chapterUrl == chapter?.url && it.paragraph == vp.index
        }?.offset
        val fraction = if (!resetToStart && restore.logical == null && !vp.end && chapter != null) {
            val legacy = book?.position?.takeIf { it.chapterUrl == chapter.url && !it.portableFallback }
            if (legacy == null) {
                book?.portableProgress?.get(chapter.url)?.takeIf { it.index == null }?.let {
                    normalizeProgressFraction(effectivePlace(openRead, it.anchorFraction ?: it.fraction))
                }
            } else null
        } else null
        JSONObject()
            .put("index", if (resetToStart) 0 else vp.index)
            .put("offset", if (resetToStart) 0 else (exactOffset ?: vp.offset))
            .put("end", if (resetToStart) false else vp.end)
            .apply {
                if (fraction != null) put("fraction", fraction)
                restoreTarget?.let { target ->
                    put("top", target.top.toJson())
                    put("place", target.place)
                    put("seq", target.seq)
                }
            }
    } ?: JSONObject.NULL)
    .put("history", JSONArray(history.map { h ->
        JSONObject()
            .put("id", h.id)
            .put("sourceId", h.chapter.key.novel.sourceId.toString())
            .put("novelUrl", h.chapter.key.novel.url)
            .put("chapterUrl", h.chapter.key.url)
            .put("novelTitle", h.chapter.novelTitle)
            .put("chapterTitle", h.chapter.chapterTitle)
            .put("chapterNumber", h.chapterNumber?.toDouble() ?: JSONObject.NULL)
            .put("openedAtMillis", h.openedAtMillis)
    }))
    .put("extensionRows", JSONArray(extensionRows.map { r ->
        JSONObject()
            .put("pkg", r.pkg)
            .put("sourceId", sourceIdFor(r.pkg).toString())
            .put("name", r.name)
            .put("lang", r.lang)
            .put("installedVersion", r.installedVersion ?: JSONObject.NULL)
            .put("availableVersion", r.availableVersion ?: JSONObject.NULL)
            .put("repository", r.repository)
            .put("status", r.status.name)
            .put("reason", r.reason ?: JSONObject.NULL)
            .put("adult", r.adult)
            .put("iconUrl", r.iconUrl ?: JSONObject.NULL)
    }))
    .put("extensionInstalls", JSONArray(extensionInstalls.map { install ->
        JSONObject().put("repository", install.repository).put("pkg", install.pkg)
            .put("bytesRead", install.bytesRead).put("totalBytes", install.totalBytes)
            .put("error", install.error ?: JSONObject.NULL)
    }))
    .put("repositories", JSONArray(repositories.map { repo ->
        JSONObject()
            .put("id", repo.id)
            .put("indexUrl", repo.indexUrl)
            .put("localOnly", io.grimoire.reading.sync.SyncRepoUrls.classify(repo.indexUrl) == io.grimoire.reading.sync.SyncRepoUrl.LocalOnly)
            .put("enabled", repo.enabled)
            .put("builtin", repo.builtin)
            .put("refreshed", repo.refreshed)
            .put("name", repo.name ?: JSONObject.NULL)
            .put("verified", repo.verified)
            .put("fingerprint", repo.fingerprint ?: JSONObject.NULL)
            .put("extensionCount", repo.extensionCount)
            .put("problem", repo.problem ?: JSONObject.NULL)
    }))
    .put("pendingRepository", pendingRepository?.let { p ->
        JSONObject()
            .put("offerToken", p.offerToken)
            .put("id", p.trust.repository)
            .put("indexUrl", p.trust.indexUrl)
            .put("name", p.name ?: JSONObject.NULL)
            .put("verified", p.verified)
            .put("fingerprint", p.fingerprint ?: JSONObject.NULL)
            .put("extensionCount", p.catalog.extensions.size)
            .put("warning", p.warning ?: JSONObject.NULL)
    } ?: JSONObject.NULL)
    .put("categories", JSONArray(categories.map { c ->
        JSONObject()
            .put("id", c.id)
            .put("name", c.name)
            .put("sortOrder", c.sortOrder)
            .put("isDefault", c.isDefault)
            .put("isHidden", c.isHidden)
    }))
    .put("updates", updatesJson())
    .put("updateIssues", JSONArray(updateIssues.filter { issue -> library.any { it.key == issue.key } }.map { issue ->
        JSONObject()
            .put("sourceId", issue.key.sourceId.toString())
            .put("novelUrl", issue.key.url)
            .put("novelTitle", issue.novelTitle)
            .put("severity", issue.severity.name)
            .put("message", issue.message)
            .put("listKept", issue.message in LIST_KEPT_ISSUES)
            .put("occurredAt", issue.occurredAt)
            .put("retrying", issue.key in retryingIssues)
    }))
    .put("libraryUpdate", libraryUpdate?.let { p ->
        JSONObject()
            .put("done", p.done)
            .put("total", p.total)
            .put("current", p.current ?: JSONObject.NULL)
            .put("categoryId", p.categoryId ?: JSONObject.NULL)
            .put("downloading", p.downloading)
    } ?: JSONObject.NULL)
    .put("chapterDownload", chapterDownload?.let { p ->
        JSONObject()
            .put("bookTitle", p.bookTitle)
            .put("chapterTitle", p.chapterTitle)
            .put("done", p.done)
            .put("total", p.total)
    } ?: JSONObject.NULL)
    .put("downloadQueue", JSONObject()
        .put("paused", downloadQueue.paused)
        .put("queued", downloadQueue.queued)
        .put("failed", downloadQueue.failed)
        .put("saved", downloadQueue.saved)
        .put("page", downloadQueue.page)
        .put("pageCount", downloadQueue.pageCount)
        .put("activeId", downloadQueue.active?.id?.toString() ?: JSONObject.NULL)
        .put("activeIds", JSONArray(downloadQueue.actives.map { it.id.toString() }))
        .put("concurrency", downloadConcurrency)
        .put("items", JSONArray(downloadQueue.items.map { item ->
            JSONObject()
                .put("id", item.id.toString())
                .put("sourceId", item.key.novel.sourceId.toString())
                .put("novelUrl", item.key.novel.url)
                .put("chapterUrl", item.key.url)
                .put("bookTitle", item.bookTitle)
                .put("chapterTitle", item.chapterTitle)
                .put("status", item.status.name)
                .put("error", item.error ?: JSONObject.NULL)
        })))
    .put("downloads", downloads?.let { novels -> JSONArray(novels.map { it.toJson() }) } ?: JSONObject.NULL)
    .put("lastLibraryUpdate", lastLibraryUpdate?.let { s ->
        JSONObject()
            .put("finishedAt", s.finishedAt)
            .put("checked", s.checked)
            .put("newChapters", s.newChapters)
            .put("warnings", s.warnings)
            .put("errors", s.errors)
            .put("cancelled", s.cancelled)
            .put("failed", s.failed)
            .put("categoryId", s.categoryId ?: JSONObject.NULL)
            .put("targeted", s.targeted)
    } ?: JSONObject.NULL)
    .put("lastDownloadRun", lastDownloadRun?.let { r ->
        JSONObject().put("finishedAt", r.finishedAt).put("saved", r.saved).put("failed", r.failed)
    } ?: JSONObject.NULL)
    .put("libraryUpdateSettings", JSONObject()
        .put("updateOnLaunch", libraryUpdateSettings.updateOnLaunch)
        .put("autoUpdate", libraryUpdateSettings.autoUpdate)
        .put("intervalHours", libraryUpdateSettings.intervalHours)
        .put("concurrency", libraryUpdateSettings.concurrency)
        .put("skipCompleted", libraryUpdateSettings.skipCompleted)
        .put("skipUnread", libraryUpdateSettings.skipUnread)
        .put("skipStarted", libraryUpdateSettings.skipStarted)
        .put("updateCategories", JSONArray(libraryUpdateSettings.visibleScope(categories).updateCategories))
        .put("preferredMinutes", libraryUpdateSettings.preferredMinutes ?: JSONObject.NULL)
        .put("nextAt", nextLibraryUpdateAt(libraryUpdateSettings, lastLibraryUpdateRun) ?: JSONObject.NULL))
    .put("autoBackup", JSONObject()
        .put("enabled", autoBackup.enabled)
        .put("folder", autoBackup.folder)
        .put("intervalHours", autoBackup.intervalHours)
        .put("nextAt", nextAutoBackupAt(autoBackup, lastAutoBackup) ?: JSONObject.NULL))
    .put("lastAutoBackup", lastAutoBackup?.let { s ->
        JSONObject()
            .put("at", s.at)
            .put("success", s.success)
            .put("message", s.message)
            .put("fileName", s.fileName ?: JSONObject.NULL)
            .put("skipped", s.skipped)
    } ?: JSONObject.NULL)
    .put("autoBackupRunning", autoBackupRunning)
    .put("chapterAlerts", JSONArray(chapterAlerts.map { a ->
        JSONObject()
            .put("id", a.id)
            .put("sourceId", a.key.sourceId.toString())
            .put("novelUrl", a.key.url)
            .put("title", a.title)
            .put("readable", a.readable)
            .put("locked", a.locked)
    }))
    .put("appearance", JSONObject()
        .put("themeMode", appearance.themeMode.name)
        .put("colorTheme", appearance.colorTheme.name))
    .put("readerSettings", JSONObject()
        .put("desktopOptions", readerSettings.desktopOptions?.let { JSONObject(it) })
        .put("fontSize", readerSettings.fontSize)
        .put("lineHeightTimes10", readerSettings.lineHeightTimes10)
        .put("paragraphSpacing", readerSettings.paragraphSpacing)
        .put("font", readerSettings.font.name)
        .put("colorTheme", readerSettings.colorTheme?.name ?: JSONObject.NULL)
        .put("textAlign", readerSettings.textAlign.name)
        .put("showChapterPercent", readerSettings.showChapterPercent)
        .put("showBookPercent", readerSettings.showBookPercent)
        .put("grimoireEasterEgg", readerSettings.grimoireEasterEgg)
        .put("markAsReadStrategy", readerSettings.markAsReadStrategy.name)
        .put("markAsReadThreshold", readerSettings.markAsReadThreshold)
        .put("markAsReadParagraphsFromEnd", readerSettings.markAsReadParagraphsFromEnd)
        .put("hideInlineImages", readerSettings.hideInlineImages))

/** Feed rows for library novels only; read, download and lock state come from the live book. */
private fun ReaderState.updatesJson(): JSONArray {
    if (updates.isEmpty()) return JSONArray()
    val books = library.associateBy { it.key }
    val chaptersByBook = HashMap<NovelKey, Map<String, Chapter>>()
    return JSONArray(updates.mapNotNull { entry ->
        val book = books[entry.key.novel] ?: return@mapNotNull null
        val chapter = chaptersByBook.getOrPut(book.key) { book.chapters.associateBy { it.url } }[entry.key.url]
        val novel = book.effectiveNovel()
        JSONObject()
            .put("id", entry.id)
            .put("sourceId", entry.key.novel.sourceId.toString())
            .put("novelUrl", entry.key.novel.url)
            .put("chapterUrl", entry.key.url)
            .put("novelTitle", novel.title)
            .put("thumbnailUrl", novel.thumbnailUrl ?: JSONObject.NULL)
            .put("chapterName", chapter?.name ?: entry.chapterName)
            .put("chapterNumber", entry.chapterNumber.toDouble())
            .put("foundAt", entry.foundAt)
            .put("locked", chapter?.locked ?: entry.locked)
            .put("unlocked", entry.unlocked)
            .put("read", entry.key.url in book.readChapters)
            .put("downloaded", entry.key.url in book.downloaded)
    })
}

private fun JSONObject.languages(): List<String> =
    optJSONArray("languages")?.let { list -> (0 until list.length()).map(list::getString) }.orEmpty()

/** Source ids arrive as strings: some do not fit a JavaScript number. */
private fun JSONArray.longs(): List<Long> = (0 until length()).map { getString(it).toLong() }

/**
 * Source ids are 64-bit and exceed JavaScript's exact integer range, so they cross the
 * bridge as strings. A plain number is still accepted for small ids.
 */
private fun JSONObject.sourceId(): Long = when (val value = get("sourceId")) {
    is Number -> value.toLong()
    else -> value.toString().toLong()
}

/** Retain compatibility with clients that did not send identity, while binding delayed writes from new clients. */
private fun JSONObject.matchesCurrentChapter(state: ReaderState): Boolean =
    !has("chapterUrl") || (optString("chapterUrl") == state.chapter?.url &&
        optString("novelUrl") == state.book?.key?.url && sourceId() == state.book?.key?.sourceId)

private fun filterStateJson(state: Any?): Any = when (state) {
    null -> JSONObject.NULL
    is SortValue -> JSONObject().put("index", state.index).put("ascending", state.ascending)
    else -> state
}

private fun filterEntriesJson(entries: List<FilterEntry>): JSONArray = JSONArray(entries.map { e ->
    JSONObject()
        .put("kind", e.kind.name)
        .put("name", e.name)
        .put("state", filterStateJson(e.state))
        .put("default", filterStateJson(e.default))
        .put("values", JSONArray(e.values))
        .put("children", filterEntriesJson(e.children))
})

/** The UI's filter states, shaped like the published entries. */
private fun filterInputs(array: JSONArray): List<FilterInput> = (0 until array.length()).map { i ->
    val item = array.optJSONObject(i) ?: JSONObject()
    val state: Any? = when (val raw = item.opt("state")) {
        null, JSONObject.NULL -> null
        is JSONObject -> SortValue(raw.getInt("index"), raw.optBoolean("ascending", true))
        is Number -> raw.toInt()
        is Boolean, is String -> raw
        else -> null
    }
    FilterInput(state, item.optJSONArray("children")?.let(::filterInputs).orEmpty())
}

private fun JSONObject.longs(name: String): List<Long> =
    getJSONArray(name).let { array -> (0 until array.length()).map(array::getLong) }

/** `[{sourceId, novelUrl}, …]`, as the library's bulk actions send it. */
private fun JSONObject.novelKeys(name: String): List<NovelKey> =
    getJSONArray(name).let { array ->
        (0 until array.length()).map { i -> array.getJSONObject(i).let { NovelKey(it.sourceId(), it.getString("novelUrl")) } }
    }

/** `targets: [{sourceId, novelUrl, chapterUrls?}, …]`; without `chapterUrls` a target covers the whole novel. */
private fun JSONObject.downloadTargets(): List<DownloadTarget> =
    getJSONArray("targets").let { array ->
        (0 until array.length()).map { i ->
            val target = array.getJSONObject(i)
            val urls = target.optJSONArray("chapterUrls")?.let { list -> (0 until list.length()).mapTo(HashSet()) { list.getString(it) } }
            DownloadTarget(NovelKey(target.sourceId(), target.getString("novelUrl")), urls)
        }
    }

private fun NovelDownloads.toJson(): JSONObject {
    val novel = book.effectiveNovel()
    return JSONObject()
        .put("sourceId", book.key.sourceId.toString())
        .put("novelUrl", book.key.url)
        .put("title", novel.title)
        .put("thumbnailUrl", novel.thumbnailUrl ?: JSONObject.NULL)
        .put("notice", notice)
        .put("counts", JSONObject()
            .put("DOWNLOADING", counts.downloading)
            .put("QUEUED", counts.queued)
            .put("DOWNLOADED", counts.downloaded)
            .put("FAILED", counts.failed))
        .put("chapters", chapters?.let { rows ->
            JSONArray(rows.map { row ->
                JSONObject().put("url", row.url).put("name", row.name).put("state", row.state.name)
                    .apply { row.error?.let { put("error", it) } }
            })
        } ?: JSONObject.NULL)
}

private fun Novel.toJson(): JSONObject = JSONObject()
    .put("url", url)
    .put("title", title)
    .put("lang", language.code)
    .put("thumbnailUrl", thumbnailUrl ?: JSONObject.NULL)
    .put("author", author ?: JSONObject.NULL)
    .put("description", description ?: JSONObject.NULL)
    .put("status", status.name)
    .put("genres", JSONArray(genres))

private fun Chapter.toJson(): JSONObject = JSONObject()
    .put("url", url)
    .put("name", name)
    .put("chapterNumber", chapterNumber.toDouble())
    .put("uploadDate", uploadDate)
    .put("locked", locked)

private fun SavedBook.toJson(
    includeChapters: Boolean,
    downloadStatuses: Map<String, QueuedDownloadStatus> = emptyMap(),
    activeChapterKeys: Set<ChapterKey> = emptySet(),
): JSONObject {
    val chapterUrls = chapters.mapTo(HashSet(chapters.size)) { it.url }
    val readableUrls = chapters.asSequence().filter { !it.locked && it.url !in restricted }.mapTo(HashSet(chapters.size)) { it.url }
    val downloadedCount = downloaded.count { it in chapterUrls }
    val readCount = readChapters.count { it in readableUrls }
    val lockedCount = chapters.size - readableUrls.size
    val readableTotal = readableUrls.size
    val unreadCount = (readableTotal - readCount).coerceAtLeast(0)
    val effective = effectiveNovel()
    val ov = JSONObject()
        .put("title", overrides.title ?: JSONObject.NULL)
        .put("author", overrides.author ?: JSONObject.NULL)
        .put("description", overrides.description ?: JSONObject.NULL)
        .put("status", overrides.status?.name ?: JSONObject.NULL)
        .put("genres", overrides.genres?.let { JSONArray(it) } ?: JSONObject.NULL)
        .put("customCoverUrl", overrides.customCoverUrl ?: JSONObject.NULL)
    val obj = JSONObject()
        .put("sourceId", key.sourceId.toString())
        .put("novelUrl", key.url)
        .put("novel", effective.toJson())
        .put("sourceNovel", novel.toJson())
        .put("overrides", ov)
        .put("favorite", favorite)
        .put("categoryId", categoryId ?: JSONObject.NULL)
        .put("lastReadAt", lastReadAt)
        .put("lastUpdated", lastUpdated)
        .put("addedAt", addedAt)
        .put("userRating", userRating ?: JSONObject.NULL)
        .put("alerts", JSONObject()
            .put("notify", alerts.notify)
            .put("notifyLocked", alerts.notifyLocked)
            .put("autoDownload", alerts.autoDownload))
        .put("readerTextAlign", readerTextAlign.name)
        .put("chapterSortOrder", chapterSortOrder.name)
        .put("totalChapters", chapters.size)
        .put("downloadedCount", downloadedCount)
        .put("sourceOriginal", sourceOriginal)
        .put("readCount", readCount)
        .put("unreadCount", unreadCount)
        .put("lockedCount", lockedCount)
        .put("resumeChapterUrl", resumeChapter()?.url ?: JSONObject.NULL)
        .put("started", isStarted())
        .put("position", position?.takeUnless { it.chapterUrl in restricted }?.let {
            JSONObject().put("chapterUrl", it.chapterUrl).put("paragraph", it.paragraph).put("offset", it.offset)
        } ?: JSONObject.NULL)
    if (includeChapters) {
        // What Continue opens. [resumeChapterUrl] is where the book was read last, for the list to show.
        obj.put("recovery", JSONArray(recovery.map { item ->
            JSONObject().put("id", item.id).put("title", item.title).put("url", item.url)
                .put("hasCopy", item.hasCopy).put("reason", item.reason)
                .put("read", item.read ?: JSONObject.NULL).put("place", item.place)
        }))
        obj.put("continueChapterUrl", continueChapter()?.url ?: JSONObject.NULL)
        val ordered = readingOrder(chapters)
        obj.put("chapters", JSONArray(ordered.map { ch ->
            val queueStatus = when {
                ch.url.isNotBlank() && ChapterKey(key, ch.url) in activeChapterKeys -> "DOWNLOADING"
                else -> downloadStatuses[ch.url]?.name
            }
            val chRead = ch.url !in restricted && ch.url in readChapters
            val progress = normalizeProgressFraction(portableProgress[ch.url]?.fraction)?.takeUnless { ch.url in restricted }?.let { effectivePlace(chRead, it) }
            ch.toJson()
                .put("withheld", ch.url in withheld)
                .put("locked", ch.locked || ch.url in restricted)
                .put("downloaded", ch.url in downloaded)
                .put("read", chRead)
                .apply { if (ch.url in incognitoRead) put("incognitoRead", true) }
                .put("queueStatus", queueStatus ?: JSONObject.NULL)
                .put("progress", progress ?: JSONObject.NULL)
        }))
    }
    return obj
}

internal fun ChapterListing.toJson(): JSONObject = JSONObject()
    .put("waiting", waiting)
    .put("loading", loading)
    .put("error", error ?: JSONObject.NULL)
    .put("empty", empty)
    .put("unsupported", unsupported)
    .put("sourceName", sourceName ?: JSONObject.NULL)

private fun decodeTopOfPage(obj: JSONObject): TopOfPage? = when (obj.optString("kind")) {
    "start" -> TopOfPage.Start
    "end" -> TopOfPage.End
    "text" -> {
        val ordinal = obj.optInt("ordinal", -1)
        val letter = obj.optInt("letter", 0).coerceAtLeast(0)
        if (ordinal >= 0) TopOfPage.Text(ordinal, letter) else null
    }
    "image" -> {
        val ordinal = obj.optInt("ordinal", -1)
        val scrolledPast = obj.optDouble("scrolledPast", 0.0)
        if (ordinal >= 0 && scrolledPast.isFinite()) TopOfPage.Image(ordinal, scrolledPast.coerceIn(0.0, 1.0)) else null
    }
    else -> null
}

private fun TopOfPage.toJson(): JSONObject = when (this) {
    TopOfPage.Start -> JSONObject().put("kind", "start")
    TopOfPage.End -> JSONObject().put("kind", "end")
    is TopOfPage.Text -> JSONObject().put("kind", "text").put("ordinal", ordinal).put("letter", letter)
    is TopOfPage.Image -> JSONObject().put("kind", "image").put("ordinal", ordinal).put("scrolledPast", scrolledPast)
}

private fun PlaceOfferView.toJson(): JSONObject = when (this) {
    PlaceOfferView.Opened -> JSONObject().put("kind", "opened")
    is PlaceOfferView.Further -> JSONObject().put("kind", "further").put("fraction", fraction).put("percent", percent)
    is PlaceOfferView.Finished -> JSONObject()
        .put("kind", "finished")
        .put("hasNext", hasNext)
        .put("isImmediateNext", isImmediateNext)
    is PlaceOfferView.OtherChapter -> JSONObject().put("kind", "otherChapter").put("chapterUrl", chapterUrl).put("name", name)
}

/** Lightweight localhost disk-cached cover proxy so covers stay available offline. */
internal class CoverProxyServer(
    private val cacheDir: Path,
    private val networkEnabled: AtomicBoolean,
    /** Source sessions, for [cacheChapterImages] only; never for requests to the local endpoint. */
    sessionCookies: okhttp3.CookieJar = okhttp3.CookieJar.NO_COOKIES,
    /** The user agent for each address, redirects included, by the same rule as the sources' own requests. */
    private val userAgent: (okhttp3.HttpUrl) -> String = { DesktopHttpPlatform.DEFAULT_USER_AGENT },
) {
    private val client = OkHttpClient.Builder()
        .callTimeout(20, TimeUnit.SECONDS)
        // Dispatcher limits apply to enqueued calls. Synchronous reads below already run on
        // independent proxy threads, so their concurrency depends on the per-image locks.
        .dispatcher(okhttp3.Dispatcher().apply { maxRequestsPerHost = 12 })
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder().header("User-Agent", userAgent(request.url))
            // Hotlink-protected images need their own origin on each hop, never the previous URL.
            if (request.header("Referer") == null) {
                val url = request.url
                val origin = okhttp3.HttpUrl.Builder().scheme(url.scheme).host(url.host).port(url.port).build()
                builder.header("Referer", origin.toString())
            }
            chain.proceed(builder.build())
        }
        .build()
    private val sessionClient = client.newBuilder().cookieJar(sessionCookies).build()
    @Volatile private var transports = client to sessionClient
    internal fun configure(settings: SourceTransport) {
        val public = settings.configure(client.newBuilder()).callTimeout(settings.timeout.toLong(), TimeUnit.SECONDS).build()
        transports = public to public.newBuilder().cookieJar(sessionClient.cookieJar).build()
    }
    private var server: HttpServer? = null
    private class ImageLock(var users: Int = 0)
    private val locks = mutableMapOf<String, ImageLock>()

    // Count waiters as well as the owner. Only the per-image monitor spans disk or network I/O.
    private fun <T> withImageLock(hash: String, action: () -> T): T {
        val lock = synchronized(locks) { locks.getOrPut(hash) { ImageLock() }.also { it.users++ } }
        try {
            return synchronized(lock, action)
        } finally {
            synchronized(locks) { if (--lock.users == 0) locks.remove(hash) }
        }
    }

    private val inFlightHashes = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private data class Image(val bytes: ByteArray, val mime: String)
    private class ImageUnavailable(val status: Int) : java.io.IOException("Image HTTP status $status")

    suspend fun cacheChapterImages(pages: List<NovelPage>) {
        val urls = pages.mapNotNull { (it.content as? PageContent.Image)?.url }.distinct()
            .filterNot { it.startsWith("data:image/") }
        val hashes = urls.map { sha256(it) }
        hashes.forEach { h -> inFlightHashes.merge(h, 1, Int::plus) }
        try {
            urls.forEach { url ->
                try { runInterruptible(Dispatchers.IO) { readImage(url, withSession = true) } }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    val reason = if (failure is ImageUnavailable) failure.message else failure.javaClass.simpleName
                    System.getLogger("ChapterDownload").log(System.Logger.Level.WARNING,
                        "Could not cache a chapter illustration ($reason)")
                }
            }
        } finally {
            hashes.forEach { h -> inFlightHashes.compute(h) { _, count -> if (count == null || count <= 1) null else count - 1 } }
        }
    }

    /** The image the local endpoint serves for [url]: the stored copy, else a new download. */
    fun image(url: String): EpubImage = readImage(url).let { EpubImage(it.bytes, it.mime) }

    fun cachedEpubImage(url: String): EpubImage? = try {
        val image = readImage(url, fetch = false)
        EpubImage(image.bytes, image.mime)
    } catch (_: Exception) {
        null
    }

    /** Clears cached cover images safely under per-hash locks while preserving downloaded & in-flight chapter illustrations. */
    fun clearCoverCache(
        protectedUrls: Set<String> = emptySet(),
        notModifiedAfter: java.time.Instant? = null,
    ) {
        if (!Files.isDirectory(cacheDir)) return
        val protectedHashes = protectedUrls.mapTo(HashSet()) { sha256(it) }
        val hashes = HashSet<String>()
        Files.list(cacheDir).use { stream ->
            stream.forEach { path ->
                if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return@forEach
                val name = path.fileName?.toString() ?: return@forEach
                when {
                    name.endsWith(".bin") -> hashes += name.removeSuffix(".bin")
                    name.endsWith(".mime") -> hashes += name.removeSuffix(".mime")
                }
            }
        }
        var failed = 0
        for (hash in hashes) {
            if (hash in protectedHashes || inFlightHashes.containsKey(hash)) continue
            withImageLock(hash) {
                if (inFlightHashes.containsKey(hash)) return@withImageLock
                try {
                    val binFile = cacheDir.resolve("$hash.bin")
                    val mimeFile = cacheDir.resolve("$hash.mime")
                    if (notModifiedAfter != null) {
                        val binRecent = Files.exists(binFile) && Files.getLastModifiedTime(binFile).toInstant().isAfter(notModifiedAfter)
                        val mimeRecent = Files.exists(mimeFile) && Files.getLastModifiedTime(mimeFile).toInstant().isAfter(notModifiedAfter)
                        if (binRecent || mimeRecent) return@withImageLock
                    }
                    Files.deleteIfExists(binFile)
                    Files.deleteIfExists(mimeFile)
                } catch (_: Exception) {
                    failed++
                }
            }
        }
        check(failed == 0) { "Could not remove $failed cached cover file${if (failed == 1) "" else "s"}" }
    }

    /** Removes the stored copies of [urls], except any being stored right now. */
    fun removeImages(urls: Set<String>) {
        for (hash in urls.map(::sha256)) {
            withImageLock(hash) {
                if (inFlightHashes.containsKey(hash)) return@withImageLock
                try {
                    Files.deleteIfExists(cacheDir.resolve("$hash.bin"))
                    Files.deleteIfExists(cacheDir.resolve("$hash.mime"))
                } catch (failure: java.io.IOException) {
                    // The chapter is gone already; clearing the cover cache removes what is left.
                    System.getLogger("ChapterDownload").log(System.Logger.Level.WARNING, "Could not remove a chapter illustration", failure)
                }
            }
        }
    }

    private fun readImage(url: String, fetch: Boolean = true, withSession: Boolean = false): Image {
        val hash = sha256(url)
        return withImageLock(hash) {
            val bodyFile = cacheDir.resolve("$hash.bin")
            val mimeFile = cacheDir.resolve("$hash.mime")
            if (Files.isRegularFile(bodyFile)) {
                require(Files.size(bodyFile) in 1..MAX_CACHED_IMAGE_BYTES.toLong()) { "Cached image is invalid" }
                val mime = runCatching { Files.readString(mimeFile).trim() }.getOrNull()
                    ?.takeIf(String::isNotEmpty) ?: "image/jpeg"
                return@withImageLock Image(Files.readAllBytes(bodyFile), mime)
            }
            if (!fetch || !networkEnabled.get()) throw ImageUnavailable(503)
            if (!url.startsWith("http://") && !url.startsWith("https://")) throw ImageUnavailable(400)
            val request = Request.Builder().url(url).build()
            val image = (if (withSession) transports.second else transports.first).newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw ImageUnavailable(response.code)
                val body = response.body ?: throw ImageUnavailable(502)
                val mime = body.contentType()?.toString()?.substringBefore(';')?.trim()?.lowercase() ?: "image/jpeg"
                if (!mime.startsWith("image/") && mime != "application/octet-stream") throw ImageUnavailable(502)
                val bytes = body.byteStream().readNBytes(MAX_CACHED_IMAGE_BYTES + 1)
                if (bytes.isEmpty() || bytes.size > MAX_CACHED_IMAGE_BYTES) throw ImageUnavailable(502)
                Image(bytes, mime)
            }
            val staging = Files.createTempFile(cacheDir, ".image-", ".tmp")
            try {
                Files.write(staging, image.bytes)
                Files.writeString(mimeFile, image.mime)
                try { Files.move(staging, bodyFile, ATOMIC_MOVE, REPLACE_EXISTING) }
                catch (_: AtomicMoveNotSupportedException) { Files.move(staging, bodyFile, REPLACE_EXISTING) }
            } finally {
                Files.deleteIfExists(staging)
            }
            image
        }
    }

    fun start(): String {
        Files.createDirectories(cacheDir)
        // Bind IPv4 loopback explicitly to match the returned 127.0.0.1 URL even when preferIPv6Addresses=system.
        val http = HttpServer.create(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 0)
        http.executor = Executors.newCachedThreadPool { r ->
            Thread(r, "cover-proxy").apply { isDaemon = true }
        }
        http.createContext("/cover") { exchange ->
            try {
                val query = exchange.requestURI.rawQuery.orEmpty()
                val encodedUrl = query.split("&").firstOrNull { it.startsWith("url=") }?.removePrefix("url=")
                val targetUrl = encodedUrl?.let { URLDecoder.decode(it, StandardCharsets.UTF_8) }
                if (targetUrl.isNullOrBlank() || (!targetUrl.startsWith("https://") && !targetUrl.startsWith("http://"))) {
                    exchange.sendResponseHeaders(400, -1)
                    return@createContext
                }
                val image = readImage(targetUrl)
                exchange.responseHeaders.add("Content-Type", image.mime)
                exchange.responseHeaders.add("X-Content-Type-Options", "nosniff")
                exchange.responseHeaders.add("Cache-Control", "public, max-age=604800")
                exchange.responseHeaders.add("Access-Control-Allow-Origin", "*")
                exchange.sendResponseHeaders(200, image.bytes.size.toLong())
                exchange.responseBody.use { it.write(image.bytes) }
            } catch (failure: ImageUnavailable) {
                runCatching { exchange.sendResponseHeaders(failure.status, -1) }
            } catch (_: Exception) {
                runCatching { exchange.sendResponseHeaders(502, -1) }
            } finally {
                exchange.close()
            }
        }
        http.start()
        server = http
        return "http://127.0.0.1:${http.address.port}"
    }

    fun stop() {
        server?.stop(0)
        server = null
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

private const val MAX_CACHED_IMAGE_BYTES = 16 * 1024 * 1024


// A refreshed listing can replace a slot without navigating away from Book Detail.
private fun ReaderState.chapterToken() = "$chapterSession:$chapterRevision"

/** Commands for the open chapter: they name no link, so only another opening retires them. */
private val openChapterMethods = setOf("readNext", "readPrevious", "download", "markCurrentChapterRead", "position",
    "dismissPlaceOffer", "acceptPlaceOffer")
private val chapterLinkMethods = setOf("read", "markChaptersRead", "downloadChapters", "deleteDownloads",
    "openSavedCopy", "deleteSavedCopy")

/** Whether [method], sent from the view that [token] was published with, still means the same chapters. */
internal fun ReaderState.accepts(method: String, token: String): Boolean = when (method) {
    in openChapterMethods -> !recoveryOpen && token.substringBefore(':') == chapterSession
    in chapterLinkMethods -> !recoveryOpen && token == chapterToken()
    else -> true
}
