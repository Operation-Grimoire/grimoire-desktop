package io.grimoire.desktop

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.TimeUnit

class CloudSessionStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private val windows = System.getProperty("os.name").startsWith("Windows")
    private val linux = System.getProperty("os.name").startsWith("Linux")
    private val secret = "SECRET-refresh-token"

    /** The size of a real session, and more than the 2,560 bytes of a Windows credential. */
    private val large = """{"refresh":"$secret","name":"Zoë 読書 📚","id":"${"x".repeat(6_000)}"}"""

    private val file: Path get() = folder.root.toPath().resolve("local/session.bin")
    private val temp: Path get() = file.resolveSibling("session.bin.tmp")

    /** Reversible and checked, like DPAPI, on any system. */
    private object FakeProtection : SessionProtection {
        override fun protect(plain: ByteArray) = byteArrayOf(42) + plain.map { (it.toInt() xor 0x5a).toByte() }
        override fun unprotect(stored: ByteArray): ByteArray {
            if (stored.firstOrNull() != 42.toByte()) throw CloudSessionStoreException.Unreadable("fake")
            return stored.drop(1).map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
        }
    }

    private fun fileStore(protection: SessionProtection = FakeProtection) = ProtectedFileSessionStore(file, protection)

    private fun roundTrip(open: () -> CloudSessionStore) {
        val store = open()
        assertNull(store.read())
        store.clear()
        store.write("""{"first":true}""")
        assertEquals("""{"first":true}""", store.read())
        store.write(large)
        assertEquals("another start reads it too", large, open().read())
        store.write("{}")
        assertEquals("{}", store.read())
        store.clear()
        assertNull(store.read())
        assertNull(open().read())
    }

    private fun assertSilent(failure: Throwable) {
        val text = StringWriter().also { failure.printStackTrace(PrintWriter(it)) }.toString()
        assertFalse(text.contains("SECRET"))
        assertFalse("the path has the user's name", text.contains(folder.root.name))
        assertNull(failure.cause)
    }

    @Test fun `a file keeps the session across starts, replaces it and removes it`() = roundTrip { fileStore() }

    @Test fun `the operating system's own storage keeps a large session`() {
        // DPAPI needs no permission and shows nothing. The others are the developer's own keyring.
        assumeTrue(windows || System.getenv("GRIMOIRE_TEST_SECRET_STORAGE") == "true")
        val service = "$CLOUD_SESSION_SERVICE.test-${UUID.randomUUID()}"
        fun open(account: String) = cloudSessionStore(account, service, folder.root.toPath())
        try {
            roundTrip { open("one") }
            open("one").write(large)
            open("two").write("{}")
            open("two").clear()
            assertEquals("another account's session stays", large, open("one").read())
        } finally {
            open("one").clear()
            open("two").clear()
        }
    }

    @Test fun `GitHub credentials stay in an isolated native store across restarts`() {
        assumeTrue(System.getenv("GRIMOIRE_TEST_SECRET_STORAGE") == "true")
        val data = folder.root.toPath()
        fun open() = githubStore(data)
        try {
            assertNull(open().read())
            open().write("example")
            assertEquals("example", open().read())
            open().write("replacement")
            assertEquals("replacement", open().read())
            assertTrue(folder.root.listFiles()!!.isEmpty())
        } finally {
            open().clear()
        }
        assertNull(open().read())
    }

    @Test fun `the source cookie key has its own entry in the operating system's storage`() {
        assumeTrue(windows || System.getenv("GRIMOIRE_TEST_SECRET_STORAGE") == "true")
        // A folder of its own, and so entries of its own, as with GRIMOIRE_DATA_DIR.
        val data = folder.newFolder("library-${UUID.randomUUID()}").toPath()
        val local = folder.newFolder("local").toPath()
        val session = cloudSessionStore(cloudSessionAccount(data), localData = local)
        val cookieKey = sourceCookieKeyStore(data, local)
        val cookies = data.resolve(DesktopCookieStore.FILE_NAME)
        val site = "https://reader.example.com/".toHttpUrl()
        try {
            session.write(large)
            DesktopCookieStore(cookies, cookieKey).use { it.setCookie(site, "sid=SECRET-cookie; Path=/; Max-Age=3600") }
            assertFalse(String(Files.readAllBytes(cookies), Charsets.ISO_8859_1).contains("SECRET"))
            assertEquals("the sign-in stays", large, session.read())
            assertNotEquals(large, cookieKey.read())
            DesktopCookieStore(cookies, sourceCookieKeyStore(data, local)).use { assertEquals("sid=SECRET-cookie", it.cookieHeader(site)) }
            session.clear()
            DesktopCookieStore(cookies, sourceCookieKeyStore(data, local)).use { assertEquals("sid=SECRET-cookie", it.cookieHeader(site)) }
        } finally {
            session.clear()
            cookieKey.clear()
        }
        assertNull(cookieKey.read())
    }

    @Test fun `each system has its storage`() {
        fun of(name: String) = cloudSessionStore(localData = folder.root.toPath(), osName = name)
        assertTrue(of("Windows 11") is ProtectedFileSessionStore)
        assertTrue(of("Mac OS X") is KeychainSessionStore)
        assertTrue(of("Linux") is SecretServiceSessionStore)
        assertEquals("opening writes nothing", 0, folder.root.list()!!.size)
        assertThrows(IllegalArgumentException::class.java) { cloudSessionStore(account = "../other") }
    }

    @Test fun `only the user can open the file, and it holds no readable text`() {
        fileStore(if (windows) DpapiProtection else FakeProtection).write(large)
        assertFalse(String(Files.readAllBytes(file), Charsets.ISO_8859_1).contains("SECRET"))
        if (windows) {
            val access = Files.getFileAttributeView(file, AclFileAttributeView::class.java).acl
            assertEquals(1, access.size)
            assertEquals(windowsUser().lowercase(), access.single().principal().name.lowercase())
        } else {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        }
        assertFalse(Files.exists(temp))
    }

    @Test fun `a write that fails leaves the session as it was`() {
        fileStore().write("{}")
        val before = Files.readAllBytes(file)
        val broken = object : SessionProtection by FakeProtection {
            override fun protect(plain: ByteArray) = throw CloudSessionStoreException.Failed("fake")
        }
        assertSilent(assertThrows(CloudSessionStoreException.Failed::class.java) { fileStore(broken).write(large) })
        // What a crash leaves between writing the new file and putting it in place.
        Files.write(temp, byteArrayOf(1, 2, 3))
        assertArrayEquals(before, Files.readAllBytes(file))
        assertEquals("{}", fileStore().read())
        fileStore().write(large)
        assertEquals(large, fileStore().read())
        assertFalse(Files.exists(temp))
    }

    @Test fun `a file that cannot be replaced is a failure without details`() {
        Files.createDirectories(file.resolve("in the way"))
        assertSilent(assertThrows(CloudSessionStoreException.Failed::class.java) { fileStore().write(large) })
        assertFalse(Files.exists(temp))
    }

    @Test fun `a damaged session is reported, kept, and can be cleared`() {
        val protection = if (windows) DpapiProtection else FakeProtection
        val store = fileStore(protection)
        Files.createDirectories(file.parent)
        for (damaged in listOf(ByteArray(0), secret.toByteArray(), protection.protect(byteArrayOf(-1, -2)))) {
            Files.write(file, damaged)
            assertSilent(assertThrows(CloudSessionStoreException.Unreadable::class.java) { store.read() })
            assertArrayEquals(damaged, Files.readAllBytes(file))
        }
        // Whole, but more than any session: refused before it is decrypted.
        Files.write(file, protection.protect(ByteArray(2_000_000) { 'x'.code.toByte() }))
        val tooLarge = assertThrows(CloudSessionStoreException.Unreadable::class.java) { store.read() }
        assertTrue(tooLarge.message!!.contains("too large"))
        store.clear()
        assertNull(store.read())
        Files.write(file, secret.toByteArray())
        store.write("{}")
        assertEquals("{}", store.read())
    }

    @Test fun `text no storage can keep whole is refused without repeating it`() {
        for (payload in listOf("", "$secret\u0000rest")) {
            assertSilent(assertThrows(IllegalArgumentException::class.java) { fileStore().write(payload) })
        }
        assertFalse(Files.exists(file))
    }

    /** Runs [StoreCalls] in a process of its own, because the message bus and the keyring come from the environment. */
    private fun calls(calls: String, prefix: List<String> = emptyList(), environment: Map<String, String>): List<String> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val log = folder.newFile()
        val process = ProcessBuilder(prefix + listOf(java, "-cp", System.getProperty("java.class.path"), StoreCalls::class.java.name, calls))
            .redirectErrorStream(true).redirectOutput(log).apply { environment().putAll(environment) }.start()
        if (!process.waitFor(60, TimeUnit.SECONDS)) process.destroyForcibly()
        val output = log.readText()
        assertFalse(output.contains("SECRET"))
        return output.lines().filter { it.startsWith("> ") }.map { it.removePrefix("> ") }.ifEmpty { listOf(output) }
    }

    object StoreCalls {
        @JvmStatic fun main(args: Array<String>) {
            val store = cloudSessionStore()
            for (call in args.single().split(',')) {
                val outcome = runCatching {
                    when (call) {
                        "read" -> if (store.read() == null) "nothing" else "session"
                        "write" -> store.write("SECRET").let { "done" }
                        else -> store.clear().let { "done" }
                    }
                }.getOrElse { it.javaClass.simpleName }
                println("> $call $outcome")
            }
        }
    }

    @Test fun `Linux without a keyring says so`() {
        assumeTrue(linux)
        assertEquals(listOf("read Unavailable", "write Unavailable", "clear Unavailable"),
            calls("read,write,clear", environment = mapOf("DBUS_SESSION_BUS_ADDRESS" to "unix:path=${folder.root}/no-bus")))
    }

    @Test fun `a locked keyring is not taken for a missing session`() {
        assumeTrue(linux)
        fun installed(tool: String) = System.getenv("PATH").split(':').any { Files.isExecutable(Path.of(it, tool)) }
        assumeTrue(System.getenv("GRIMOIRE_TEST_SECRET_STORAGE") == "true" ||
            installed("dbus-run-session") && installed("gnome-keyring-daemon"))
        // A keyring and a message bus of the test's own, with no display to ask for a password on.
        val home = folder.newFolder("home").path
        val own = listOf("HOME", "XDG_DATA_HOME", "XDG_CONFIG_HOME", "XDG_CACHE_HOME", "XDG_RUNTIME_DIR").associateWith { home } +
            mapOf("DISPLAY" to "", "WAYLAND_DISPLAY" to "")
        Files.setPosixFilePermissions(Path.of(home), PosixFilePermissions.fromString("rwx------"))
        fun session(daemon: String) = listOf("dbus-run-session", "--", "sh", "-c", "$daemon >/dev/null && exec \"$@\"", "sh")
        val unlocked = session("printf test | gnome-keyring-daemon --unlock --components=secrets")
        val locked = session("gnome-keyring-daemon --daemonize --components=secrets")

        assertEquals(listOf("write done", "read session"), calls("write,read", unlocked, own))
        assertEquals(listOf("read Locked", "write Locked", "clear Locked"), calls("read,write,clear", locked, own))
        assertEquals(listOf("read session", "clear done", "read nothing"), calls("read,clear,read", unlocked, own))
    }

    @Test fun `a build has cloud sign-in only when it was asked for`() {
        assertEquals(System.getProperty("grimoire.cloudAuth") == "true", HostRuntime.cloudAuth)
    }

    @Test fun eachDataFolderHasItsOwnEntry() {
        assertEquals("default", cloudSessionAccount(null))
        val one = cloudSessionAccount(folder.root.toPath().resolve("a"))
        assertTrue(one.matches(Regex("data-[0-9a-f]{32}")))
        assertEquals(one, cloudSessionAccount(folder.root.toPath().resolve("b/../a")))
        assertNotEquals(one, cloudSessionAccount(folder.root.toPath().resolve("b")))
        // A name every store takes.
        cloudSessionStore(one, localData = folder.root.toPath(), osName = "Windows 11")
    }
}
