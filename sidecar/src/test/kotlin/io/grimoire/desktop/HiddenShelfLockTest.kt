package io.grimoire.desktop

import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.HiddenLock
import io.grimoire.reading.sync.HiddenLockResult
import io.grimoire.reading.sync.HiddenPin
import io.grimoire.reading.sync.HiddenPinHash
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.RemoteFailure
import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.StampedHiddenLock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEngine
import io.grimoire.reading.sync.SyncIds
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.SyncReport
import io.grimoire.reading.sync.cursorSeq
import io.grimoire.reading.sync.hiddenLockView
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean

/** A PIN as a desktop version before synced PINs stored it. */
internal fun LocalLibrary.storeLegacyHiddenShelfPin(pin: String) = extensionWrite { db ->
    db.prepareStatement("INSERT INTO settings(name,value) VALUES(?,?) ON CONFLICT(name) DO UPDATE SET value=excluded.value").use {
        it.setString(1, HiddenShelfLock.PIN)
        it.setString(2, LegacyDesktopPin.hash(pin))
        it.execute()
    }
}

/**
 * The hidden shelves PIN synced as reading-core's hidden-categories lock: the shared hash, offline checks,
 * the first sign-in, conflicts and relocking, legacy PINs, removal and sign-out, against [FakeSyncService].
 */
class HiddenShelfLockTest {
    @get:Rule val temp = TemporaryFolder()

    private val opened = ArrayList<AutoCloseable>()
    private val phone = "dev_phone0000000000000000000"

    @After fun close() = opened.asReversed().forEach { it.close() }

    /** One computer signed in to [account] of [service]: its library, sync engine and PIN. */
    private inner class Device(
        val service: FakeSyncService,
        val library: LocalLibrary = LocalLibrary(temp.newFolder().toPath()).also { opened += it },
        account: String = "acct_a",
        remote: SyncRemote = service.remote,
    ) {
        val database = DesktopSyncDatabase(library)
        private val mirror = DesktopLibraryMirror(Random(account.hashCode().toLong()))
        val engine = SyncEngine(account, syncDevice("1.0"), SqlSyncStore(database, mirror), remote)
        val lock = HiddenShelfLock(library)
        var requests = 0
        private var prepared = false

        init {
            lock.requestSync = { requests++ }
        }

        fun sync(): SyncReport = runBlocking {
            if (!prepared) {
                database.transaction { mirror.install(it) }
                prepared = true
            }
            engine.sync()
        }

        /** As [DesktopSync]: a sync, then the PIN brought in line with it. Returns whether the session locks. */
        fun syncAndReconcile(): Boolean {
            sync()
            return runBlocking { lock.reconcile() }
        }

        fun pin(): LocalPin = LocalPin.decode(library.hiddenShelfPin())

        fun binding(): String? = library.extensionRead { db ->
            db.prepareStatement("SELECT value FROM settings WHERE name = ?").use {
                it.setString(1, HiddenShelfLock.BINDING)
                it.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
            }
        }

        /** Sets [pin], and lets sync send and answer it as [DesktopSync] would. */
        fun synced(pin: String) {
            runBlocking { lock.create(pin) }
            syncAndReconcile()
            syncAndReconcile()
        }
    }

    private fun hash(pin: String) = HiddenPin.create(pin, Random(pin.hashCode().toLong()))

    @Test fun theSharedVectorIsTheHashThisComputerKeepsAndChecksOffline() {
        val salt = ByteArray(16) { it.toByte() }
        val vector = HiddenPin.hash("2468", salt, 310_000)
        assertEquals(
            HiddenPinHash("pbkdf2-sha256", 310_000, "AAECAwQFBgcICQoLDA0ODw", "PWr8NDWg72tfA6E2UezL_2M2K2tHBpG-5K5iGYNJb5M"),
            vector,
        )
        val text = LocalPin.encode(vector)
        assertEquals("pbkdf2-sha256:310000:AAECAwQFBgcICQoLDA0ODw:PWr8NDWg72tfA6E2UezL_2M2K2tHBpG-5K5iGYNJb5M", text)
        assertEquals(LocalPin.Synced(vector), LocalPin.decode(text))
        // A hash this version cannot check is still a PIN: never taken for none.
        assertTrue(LocalPin.decode("pbkdf2-sha256:99:AAECAwQFBgcICQoLDA0ODw:x") is LocalPin.Legacy)
        assertEquals(LocalPin.None, LocalPin.decode(null))

        val device = Device(FakeSyncService())
        device.library.extensionWrite { db ->
            db.prepareStatement("INSERT INTO settings(name,value) VALUES(?,?)").use {
                it.setString(1, HiddenShelfLock.PIN)
                it.setString(2, text)
                it.execute()
            }
        }
        runBlocking {
            assertTrue(device.lock.verify("2468"))
            assertFalse(device.lock.verify("2469"))
            assertFalse(device.lock.verify("246"))
        }
    }

