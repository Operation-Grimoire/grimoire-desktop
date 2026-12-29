package io.grimoire.desktop

import io.grimoire.api.network.SourceCookieStore
import io.grimoire.sessions.BrowserCookieStore
import io.grimoire.sessions.CookiePriority
import io.grimoire.sessions.SameSite
import io.grimoire.sessions.SessionCookie
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.crypto.SecretKey

/** RFC 6265 identity: a cookie with the same name, domain and path replaces the old one, whatever its scope. */
data class BrowserCookieKey(val name: String, val domain: String, val path: String) {
    /** The store's spelling (lowercase domain without a leading dot), or null for a domain it never holds. */
    internal fun normalized(): BrowserCookieKey? {
        val host = domain.trim().trimStart('.').lowercase()
        if (name.isEmpty() || !DesktopCookieStore.acceptableDomain(host)) return null
        return BrowserCookieKey(name, host, path.ifEmpty { "/" })
    }
}

/**
 * The sidecar's source cookie profile. Desktop has no browser engine in the JVM, so this store
 * owns persistence, and the Tauri source browser hands it the cookies a login or Cloudflare check
 * produced ([importBrowserCookies]). Cookies use browser-sessions' [SessionCookie] model, so
 * SameSite and priority survive the round trip. A site whose cookies came from the browser is requested with
 * that browser's user agent ([browserAgent]); every other site never sees it.
 *
 * The file stays in the app data folder with owner-only permissions where the file system
 * supports them, sealed with AES-256-GCM ([SourceCookieCipher]) under a key that [keys] keeps in the
 * system's secret storage, never next to the file. A plaintext file of an older version is sealed in
 * place when the store opens. Without secret storage (Linux with no keyring, a locked keyring) the
 * cookies live in memory for this run only and nothing is written. A file that is damaged, altered or
 * whose key is gone is set aside: the store starts empty and the next save replaces it. Values and
 * keys are never logged, and backups do not include the file.
 *
 * Secret storage can wait on an unlock prompt, so only the store's own thread asks it and touches the
 * file. The constructor, [flush] and [close] wait for that thread [shortWaitMillis] at most; a save that
 * takes longer goes on behind them. Calls that need the saved cookies wait [loadWaitMillis], after which
 * this run keeps its cookies in memory and leaves the file alone. [hasSessionCookies] and
 * [sessionDomains] never wait: they show the cookies once they are read.
 */
