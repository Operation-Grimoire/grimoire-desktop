package io.grimoire.desktop

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

class SourceCookieEncryptionTest {
    @get:Rule val temp = TemporaryFolder()

    private val now = System.currentTimeMillis()
    private val site = "https://reader.example.com/".toHttpUrl()
    private val file: Path get() = temp.root.toPath().resolve(DesktopCookieStore.FILE_NAME)
    private val raw: String get() = String(Files.readAllBytes(file), Charsets.ISO_8859_1)

    /** Every message the store logs, to prove none carries a cookie or a key. */
    private val logged = ArrayList<String>()
    private val logger = Logger.getLogger("Cookies")
    private val capture = object : Handler() {
        override fun publish(record: LogRecord) { synchronized(logged) { logged += record.message } }
        override fun flush() = Unit
        override fun close() = Unit
    }

    @Before fun listen() = logger.addHandler(capture)
    @After fun stopListening() = logger.removeHandler(capture)

    /** A keyring in memory that counts its calls and can be made to fail. */
    private class FakeKeys(var failure: CloudSessionStoreException? = null) : CloudSessionStore {
        var text: String? = null
        var writes = 0
        override fun read(): String? { failure?.let { throw it }; return text }
        override fun write(payload: String) { failure?.let { throw it }; writes++; text = payload }
        override fun clear() { failure?.let { throw it }; text = null }
    }

    private fun open(keys: CloudSessionStore) = DesktopCookieStore(file, keys, saveDelayMillis = 60_000)

    private fun DesktopCookieStore.signIn(name: String = "SECRETNAME", value: String = "SECRETVALUE") =
        setCookie(site, "$name=$value; Path=/; Max-Age=3600; HttpOnly")

    private fun assertNoPlaintext(vararg secrets: String) {
        val text = raw
        for (secret in secrets.toList() + listOf("SECRET", "reader.example.com", "httpOnly")) assertFalse("$secret is on disk", text.contains(secret))
        assertFalse(Files.exists(file.resolveSibling("${file.fileName}.tmp")))
    }

    private fun assertLogsSilent(keys: FakeKeys? = null) = synchronized(logged) {
        for (message in logged) {
            assertFalse(message, message.contains("SECRET"))
            assertFalse(message, message.contains(temp.root.name))
            keys?.text?.let { assertFalse(message, message.contains(it)) }
        }
    }

    private fun legacyFile(vararg cookies: JSONObject) {
        Files.write(file, JSONObject().put("version", 1).put("userAgent", "Mozilla/5.0 Old")
            .put("cookies", JSONArray(cookies.toList())).toString().toByteArray())
    }

    private fun legacyCookie(name: String, value: String, expiresAt: Long?) = JSONObject()
        .put("name", name).put("value", value).put("domain", "reader.example.com").put("path", "/")
        .put("hostOnly", true).put("secure", false).put("httpOnly", true)
        .put("expiresAt", expiresAt ?: JSONObject.NULL).put("sameSite", JSONObject.NULL).put("priority", JSONObject.NULL)

    @Test fun `cookies survive a restart sealed, and every save has a fresh IV`() {
        val keys = FakeKeys()
        open(keys).use { it.signIn() }
        assertNoPlaintext()
        val first = JSONObject(raw)
        assertEquals("grimoire-source-cookies", first.getString("format"))
        assertEquals("AES-256-GCM", first.getString("cipher"))
        assertEquals(12, Base64.getDecoder().decode(first.getString("iv")).size)
        assertEquals("one key, kept in the keyring", 32, Base64.getDecoder().decode(keys.text).size)
        assertFalse(raw.contains(keys.text!!))
        if ("posix" in file.fileSystem.supportedFileAttributeViews()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        }

        open(keys).use { store ->
            assertEquals("SECRETNAME=SECRETVALUE", store.cookieHeader(site))
            assertTrue(store.hasSessionCookies("example.com"))
            assertEquals(setOf("reader.example.com"), store.sessionDomains.value)
            store.signIn(value = "SECRETOTHER")
        }
        val second = JSONObject(raw)
        assertNotEquals(first.getString("iv"), second.getString("iv"))
        assertNotEquals(first.getString("data"), second.getString("data"))
        assertEquals("the key is made once", 1, keys.writes)
        open(keys).use { assertEquals("SECRETNAME=SECRETOTHER", it.cookieHeader(site)) }
        assertLogsSilent(keys)
    }