    @Test fun aPinIsFourToEightDigits() = runBlocking {
        val device = Device(FakeSyncService())
        for (pin in listOf("123", "123456789", "12a4", "١٢٣٤")) {
            assertThrows(IllegalArgumentException::class.java) { runBlocking { device.lock.create(pin) } }
        }
        assertFalse(device.lock.configured())
        device.lock.create("0000")
        assertTrue(device.lock.verify("0000"))
        assertThrows(IllegalStateException::class.java) { runBlocking { device.lock.create("1111") } }
        device.lock.change("87654321")
        assertTrue(device.lock.verify("87654321"))
        assertFalse(device.lock.verify("0000"))
    }

    @Test fun unlockingNeedsNoNetwork() {
        val service = FakeSyncService()
        val device = Device(service)
        device.synced("2468")
        // The service is gone: every request fails, and the PIN still checks.
        val down = object : SyncRemote {
            override suspend fun register(deviceId: String, device: SyncDevice) = throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
                throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse =
                throw SyncRemoteException(RemoteFailure.UNAVAILABLE)
        }
        val offline = Device(service, device.library, remote = down)
        assertThrows(SyncRemoteException::class.java) { offline.sync() }
        runBlocking {
            assertTrue(offline.lock.verify("2468"))
            assertFalse(offline.lock.verify("1357"))
            assertFalse(offline.lock.reconcile())
        }
    }

    @Test fun aPinHereIsSentOnlyOnceAFullPullFindsNoneOnTheAccount() {
        val service = FakeSyncService()
        val device = Device(service)
        // Set before sign-in: nothing to queue into.
        runBlocking { device.lock.create("1357") }
        device.sync()
        assertTrue(service.lockPushes.isEmpty())
        assertFalse(runBlocking { device.lock.reconcile() })
        assertEquals(1, device.requests)
        device.sync()
        val sent = service.lockPushes.single()
        assertEquals(HiddenLock.enabled((device.pin() as LocalPin.Synced).hash), sent.lock)
        assertEquals(sent.lock, service.lock!!.lock)
        // Its own answered lock: bound, not relocked, not sent again.
        assertFalse(runBlocking { device.lock.reconcile() })
        assertEquals("acct_a:${service.lock!!.seq}", device.binding())
        device.syncAndReconcile()
        assertEquals(1, service.lockPushes.size)
        assertEquals(1, device.requests)
    }

    @Test fun aComputerWithoutAPinSendsNothing() {
        val service = FakeSyncService()
        val device = Device(service)
        repeat(3) { assertFalse(device.syncAndReconcile()) }
        assertTrue(service.lockPushes.isEmpty())
        assertNull(service.lock)
        assertEquals(0, device.requests)
    }

    @Test fun aFirstSignInTakesTheAccountsLockOverThePinHere() {
        val service = FakeSyncService()
        val phonePin = hash("2468")
        service.setLock(HiddenLock.enabled(phonePin), Hlc(System.currentTimeMillis() - 60_000, 0, phone))
        val device = Device(service)
        runBlocking { device.lock.create("1357") }
        assertTrue(device.syncAndReconcile())
        assertEquals(LocalPin.Synced(phonePin), device.pin())
        runBlocking {
            assertTrue(device.lock.verify("2468"))
            assertFalse(device.lock.verify("1357"))
        }
        device.syncAndReconcile()
        assertTrue(service.lockPushes.isEmpty())
    }