class DesktopCookieStore internal constructor(
    private val file: Path,
    private val keys: CloudSessionStore,
    private val clock: () -> Long = System::currentTimeMillis,
    private val saveDelayMillis: Long = 1_000,
    private val shortWaitMillis: Long = 2_000,
    private val loadWaitMillis: Long = 15_000,
) : BrowserCookieStore, SourceCookieStore, Closeable {

    /** A store whose key lives in this process only: its cookies survive a new store, not a restart. */
    constructor(
        file: Path,
        clock: () -> Long = System::currentTimeMillis,
        saveDelayMillis: Long = 1_000,
    ) : this(file, ProcessCookieKeyStore.shared, clock, saveDelayMillis)

    private val lock = Any()
    /** Held while the file is replaced or removed, never while [keys] is asked. */
    private val fileLock = Any()
    private val cookies = LinkedHashMap<BrowserCookieKey, SessionCookie>()
    /** The user agent of the browser that handed over a site's cookies, by registrable domain. */
    private val agents = HashMap<String, String>()
    private var dirty = false
    private var pendingSave: ScheduledFuture<*>? = null
    private val saver = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "cookie-store").apply { isDaemon = true }
    }
    private val liveDomains = MutableStateFlow<Set<String>>(emptySet())

    /** The key once [keys] gave or took it. Like [keyAbsent], only the saver thread uses it. */
    private var key: SecretKey? = null
    /** [keys] was asked and holds no usable key: the next save stores a new one. */
    private var keyAbsent = false
    /** Secret storage did not answer, or not in time: nothing reaches the disk this run. */
    @Volatile private var memoryOnly = false
    /** Open once the saved cookies are read, or cannot be. */
    private val loaded = CountDownLatch(1)
    /** A call stopped waiting for [load]: what it reads later is dropped. Changed under [lock]. */
    @Volatile private var gaveUp = false
    /** The file on disk is plaintext from an older version. Changed under [fileLock]. */
    @Volatile private var plaintextOnDisk = false
    /** A save that outlasted its caller's wait. Until it ends, no other call waits for the saver thread. */
    @Volatile private var slowSave: Future<*>? = null
    /** Set when [close] begins so a racing saver thread never writes after cleanup. */
    @Volatile private var closed = false

    /**
     * Domains that hold at least one cookie, for the window's per-source "signed in" marks. Only domains:
     * never names or values. It follows every change to the store; a cookie that simply runs out stays
     * listed until the store next looks at it (any request), so readers check [hasSessionCookies] too.
     */
    val sessionDomains: StateFlow<Set<String>> = liveDomains.asStateFlow()

    init {
        val opening = saver.submit {
            try {
                load()
            } catch (failure: Throwable) {
                log("Could not open the cookie store (${failure.javaClass.simpleName})")
            } finally {
                loaded.countDown()
            }
            if (plaintextOnDisk) sealPlaintext()
        }
        if (!finished(opening)) slowSave = opening
    }

    /**
     * The user agent of the browser that handed over [url]'s session, or null when its site has none. A site may tie
     * its session to it, as Cloudflare does with `cf_clearance`; another site may refuse it, so it stays with this one.
     */
    fun browserAgent(url: HttpUrl): String? {
        val site = siteOf(url) ?: return null
        awaitLoad()
        return synchronized(lock) {
            purgeExpired()
            agents[site]
        }
    }

    /** True when a cookie called [name] is stored for [url]'s site, whether or not [url] would send it. */
    internal fun holds(url: HttpUrl, name: String): Boolean {
        val site = siteOf(url) ?: return false
        awaitLoad()
        return synchronized(lock) { cookies.values.any { it.name == name && !it.expired() && inSite(it.domain, site) } }
    }

    override fun cookiesForRequest(url: HttpUrl): List<Cookie> = awaitLoad().let { synchronized(lock) {
        purgeExpired()
        cookies.values.map { it.toCookie() }.filter { it.matches(url) }
    } }

    override fun setCookie(url: HttpUrl, header: String) {
        val cookie = SessionCookie.parse(url, header) ?: return
        awaitLoad()
        synchronized(lock) {
            val key = cookie.key()
            if (cookie.expired()) {
                if (cookies.remove(key) != null) changed()
            } else if (cookies[key] != cookie) {
                cookies.remove(key)
                cookies[key] = cookie
                trim()
                changed()
            }
        }
    }

    override fun snapshot(url: HttpUrl): List<SessionCookie> = awaitLoad().let { synchronized(lock) {
        purgeExpired()
        cookies.values.filter { it.toCookie().matches(url) }
    } }

    override fun cookieHeader(url: HttpUrl): String =
        cookiesForRequest(url).sortedByDescending { it.path.length }.joinToString("; ") { "${it.name}=${it.value}" }

    /** Saves what changed. When secret storage is slow it returns first, and the save follows once it answers. */
    override fun flush() {
        awaitLoad()
        flushBriefly()
    }

    private fun flushBriefly() {
        if (memoryOnly || slowSave?.isDone == false) return
        val saving = try {
            saver.submit(::save)
        } catch (_: RejectedExecutionException) {
            return // Closed.
        }
        if (finished(saving)) return
        slowSave = saving
        log("Secret storage is slow; source cookies are saved once it answers")
    }

    /** Waits [shortWaitMillis] at most for [task] and throws its failure. False when it still runs. */
    private fun finished(task: Future<*>): Boolean = try {
        task.get(shortWaitMillis, TimeUnit.MILLISECONDS)
        true
    } catch (_: TimeoutException) {
        false
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (failure: ExecutionException) {
        throw failure.cause ?: failure
    }

    /** Runs on the saver thread. The key comes first, so cookies that change while it is awaited are saved too. */
    private fun save() {
        synchronized(lock) {
            pendingSave?.cancel(false)
            pendingSave = null
            if (!dirty) return
        }
        if (memoryOnly || closed) return
        val key = try {
            encryptionKey()
        } catch (failure: CloudSessionStoreException) {
            keepInMemory(failure)
            return
        }
        val payload = synchronized(lock) {
            if (closed) return
            dirty = false
            encode()
        }
        try {
            val sealed = SourceCookieCipher.seal(key, payload).toString()
            synchronized(fileLock) {
                if (closed) return
                replaceFile(sealed)
                plaintextOnDisk = false
            }
        } catch (failure: Exception) {
            synchronized(lock) { dirty = true }
            throw failure
        }
    }

    /**
     * Merges the source browser's cookies into the store. Each imported cookie replaces the stored one
     * with the same name, domain and path; [removed] lists cookies the browser had and then dropped
     * (a sign-out, or a page deleting them), which go too. Nothing else is touched: cookies the engine
     * got from its own requests never reached the browser, so their absence there means nothing.
     * The sites of the stored cookies are requested with [userAgent] from now on.
     * Returns how many cookies were stored.
     */
    fun importBrowserCookies(
        imported: List<SessionCookie>,
        userAgent: String?,
        removed: Collection<BrowserCookieKey> = emptyList(),
    ): Int {
        val ua = userAgent?.trim()?.takeIf(::validUserAgent)
        awaitLoad()
        val count = synchronized(lock) {
            val live = imported.filterNot { it.expired() }
            val gone = removed.mapNotNullTo(HashSet()) { it.normalized() } + imported.filter { it.expired() }.map { it.key() }
            val removedAny = cookies.keys.removeAll(gone)
            // A renewed session belongs at the back of the eviction queue too. Replacing
            // a LinkedHashMap value in place would leave it first in line for trim().
            live.forEach {
                cookies.remove(it.key())
                cookies[it.key()] = it
            }
            if (ua != null) live.mapNotNull { it.site() }.forEach { agents[it] = ua }
            if (removedAny || live.isNotEmpty()) changed()
            trim()
            live.count { cookies[it.key()] == it }
        }
        flush()
        return count
    }

    /**
     * Removes the cookies of [site] (a registrable domain) and its subdomains, and with them its browser's user agent.
     * Returns how many were removed.
     */
    fun clearSite(site: String): Int {
        val target = site.trim().trimStart('.').lowercase()
        // Same rule as siteOf: a registrable domain, an IP, or a single-label host such as localhost.
        require(target.isNotEmpty() && siteOf("https://$target/") == target) { "This site's cookies cannot be cleared" }
        awaitLoad()
        val removed = synchronized(lock) {
            val before = cookies.size
            cookies.keys.removeAll { inSite(it.domain, target) }
            (before - cookies.size).also { if (it > 0) changed() }
        }
        flush()
        return removed
    }

    /**
     * True when [site] (a registrable domain, as [SourceWeb.site]) or one of its subdomains holds a cookie
     * that has not expired. Read-only: it reports presence and nothing about the cookies themselves.
     */
    fun hasSessionCookies(site: String): Boolean {
        val target = site.trim().trimStart('.').lowercase()
        if (target.isEmpty()) return false
        return synchronized(lock) { cookies.values.any { !it.expired() && inSite(it.domain, target) } }
    }

    /** Domains that hold at least one live cookie, for diagnostics without values. */
    fun domains(): Set<String> = awaitLoad().let { synchronized(lock) {
        purgeExpired()
        cookies.keys.mapTo(sortedSetOf()) { it.domain }
    } }

    /**
     * Waits for [load], [loadWaitMillis] at most. After that this run gives up on the file: it keeps its
     * cookies in memory, and what [load] reads later is dropped, so the file keeps the saved ones.
     */
    private fun awaitLoad() {
        if (loaded.count == 0L || gaveUp) return
        val done = try {
            loaded.await(loadWaitMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
        if (done) return
        synchronized(lock) {
            if (loaded.count == 0L || gaveUp) return
            gaveUp = true
            memoryOnly = true
        }
        log("Secret storage did not answer in time; keeping source cookies in memory for this run")
    }

    override fun close() {
        try {
            // Nothing can have changed before the saved cookies are read.
            if (loaded.count == 0L) flushBriefly()
        } finally {
            closed = true
            saver.shutdownNow()
            // If sealing never completed before shutdown, the old plaintext file must not outlive this run.
            removePlaintext()
        }
    }

    private fun SessionCookie.key() = BrowserCookieKey(name, domain, path)

    private fun SessionCookie.site() = siteOf("https://$domain/")

    private fun SessionCookie.expired() = expiresAt?.let { it <= clock() } == true

    private fun purgeExpired() {
        if (cookies.values.removeAll { it.expired() }) changed()
    }

    /** Drops the oldest insertions beyond the cap, like a browser's per-profile limit. */
    private fun trim() {
        val excess = cookies.size - MAX_COOKIES
        if (excess <= 0) return
        cookies.keys.take(excess).forEach(cookies::remove)
        changed()
    }

    private fun changed() {
        dirty = true
        refreshDomains()
        if (pendingSave == null && !saver.isShutdown) {
            pendingSave = saver.schedule({ runCatching { save() }.onFailure(::reportFailure) }, saveDelayMillis, TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Called with [lock] held. A StateFlow ignores an equal set, so most changes publish nothing. A site without
     * cookies has no browser session left, so its user agent goes too.
     */
    private fun refreshDomains() {
        val live = cookies.values.filterNot { it.expired() }.mapTo(sortedSetOf()) { it.domain }
        liveDomains.value = live
        agents.keys.retainAll { site -> live.any { inSite(it, site) } }
    }

    private fun encode(): String = JSONObject()
        .put("version", FORMAT_VERSION)
        .put("browserAgents", JSONObject(agents.toMap()))
        .put("cookies", JSONArray(cookies.values.filterNot { it.expired() }.map { it.toJson() }))
        .toString()

    /** The stored key, or a new one stored now. Throws when secret storage does not answer. */
    private fun encryptionKey(): SecretKey {
        key?.let { return it }
        if (!keyAbsent) storedKey()?.let { found -> return found.also { key = it } }
        val fresh = SourceCookieCipher.newKey()
        // Replaces a damaged entry too: the file it sealed is unreadable already.
        keys.write(SourceCookieCipher.encodeKey(fresh))
        keyAbsent = false
        return fresh.also { key = it }
    }

    /** The key in secret storage, or null when there is none or it is damaged. Throws when the storage does not answer. */
    private fun storedKey(): SecretKey? {
        val text = try {
            keys.read()
        } catch (_: CloudSessionStoreException.Unreadable) {
            null
        }
        return text?.let(SourceCookieCipher::decodeKey).also { if (it == null) keyAbsent = true }
    }

    /**
     * From now on the cookies stay in memory. A sealed file stays for a later run that can open it;
     * a plaintext one goes, so no cookie value outlives this run unencrypted.
     */
    private fun keepInMemory(failure: CloudSessionStoreException) {
        memoryOnly = true
        log("No secret storage for source cookies (${failure.javaClass.simpleName}); keeping them in memory for this run")
        removePlaintext()
    }

    private fun removePlaintext() = synchronized(fileLock) {
        if (plaintextOnDisk) {
            runCatching { Files.deleteIfExists(file) }.onFailure { log("Could not remove the old plaintext cookie file (${it.javaClass.simpleName})") }
            plaintextOnDisk = false
        }
    }

    private fun replaceFile(payload: String) {
        Files.createDirectories(file.toAbsolutePath().parent)
        val temp = file.resolveSibling("${file.fileName}.tmp")
        Files.deleteIfExists(temp)
        val posix = runCatching { "posix" in file.fileSystem.supportedFileAttributeViews() }.getOrDefault(false)
        if (posix) Files.createFile(temp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.write(temp, payload.toByteArray(StandardCharsets.UTF_8))
        try {
            Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, file, REPLACE_EXISTING)
        }
    }

    private fun load() {
        // A save that stopped halfway, possibly the plaintext of an older version.
        runCatching { Files.deleteIfExists(file.resolveSibling("${file.fileName}.tmp")) }
        if (!Files.isRegularFile(file)) return
        val stored = try {
            require(Files.size(file) <= MAX_FILE_BYTES) { "too large" }
            JSONObject(String(Files.readAllBytes(file), StandardCharsets.UTF_8))
        } catch (failure: Exception) {
            // Never include the content: it holds session values.
            log("Ignoring unreadable cookie store (${failure.javaClass.simpleName})")
            return
        }
        val root = if (SourceCookieCipher.isSealed(stored)) {
            val key = try {
                storedKey()
            } catch (failure: CloudSessionStoreException) {
                keepInMemory(failure)
                return
            }
            if (key == null) {
                log("Ignoring sealed cookie store (key missing)")
                return
            }
            this.key = key
            try {
                JSONObject(SourceCookieCipher.open(key, stored))
            } catch (failure: CookieFileException) {
                log("Ignoring sealed cookie store (${failure.category})")
                return
            } catch (failure: Exception) {
                log("Ignoring sealed cookie store (${failure.javaClass.simpleName})")
                return
            }
        } else {
            plaintextOnDisk = true
            stored
        }
        readCookies(root)
    }

    /**
     * Replaces the plaintext file of an older version with a sealed one at once. Without secret storage the
     * plaintext file is removed instead ([keepInMemory]); after any other failure the next save tries again.
     */
    private fun sealPlaintext() {
        synchronized(lock) { dirty = true }
        try {
            save()
        } catch (failure: Exception) {
            log("Could not seal the old cookie file (${failure.javaClass.simpleName}); it will be retried")
            synchronized(lock) { changed() }
            return
        }
        if (!memoryOnly) log("Sealed the old plaintext cookie file")
    }

    /** Puts the cookies of [root] in the store, unless a call gave up waiting for them. */
    private fun readCookies(root: JSONObject) {
        synchronized(lock) {
            if (gaveUp) return
            val list = root.optJSONArray("cookies") ?: JSONArray()
            for (index in 0 until minOf(list.length(), MAX_COOKIES)) {
                val cookie = list.optJSONObject(index)?.let(::storedCookie) ?: continue
                if (!cookie.expired()) cookies[cookie.key()] = cookie
            }
            readAgents(root)
            refreshDomains()
        }
    }

    /**
     * An older version kept one user agent and sent it to every site. It stays only with the sites whose cookies the
     * browser handed over ([fromBrowser]), so signed-in sites keep theirs and the rest are asked as Grimoire again.
     */
    private fun readAgents(root: JSONObject) {
        val saved = root.optJSONObject("browserAgents")
        if (saved != null) {
            for (site in saved.keySet()) saved.optString(site).takeIf(::validUserAgent)?.let { agents[site] = it }
            return
        }
        val single = root.optString("userAgent", "").trim().takeIf(::validUserAgent) ?: return
        cookies.values.filter(::fromBrowser).mapNotNull { it.site() }.forEach { agents[it] = single }
    }

    private fun reportFailure(failure: Throwable) = log("Could not save cookies (${failure.javaClass.simpleName})")

    /** Only fixed texts and class names: never a cookie, a key or a path. */
    private fun log(message: String) = System.getLogger("Cookies").log(System.Logger.Level.WARNING, message)

    companion object {
        const val FILE_NAME = "source-cookies.json"
        /** The version of the plaintext inside the seal, which version 1 kept in the open. */
        private const val FORMAT_VERSION = 1
        const val MAX_COOKIES = 3_000
        private const val MAX_FILE_BYTES = 8L * 1024 * 1024

        /** Cloudflare sets these on requests of any client, so they say nothing about a browser visit. */
        private val EDGE_COOKIES = setOf("__cf_bm", "_cfuvid", "__cflb")

        /**
         * Whether an older version's cookie came from the source browser. The webview names a SameSite policy for every
         * cookie, while most sites leave it out of the answers the engine reads. The engine never stores a clearance itself.
         */
        private fun fromBrowser(cookie: SessionCookie): Boolean =
            cookie.name == CLEARANCE_COOKIE || (cookie.sameSite != null && cookie.name !in EDGE_COOKIES)

        internal fun validUserAgent(value: String): Boolean =
            value.isNotEmpty() && value.length <= 512 && value.all { it.code in 0x20..0x7e }

        private fun SessionCookie.toJson(): JSONObject = JSONObject()
            .put("name", name)
            .put("value", value)
            .put("domain", domain)
            .put("path", path)
            .put("hostOnly", hostOnly)
            .put("secure", secure)
            .put("httpOnly", httpOnly)
            .put("expiresAt", expiresAt ?: JSONObject.NULL)
            .put("sameSite", sameSite?.name ?: JSONObject.NULL)
            .put("priority", priority?.name ?: JSONObject.NULL)

        private fun storedCookie(json: JSONObject): SessionCookie? = runCatching {
            SessionCookie(
                name = json.getString("name"),
                value = json.getString("value"),
                domain = json.getString("domain"),
                path = json.getString("path"),
                hostOnly = json.getBoolean("hostOnly"),
                secure = json.getBoolean("secure"),
                httpOnly = json.getBoolean("httpOnly"),
                expiresAt = if (json.isNull("expiresAt")) null else json.getLong("expiresAt"),
                sameSite = json.optString("sameSite", "").takeIf { it.isNotEmpty() }?.let(SameSite::valueOf),
                priority = json.optString("priority", "").takeIf { it.isNotEmpty() }?.let(CookiePriority::valueOf),
            ).takeIf { acceptableDomain(it.domain) }
        }.getOrNull()

        /**
         * A cookie handed over by the source browser. `domain` may carry the leading dot browsers use
         * for domain cookies; that, or an explicit `hostOnly: false`, makes it a domain cookie.
         * `expires` is seconds since the epoch (browser style), `expiresAt` milliseconds; neither means a session cookie.
         * A cookie OkHttp cannot represent gives null, and [rejected] gets the reason, which never quotes the cookie.
         */
        fun browserCookie(json: JSONObject, rejected: (String) -> Unit = {}): SessionCookie? = try {
            val rawDomain = json.getString("domain").trim().lowercase()
            val dotted = rawDomain.startsWith(".")
            val domain = rawDomain.trimStart('.')
            val hostOnly = if (json.has("hostOnly") && !json.isNull("hostOnly")) json.getBoolean("hostOnly") else !dotted
            val expiresAt = when {
                json.has("expiresAt") && !json.isNull("expiresAt") -> json.getLong("expiresAt")
                json.has("expires") && !json.isNull("expires") -> (json.getDouble("expires") * 1000).toLong()
                else -> null
            }
            val sameSite = json.optString("sameSite", "").takeIf { it.isNotEmpty() }
                ?.let { value -> SameSite.entries.firstOrNull { it.name.equals(value, true) || it.headerValue.equals(value, true) } }
            val priority = json.optString("priority", "").takeIf { it.isNotEmpty() }
                ?.let { value -> CookiePriority.entries.firstOrNull { it.name.equals(value, true) } }
            SessionCookie(
                name = json.getString("name"),
                value = json.optString("value", ""),
                domain = domain,
                path = json.optString("path", "/").ifEmpty { "/" },
                hostOnly = hostOnly,
                secure = json.optBoolean("secure", false),
                httpOnly = json.optBoolean("httpOnly", false),
                expiresAt = expiresAt,
                sameSite = sameSite,
                priority = priority,
            ).takeIf { acceptableDomain(it.domain) }.also { if (it == null) rejected("Domain is a public suffix") }
        } catch (invalid: IllegalArgumentException) {
            // SessionCookie words its own checks without the values it checked; a subclass may quote them.
            rejected(invalid.message?.takeIf { invalid.javaClass == IllegalArgumentException::class.java } ?: "Malformed cookie")
            null
        } catch (_: RuntimeException) {
            rejected("Malformed cookie")
            null
        }

        /** Rejects cookies scoped to a public suffix such as `com` or `co.uk`. */
        internal fun acceptableDomain(domain: String): Boolean {
            val url = "https://$domain/".toHttpUrlOrNull() ?: return false
            return isIpHost(domain) || url.topPrivateDomain() != null
        }
    }
}

/** The cookie Cloudflare sets once a browser passed its check. */
internal const val CLEARANCE_COOKIE = "cf_clearance"

/** [domain] is [site] itself or one of its subdomains; both in the store's spelling (lowercase, no leading dot). */
internal fun inSite(domain: String, site: String) = domain == site || domain.endsWith(".$site")

private fun isIpHost(host: String) = host.contains(':') || (host.isNotEmpty() && host.all { it.isDigit() || it == '.' })

/**
 * The registrable domain of [url] (`www.example.co.uk` gives `example.co.uk`). IP addresses and
 * single-label hosts such as `localhost` are their own site; a public suffix such as `github.io` is none.
 */
fun siteOf(url: String?): String? {
    return siteOf(url?.trim()?.toHttpUrlOrNull() ?: return null)
}

internal fun siteOf(url: HttpUrl): String? {
    url.topPrivateDomain()?.let { return it }
    val host = url.host
    return host.takeIf { isIpHost(it) || '.' !in it }
}
