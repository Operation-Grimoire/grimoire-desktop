package io.grimoire.desktop

import io.grimoire.api.source.sourceIdFor
import io.grimoire.reading.supportsExtensionApi
import io.grimoire.reading.sync.SyncRepoUrl
import io.grimoire.reading.sync.SyncRepoUrls
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.sql.Connection
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private val extensionLog: System.Logger = System.getLogger("Extensions")

/** A failure message that is safe to show and does not echo addresses, paths or parser data. */
internal fun safeExtensionFailureReason(failure: Throwable): String? {
    val allowed = failure is IllegalArgumentException || failure is IllegalStateException || failure is IOException
    if (!allowed) return null
    val message = failure.message?.trim().orEmpty()
    if (message.isEmpty() || message.length > 200) return null
    if (message.any { it == '\n' || it == '\r' || it == '/' || it == '\\' || it == '\u0000' }) return null
    if (listOf("http:", "https:", "file:", "JSONObject", "JSONArray").any { message.contains(it, ignoreCase = true) }) return null
    return message
}

internal fun extensionFailureMessage(failure: Throwable, fallback: String): String =
    safeExtensionFailureReason(failure) ?: fallback

/** Downloads at most [limit] bytes; implementations must refuse non-HTTP(S) URLs and HTTPS downgrades. */
fun interface ArtifactFetcher {
    fun fetch(url: String, limit: Long): ByteArray

    /** Like [fetch], reporting the bytes read so far; the default reports once, at the end. */
    fun fetch(url: String, limit: Long, onProgress: (Long) -> Unit): ByteArray =
        fetch(url, limit).also { onProgress(it.size.toLong()) }
}

internal class ArtifactHttpError(val status: Int, url: String) :
    IOException("HTTP $status for ${SyncRepoUrls.safeHostForLog(url)}")

class HttpArtifactFetcher(
    private val networkEnabled: AtomicBoolean,
    github: okhttp3.Interceptor? = null,
    builder: OkHttpClient.Builder = OkHttpClient.Builder(),
) : ArtifactFetcher {
    private val base = builder
        .apply { if (github != null) addNetworkInterceptor(github) }
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(2, TimeUnit.MINUTES)
        .build()

    @Volatile private var client = base
    internal fun configure(settings: SourceTransport) {
        client = settings.configure(base.newBuilder()).addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("User-Agent", settings.agent).build())
        }.build()
    }

    override fun fetch(url: String, limit: Long): ByteArray = fetch(url, limit) {}

    override fun fetch(url: String, limit: Long, onProgress: (Long) -> Unit): ByteArray {
        if (!networkEnabled.get()) throw IOException("Offline mode is enabled")
        val host = SyncRepoUrls.safeHostForLog(url)
        var target = runCatching { Request.Builder().url(url).build().url }
            .getOrNull() ?: throw IllegalArgumentException("Invalid download address for $host")
        if ((SyncRepoUrls.classify(url) as? SyncRepoUrl.Eligible)?.normalizedUrl == url) {
            require(target.toString() == url) { "Unsupported repository address for $host" }
        }
        try {
            repeat(10) {
                if (!networkEnabled.get() || Thread.currentThread().isInterrupted) throw IOException()
                if (target.username.isNotEmpty() || target.password.isNotEmpty()) throw java.net.ProtocolException()
                // Rebuild every request so headers added for one origin cannot be forwarded to another.
                val request = Request.Builder().url(target).header("User-Agent", "Grimoire-Desktop/0.1").build()
                client.newCall(request).execute().use { response ->
                    if (response.isRedirect) {
                        val next = response.header("Location")?.let(target::resolve) ?: throw java.net.ProtocolException()
                        if (target.isHttps && !next.isHttps) throw java.net.ProtocolException()
                        target = next
                        return@use
                    }
                    if (!response.isSuccessful) throw ArtifactHttpError(response.code, url)
                    val output = java.io.ByteArrayOutputStream()
                    checkNotNull(response.body).byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (output.size().toLong() + read > limit) throw IOException()
                            output.write(buffer, 0, read)
                            onProgress(output.size().toLong())
                        }
                    }
                    return output.toByteArray()
                }
            }
            throw java.net.ProtocolException()
        } catch (failure: ArtifactHttpError) {
            throw failure
        } catch (_: java.net.ProtocolException) {
            throw java.net.ProtocolException("Invalid download response from $host")
        } catch (_: IOException) {
            throw IOException("Download failed for $host")
        }
    }

}

