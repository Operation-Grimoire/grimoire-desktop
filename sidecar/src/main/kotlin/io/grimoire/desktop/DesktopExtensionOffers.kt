package io.grimoire.desktop

import io.grimoire.reading.sync.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The webview gets opaque handles. It cannot supply an address, a key or an origin. */
internal class DesktopExtensionOffers(private val sync: DesktopExtensionSync) {
    private val library get() = sync.library
    private val manager get() = checkNotNull(sync.model.extensions)
    private val official get() = OFFICIAL_REPOSITORY

    private data class Plan(
        val owner: String,
        val generation: Long,
        val access: HiddenAccessState,
        val offers: ExtensionOfferPlan,
        val local: List<RepositoryRecord>,
    )

    private class Offer(val row: ExtensionOfferRow, val snapshot: ExtensionConsentSnapshot?, val generation: Long) {
        val token = UUID.randomUUID().toString()
        var pending: PendingRepository? = null
    }

    // Guarded by the library monitor. Build the cloud and local views on the same connection.
    private var handles = emptyMap<String, Offer>()
    private fun plan(sql: SyncSql): Plan? {
        val binding = sync.active?.takeIf { it.enabled && it.available } ?: return null
        val state = sql.syncState() ?: return null
        if (state.account != binding.session.accountId || state.scanDirty || state.fullResync ||
            state.cursor == null || !state.features.extensions) return null
        val access = HiddenAccessState.from(
            library.categories().any { it.isHidden },
            library.hiddenShelfPin() != null || sql.query("SELECT 1 FROM sync_hidden_lock WHERE enabled=1") { true }.isNotEmpty(),
            sync.model.state.value.hiddenShelvesUnlocked,
        )
        if (access.hideOffers) return null
        val local = manager.repositories().filter { it.trust.syncId() != null }
        val aliases = local.map { ReconcilerLocalRepo(it.trust.indexUrl, it.enabled, it.name, it.trust.publicKey.ifEmpty { null }) }
        val catalogs = local.filter { it.enabled && it.catalog != null }.groupBy { it.trust.syncId()!! }
            .mapValues { (_, rows) -> rows.flatMap { manager.compatible(it.catalog!!) }.mapTo(HashSet()) { it.pkg } }
        val installed = manager.installed().mapTo(HashSet()) { it.pkg }
        sync.model.sessionPackage?.let(installed::add)
        val records = SyncRecords(sql)
        fun suppressed(kind: String) = sql.query(
            "SELECT id FROM local_extension_dismissals WHERE kind=? OR kind LIKE ?", listOf(kind, "dismissed:$kind:%"),
        ) { it.text(0)!! }.toSet()
        val offers = ExtensionSyncReconciler.plan(ExtensionPlatform.DESKTOP, true, access.hideOffers,
            records.repos(), records.sources(), aliases, installed, suppressed("repo"), suppressed("source"),
            sql.query("SELECT repo_id FROM extension_sibling_probes") { it.text(0)!! }.toSet(), catalogs)
        return Plan(state.account, sync.version, access, offers, local)
    }

    private fun Plan.localFor(snapshot: ExtensionConsentSnapshot) = local.find { repo ->
        val trust = repo.trust
        repo.enabled && if (snapshot.repoId == "official") trust == official else
            (SyncRepoUrls.classify(trust.indexUrl) as? SyncRepoUrl.Eligible)?.normalizedUrl == snapshot.targetUrl &&
                trust.publicKey.ifEmpty { null } == snapshot.desktopPublicKey
    }

    fun json(): JSONObject? = library.extensionRead { db ->
        val plan = plan(JdbcSyncSql(db))
        if (plan == null) {
            handles = emptyMap()
            return@extensionRead null
        }
        val next = mutableMapOf<String, Offer>()
        val rows = JSONArray()
        for (row in plan.offers.rows) {
            val snapshot = ExtensionConsentSnapshot.capture(plan.owner, plan.generation, plan.access, row, official.indexUrl, official.publicKey)
            val direct = row as? ExtensionOfferRow.Direct
            val review = row as? ExtensionOfferRow.Review
            val local = if (direct != null && snapshot != null) plan.localFor(snapshot) else null
            if (direct != null && local?.catalog == null) continue
            val offer = handles[row.repoId]?.takeIf { it.row == row && it.generation == plan.generation }
                ?: Offer(row, snapshot, plan.generation)
            next[row.repoId] = offer
            val pending = offer.pending
            val catalog = (pending?.catalog ?: local?.catalog)?.let { manager.compatible(it).associateBy { entry -> entry.pkg } }
            val items = row.extensions.mapNotNull { source ->
                val entry = catalog?.get(source.packageName)
                if (catalog != null && entry == null) return@mapNotNull null
                JSONObject().put("pkg", source.packageName).put("name", entry?.name ?: source.displayLabel())
                    .put("lang", entry?.lang ?: source.lang.orEmpty()).put("version", entry?.versionName ?: JSONObject.NULL)
                    .put("adult", entry?.let { isAdultRating(it.adultContent) } ?: false)
                    .put("iconUrl", entry?.iconUrl ?: JSONObject.NULL)
            }
            rows.put(JSONObject().put("repoId", row.repoId).put("token", offer.token).put("name", row.displayLabel())
                .put("official", direct?.isOfficial == true).put("alreadyEnrolled", direct != null)
                .put("host", (review?.targetUrl ?: snapshot?.targetUrl?.takeUnless { direct?.isOfficial == true })?.let(SyncRepoUrls::safeHostForLog))
                .put("conflict", snapshot == null).put("reviewed", pending != null)
                .put("address", review?.displayAddress).put("indexUrl", review?.targetUrl)
                .put("verified", pending?.verified == true)
                .put("fingerprint", pending?.trust?.publicKey?.let(::desktopKeyFingerprint))
                .put("warning", pending?.warning != null).put("extensions", JSONArray(items))
                .put("unavailableCount", row.extensions.size - items.size))
        }
        handles = next
        val dismissed = JdbcSyncSql(db).query("SELECT COUNT(DISTINCT kind) FROM local_extension_dismissals WHERE kind LIKE 'dismissed:%'") {
            it.long(0)!!
        }.single()
        // The shared planner's showUnavailableNote requires another row. Desktop also shows the note on its own.
        val unavailable = plan.offers.showUnavailableNote || plan.offers.unavailableExtensions.isNotEmpty()
        if (next.isEmpty() && dismissed == 0L && !unavailable) null else JSONObject()
            .put("hiddenCount", dismissed).put("restoreToken", plan.generation.toString()).put("offers", rows)
            .put("unavailableOnDesktopCount", if (unavailable) 1 else 0)
    }