    @Test fun aFirstSignInWithoutAPinTakesTheAccountsLock() {
        val service = FakeSyncService()
        service.setLock(HiddenLock.enabled(hash("2468")), Hlc(System.currentTimeMillis(), 0, phone))
        val device = Device(service)
        assertFalse(device.lock.configured())
        device.syncAndReconcile()
        assertTrue(device.lock.configured())
        assertTrue(runBlocking { device.lock.verify("2468") })
    }

    @Test fun aNewerLockFromAnotherDeviceIsTakenAndLocksTheSession() {
        val service = FakeSyncService()
        val first = Device(service)
        first.synced("1357")
        val second = Device(service)
        // The other computer's PIN works here: the same hash on every device.
        assertTrue(second.syncAndReconcile())
        assertTrue(runBlocking { second.lock.verify("1357") })
        runBlocking { second.lock.change("2468") }
        assertEquals(1, second.requests)
        assertFalse(second.syncAndReconcile())

        val seq = service.lock!!.seq
        assertTrue(first.syncAndReconcile())
        assertEquals("acct_a:$seq", first.binding())
        runBlocking {
            assertTrue(first.lock.verify("2468"))
            assertFalse(first.lock.verify("1357"))
        }
        // Nothing newer: no relock again.
        assertFalse(first.syncAndReconcile())
    }

    @Test fun aSupersededLockStoresTheWinnerAndTakesIt() {
        val service = FakeSyncService()
        val device = Device(service)
        device.synced("1357")
        val phonePin = hash("9753")
        service.lockAnswer = {
            val winner = service.setLock(HiddenLock.enabled(phonePin), Hlc(it.hlc.wallMillis + 1_000, 0, phone))
            HiddenLockResult.Accepted(EditResult.Outcome.SUPERSEDED, winner)
        }
        runBlocking { device.lock.change("2468") }
        device.sync()
        service.lockAnswer = { null }
        assertEquals(service.lock, runBlocking { device.database.transaction { db -> view(db) } }?.record)
        assertTrue(runBlocking { device.lock.reconcile() })
        assertEquals(LocalPin.Synced(phonePin), device.pin())
        runBlocking { assertFalse(device.lock.verify("2468")) }
    }

    @Test fun aLockTooFarAheadIsStampedAgainAndSent() {
        val service = FakeSyncService()
        var refused = false
        service.lockAnswer = {
            if (refused) null else {
                refused = true
                HiddenLockResult.Rejected(Rejection.CLOCK_AHEAD, System.currentTimeMillis())
            }
        }
        val device = Device(service)
        device.synced("1357")
        assertEquals(2, service.lockPushes.size)
        assertEquals((device.pin() as LocalPin.Synced).hash, service.lock!!.pin)
    }

    @Test fun theCursorMovesPastAChangeOfTheLockAlone() {
        val service = FakeSyncService()
        val device = Device(service)
        device.syncAndReconcile()
        val before = cursor(device)
        val record = service.setLock(HiddenLock.enabled(hash("2468")), Hlc(System.currentTimeMillis(), 0, phone))
        val report = device.sync()
        assertEquals(0, report.pulled)
        assertEquals(record, report.hiddenLock)
        assertEquals(record.seq, cursor(device))
        assertTrue(cursor(device)!! > (before ?: 0))
        assertTrue(runBlocking { device.lock.reconcile() })
    }

