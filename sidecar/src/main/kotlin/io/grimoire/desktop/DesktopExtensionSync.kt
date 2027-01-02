package io.grimoire.desktop

import io.grimoire.reading.sync.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.sql.Connection
import java.util.concurrent.atomic.AtomicLong

internal fun RepositoryTrust.syncId(): String? = when (val target = SyncRepoUrls.classify(indexUrl)) {
    SyncRepoUrl.Official -> "official".takeIf { this == OFFICIAL_REPOSITORY }
    is SyncRepoUrl.Eligible -> target.repoId
    SyncRepoUrl.LocalOnly -> null
}

internal fun SyncSql.setting(name: String) =
    query("SELECT value FROM settings WHERE name=?", listOf(name)) { it.text(0) }.firstOrNull()

// Older versions stored both removal and dismissal under the bare kind. Keep those suppressions,
// but only offer to restore actions known to be explicit dismissals.
internal fun SyncSql.dismiss(kind: String, id: String, group: String = java.util.UUID.randomUUID().toString()) {
    execute("INSERT OR IGNORE INTO local_extension_dismissals VALUES(?,?)", listOf("dismissed:$kind:$group", id))
}

private fun SyncSql.localChoice(kind: String, id: String, removed: Boolean) {
    execute("DELETE FROM local_extension_dismissals WHERE (kind=? OR kind LIKE ?) AND id=?", listOf(kind, "dismissed:$kind:%", id))
    if (removed) execute("INSERT INTO local_extension_dismissals VALUES(?,?)", listOf(kind, id))
}

/** The mutation and its typed edit are committed by the same SQLite transaction. */
internal sealed interface CatalogEdit {
    suspend fun enqueue(sql: SyncSql, tx: SyncTransaction, ticket: ExtensionAction?, clock: SyncClock, anchor: MonotonicAnchor?)

    class Repo(val trust: RepositoryTrust, val name: String?, val add: Boolean) : CatalogEdit {
        override suspend fun enqueue(sql: SyncSql, tx: SyncTransaction, ticket: ExtensionAction?, clock: SyncClock, anchor: MonotonicAnchor?) {
            val id = trust.syncId()?.takeUnless { it == "official" } ?: return
            // Several local enrollments may name the same canonical repository.
            if (!add && sql.query("SELECT index_url FROM extension_repositories") {
                    (SyncRepoUrls.classify(it.text(0)!!) as? SyncRepoUrl.Eligible)?.repoId
                }.any { it == id }) return
            sql.localChoice("repo", id, !add)
            sql.execute("DELETE FROM extension_sibling_probes WHERE repo_id=?", listOf(id))
            ticket?.queue(tx) {
                if (add) queueRepoAdd(trust.indexUrl, ExtensionPlatform.DESKTOP, name, trust.publicKey.ifEmpty { null }, clock = clock, anchor = anchor)
                else queueRepoRemove(trust.indexUrl, clock = clock, anchor = anchor)
            }
        }
    }

    class Source(val pkg: String, val owner: RepositoryTrust?, val install: InstalledArtifact?) : CatalogEdit {
        override suspend fun enqueue(sql: SyncSql, tx: SyncTransaction, ticket: ExtensionAction?, clock: SyncClock, anchor: MonotonicAnchor?) {
            val id = SyncRepoUrls.sourceIdForPackage(pkg) ?: return
            sql.localChoice("source", id, install == null)
            val parent = owner?.syncId()
            if (install != null && (parent == null || tx.hasExtensionLimit(RecordRef(RecordKind.REPO, parent)))) return
            if (install == null && parent == null && tx.storedSources().none { it.sourceId == id && it.installed }) return
            ticket?.queue(tx) {
                if (install == null) queueSourceUninstall(pkg, clock = clock, anchor = anchor)
                else queueSourceInstall(pkg, owner?.indexUrl, install.name, install.lang, clock = clock, anchor = anchor)
            }
        }
    }
}