    private fun current(token: String): Offer = library.extensionRead {
        handles.values.single { it.token == token && it.generation == sync.version }
    }

    private fun verify(offer: Offer, approval: ExtensionConsentSnapshot, packages: Set<String>? = null): Plan =
        library.extensionRead { db ->
            val plan = checkNotNull(plan(JdbcSyncSql(db)))
            val row = plan.offers.rows.find { it.repoId == approval.repoId }
            check(offer.row == row && if (packages == null)
                approval.verifyFetch(plan.owner, plan.generation, plan.access, row, approval.targetUrl, official.indexUrl, official.publicKey)
            else approval.verify(plan.owner, plan.generation, plan.access, row, approval.targetUrl, packages, official.indexUrl, official.publicKey))
            plan
        }

    /** The signing-key path is still a review of this exact offer, even after leaving the dialog. */
    fun verifyPrefill(token: String, indexUrl: String) {
        val offer = current(token)
        val approval = checkNotNull(offer.snapshot)
        check(offer.row is ExtensionOfferRow.Review && offer.pending != null && approval.targetUrl == indexUrl)
        verify(offer, approval)
    }

    fun review(token: String) {
        val offer = current(token)
        val row = offer.row as ExtensionOfferRow.Review
        val snapshot = checkNotNull(offer.snapshot)
        verify(offer, snapshot)
        val pending = try {
            manager.check(snapshot.targetUrl, snapshot.desktopPublicKey.orEmpty(), row.displayName) { verify(offer, snapshot) }
        } catch (failure: ArtifactHttpError) {
            if (!row.probingSibling || failure.status != 404) throw failure
            library.extensionWrite { db ->
                verify(offer, snapshot)
                db.execute("INSERT OR IGNORE INTO extension_sibling_probes VALUES(?)", row.repoId)
            }
            sync.changed()
            return
        }
        library.extensionRead {
            verify(offer, snapshot)
            offer.pending = pending
        }
        sync.changed()
    }

    fun restore(token: String) {
        library.extensionWrite { db ->
            check(token == sync.version.toString() && plan(JdbcSyncSql(db)) != null)
            db.execute("DELETE FROM local_extension_dismissals WHERE kind LIKE 'dismissed:%'")
        }
        sync.changed(true)
    }

    fun clear() = library.extensionRead { handles = emptyMap() }

    fun dismiss(token: String) {
        library.extensionWrite { db ->
            val offer = current(token)
            val sql = JdbcSyncSql(db)
            val row = offer.row
            check(plan(sql)?.offers?.rows?.contains(row) == true)
            if (row is ExtensionOfferRow.Review) sql.dismiss("repo", row.repoId)
            else {
                // A card listing several packages is one dismissal. Each package remains suppressed individually.
                val group = UUID.randomUUID().toString()
                row.extensions.forEach { sql.dismiss("source", it.sourceId, group) }
            }
        }
        sync.changed(true)
    }

    fun accept(token: String, selected: Set<String>, action: DesktopExtensionSync.Action = sync.Action(selected.size + 1)): List<LocalExtension> {
        val offer = current(token)
        val approval = checkNotNull(offer.snapshot?.forSelection(selected))
        val pending = if (offer.row is ExtensionOfferRow.Review) checkNotNull(offer.pending) else null
        check(selected.isNotEmpty() || pending != null)
        verify(offer, checkNotNull(offer.snapshot))
        val plan = verify(offer, approval, selected)
        val record = if (pending != null) RepositoryRecord(pending.trust, null, pending.catalog, true, false, null, pending.name)
            else checkNotNull(plan.localFor(approval))
        check(manager.compatible(checkNotNull(record.catalog)).map { it.pkg }.containsAll(selected))
        return manager.installSelected(record, pending, selected, action, {
            verify(offer, approval, selected)
            check(record.trust.indexUrl == approval.targetUrl ||
                (SyncRepoUrls.classify(record.trust.indexUrl) as? SyncRepoUrl.Eligible)?.normalizedUrl == approval.targetUrl)
        }, base = approval.targetUrl)
    }
}