/** One installed artifact set. The digest is checked again before every load. */
internal data class InstalledArtifact(
    val metadata: ExtensionMetadata,
    val name: String,
    val lang: String,
    val sha256: String,
    val libraryCoordinate: String?,
    val librarySha256: String?,
    /** The catalog's content rating at install time; null for installs made before it was kept. */
    val adultContent: String? = null,
    /** The catalog's icon at install time, so it still shows when the repository is disabled. */
    val iconUrl: String? = null,
)

/** [key] is the repository key that installed the package; ownership needs the same id and key. */
internal data class InstalledRecord(
    val repository: String,
    val key: String,
    val current: InstalledArtifact,
    val previous: InstalledArtifact?,
) {
    val pkg get() = current.metadata.pkg
}

internal data class RepositoryRecord(
    val trust: RepositoryTrust,
    val accepted: AcceptedIndex?,
    val catalog: ExtensionCatalog?,
    val enabled: Boolean,
    val builtin: Boolean,
    val catalogProblem: String? = null,
    val name: String? = null,
) {
    /** The official key may rotate with a Desktop update; other repositories must keep their key. */
    fun owns(record: InstalledRecord) = record.repository == trust.repository && (builtin || record.key == trust.ownerKey)
}

/** A checked index awaiting explicit user confirmation. */
data class PendingRepository(
    val trust: RepositoryTrust,
    val name: String?,
    val catalog: ExtensionCatalog,
    internal val bytes: ByteArray,
    val warning: String? = null,
    val offerToken: String? = null,
) {
    val fingerprint get() = trust.fingerprint
    val verified get() = trust.verified
}

data class RepositoryView(
    val id: String,
    val indexUrl: String,
    val fingerprint: String?,
    val verified: Boolean,
    val name: String?,
    val builtin: Boolean,
    val enabled: Boolean,
    val refreshed: Boolean,
    val extensionCount: Int,
    val problem: String? = null,
)

enum class ExtensionStatus { INSTALLED, UPDATE, AVAILABLE, INCOMPATIBLE, CONFLICT, UNAVAILABLE }

data class ExtensionRow(
    val pkg: String,
    val name: String,
    val lang: String,
    val repository: String,
    val installedVersion: String?,
    val availableVersion: String?,
    val status: ExtensionStatus,
    val reason: String? = null,
    /** The index lists the source as serving adult content (PARTIAL or FULL); drives the 18+ badge and filter. */
    val adult: Boolean = false,
    /** An HTTPS icon from the index; the screen falls back to a language badge. */
    val iconUrl: String? = null,
)

private val ADULT_RATINGS = setOf("PARTIAL", "FULL")

/** An index `adultContent` value that earns the 18+ badge. As on Android, unknown values count as NONE. */
internal fun isAdultRating(raw: String) = raw.trim().uppercase() in ADULT_RATINGS

/**
 * Repository trust, catalogs and installed artifacts (docs/desktop-extensions.md).
 * Callers serialize operations; the database transactions are the commit points.
 */
