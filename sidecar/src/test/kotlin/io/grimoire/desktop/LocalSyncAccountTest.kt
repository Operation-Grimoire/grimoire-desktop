package io.grimoire.desktop

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class LocalSyncAccountTest {
    @get:Rule val temp = TemporaryFolder()

    private val token = "tok-${"x".repeat(40)}"

    private fun tokenFile(text: String = "$token\n"): Path = temp.newFile().toPath().also { Files.writeString(it, text) }

    private fun env(endpoint: String?, file: Path? = tokenFile()) = buildMap {
        endpoint?.let { put(LocalSyncAccount.ENDPOINT, it) }
        file?.let { put(LocalSyncAccount.TOKEN_FILE, it.toString()) }
    }

    private fun refused(environment: Map<String, String>): String {
        try {
            LocalSyncAccount.from(environment)
        } catch (refused: IllegalArgumentException) {
            val message = refused.message.orEmpty()
            assertTrue(message, token !in message)
            return message
        }
        fail("Accepted $environment")
        error("unreachable")
    }

    @Test fun withoutAnEndpointNobodyIsSignedIn() {
        assertSame(NoSyncAccount, LocalSyncAccount.from(emptyMap()))
        assertSame(NoSyncAccount, LocalSyncAccount.from(env(null)))
        assertSame(NoSyncAccount, LocalSyncAccount.from(env("  ")))
        assertNull(NoSyncAccount.session.value)
    }

    @Test fun theDaemonFallsBackToNoAccountAndSaysWhyWithoutTheToken() {
        val said = ArrayList<String>()
        assertSame(NoSyncAccount, syncAccounts(emptyMap(), said::add))
        assertEquals(emptyList<String>(), said)

        assertSame(NoSyncAccount, syncAccounts(env("http://sync.example.com"), said::add))
        assertEquals(1, said.size)
        assertTrue(said.single(), said.single().startsWith("Local sync is off: "))

        said.clear()
        val accounts = syncAccounts(env("http://127.0.0.1:8080/"), said::add)
        assertTrue(accounts is LocalSyncAccount)
        assertEquals(listOf("Local sync is on: http://127.0.0.1:8080"), said)
    }

    @Test fun onlyThisComputersOwnAddressIsTaken() {
        for (address in listOf("http://127.0.0.1:8080", "http://localhost:9", "http://LOCALHOST:9/", "http://[::1]:8080", "https://localhost:8443")) {
            val session = LocalSyncAccount.from(env(address)).session.value!!
            assertEquals(address.trimEnd('/'), session.endpoint)
            assertEquals(LocalSyncAccount.ACCOUNT, session.accountId)
        }
        for (address in listOf(
            "http://sync.example.com", "https://sync.example.com:443", "http://10.0.0.2:8080", "http://192.168.1.4:8080",
            "http://0.0.0.0:8080", "http://127.0.0.2:8080", "http://127.0.0.1.example.com", "http://localhost.example.com",
            "http://localhost@sync.example.com", "http://user@localhost:8080", "http://[::2]:8080", "ftp://localhost",
            "file:///tmp/sync", "localhost:8080", "http://localhost:8080/api", "http://localhost:8080?x=1",
            "http://localhost:8080#x", "http//localhost", "http://local host",
        )) {
            refused(env(address))
        }
    }

    @Test fun theNudgeSocketIsOptionalAndAlsoOnlyOnThisComputer() {
        // Without it there is no socket: sync keeps to its own cadence. No bootstrap is ever asked.
        assertNull(LocalSyncAccount.from(env("http://127.0.0.1:8080")).session.value!!.wsUrl)
        for (address in listOf("ws://127.0.0.1:8081", "ws://localhost:9/", "wss://[::1]:8443")) {
            val session = LocalSyncAccount.from(env("http://127.0.0.1:8080") + (LocalSyncAccount.WS_ENDPOINT to address)).session.value!!
            assertEquals(address.trimEnd('/'), session.wsUrl)
            assertEquals("http://127.0.0.1:8080", session.endpoint)
        }
        for (address in listOf("wss://ws.example.org", "ws://10.0.0.2:8081", "http://127.0.0.1:8081", "ws://localhost:8081/socket", "ws://localhost:8081?ticket=x")) {
            val message = refused(env("http://127.0.0.1:8080") + (LocalSyncAccount.WS_ENDPOINT to address))
            assertTrue(message, message.startsWith(LocalSyncAccount.WS_ENDPOINT))
        }
    }

    @Test fun theTokenComesFromItsFileAndOnlyFromThere() = runBlocking {
        assertTrue(refused(env("http://127.0.0.1:8080", file = null)).contains(LocalSyncAccount.TOKEN_FILE))
        refused(env("http://127.0.0.1:8080", file = Paths.get(temp.root.path, "missing")))
        refused(env("http://127.0.0.1:8080", file = tokenFile("")))
        refused(env("http://127.0.0.1:8080", file = tokenFile(" \n\t")))
        refused(env("http://127.0.0.1:8080", file = tokenFile("$token\nsecond")))
        refused(env("http://127.0.0.1:8080", file = tokenFile("tok\u0000x")))
        // 4096 bytes are the most a token file may hold.
        refused(env("http://127.0.0.1:8080", file = tokenFile("x".repeat(4097))))
        val longest = "x".repeat(4096)
        assertEquals(longest, LocalSyncAccount.from(env("http://127.0.0.1:8080", tokenFile(longest))).session.value!!.idToken())
        refused(env("http://127.0.0.1:8080", file = temp.newFolder().toPath()))
        // A token in the environment itself is not read.
        refused(mapOf(LocalSyncAccount.ENDPOINT to "http://127.0.0.1:8080", "GRIMOIRE_DEV_SYNC_TOKEN" to token))

        val file = tokenFile()
        val session = LocalSyncAccount.from(env("http://127.0.0.1:8080", file)).session.value!!
        assertEquals(token, session.idToken())
        // The service was started again with another token: the next request takes it.
        Files.writeString(file, "renewed")
        assertEquals("renewed", session.idToken())
        Files.delete(file)
        try {
            session.idToken()
            fail("A missing token file gave a token")
        } catch (_: IOException) {
        }
    }

    @Test fun itsSessionEndsOnlyByItsOwnName() = runBlocking {
        val accounts = LocalSyncAccount.from(env("http://127.0.0.1:8080"))
        assertSame(accounts.session.value, accounts.current())
        accounts.end("another")
        assertTrue(accounts.session.value != null)
        accounts.end(LocalSyncAccount.ACCOUNT)
        assertNull(accounts.session.value)
        assertNull(accounts.current())
        NoSyncAccount.end(LocalSyncAccount.ACCOUNT)
        assertNull(NoSyncAccount.current())
    }

    @Test fun theWindowShowsTheServiceAsTheAccountUntilItsSessionEnds() = runBlocking {
        val accounts = LocalSyncAccount.from(env("http://127.0.0.1:8080"))
        assertEquals(CloudIdentity(email = "http://127.0.0.1:8080", name = "Local sync"), localSyncIdentity(accounts).first())
        accounts.end(LocalSyncAccount.ACCOUNT)
        assertEquals(CloudIdentity(), localSyncIdentity(accounts).first())
    }

    @Test fun releaseBuildsOfTheShellDoNotPassItOn() {
        val shell = Files.readString(Paths.get("..", "src-tauri", "src", "sidecar.rs"))
        val names = Regex("const LOCAL_SYNC_ENV: \\[&str; \\d+] = \\[([^]]*)]").find(shell)?.groupValues?.get(1)
            ?.split(',')?.map { it.trim().trim('"') }?.filter { it.isNotEmpty() }?.toSet()
        assertEquals(setOf(LocalSyncAccount.ENDPOINT, LocalSyncAccount.TOKEN_FILE, LocalSyncAccount.WS_ENDPOINT), names)
        assertTrue(Regex("""if !cfg!\(debug_assertions\) \{\s*for name in LOCAL_SYNC_ENV \{\s*cmd\.env_remove\(name\);""").containsMatchIn(shell))
    }
}