    @Test fun `the same cookies sealed twice never give the same file`() {
        val keys = FakeKeys()
        val store = open(keys)
        store.signIn()
        store.flush()
        val first = raw
        store.signIn(value = "SECRET2")
        store.flush()
        store.signIn()
        store.flush()
        assertNotEquals(first, raw)
        store.close()
    }

    @Test fun `an altered file is set aside without a crash and replaced by the next save`() {
        val keys = FakeKeys()
        open(keys).use { it.signIn() }
        val sealed = JSONObject(raw)
        val data = Base64.getDecoder().decode(sealed.getString("data"))
        val iv = Base64.getDecoder().decode(sealed.getString("iv"))
        fun flipped(bytes: ByteArray, at: Int) = bytes.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
        val encoder = Base64.getEncoder()
        val damaged = listOf(
            JSONObject(sealed.toString()).put("data", encoder.encodeToString(flipped(data, 0))),
            JSONObject(sealed.toString()).put("data", encoder.encodeToString(flipped(data, data.size - 1))), // the tag
            JSONObject(sealed.toString()).put("iv", encoder.encodeToString(flipped(iv, 3))),
            JSONObject(sealed.toString()).put("data", encoder.encodeToString(data.copyOf(10))), // shorter than a tag
            JSONObject(sealed.toString()).put("iv", "not base64!"),
            JSONObject(sealed.toString()).put("version", 3),
        )
        for (file in damaged) {
            Files.write(this.file, file.toString().toByteArray())
            open(keys).use { store ->
                assertTrue(store.domains().isEmpty())
                assertFalse(store.hasSessionCookies("example.com"))
            }
        }
        synchronized(logged) {
            assertTrue(logged.toString(), logged.any { it.contains("authentication failed") })
            assertTrue(logged.toString(), logged.any { it.contains("malformed") })
        }
        // The same key seals the next save, which replaces the damaged file.
        open(keys).use { it.signIn(value = "SECRETNEW") }
        open(keys).use { assertEquals("SECRETNAME=SECRETNEW", it.cookieHeader(site)) }
        assertEquals(1, keys.writes)
        assertLogsSilent(keys)
    }

    @Test fun `a file whose key is gone or damaged starts empty and gets a new key`() {
        /** An entry the keyring cannot read until it is replaced. */
        class Damaged(val inner: FakeKeys) : CloudSessionStore by inner {
            var damaged = true
            override fun read(): String? = if (damaged) throw CloudSessionStoreException.Unreadable("fake") else inner.read()
            override fun write(payload: String) { inner.write(payload); damaged = false }
        }
        val cases = listOf<(FakeKeys) -> CloudSessionStore>(
            { it.text = null; it },
            { it.text = "not a key"; it },
            { Damaged(it) },
        )
        for (lose in cases) {
            Files.deleteIfExists(file)
            val keys = FakeKeys()
            open(keys).use { it.signIn() }
            val before = keys.text
            open(lose(keys)).use { store ->
                assertTrue(store.domains().isEmpty())
                store.signIn(value = "SECRETNEW")
            }
            assertNotNull(keys.text)
            assertNotEquals(before, keys.text)
            open(keys).use { assertEquals("SECRETNAME=SECRETNEW", it.cookieHeader(site)) }
            assertNoPlaintext()
        }
        assertTrue(logged.toString(), logged.any { it.contains("key missing") })
        assertLogsSilent()
    }

