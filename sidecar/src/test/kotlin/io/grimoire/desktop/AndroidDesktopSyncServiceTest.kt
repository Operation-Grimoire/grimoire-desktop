package io.grimoire.desktop

import io.grimoire.reading.sync.SyncSession
import io.grimoire.reading.sync.HttpSyncRemote
import io.grimoire.reading.sync.SyncRemote
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import java.util.Random

/**
 * [AndroidDesktopConvergence] through the sync service itself. The desktop install is the app's
 * [DesktopSyncClient], with its HTTP client; the Android install reaches the service with
 * reading-core's HTTP remote over OkHttp, as the Android app does. Both are signed in to the one
 * account the service's local build has.
 *
 * Runs only where `GRIMOIRE_SYNC_SERVICE` names the service's local build; see README, "Sync".
 */
class AndroidDesktopSyncServiceTest : AndroidDesktopConvergence() {
    private var service: LocalSyncService? = null
    private val http = OkHttpClient()

    @Before fun start() {
        assumeTrue("GRIMOIRE_SYNC_SERVICE names no service binary", LocalSyncService.binary != null)
        service = LocalSyncService.start()
    }

    @After fun stop() {
        service?.close()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private val session = object : SyncSession {
        override val accountId = "owner"
        override val endpoint get() = checkNotNull(service).endpoint
        override suspend fun idToken(forceRefresh: Boolean) = checkNotNull(service).token
    }

    override fun desktopClient(library: LocalLibrary, random: Random): SyncClient =
        DesktopSyncClient(library, session, syncDevice("1.0"), { true })

    override fun androidRemote(): SyncRemote {
        val running = checkNotNull(service)
        return HttpSyncRemote(running.endpoint, { running.token }, OkHttpSyncTransport(http))
    }
}
