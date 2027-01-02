package io.grimoire.desktop

import io.grimoire.reading.sync.HiddenLock
import io.grimoire.reading.sync.HiddenLockRecord
import io.grimoire.reading.sync.HiddenPin
import io.grimoire.reading.sync.HiddenPinHash
import io.grimoire.reading.sync.MonotonicAnchor
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncTransaction
import io.grimoire.reading.sync.hiddenLockView
import io.grimoire.reading.sync.queueHiddenLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Random
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * The hidden shelves PIN as it is kept on this computer, in the `hidden_shelf_pin` setting.
 *
 * - [Synced]: reading-core's [HiddenPinHash], written `algorithm:iterations:salt:verifier` as sync
 *   stores it. Every PIN set from this version on is one of these.
 * - [Legacy]: what versions before synced PINs wrote, `salt:key` in standard base64 (PBKDF2-HMAC-SHA256
 *   over the bare PIN, 600,000 rounds, 6 to 12 digits). It still unlocks, and becomes [Synced] at its
 *   next unlock when the PIN is one sync takes (4 to 8 digits).
 */
internal sealed interface LocalPin {
    /** The setting's text, or null for none. */
    val text: String?

    /** This PIN as the account's lock; null for a legacy one, which cannot be sent. */
    val lock: HiddenLock?

    fun matches(record: HiddenLockRecord): Boolean

    data object None : LocalPin {
        override val text: String? get() = null
        override val lock get() = HiddenLock.DISABLED
        override fun matches(record: HiddenLockRecord) = !record.enabled
    }

    data class Synced(val hash: HiddenPinHash) : LocalPin {
        override val text get() = encode(hash)
        override val lock get() = HiddenLock.enabled(hash)
        override fun matches(record: HiddenLockRecord) = record.enabled && record.pin == hash
        fun verify(pin: String) = HiddenPin.verify(pin, hash)
    }

    data class Legacy(override val text: String) : LocalPin {
        override val lock: HiddenLock? get() = null
        override fun matches(record: HiddenLockRecord) = false
        fun verify(pin: String) = LegacyDesktopPin.matches(pin, text)
    }

    companion object {
        fun encode(hash: HiddenPinHash): String = "${hash.algorithm}:${hash.iterations}:${hash.salt}:${hash.verifier}"

        /** What [text] holds. Something this version cannot check a PIN against is still a PIN: it is never taken as none. */
        fun decode(text: String?): LocalPin {
            if (text.isNullOrEmpty()) return None
            val parts = text.split(':')
            if (parts.size == 4) {
                val hash = HiddenPinHash(parts[0], parts[1].toIntOrNull() ?: -1, parts[2], parts[3])
                if (hash.isValid) return Synced(hash)
            }
            return Legacy(text)
        }
    }
}

/** The PIN hash of desktop versions before synced PINs. Only checked now: nothing writes it. */
internal object LegacyDesktopPin {
    private const val ROUNDS = 600_000
    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()

    fun isValid(pin: String): Boolean = pin.length in 6..12 && pin.all { it in '0'..'9' }

    /** Only for tests: a PIN as an older version stored it. */
    fun hash(pin: String, random: Random = SecureRandom()): String {
        require(isValid(pin))
        val salt = ByteArray(16).also(random::nextBytes)
        return "${encoder.encodeToString(salt)}:${encoder.encodeToString(derive(pin, salt))}"
    }

    fun matches(pin: String, record: String): Boolean {
        if (!isValid(pin)) return false
        val parts = record.split(':', limit = 2)
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) return false
        return runCatching {
            MessageDigest.isEqual(decoder.decode(parts[1]), derive(pin, decoder.decode(parts[0])))
        }.getOrDefault(false)
    }

    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ROUNDS, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }
}

/**
 * The hidden shelves PIN, synced with the account as reading-core's hidden-categories lock: one PIN for
 * every device, the newest one set winning. It works offline: a PIN is always checked against the hash
 * kept here. Whether the shelves are unlocked, and whether biometrics unlock them, stay on this computer
 * ([ReaderModel], [ShelfVerification]). Removing the PIN keeps hidden shelves hidden. There is no
 * lockout after wrong PINs.
 *
 * The PIN here and sync's tables share the library's database, so a change here and the lock it queues
 * are written in one transaction. [reconcile] compares them after every sync, as Android's
 * `HiddenCategoriesAuthManager` does:
 * - A PIN set or removed here is queued with it, stamped above any lock sync holds. While it is on its
 *   way, nothing is taken. A lock the service refused and set aside blocks nothing.
 * - Sync holds another device's lock, newer than the one the PIN here last agreed with: it is taken, and
 *   an unlocked session locks.
 * - Otherwise a PIN here that differs from sync's is sent. With no lock in sync, a PIN is sent only once
 *   a pull of every record has ended without one: a first sign-in takes the account's lock over this
 *   computer's. A computer without a PIN sends nothing; a lock that is off goes only when a PIN is removed.
 */