    @Test fun `an older plaintext file is sealed in place on upgrade`() {
        legacyFile(
            legacyCookie("SECRETLIVE", "SECRETV1", now + 3_600_000),
            legacyCookie("SECRETSESSION", "SECRETV2", null),
            legacyCookie("SECRETGONE", "SECRETV3", now - 1_000),
        )
        Files.write(file.resolveSibling("${file.fileName}.tmp"), "SECRET half-written".toByteArray())
        val keys = FakeKeys()
        open(keys).use { store ->
            // Sealed when the store opened, not at the first change.
            assertNoPlaintext("SECRETV1", "SECRETV2", "SECRETV3", "Mozilla")
            assertTrue(JSONObject(raw).has("iv"))
            assertEquals("SECRETLIVE=SECRETV1; SECRETSESSION=SECRETV2", store.cookieHeader(site))
            assertNull("nothing says these cookies came from a browser", store.browserAgent(site))
        }
        if ("posix" in file.fileSystem.supportedFileAttributeViews()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        }
        open(keys).use { store ->
            assertEquals("SECRETLIVE=SECRETV1; SECRETSESSION=SECRETV2", store.cookieHeader(site))
            assertTrue(store.hasSessionCookies("example.com"))
        }
        assertLogsSilent(keys)
    }

    @Test fun `an older version's one user agent stays only with the sites its browser verified`() {
        fun held(name: String, domain: String, sameSite: String? = null) = legacyCookie(name, "SECRETV", null)
            .put("domain", domain).put("sameSite", sameSite ?: JSONObject.NULL)
        legacyFile(
            held("cf_clearance", "foxaholic.com", "NONE").put("secure", true).put("hostOnly", false),
            held("remix_userid", "z-lib.gd", "LAX"),
            // What LibGen's answers, and Cloudflare in front of one, set for any client.
            held("res", "libgen.la"),
            held("__cf_bm", "libgen.la", "NONE").put("secure", true),
        )
        val keys = FakeKeys()
        fun agents(store: DesktopCookieStore) = listOf("https://www.foxaholic.com/", "https://z-lib.gd/s/x", "https://libgen.la/", "https://libgen.li/")
            .map { store.browserAgent(it.toHttpUrl()) }
        val expected = listOf("Mozilla/5.0 Old", "Mozilla/5.0 Old", null, null)
        open(keys).use { store ->
            assertEquals(expected, agents(store))
            assertEquals("the sign-ins stay", setOf("foxaholic.com", "libgen.la", "z-lib.gd"), store.domains())
        }
        // Saved per site now, so a cookie LibGen sets later cannot bring it back.
        open(keys).use { store ->
            assertEquals(expected, agents(store))
            store.setCookie("https://libgen.la/".toHttpUrl(), "late=1; Path=/; SameSite=Lax")
        }
        open(keys).use { store ->
            assertEquals(expected, agents(store))
            store.clearSite("foxaholic.com")
            assertEquals(listOf(null, "Mozilla/5.0 Old", null, null), agents(store))
        }
        open(keys).use { assertEquals(listOf(null, "Mozilla/5.0 Old", null, null), agents(it)) }
    }

    @Test fun `without secret storage cookies stay in memory and no plaintext stays on disk`() {
        for (failure in listOf(CloudSessionStoreException.Unavailable("fake"), CloudSessionStoreException.Locked("fake"),
            CloudSessionStoreException.Failed("fake"))) {
            Files.deleteIfExists(file)
            val keys = FakeKeys(failure)
            // Nothing on disk: the store works for this run and writes nothing.
            open(keys).use { store ->
                store.signIn()
                assertEquals("SECRETNAME=SECRETVALUE", store.cookieHeader(site))
                assertTrue(store.hasSessionCookies("example.com"))
                assertEquals(1, store.importBrowserCookies(listOfNotNull(DesktopCookieStore.browserCookie(JSONObject()
                    .put("name", "SECRETIMPORT").put("value", "SECRETX").put("domain", "reader.example.com"))), "Agent/1"))
                assertEquals(2, store.clearSite("example.com"))
                assertFalse(store.hasSessionCookies("example.com"))
            }
            assertFalse(Files.exists(file))

            // An older plaintext file is read for this run and removed.
            legacyFile(legacyCookie("SECRETLIVE", "SECRETV1", now + 3_600_000))
            open(keys).use { store ->
                assertFalse(Files.exists(file))
                assertEquals("SECRETLIVE=SECRETV1", store.cookieHeader(site))
            }
            assertFalse(Files.exists(file))
        }

        // A sealed file waits, untouched, for a run that has its key.
        val keys = FakeKeys()
        open(keys).use { it.signIn() }
        val sealed = raw
        keys.failure = CloudSessionStoreException.Locked("fake")
        open(keys).use { store ->
            assertTrue(store.domains().isEmpty())
            store.signIn(value = "SECRETMEMORY")
        }
        assertEquals(sealed, raw)
        keys.failure = null
        open(keys).use { assertEquals("SECRETNAME=SECRETVALUE", it.cookieHeader(site)) }
        assertTrue(logged.toString(), logged.any { it.contains("in memory") })
        assertLogsSilent(keys)
    }