class ExtensionManager(
    private val library: LocalLibrary,
    private val hostApi: String,
    private val fetcher: ArtifactFetcher,
    builtins: List<RepositoryTrust>,
) {
    @Volatile internal var sync: DesktopExtensionSync? = null

    private fun edit(action: DesktopExtensionSync.Action?, edits: List<CatalogEdit>, write: (Connection) -> Unit) {
        if (action != null) action.commit(edits, write) else library.extensionWrite(write)
    }

    internal fun compatible(catalog: ExtensionCatalog) = catalog.extensions.filter { catalog.compatibilityProblem(it, hostApi) == null }

    private val staging = library.extensionDirectory.resolve("staging")
    private val artifacts = library.extensionDirectory.resolve("artifacts")

    init {
        Files.createDirectories(staging)
        Files.createDirectories(artifacts)
        // Interrupted writes never resume.
        Files.list(staging).use { files -> files.forEach(Files::deleteIfExists) }
        library.extensionWrite { db ->
            builtins.forEach { trust ->
                require(trust.verified) { "Built-in repositories require a key" }
                // A rotated key discards the catalog the old key signed; installs wait for an index verified with the new key.
                db.execute("""INSERT INTO extension_repositories(repository,index_url,public_key,builtin) VALUES(?,?,?,1)
                    ON CONFLICT(repository) DO UPDATE SET index_url=excluded.index_url, public_key=excluded.public_key, builtin=1, name=NULL,
                    catalog=CASE WHEN extension_repositories.public_key=excluded.public_key THEN extension_repositories.catalog ELSE NULL END""",
                    trust.repository, trust.indexUrl, trust.publicKey)
            }
            // A built-in repository dropped by a Desktop update is revoked, not kept as user-trusted.
            val current = builtins.map { it.repository }.toSet()
            db.query("SELECT repository FROM extension_repositories WHERE builtin=1") { it.getString(1) }
                .filter { it !in current }
                .forEach { db.execute("DELETE FROM extension_repositories WHERE repository=?", it) }
        }
    }

    internal fun repositories(): List<RepositoryRecord> = library.extensionRead(::readRepositories)

    internal fun installed(): List<InstalledRecord> = library.extensionRead(::readInstalled)

    /** Display names of known sources by 64-bit source id: installed/disabled artifacts first, then enabled catalogs. */
    fun knownSourceNames(): Map<Long, String> {
        val names = LinkedHashMap<Long, String>()
        for (record in runCatching { installed() }.getOrDefault(emptyList())) {
            val name = record.current.name.trim()
            if (name.isNotEmpty()) names.putIfAbsent(sourceIdFor(record.pkg), name)
        }
        for (repository in runCatching { repositories() }.getOrDefault(emptyList())) {
            if (!repository.enabled) continue
            val catalog = repository.catalog ?: continue
            for (entry in catalog.extensions) {
                val name = entry.name.trim()
                if (name.isNotEmpty()) names.putIfAbsent(sourceIdFor(entry.pkg), name)
            }
        }
        return names
    }

    /** Display name for [sourceId] from installed artifacts or enabled repository catalogs, or null. */
    fun sourceName(sourceId: Long): String? = knownSourceNames()[sourceId]

    fun repositoryViews(): List<RepositoryView> = repositories().map { record ->
        RepositoryView(record.trust.repository, record.trust.indexUrl, record.trust.fingerprint,
            record.trust.verified, record.name,
            record.builtin, record.enabled, record.catalog != null, record.catalog?.extensions?.size ?: 0, record.catalogProblem)
    }

    /** Refreshes every enabled repository; returns one message per repository that failed. */
    fun refresh(checkActive: () -> Unit = {}): List<String> = repositories().filter { it.enabled }.mapNotNull { record ->
        checkActive()
        try {
            val (bytes, catalog) = fetchIndex(record.trust, record.accepted)
            checkActive()
            val accepted = AcceptedIndex(catalog.sequence, sha256(bytes))
            if (accepted != record.accepted || record.catalog == null) library.extensionWrite { db ->
                val stored = db.query("SELECT sequence FROM extension_repositories WHERE repository=?", record.trust.repository) { it.getLong(1) }.single()
                check(stored <= catalog.sequence) { "A newer index was accepted concurrently" }
                db.execute("UPDATE extension_repositories SET sequence=?, index_sha256=?, catalog=? WHERE repository=?",
                    accepted.sequence, accepted.sha256, bytes, record.trust.repository)
            }
            null
        } catch (failure: Exception) {
            extensionLog.log(System.Logger.Level.WARNING, "Repository refresh failed (${failure.javaClass.simpleName})")
            val host = SyncRepoUrls.safeHostForLog(record.trust.indexUrl)
            val reason = safeExtensionFailureReason(failure)
            if (reason == null) "Could not refresh repository at $host"
            else "Could not refresh repository at $host: $reason"
        }
    }

    /** Downloads and verifies a repository the user wants to add. Nothing is stored yet. */
    fun check(indexUrl: String, publicKey: String = "", name: String? = null, verify: () -> Unit = {}): PendingRepository {
        val url = indexUrl
        require(url.none { it.isWhitespace() }) { "Invalid repository address" }
        val uri = try { URI(url) } catch (_: java.net.URISyntaxException) { null }
        require(uri != null && uri.scheme?.lowercase() in setOf("http", "https") && uri.host != null &&
            uri.userInfo == null && uri.path.endsWith(".json", ignoreCase = true)) { "Expected an HTTP(S) JSON index URL" }
        require(uri.rawQuery == null && uri.rawFragment == null) { "Repository URL cannot contain a query or fragment" }
        require(SyncRepoUrls.classify(url) != SyncRepoUrl.Official) { "Use the built-in official repository" }
        val key = publicKey.trim()
        if (key.isNotEmpty()) ExtensionIndex.publicKey(key)
        verify()
        val bytes = fetcher.fetch(url, ExtensionIndex.MAX_INDEX_BYTES.toLong())
        if (key.isNotEmpty()) {
            verify()
            ExtensionIndex.verifySignature(bytes, fetchSignature(url), key)
        }
        val catalog = ExtensionIndex.parse(bytes)
        val claimed = catalog.repository
        val trust = RepositoryTrust(claimed, url, key)
        library.extensionRead { requireNewRepository(it, trust) }
        val orphaned = installed().count { it.repository == claimed && it.key != trust.ownerKey }
        val warning = if (orphaned == 0) null else
            "$orphaned installed extension(s) from this repository have a different signing key or unsigned index URL. " +
                "They stay disabled. Remove and reinstall them only if you trust this repository."
        return PendingRepository(trust, name?.trim()?.takeIf { it.isNotEmpty() }, catalog, bytes, warning)
    }

    private fun requireNewRepository(db: Connection, trust: RepositoryTrust) {
        val existing = db.query("SELECT repository FROM extension_repositories WHERE repository=? OR index_url=?",
            trust.repository, trust.indexUrl) { it.getString(1) }
        require(trust.repository !in existing) { "Repository is already added" }
        require(existing.isEmpty()) { "This index URL is already used" }
    }

    internal fun enroll(pending: PendingRepository, acceptUnsigned: Boolean = false, action: DesktopExtensionSync.Action? = sync?.Action(1)) =
        edit(action, listOf(CatalogEdit.Repo(pending.trust, pending.name, true))) { db ->
            enroll(db, pending, acceptUnsigned)
        }

    private fun enroll(db: Connection, pending: PendingRepository, acceptUnsigned: Boolean) {
        pending.offerToken?.let { checkNotNull(sync).offers.verifyPrefill(it, pending.trust.indexUrl) }
        require(pending.verified || acceptUnsigned) { "Unsigned repository requires confirmation" }
        requireNewRepository(db, pending.trust)
        db.execute("""INSERT INTO extension_repositories(repository,index_url,public_key,sequence,index_sha256,catalog,enabled,builtin,name)
            VALUES(?,?,?,?,?,?,1,0,?)""", pending.trust.repository, pending.trust.indexUrl, pending.trust.publicKey,
            pending.catalog.sequence, sha256(pending.bytes), pending.bytes, pending.name)
    }

    fun setEnabled(repository: String, enabled: Boolean) {
        library.extensionWrite { db ->
            db.execute("UPDATE extension_repositories SET enabled=? WHERE repository=?", if (enabled) 1 else 0, repository)
        }
        sync?.changed(true)
    }

    /** Revokes trust. Installed extensions from it stop loading; library data is kept. */
    internal fun removeRepository(repository: String, action: DesktopExtensionSync.Action? = sync?.Action(1)) {
        val record = repositories().find { it.trust.repository == repository } ?: return
        edit(action, listOf(CatalogEdit.Repo(record.trust, record.name, false))) { db ->
            require(!record.builtin) { "The official repository can be disabled but not removed" }
            db.execute("DELETE FROM extension_repositories WHERE repository=? AND index_url=?", repository, record.trust.indexUrl)
        }
    }

    /** Installs or updates [pkg]; the returned extension is active and the record committed. */
    /** [progress] gets the bytes downloaded so far and the total from the index (source plus library). */
    internal fun install(repository: String, pkg: String, action: DesktopExtensionSync.Action? = sync?.Action(1), progress: (read: Long, total: Long) -> Unit = { _, _ -> }): LocalExtension {
        val record = repositories().firstOrNull { it.trust.repository == repository } ?: error("Repository is not trusted")
        return installSelected(record, null, setOf(pkg), action, {}, progress).single()
    }

    /** Stage content-addressed artifacts first. Until activation and the joint SQLite commit
     * succeed, neither local enrollment nor installed ownership nor the outbox has changed. */
    internal fun installSelected(
        record: RepositoryRecord, pending: PendingRepository?, packages: Set<String>,
        action: DesktopExtensionSync.Action?, verify: () -> Unit, progress: (Long, Long) -> Unit = { _, _ -> },
        base: String = record.trust.indexUrl,
    ): List<LocalExtension> {
        val loaded = mutableListOf<LocalExtension>()
        try {
            val records = packages.map { pkg ->
                verify()
                val (item, extension) = stage(record, pkg, progress, verify, base)
                loaded += extension
                item
            }
            val edits = buildList {
                if (pending != null) add(CatalogEdit.Repo(pending.trust, pending.name, true))
                records.forEach { add(CatalogEdit.Source(it.pkg, record.trust, it.current)) }
            }
            edit(action, edits) { db ->
                verify()
                if (pending != null) enroll(db, pending, true)
                else check(readRepositories(db).any { it.enabled && it.trust == record.trust && it.accepted == record.accepted })
                records.forEach { save(db, it) }
            }
            return loaded
        } catch (failure: Throwable) {
            loaded.forEach { runCatching { it.close() } }
            throw failure
        }
    }

    private fun stage(record: RepositoryRecord, pkg: String, progress: (Long, Long) -> Unit, verify: () -> Unit, base: String): Pair<InstalledRecord, LocalExtension> {
        val repository = record.trust.repository
        check(record.enabled) { "Repository is disabled" }
        val catalog = record.catalog ?: error("Refresh this repository before installing")
        val entry = catalog.extensions.firstOrNull { it.pkg == pkg } ?: error("Extension unavailable from this repository")
        val existing = installed().firstOrNull { it.pkg == pkg }
        if (existing != null) {
            require(record.owns(existing)) { "Extension was installed under another key. Remove it first." }
            require(entry.versionCode > existing.current.metadata.versionCode) { "No newer version is available" }
        }
        catalog.compatibilityProblem(entry, hostApi)?.let { problem ->
            throw IllegalArgumentException("Incompatible extension: $problem")
        }
        val libraryEntry = entry.hostLibraries.firstOrNull { it != HostRuntime.jsonCoordinate }?.let { checkNotNull(catalog.library(it)) }

        val librarySize = libraryEntry?.artifact?.size ?: 0L
        val total = librarySize + entry.artifact.size
        progress(0L, total)
        verify()
        val libraryBytes = libraryEntry?.let { download(base, it.artifact) { read -> progress(read, total) } }
        verify()
        val sourceBytes = download(base, entry.artifact) { read -> progress(librarySize + read, total) }
        val libraryArtifact = libraryEntry?.let { LibraryArtifact(it.coordinate, libraryBytes!!) }
        LocalExtension.verify(sourceBytes, entry.metadata, libraryArtifact, hostApi)
        libraryEntry?.let { publish(it.artifact.sha256, libraryBytes!!) }
        publish(entry.artifact.sha256, sourceBytes)

        val artifact = InstalledArtifact(entry.metadata, entry.name, entry.lang, entry.artifact.sha256,
            libraryEntry?.coordinate, libraryEntry?.artifact?.sha256, entry.adultContent, entry.iconUrl)
        verify()
        val loaded = LocalExtension.load(sourceBytes, entry.metadata, libraryArtifact, hostApi, expectedName = entry.name)
        return InstalledRecord(repository, record.trust.ownerKey, artifact, null) to loaded
    }

    internal fun remove(pkg: String, action: DesktopExtensionSync.Action? = sync?.Action(1)) {
        val installed = installed().find { it.pkg == pkg } ?: return
        val owner = repositories().find { it.owns(installed) }
        edit(action, listOf(CatalogEdit.Source(pkg, owner?.trust, null))) {
            it.execute("DELETE FROM installed_extensions WHERE pkg=?", pkg)
        }
    }

    /**
     * Loads installed extensions from the local store. An update that was committed but never
     * activated falls back to its previous artifact when the new one fails. One bad record,
     * including one whose code throws an Error while loading, never stops the others.
     */
    internal fun loadInstalled(only: (InstalledRecord) -> Boolean = { true }): Pair<Map<String, LocalExtension>, Map<String, String>> {
        val repositories = repositories()
        val all = installed()
        if (all.all(only)) collectUnreferenced(all)
        val loaded = linkedMapOf<String, LocalExtension>()
        val failures = linkedMapOf<String, String>()
        for (record in all.filter(only)) {
            if (repositories.none { it.owns(record) }) { failures[record.pkg] = "Repository is no longer trusted"; continue }
            val current = attempt { load(record.current) }
            if (current.isSuccess) {
                loaded[record.pkg] = current.getOrThrow()
                if (record.previous != null) runCatching { commit(record.copy(previous = null)) }
                continue
            }
            val restored = record.previous?.let { previous -> attempt { load(previous) }.getOrNull()?.let { previous to it } }
            if (restored != null) {
                loaded[record.pkg] = restored.second
                runCatching { commit(record.copy(current = restored.first, previous = null)) }
            } else {
                val failure = current.exceptionOrNull()!!
                extensionLog.log(System.Logger.Level.WARNING, "Installed extension failed to load (${failure.javaClass.simpleName})")
                failures[record.pkg] = extensionFailureMessage(failure, "Could not load extension")
            }
        }
        return loaded to failures
    }

    fun rows(failures: Map<String, String>): List<ExtensionRow> {
        val installed = installed().associateBy { it.pkg }
        val repositories = repositories()
        // The rating is kept with the install, so it survives the owner being disabled or dropping the package.
        // Installs made before that fall back to the owner's stored catalog, never to another repository's listing.
        fun adult(record: InstalledRecord, owner: RepositoryRecord?) = record.current.adultContent?.let(::isAdultRating)
            ?: owner?.catalog?.extensions?.firstOrNull { it.pkg == record.pkg }?.let(::isAdult) ?: false
        val rows = mutableListOf<ExtensionRow>()
        for (record in installed.values) {
            val owner = repositories.firstOrNull { it.owns(record) }
            val catalog = owner?.takeIf { it.enabled }?.catalog
            val offered = catalog?.extensions?.firstOrNull { it.pkg == record.pkg }
            val current = record.current
            val status = when {
                // A newer release may fix a load failure, so it stays installable; the reason is still shown.
                offered != null && offered.versionCode > current.metadata.versionCode &&
                    catalog.compatibilityProblem(offered, hostApi) == null -> ExtensionStatus.UPDATE
                record.pkg in failures -> ExtensionStatus.UNAVAILABLE
                else -> ExtensionStatus.INSTALLED
            }
            rows += ExtensionRow(record.pkg, current.name, current.lang, record.repository, current.metadata.versionName,
                offered?.versionName, status, failures[record.pkg], adult(record, owner),
                record.current.iconUrl ?: owner?.catalog?.extensions?.firstOrNull { it.pkg == record.pkg }?.iconUrl)
        }
        for (repository in repositories.filter { it.enabled }) {
            val catalog = repository.catalog ?: continue
            for (entry in catalog.extensions) {
                val existing = installed[entry.pkg]
                if (existing != null) {
                    val sameVersion = existing.current.metadata.versionCode == entry.versionCode
                    if (repository.owns(existing) && sameVersion && existing.current.sha256 != entry.artifact.sha256) {
                        rows += ExtensionRow(entry.pkg, entry.name, entry.lang, repository.trust.repository, existing.current.metadata.versionName,
                            entry.versionName, ExtensionStatus.CONFLICT, "Same version with different contents", isAdult(entry), entry.iconUrl)
                    }
                    continue
                }
                val problem = catalog.compatibilityProblem(entry, hostApi)
                rows += ExtensionRow(entry.pkg, entry.name, entry.lang, repository.trust.repository, null, entry.versionName,
                    if (problem == null) ExtensionStatus.AVAILABLE else ExtensionStatus.INCOMPATIBLE, problem, isAdult(entry), entry.iconUrl)
            }
        }
        return rows
    }

    private fun isAdult(entry: CatalogExtension) = isAdultRating(entry.adultContent)

    private fun load(artifact: InstalledArtifact): LocalExtension {
        val source = readArtifact(artifact.sha256)
        val library = artifact.libraryCoordinate?.let { LibraryArtifact(it, readArtifact(checkNotNull(artifact.librarySha256))) }
        return LocalExtension.load(source, artifact.metadata, library, hostApi, expectedName = artifact.name)
    }

    /** Extension code can throw Errors (initializer or linkage failures); only VM failures propagate. */
    private fun <T> attempt(action: () -> T): Result<T> = try { Result.success(action()) }
    catch (fatal: VirtualMachineError) { throw fatal }
    catch (failure: Throwable) { Result.failure(failure) }

    private fun readArtifact(digest: String): ByteArray {
        val path = artifacts.resolve("$digest.jar")
        if (!Files.isRegularFile(path)) throw IOException("Extension file is missing")
        val bytes = Files.newInputStream(path).use { it.readNBytes(ExtensionIndex.MAX_ARTIFACT_BYTES.toInt() + 1) }
        if (bytes.size > ExtensionIndex.MAX_ARTIFACT_BYTES || sha256(bytes) != digest) throw IOException("Extension file changed on disk")
        return bytes
    }

    private fun fetchIndex(trust: RepositoryTrust, previous: AcceptedIndex?): Pair<ByteArray, ExtensionCatalog> {
        val bytes = fetcher.fetch(trust.indexUrl, ExtensionIndex.MAX_INDEX_BYTES.toLong())
        val catalog = if (trust.verified) {
            ExtensionIndex.verify(bytes, fetchSignature(trust.indexUrl), trust, previous)
        } else {
            ExtensionIndex.validate(bytes, trust.repository, previous)
        }
        return bytes to catalog
    }

    private fun fetchSignature(url: String) =
        fetcher.fetch("$url.sig", ExtensionIndex.MAX_SIGNATURE_BYTES.toLong())

    private fun download(base: String, artifact: IndexArtifact, onProgress: (Long) -> Unit = {}): ByteArray {
        // Downloads stay in memory (at most 20 MiB) until verified; only publish() writes files.
        val bytes = fetcher.fetch(URI(base).resolve(artifact.file).toString(), artifact.size, onProgress)
        if (bytes.size.toLong() != artifact.size) throw IOException("Artifact size does not match the index")
        if (sha256(bytes) != artifact.sha256) throw IOException("Artifact digest does not match the index")
        return bytes
    }

    /** Content-addressed: a file named by its digest is replaced only if its bytes differ. */
    private fun publish(digest: String, bytes: ByteArray) {
        val target = artifacts.resolve("$digest.jar")
        if (Files.isRegularFile(target) && runCatching { sha256(Files.readAllBytes(target)) == digest }.getOrDefault(false)) return
        val temporary = Files.createTempFile(staging, "publish-", ".jar")
        try {
            Files.write(temporary, bytes)
            FileChannel.open(temporary, WRITE).use { it.force(true) }
            try { Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(temporary, target, REPLACE_EXISTING) }
        } finally { Files.deleteIfExists(temporary) }
    }

    private fun collectUnreferenced(records: List<InstalledRecord>) {
        val referenced = records.flatMap { record -> listOfNotNull(record.current, record.previous) }
            .flatMap { listOfNotNull(it.sha256, it.librarySha256) }.map { "$it.jar" }.toSet()
        Files.list(artifacts).use { files -> files.filter { it.fileName.toString() !in referenced }.forEach(Files::deleteIfExists) }
    }

    private fun commit(record: InstalledRecord) = library.extensionWrite { db -> save(db, record) }

    private fun save(db: Connection, record: InstalledRecord) {
        db.execute("""INSERT INTO installed_extensions(pkg,repository,repository_key,metadata,sha256,previous,library_coordinate,library_sha256,installed_at)
            VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(pkg) DO UPDATE SET repository=excluded.repository, repository_key=excluded.repository_key,
            metadata=excluded.metadata, sha256=excluded.sha256, previous=excluded.previous, library_coordinate=excluded.library_coordinate,
            library_sha256=excluded.library_sha256, installed_at=excluded.installed_at""",
            record.pkg, record.repository, record.key, encode(record.current).toString(), record.current.sha256,
            record.previous?.let { encode(it).toString() }, record.current.libraryCoordinate, record.current.librarySha256,
            System.currentTimeMillis())
    }

    private fun readRepositories(db: Connection) = db.query(
        "SELECT repository,index_url,public_key,sequence,index_sha256,catalog,enabled,builtin,name FROM extension_repositories ORDER BY builtin DESC, repository",
    ) { row ->
        // A stored catalog this build cannot read is isolated to its repository; refreshing replaces it.
        val catalog = row.getBytes(6)?.let { bytes -> runCatching { ExtensionIndex.parse(bytes) } }
        RepositoryRecord(
            RepositoryTrust(row.getString(1), row.getString(2), row.getString(3)),
            row.getString(5)?.let { AcceptedIndex(row.getLong(4), it) },
            catalog?.getOrNull(),
            row.getInt(7) == 1,
            row.getInt(8) == 1,
            catalog?.exceptionOrNull()?.let { "Stored catalog is unreadable; refresh to replace it" },
            row.getString("name"),
        )
    }

    private fun readInstalled(db: Connection) = db.query(
        "SELECT repository,repository_key,metadata,previous FROM installed_extensions ORDER BY pkg",
    ) { row ->
        InstalledRecord(row.getString(1), row.getString(2), decode(JSONObject(row.getString(3))), row.getString(4)?.let { decode(JSONObject(it)) })
    }

    internal fun encode(artifact: InstalledArtifact) = JSONObject()
        .put("pkg", artifact.metadata.pkg).put("sourceClass", artifact.metadata.sourceClass)
        .put("versionCode", artifact.metadata.versionCode).put("versionName", artifact.metadata.versionName)
        .put("sourceVersionCode", artifact.metadata.sourceVersionCode).put("coreApi", artifact.metadata.coreApi)
        .put("hostLibraries", JSONArray(artifact.metadata.hostLibraries))
        .put("name", artifact.name).put("lang", artifact.lang).put("sha256", artifact.sha256)
        .put("libraryCoordinate", artifact.libraryCoordinate ?: JSONObject.NULL)
        .put("librarySha256", artifact.librarySha256 ?: JSONObject.NULL)
        .put("adultContent", artifact.adultContent ?: JSONObject.NULL)
        .put("iconUrl", artifact.iconUrl ?: JSONObject.NULL)

    internal fun decode(json: JSONObject) = InstalledArtifact(
        ExtensionMetadata(json.getString("pkg"), json.getString("sourceClass"), json.getInt("versionCode"),
            json.getString("versionName"), json.getInt("sourceVersionCode"), json.getString("coreApi"),
            json.getJSONArray("hostLibraries").let { list -> (0 until list.length()).map(list::getString) }),
        json.getString("name"), json.getString("lang"), json.getString("sha256"),
        json.optString("libraryCoordinate").takeIf { !json.isNull("libraryCoordinate") },
        json.optString("librarySha256").takeIf { !json.isNull("librarySha256") },
        json.optString("adultContent").takeIf { json.has("adultContent") && !json.isNull("adultContent") },
        json.optString("iconUrl").takeIf { it.startsWith("https://") },
    )
}