internal class DesktopExtensionSync(
    val library: LocalLibrary,
    val model: ReaderModel,
    private val accounts: SyncAccounts,
    private val clock: SyncClock = SyncClock.SYSTEM,
) {
    internal class Binding(val session: SyncSession, val engine: SyncEngine, @Volatile var preference: String) {
        @Volatile var available = false
        var promptId = java.util.UUID.randomUUID().toString()
        var shown = false
        @Volatile var switchGeneration = 0L
        val enabled get() = preference == "on"
    }
    private val transitions = Mutex()
    private val store = SqlSyncStore(DesktopSyncDatabase(library))
    private val generation = AtomicLong()
    val revision = MutableStateFlow(0L)
    @Volatile private var bound: Binding? = null
    val active get() = bound?.takeIf { accounts.session.value === it.session }
    val version get() = generation.get()
    val offers = DesktopExtensionOffers(this)

    fun changed(invalidate: Boolean = false) {
        if (invalidate) {
            generation.incrementAndGet()
            offers.clear()
            model.clearOfferPreview()
        }
        revision.update { it + 1 }
    }

    suspend fun bind(session: SyncSession, engine: SyncEngine) = transitions.withLock {
        val preference = store.transactionWithSql { sql, tx ->
            val owner = LibraryAccount(sql)
            owner.switchTo(session.accountId)?.let { throw AccountChoiceRequiredException(it) }
            if (owner.syncing() == session.accountId && sql.setting("sync_endpoint")?.let { !accounts.continuesEndpoint(session, it) } == true) {
                throw SyncAccountException("Sync endpoint changed")
            }
            owner.claim(session.accountId)
            sql.execute("INSERT OR REPLACE INTO settings VALUES('sync_endpoint',?)", listOf(session.endpoint))
            val value = sql.setting("extension_sync") ?: "on"
            if (value != "on" && tx.state() != null) tx.resetExtensionLane()
            value
        }
        bound = Binding(session, engine, preference)
        if (library.extensionRead { JdbcSyncSql(it).setting("extension_replace") } != null) {
            engine.suppressAutomaticExtensionUploads()
        }
        changed(true)
    }

    suspend fun unbind(engine: SyncEngine) = transitions.withLock {
        if (bound?.engine === engine) {
            bound = null
            changed(true)
            model.stopExtensionWork()
        }
        engine.invalidateExtensionSession(dropEdits = false)
    }

    suspend fun promptVisible(id: String, visible: Boolean) = transitions.withLock {
        val binding = active ?: return@withLock
        if (binding.available && binding.preference == "ask" && binding.promptId == id) binding.shown = visible
    }

    suspend fun closePrompt() = transitions.withLock {
        val binding = active ?: return@withLock
        if (binding.available && binding.shown && binding.preference == "ask") applyPreference(binding, false)
    }

    suspend fun switch(enabled: Boolean, answering: Boolean, promptId: String? = null) = transitions.withLock {
        val binding = active?.takeIf { it.available } ?: return@withLock
        if (answering && promptId != null && promptId != binding.promptId) return@withLock
        if (answering != (binding.preference == "ask") || !answering && binding.enabled == enabled) return@withLock
        applyPreference(binding, enabled)
    }

    private suspend fun applyPreference(binding: Binding, enabled: Boolean) {
        val next = if (enabled) "on" else "off"
        store.transactionWithSql { sql, _ ->
            check(active === binding)
            sql.execute("INSERT OR REPLACE INTO settings VALUES('extension_sync',?)", listOf(next))
            if (!enabled) sql.execute("DELETE FROM settings WHERE name='extension_replace'")
            binding.switchGeneration++
            binding.shown = false
        }
        binding.preference = next
        changed(true)
        if (!enabled) model.stopExtensionWork()
        binding.engine.onExtensionsSwitchChanged(enabled)
        changed()
    }

    suspend fun accountJson(json: JSONObject) {
        val binding = active ?: return
        val limits = store.transaction { extensionLimitRefusals() }
        if (binding !== active) return
        json.put("extensionSyncAvailable", binding.available)
        if (!binding.available) return
        if (binding.preference == "ask") json.put("extensionPromptId", binding.promptId)
        json.put("syncExtensionsEnabled", binding.enabled)
            .put("extensionSyncUpgradePrompt", binding.preference == "ask")
        limits.firstOrNull()?.let {
            val repos = it.kind == ExtensionLimitRefusal.Kind.REPOS
            json.put("extensionSyncLimit", JSONObject().put("kind", if (repos) "repos" else "sources")
                .put("limit", if (repos) 50 else 500))
        }
    }

    suspend fun actionable(): Boolean = active?.enabled == true && store.transaction { hasActionableExtensionEdits() }

    suspend fun afterPull(engine: SyncEngine, report: SyncReport): SyncReport {
        val binding = active?.takeIf { it.engine === engine } ?: return report
        val state = store.transaction { state() }
        val available = state?.account == binding.session.accountId && state.features.extensions &&
            (report.completedPull || binding.available)
        transitions.withLock {
            if (binding !== active) return report
            if (binding.available != available) {
                binding.available = available
                binding.shown = false
                binding.promptId = java.util.UUID.randomUUID().toString()
                changed(true)
            }
        }
        if (!binding.enabled || !available) return report
        if (report.completedPull && state?.extensionsSeedSuppressed == false) {
            val manager = model.extensions ?: return report
            val (repos, installed) = library.extensionRead {
                val repos = manager.repositories()
                val eligible = repos.filter { it.trust.syncId() != null }
                eligible.map { LocalExtensionRepo(it.trust.indexUrl, it.name, ExtensionPlatform.DESKTOP,
                    it.trust.publicKey.ifEmpty { null }) } to manager.installed().mapNotNull { record ->
                    val owner = eligible.find { it.owns(record) } ?: return@mapNotNull null
                    LocalInstalledExtension(record.pkg, owner.trust.indexUrl, record.current.name, record.current.lang)
                }
            }
            if (binding === active) {
                engine.seedExtensionsAfterPull(repos, installed, pushNow = false)
                engine.fillMissingPlatformSlots(repos)
            }
        }
        changed()
        return if (!report.unsent && actionable()) report.copy(unsent = true) else report
    }

    /** Capture before waiting for network, catalog or database access. A token cannot cross a login. */
    inner class Action(private val count: Int) {
        private val binding = active
        private val switchGeneration = binding?.switchGeneration
        private val tickets = List(count) { binding?.takeIf { it.enabled }?.engine?.captureExtensionAction() }
        fun commit(edits: List<CatalogEdit>, write: (Connection) -> Unit) {
            require(edits.size <= count)
            var written = false
            runBlocking {
                val activeBinding = binding
                val mirror = if (activeBinding != null && edits.isNotEmpty()) {
                    // Collect earlier library changes before queuing extension edits advances lastQueued.
                    DesktopLibraryMirror(
                        clock = clock,
                        anchor = { activeBinding.engine.monotonicAnchor },
                        sourceName = model::resolveSourceName,
                        reconcileOnCollect = false,
                        releaseHeldOnCollect = false,
                    )
                } else null
                val txStore = if (mirror != null) SqlSyncStore(DesktopSyncDatabase(library), mirror) else store
                txStore.transactionWithSql { sql, tx ->
                    check(binding === active) { "Account changed" }
                    val valid = binding?.switchGeneration == switchGeneration
                    write((sql as JdbcSyncSql).connection)
                    if (binding != null) edits.forEachIndexed { index, edit ->
                        edit.enqueue(sql, tx, tickets[index].takeIf { valid }, clock, binding.engine.monotonicAnchor)
                    }
                }
                written = mirror?.takeWritten() == true
            }
            if (written) model.publishSyncedLibrary()
            changed(true)
        }
    }
}