    /** A keyring whose reads wait for [answer], like one showing an unlock prompt. */
    private fun slow(keys: FakeKeys, answer: CountDownLatch) = object : CloudSessionStore by keys {
        override fun read(): String? {
            answer.await()
            return keys.read()
        }
    }

    @Test fun `a slow keyring never holds up the start`() {
        val keys = FakeKeys()
        open(keys).use { it.signIn() }
        val answer = CountDownLatch(1)
        val started = System.nanoTime()
        DesktopCookieStore(file, slow(keys, answer), saveDelayMillis = 60_000, shortWaitMillis = 50, loadWaitMillis = 60_000).use { store ->
            assertTrue("the constructor returned without the keyring", System.nanoTime() - started < 5_000_000_000)
            // The window's marks never wait: nothing is known yet.
            assertFalse(store.hasSessionCookies("example.com"))
            assertEquals(emptySet<String>(), store.sessionDomains.value)
            answer.countDown()
            // A request waits for the cookies, and then the marks show them.
            assertEquals("SECRETNAME=SECRETVALUE", store.cookieHeader(site))
            assertTrue(store.hasSessionCookies("example.com"))
            assertEquals(setOf("reader.example.com"), store.sessionDomains.value)
        }
    }

    @Test fun `a keyring that never answers in time keeps the run in memory and the file as it was`() {
        val keys = FakeKeys()
        open(keys).use { it.signIn() }
        val sealed = raw
        val answer = CountDownLatch(1)
        DesktopCookieStore(file, slow(keys, answer), saveDelayMillis = 60_000, shortWaitMillis = 10, loadWaitMillis = 100).use { store ->
            assertEquals("", store.cookieHeader(site))
            store.signIn(value = "SECRETMEMORY")
            // The keyring answers late: what it unlocks no longer replaces this run's cookies.
            answer.countDown()
            Thread.sleep(300)
            assertEquals("SECRETNAME=SECRETMEMORY", store.cookieHeader(site))
            store.flush()
        }
        assertEquals("the file keeps the saved cookies", sealed, raw)
        open(keys).use { assertEquals("SECRETNAME=SECRETVALUE", it.cookieHeader(site)) }
        assertTrue(logged.toString(), logged.any { it.contains("did not answer in time") })
        assertLogsSilent(keys)
    }

    @Test fun `a save waiting for the keyring holds up neither its callers nor closing`() {
        val keys = FakeKeys()
        val answer = CountDownLatch(1)
        DesktopCookieStore(file, slow(keys, answer), saveDelayMillis = 10, shortWaitMillis = 50).use { store ->
            val started = System.nanoTime()
            val cookie = listOfNotNull(DesktopCookieStore.browserCookie(JSONObject()
                .put("name", "SECRETNAME").put("value", "SECRETVALUE").put("domain", "reader.example.com")))
            repeat(3) { assertEquals(1, store.importBrowserCookies(cookie, "Agent/1")) }
            store.signIn("SECRETLATER", "SECRET2")
            store.flush()
            assertTrue(System.nanoTime() - started < 5_000_000_000)
            assertFalse(Files.exists(file))
            // Once the keyring answers, everything that changed meanwhile is saved.
            answer.countDown()
            val deadline = System.nanoTime() + 10_000_000_000
            while (!Files.exists(file) && System.nanoTime() < deadline) Thread.sleep(10)
        }
        open(keys).use { assertEquals("SECRETNAME=SECRETVALUE; SECRETLATER=SECRET2", it.cookieHeader(site)) }
        assertNoPlaintext()
        assertLogsSilent(keys)

        val never = CountDownLatch(1)
        Files.delete(file)
        val started = System.nanoTime()
        DesktopCookieStore(file, slow(FakeKeys(), never), shortWaitMillis = 50).use { it.signIn() }
        assertTrue("closing is bounded too", System.nanoTime() - started < 5_000_000_000)
        assertFalse(Files.exists(file))
    }