    @Test fun aLockOnALaterPageOfAPullIsTaken() {
        val service = FakeSyncService()
        val stamp = Hlc(System.currentTimeMillis(), 0, phone)
        service.insert(SyncRecord.Category(SyncIds.newCategoryId(Random(1)), "One", 1, false, 0, stamp))
        val record = service.setLock(HiddenLock.enabled(hash("2468")), stamp)
        service.insert(SyncRecord.Category(SyncIds.newCategoryId(Random(2)), "Two", 2, true, 0, stamp))
        // One change a page: the lock comes on the second.
        val paged = object : SyncRemote by service.remote {
            override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>, hiddenLock: StampedHiddenLock?) =
                service.remote.push(deviceId, clientToken, edits, hiddenLock)
            override suspend fun pull(deviceId: String, cursor: String?, limit: Int) = service.remote.pull(deviceId, cursor, 1)
        }
        val device = Device(service, remote = paged)
        val report = device.sync()
        assertEquals(2, report.pulled)
        assertEquals(record, report.hiddenLock)
        assertTrue(runBlocking { device.lock.reconcile() })
        assertTrue(runBlocking { device.lock.verify("2468") })
        // The hidden shelf came with it, and stays hidden.
        assertTrue(device.library.categories().single { it.name == "Two" }.isHidden)
    }

    @Test fun removingThePinSendsItOffAndKeepsHiddenShelvesHidden() {
        val service = FakeSyncService()
        val device = Device(service)
        device.synced("1357")
        val shelf = device.library.createCategory("Secret").last().id
        device.library.setCategoryHidden(shelf, true)
        device.syncAndReconcile()

        runBlocking { device.lock.remove() }
        assertNull(device.library.hiddenShelfPin())
        assertEquals(2, device.requests)
        device.syncAndReconcile()
        assertEquals(HiddenLock.DISABLED, service.lockPushes.last().lock)
        assertEquals(HiddenLock.DISABLED, service.lock!!.lock)
        assertTrue(device.library.categories().single { it.id == shelf }.isHidden)
        assertTrue(service.live().values.filterIsInstance<SyncRecord.Category>().single { it.name == "Secret" }.hidden)

        // Another computer takes the removal, and its hidden shelf stays hidden too.
        val other = Device(service)
        other.syncAndReconcile()
        assertFalse(other.lock.configured())
        assertTrue(other.library.categories().single { it.name == "Secret" }.isHidden)
    }

    @Test fun removingAPinTheAccountNeverHadSendsNothing() {
        val service = FakeSyncService()
        val device = Device(service)
        runBlocking { device.lock.create("1357") }
        device.sync()
        runBlocking { device.lock.remove() }
        device.syncAndReconcile()
        assertTrue(service.lockPushes.isEmpty())
        assertNull(service.lock)
    }

    @Test fun aLegacyPinStillUnlocksAndIsRehashedForSync() {
        val service = FakeSyncService()
        val device = Device(service)
        device.library.storeLegacyHiddenShelfPin("123456")
        // An old PIN cannot be sent until it is re-hashed.
        device.syncAndReconcile()
        assertTrue(service.lockPushes.isEmpty())
        runBlocking {
            assertFalse(device.lock.verify("654321"))
            assertTrue(device.pin() is LocalPin.Legacy)
            assertTrue(device.lock.verify("123456"))
        }
        val upgraded = device.pin() as LocalPin.Synced
        assertEquals(HiddenPin.ITERATIONS, upgraded.hash.iterations)
        assertEquals(1, device.requests)
        device.syncAndReconcile()
        assertEquals(upgraded.hash, service.lock!!.pin)
        runBlocking {
            assertTrue(device.lock.verify("123456"))
            assertFalse(device.lock.verify("654321"))
        }
    }

    @Test fun aLegacyPinLongerThanSyncTakesKeepsWorkingHere() = runBlocking {
        val device = Device(FakeSyncService())
        device.library.storeLegacyHiddenShelfPin("1234567890")
        assertTrue(device.lock.verify("1234567890"))
        assertTrue(device.pin() is LocalPin.Legacy)
        assertEquals(0, device.requests)
    }

    @Test fun aLockSyncBroughtWinsOverALegacyPin() {
        val service = FakeSyncService()
        service.setLock(HiddenLock.enabled(hash("2468")), Hlc(System.currentTimeMillis(), 0, phone))
        val device = Device(service)
        device.library.storeLegacyHiddenShelfPin("123456")
        device.sync()
        runBlocking {
            // The account's lock is taken first, and the old PIN no longer unlocks.
            assertFalse(device.lock.verify("123456"))
            assertTrue(device.lock.verify("2468"))
        }
        assertTrue(service.lockPushes.isEmpty())
    }

    @Test fun signingOutKeepsThePinAndForgetsWhichLockItAgreedWith() {
        val service = FakeSyncService()
        val device = Device(service)
        device.synced("1357")
        assertNotNull(device.binding())
        runBlocking { device.database.transaction { LibraryAccount(it).leave() } }
        assertNull(device.binding())
        assertTrue(runBlocking { device.lock.verify("1357") })
        // Signed out, a change stays here: nothing is queued, and no sync is asked for.
        val requests = device.requests
        runBlocking { device.lock.change("2468") }
        assertEquals(requests, device.requests)
        assertNull(runBlocking { device.database.transaction { db -> view(db) } })
        // A device identity is bound to its engine for its lifetime. Sign in afresh.
        Device(service, device.library).sync()
        assertEquals(1, service.lockPushes.size)
    }

    @Test fun removingAPinStillOnItsWayReplacesIt() {
        val service = FakeSyncService()
        val device = Device(service)
        device.sync()
        runBlocking {
            device.lock.create("1357")
            device.lock.remove()
        }
        assertEquals(HiddenLock.DISABLED, runBlocking { device.database.transaction { db -> view(db) } }!!.pending!!.lock)
        device.syncAndReconcile()
        device.syncAndReconcile()
        assertEquals(LocalPin.None, device.pin())
        assertEquals(listOf(HiddenLock.DISABLED), service.lockPushes.map { it.lock })
        assertTrue(service.lock?.enabled != true)
    }

    @Test fun aRefusedLockIsNotSentAgainAndANewPinReplacesIt() {
        val service = FakeSyncService()
        var refuse = true
        service.lockAnswer = { if (refuse) HiddenLockResult.Rejected(Rejection.QUOTA_EXCEEDED) else null }
        val device = Device(service)
        device.synced("1357")
        assertEquals(1, service.lockPushes.size)
        assertEquals(Rejection.QUOTA_EXCEEDED, runBlocking { device.database.transaction { db -> view(db) } }!!.pending!!.rejection)
        // Set aside: the same lock is not queued again by itself.
        repeat(2) { device.syncAndReconcile() }
        assertEquals(1, service.lockPushes.size)
        assertNull(service.lock)

        refuse = false
        runBlocking { device.lock.change("2468") }
        device.syncAndReconcile()
        assertEquals(2, service.lockPushes.size)
        assertEquals((device.pin() as LocalPin.Synced).hash, service.lock!!.pin)
        assertNull(runBlocking { device.database.transaction { db -> view(db) } }!!.pending)
    }

    @Test fun anotherDevicesLockDropsARefusedOne() {
        val service = FakeSyncService()
        service.lockAnswer = { HiddenLockResult.Rejected(Rejection.QUOTA_EXCEEDED) }
        val device = Device(service)
        device.synced("1357")
        service.lockAnswer = { null }
        service.setLock(HiddenLock.enabled(hash("2468")), Hlc(System.currentTimeMillis(), 0, phone))
        assertTrue(device.syncAndReconcile())
        assertNull(runBlocking { device.database.transaction { db -> view(db) } }!!.pending)
        assertTrue(runBlocking { device.lock.verify("2468") })
        device.syncAndReconcile()
        assertEquals(1, service.lockPushes.size)
    }

    @Test fun anotherAccountStartsFromItsOwnLock() {
        val first = FakeSyncService()
        val device = Device(first)
        device.synced("1357")
        val second = FakeSyncService()
        second.setLock(HiddenLock.enabled(hash("2468")), Hlc(System.currentTimeMillis() - 3_600_000, 0, phone))
        runBlocking { device.database.transaction { LibraryAccount(it).claim("acct_b") } }
        val switched = Device(second, device.library, account = "acct_b")
        // Even an older lock: this computer's PIN never agreed with that account.
        assertTrue(switched.syncAndReconcile())
        assertTrue(runBlocking { switched.lock.verify("2468") })
        assertTrue(second.lockPushes.isEmpty())
        assertEquals("acct_b:${second.lock!!.seq}", switched.binding())
    }

    @Test fun biometricUnlockFollowsThePinAndGoesWithIt() = runBlocking {
        val device = Device(FakeSyncService())
        device.library.storeLegacyHiddenShelfPin("123456")
        val gate = ShelfVerification(temp.newFolder().toPath().resolve("biometric"), device.library::hiddenShelfPin)
        device.lock.pinChanged = gate::rebind
        gate.configure(enabled = true, unlocked = true)
        assertTrue(device.lock.verify("123456"))
        assertTrue(device.pin() is LocalPin.Synced)
        assertTrue(gate.enabled())
        device.lock.change("2468")
        assertTrue(gate.enabled())
        device.lock.remove()
        assertFalse(gate.enabled())
        device.lock.create("1357")
        assertFalse(gate.enabled())
    }

    @Test fun theFakeServiceRefusesWhatTheServiceRefuses() = runBlocking {
        val service = FakeSyncService()
        val remote = service.remote
        remote.register("dev_a", syncDevice("1.0"))
        val stamp = Hlc(System.currentTimeMillis(), 0, "dev_a")
        val broken = StampedHiddenLock(HiddenLock(true, null), stamp)
        val failure = assertThrows(SyncRemoteException::class.java) { runBlocking { remote.push("dev_a", "t1", emptyList(), broken) } }
        assertEquals(RemoteFailure.INVALID, failure.failure)
        val good = StampedHiddenLock(HiddenLock.enabled(hash("2468")), stamp)
        val answer = remote.push("dev_a", "t2", emptyList(), good).hiddenLock as HiddenLockResult.Accepted
        assertEquals(EditResult.Outcome.APPLIED, answer.outcome)
        // The same token with another lock.
        val mismatch = assertThrows(SyncRemoteException::class.java) {
            runBlocking { remote.push("dev_a", "t2", emptyList(), StampedHiddenLock(HiddenLock.DISABLED, stamp)) }
        }
        assertEquals(RemoteFailure.TOKEN_MISMATCH, mismatch.failure)
        // The same lock again, and an older one.
        assertEquals(answer, remote.push("dev_a", "t2", emptyList(), good).hiddenLock)
        val older = StampedHiddenLock(HiddenLock.DISABLED, Hlc(stamp.wallMillis - 1, 0, "dev_a"))
        assertEquals(EditResult.Outcome.SUPERSEDED, (remote.push("dev_a", "t3", emptyList(), older).hiddenLock as HiddenLockResult.Accepted).outcome)
        val ahead = StampedHiddenLock(HiddenLock.DISABLED, Hlc(System.currentTimeMillis() + Hlc.MAX_AHEAD_MILLIS + 60_000, 0, "dev_a"))
        assertEquals(Rejection.CLOCK_AHEAD, (remote.push("dev_a", "t4", emptyList(), ahead).hiddenLock as HiddenLockResult.Rejected).reason)
        // A pull carries the lock only after the cursor.
        val all = remote.pull("dev_a", null, 100)
        assertEquals(answer.record, all.hiddenLock)
        assertNull(remote.pull("dev_a", all.cursor, 100).hiddenLock)
    }

    @Test fun removingThePinInTheAppLocksTheShelvesAndKeepsThemHidden() = runBlocking {
        val library = LocalLibrary(temp.newFolder().toPath()).also { opened += it }
        val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(false))
        try {
            val shelf = library.createCategory("Secret").last().id
            model.unlockHiddenShelves("1234", create = true, categoryId = shelf, categoryHidden = true)
            withTimeout(10_000) { model.state.first { !it.busy && it.hiddenShelvesUnlocked } }
            assertTrue(library.categories().single { it.id == shelf }.isHidden)

            model.changeHiddenShelfPin("24680")
            withTimeout(10_000) { model.state.first { !it.busy } }
            assertTrue(model.hiddenLock.verify("24680"))

            model.removeHiddenShelfPin()
            val locked = withTimeout(10_000) { model.state.first { !it.busy && !it.hiddenShelvesUnlocked } }
            assertFalse(locked.hiddenShelfPinConfigured)
            assertTrue(library.categories().single { it.id == shelf }.isHidden)
            val shown = model.clientState()
            assertTrue(shown.hasHiddenShelves)
            assertTrue(shown.categories.none { it.id == shelf })

            // Locked: neither a change nor a removal goes through.
            model.unlockHiddenShelves("1357", create = true)
            withTimeout(10_000) { model.state.first { !it.busy && it.hiddenShelvesUnlocked } }
            model.lockHiddenShelves()
            withTimeout(10_000) { model.state.first { !it.busy && !it.hiddenShelvesUnlocked } }
            model.removeHiddenShelfPin()
            withTimeout(10_000) { model.state.first { !it.busy && it.error != null } }
            assertTrue(model.hiddenLock.verify("1357"))
        } finally {
            model.close()
        }
    }

    @Test fun anotherDevicesLockLocksAnUnlockedSessionAtOnce() = runBlocking {
        val service = FakeSyncService()
        val device = Device(service)
        val model = desktopReaderModel(device.library, "1.6.0", AtomicBoolean(false))
        try {
            device.sync()
            model.unlockHiddenShelves("1357", create = true)
            withTimeout(10_000) { model.state.first { !it.busy && it.hiddenShelvesUnlocked } }
            model.hiddenPinSynced(model.hiddenLock.reconcile())
            device.sync()
            // This computer's own lock, answered: still unlocked.
            model.hiddenPinSynced(model.hiddenLock.reconcile())
            assertTrue(model.state.value.hiddenShelvesUnlocked)

            service.setLock(HiddenLock.enabled(hash("2468")), Hlc(System.currentTimeMillis() + 1_000, 0, phone))
            device.sync()
            model.hiddenPinSynced(model.hiddenLock.reconcile())
            assertFalse(model.state.value.hiddenShelvesUnlocked)
            assertTrue(model.state.value.hiddenShelfPinConfigured)
            assertTrue(model.hiddenLock.verify("2468"))

            // A relock while an unlock checks the old PIN: the unlock does not go through.
            model.hiddenPinSynced(relock = true)
            model.unlockHiddenShelves("2468", create = false)
            withTimeout(10_000) { model.state.first { !it.busy && it.hiddenShelvesUnlocked } }
            model.lockHiddenShelves()
            withTimeout(10_000) { model.state.first { !it.busy && !it.hiddenShelvesUnlocked } }
            Unit
        } finally {
            model.close()
        }
    }

    @Test fun anUnlockRacingARelockIsRefused() = runBlocking {
        val library = LocalLibrary(temp.newFolder().toPath()).also { opened += it }
        val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(false))
        try {
            model.unlockHiddenShelves("1357", create = true)
            withTimeout(10_000) { model.state.first { !it.busy && it.hiddenShelvesUnlocked } }
            model.lockHiddenShelves()
            withTimeout(10_000) { model.state.first { !it.busy && !it.hiddenShelvesUnlocked } }
            // The relock lands while the PIN is being checked (PBKDF2 takes a while).
            model.unlockHiddenShelves("1357", create = false)
            model.hiddenPinSynced(relock = true)
            val after = withTimeout(10_000) { model.state.first { !it.busy } }
            assertFalse(after.hiddenShelvesUnlocked)
            assertNotNull(after.error)
        } finally {
            model.close()
        }
    }

    @Test fun legacyPinReportsNotSyncedUntilUpgradedOrCreatedInSyncedFormat() = runBlocking {
        val library = LocalLibrary(temp.newFolder().toPath()).also { opened += it }
        library.storeLegacyHiddenShelfPin("123456789")
        val model = desktopReaderModel(library, "1.6.0", AtomicBoolean(false))
        try {
            assertTrue(model.state.value.hiddenShelfPinConfigured)
            assertFalse(model.state.value.hiddenShelfPinSynced)
            // Unlocking a 9-digit legacy PIN keeps it legacy (not synced).
            model.unlockHiddenShelves("123456789", create = false)
            val unlocked = withTimeout(10_000) { model.state.first { !it.busy && it.hiddenShelvesUnlocked } }
            assertFalse(unlocked.hiddenShelfPinSynced)
            // Changing to a 4–8 digit PIN upgrades it to the synced format.
            model.changeHiddenShelfPin("2468")
            val changed = withTimeout(10_000) { model.state.first { !it.busy && it.hiddenShelfPinSynced } }
            assertTrue(changed.hiddenShelfPinConfigured)
            assertTrue(changed.hiddenShelfPinSynced)
            assertTrue(changed.toJson { false }.getBoolean("hiddenShelfPinSynced"))
        } finally {
            model.close()
        }
    }

    private suspend fun view(db: io.grimoire.reading.sync.SyncSql) = SqlSyncStore(object : io.grimoire.reading.sync.SyncSqlDatabase {
        override suspend fun <T> transaction(block: suspend (io.grimoire.reading.sync.SyncSql) -> T): T = block(db)
    }).transaction { hiddenLockView() }

    private fun cursor(device: Device): Long? = cursorSeq(
        device.library.extensionRead { db ->
            db.createStatement().use { it.executeQuery("SELECT cursor FROM sync_state WHERE id = 1").use { rows -> if (rows.next()) rows.getString(1) else null } }
        },
    )
}