internal class HiddenShelfLock(
    private val library: LocalLibrary,
    private val database: SyncSqlDatabase = DesktopSyncDatabase(library),
    private val clock: SyncClock = SyncClock.SYSTEM,
    private val random: Random = SecureRandom(),
    /** Display name of an extension source by 64-bit source id, for [DesktopLibraryMirror]. */
    private val sourceName: (Long) -> String? = { null },
    /** A failure to bring the PIN in line with sync, by name only. The next sync tries again. */
    private val report: (Exception) -> Unit = {
        System.getLogger("HiddenShelves").log(System.Logger.Level.WARNING, "Hidden shelf PIN sync failed (${it.javaClass.simpleName})")
    },
) {
    private val mutex = Mutex()

    /** Monotonic anchor of the running sync engine, if any. Set by [DesktopSync]. */
    @Volatile var anchor: () -> MonotonicAnchor? = { null }

    /** Called after a transaction when mirror collection wrote synced state to the library. Set by [DesktopSync]. */
    @Volatile var onLibraryWritten: suspend () -> Unit = {}

    /** Asks for a sync soon, once a lock is queued. Set by [DesktopSync]. */
    @Volatile var requestSync: () -> Unit = {}

    /** The PIN here changed from the first text to the second (null: none). [ShelfVerification] follows it. */
    @Volatile var pinChanged: (String?, String?) -> Unit = { _, _ -> }

    fun configured(): Boolean = library.hiddenShelfPin() != null

    /** True when the configured local PIN is in the synced format (not a legacy local-only or 9–12 digit PIN). */
    fun isSyncedFormat(): Boolean = LocalPin.decode(library.hiddenShelfPin()) is LocalPin.Synced

    /** Sets the first PIN, 4 to 8 digits. Throws when there already is one. */
    suspend fun create(pin: String) {
        val hash = derive { HiddenPin.create(pin, random) }
        change(HiddenLock.enabled(hash)) { check(it is LocalPin.None) { "A hidden category PIN already exists" } }
    }

    /** Replaces the PIN with a new one of 4 to 8 digits, here and on the account's other devices. */
    suspend fun change(pin: String) {
        val hash = derive { HiddenPin.create(pin, random) }
        change(HiddenLock.enabled(hash)) { check(it !is LocalPin.None) { "Set a PIN for hidden categories first" } }
    }

    /**
     * Removes the PIN here and on the account's other devices. Hidden shelves stay hidden: they show
     * again once a new PIN unlocks them.
     */
    suspend fun remove() = change(HiddenLock.DISABLED) {}

    /**
     * Whether [pin] is the PIN, checked against the hash here: no network. A legacy PIN that matches is
     * re-hashed for sync when it can be one; a lock sync brought before it wins over it.
     */
    suspend fun verify(pin: String): Boolean {
        val legacy = when (val local = LocalPin.decode(library.hiddenShelfPin())) {
            is LocalPin.Synced -> return derive { local.verify(pin) }
            is LocalPin.Legacy -> local
            LocalPin.None -> return false
        }
        if (!derive { legacy.verify(pin) }) return false
        // A 9 to 12 digit PIN cannot be synced: it keeps working here as it is.
        if (!HiddenPin.isValidPin(pin)) return true
        reconcile()
        val hash = derive { HiddenPin.create(pin, random) }
        val upgraded = mutex.withLock {
            transactionOutcome {
                // Still the PIN just checked, unless a lock sync brought replaced it meanwhile.
                if (local() != legacy) return@transactionOutcome Outcome(before = legacy.text)
                save(LocalPin.Synced(hash))
                reconcileHere(legacy.text)
            }
        }
        upgraded.after()
        return when (val after = LocalPin.decode(library.hiddenShelfPin())) {
            is LocalPin.Synced -> derive { after.verify(pin) }
            is LocalPin.Legacy -> derive { after.verify(pin) }
            LocalPin.None -> false
        }
    }

    /**
     * Brings the PIN here and sync's lock in line; see the class. Returns whether an unlocked session
     * must lock: another device's lock was taken. A failure is reported, and the PIN here keeps working.
     */
    suspend fun reconcile(): Boolean = try {
        mutex.withLock { transactionOutcome { reconcileHere(local().text) } }.also { it.after() }.relock
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        report(failure)
        false
    }

    private class Outcome(
        val before: String?,
        val after: String? = before,
        val relock: Boolean = false,
        val queued: Boolean = false,
        val written: Boolean = false,
    ) {
        fun withWritten(): Outcome = if (written) this else Outcome(before, after, relock, queued, written = true)
    }

    private suspend fun Outcome.after() {
        if (before != after) pinChanged(before, after)
        if (written) onLibraryWritten()
        if (queued) requestSync()
    }

    /**
     * Queues [lock] when there is something to tell, and saves it here, in one transaction: a lock
     * another device set earlier, stored but not yet taken here, cannot replace it. Not queued when sync
     * is off, when the account has no lock and none is on its way (a removal), or before the first full
     * pull has ended (a PIN, which then waits for that pull as at sign-in).
     */
    private suspend fun change(lock: HiddenLock, allowed: (LocalPin) -> Unit) {
        val outcome = mutex.withLock {
            transactionOutcome {
                val before = local()
                allowed(before)
                val view = sync.hiddenLockView()
                val active = view?.pending?.takeIf { it.rejection == null }
                val record = view?.record
                val send = when {
                    view == null -> false
                    active != null -> true
                    record != null -> !(record.enabled == lock.enabled && record.pin == lock.pin)
                    !lock.enabled -> false
                    else -> !view.fullResync
                }
                if (send) sync.queueHiddenLock(lock, clock, anchor())
                save(lock.pin?.let { LocalPin.Synced(it) } ?: LocalPin.None)
                // Binds the account's lock when it is this one, and drops a refused lock this one replaces.
                if (send) Outcome(before.text, local().text, queued = true) else reconcileHere(before.text)
            }
        }
        outcome.after()
    }

    private suspend fun Here.reconcileHere(before: String?): Outcome {
        val view = sync.hiddenLockView()
        val local = local()
        if (view == null) {
            // Not syncing: the next account starts from its own lock.
            setting(BINDING, null)
            return Outcome(before, local.text)
        }
        val active = view.pending?.takeIf { it.rejection == null }
        val setAside = view.pending?.takeIf { it.rejection != null }
        if (active != null) {
            // This device's lock is on its way, written here with it: the service's answer says whose won.
            if (local.lock != active.lock) save(active.lock)
            return Outcome(before, local().text)
        }
        val record = view.record
        val agreed = binding()?.takeIf { it.first == view.account }?.second ?: 0L
        if (record != null && record.seq > agreed) {
            val own = record.hlc.deviceId == view.deviceId
            // Taken before the binding says the PIN agrees, so a failure in between takes it again
            // rather than sending the old PIN here over the account's newer lock.
            if (!local.matches(record)) save(record.lock)
            setting(BINDING, "${view.account}:${record.seq}")
            if (setAside != null && (!own || setAside.lock != record.lock)) sync.savePendingHiddenLock(null)
            // Another device's newer lock locks the session; this device's own answered one does not.
            return Outcome(before, local().text, relock = !own)
        }
        val wanted = when {
            record == null -> (local as? LocalPin.Synced)?.takeIf { !view.fullResync }?.lock
            local.matches(record) -> null
            local is LocalPin.Synced -> local.lock
            local is LocalPin.None -> HiddenLock.DISABLED
            // A legacy PIN goes once it is re-hashed, at its next unlock.
            else -> null
        }
        return when {
            // Refused once already: it waits for a retry, not for the same lock again.
            wanted != null && wanted == setAside?.lock -> Outcome(before, local.text)
            wanted != null -> {
                sync.queueHiddenLock(wanted, clock, anchor())
                Outcome(before, local.text, queued = true)
            }
            else -> {
                if (setAside != null && setAside.lock != local.lock) sync.savePendingHiddenLock(null)
                Outcome(before, local.text)
            }
        }
    }

    /** A transaction on the library's database, with sync's store in it. */
    private class Here(val sql: SyncSql, val sync: SyncTransaction) {
        fun local(): LocalPin = LocalPin.decode(setting(PIN))

        fun save(pin: LocalPin) = setting(PIN, pin.text)

        fun save(lock: HiddenLock) = save(lock.pin?.let { LocalPin.Synced(it) } ?: LocalPin.None)

        fun binding(): Pair<String, Long>? {
            val text = setting(BINDING) ?: return null
            val at = text.lastIndexOf(':').takeIf { it > 0 } ?: return null
            return text.substring(0, at) to (text.substring(at + 1).toLongOrNull() ?: return null)
        }

        fun setting(name: String): String? =
            sql.query("SELECT value FROM settings WHERE name = ?", listOf(name)) { it.text(0) }.firstOrNull()

        fun setting(name: String, value: String?) {
            if (value == null) sql.execute("DELETE FROM settings WHERE name = ?", listOf(name))
            else sql.execute(
                "INSERT INTO settings (name, value) VALUES (?, ?) ON CONFLICT(name) DO UPDATE SET value = excluded.value",
                listOf(name, value),
            )
        }
    }

    private suspend fun transactionOutcome(block: suspend Here.() -> Outcome): Outcome {
        // Collect earlier library changes before queuing a lock advances lastQueued.
        // Otherwise an older opening, read/unread mark or reading place takes the PIN's
        // later time and can overrule newer reading on another device.
        val mirror = DesktopLibraryMirror(
            random = random,
            clock = clock,
            anchor = { anchor() },
            sourceName = sourceName,
            reconcileOnCollect = false,
            releaseHeldOnCollect = false,
        )
        val outcome = SqlSyncStore(database, mirror).transactionWithSql { sql, sync ->
            Here(sql, sync).block()
        }
        return if (mirror.takeWritten()) outcome.withWritten() else outcome
    }

    private suspend fun <T> derive(work: () -> T): T = withContext(Dispatchers.Default) { work() }

    companion object {
        const val PIN = "hidden_shelf_pin"

        /**
         * Which synced lock the PIN here last agreed with: "account:seq". Never synced or backed up: it tells
         * this computer's own changes from the ones sync brought. Signing out forgets it ([LibraryAccount.leave]).
         */
        const val BINDING = "hidden_shelf_pin_synced"
    }
}