    @Test fun `an older plaintext file is usable while the keyring waits, and does not outlive the run`() {
        legacyFile(legacyCookie("SECRETLIVE", "SECRETV1", now + 3_600_000))
        DesktopCookieStore(file, slow(FakeKeys(), CountDownLatch(1)), shortWaitMillis = 50, loadWaitMillis = 60_000).use { store ->
            assertEquals("SECRETLIVE=SECRETV1", store.cookieHeader(site))
            assertEquals(1, store.clearSite("example.com"))
        }
        assertFalse("a cleared sign-in does not come back", Files.exists(file))
        assertLogsSilent()
    }

    @Test fun `each library folder has its own key, apart from the sign-in`() {
        val one = temp.newFolder("one").toPath()
        val two = temp.newFolder("two").toPath()
        val keysOne = FakeKeys()
        val keysTwo = FakeKeys()
        DesktopCookieStore(one.resolve(DesktopCookieStore.FILE_NAME), keysOne).use { it.signIn(value = "SECRETONE") }
        DesktopCookieStore(two.resolve(DesktopCookieStore.FILE_NAME), keysTwo).use { it.signIn(value = "SECRETTWO") }
        assertNotEquals(keysOne.text, keysTwo.text)
        // Folder two's file with folder one's key: set aside, nothing crosses over.
        Files.copy(two.resolve(DesktopCookieStore.FILE_NAME), one.resolve("copied.json"))
        DesktopCookieStore(one.resolve("copied.json"), keysOne).use { assertTrue(it.domains().isEmpty()) }
        DesktopCookieStore(one.resolve(DesktopCookieStore.FILE_NAME), keysOne).use { assertEquals("SECRETNAME=SECRETONE", it.cookieHeader(site)) }
        DesktopCookieStore(two.resolve(DesktopCookieStore.FILE_NAME), keysTwo).use { assertEquals("SECRETNAME=SECRETTWO", it.cookieHeader(site)) }

        // The keyring entries: per folder like the sign-in, under a service the sign-in never uses.
        assertNotEquals(SOURCE_COOKIE_KEY_SERVICE, CLOUD_SESSION_SERVICE)
        assertNotEquals(SOURCE_COOKIE_KEY_LABEL, CLOUD_SESSION_LABEL)
        assertNotEquals(cloudSessionAccount(one), cloudSessionAccount(two))
        val local = temp.newFolder("local").toPath()
        assertTrue(sourceCookieKeyStore(one, local, "Mac OS X") is KeychainSessionStore)
        assertTrue(sourceCookieKeyStore(one, local, "Linux") is SecretServiceSessionStore)
        assertTrue(sourceCookieKeyStore(null, local, "Windows 11") is ProtectedFileSessionStore)
        assertEquals("opening writes nothing", 0, local.toFile().list()!!.size)
    }

    @Test fun `Windows keeps the cookie key in a file of its own`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"))
        val local = temp.newFolder("local").toPath()
        val data = temp.newFolder("data").toPath()
        val session = cloudSessionStore(cloudSessionAccount(data), localData = local)
        val cookieKey = sourceCookieKeyStore(data, local)
        session.write("{\"session\":true}")
        cookieKey.write("key")
        assertEquals("{\"session\":true}", session.read())
        assertEquals("key", cookieKey.read())
        assertEquals(2, local.toFile().list()!!.size)
        cookieKey.clear()
        assertEquals("{\"session\":true}", session.read())
        assertNull(cookieKey.read())
    }
}
