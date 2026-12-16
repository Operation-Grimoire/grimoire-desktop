package io.grimoire.desktop

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LoopbackAuthServerTest {
    private class Reply(val status: Int, val body: String, val headers: Map<String?, List<String>>)

    private fun request(uri: String, method: String = "GET"): Reply {
        val connection = URI(uri).toURL().openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        val status = connection.responseCode
        val body = (if (status < 400) connection.inputStream else connection.errorStream)?.use { it.readBytes().decodeToString() }
        return Reply(status, body.orEmpty(), connection.headerFields)
    }

    /** For a target that no URL class takes. */
    private fun rawRequest(port: Int, target: String): String = Socket("127.0.0.1", port).use {
        it.soTimeout = 5_000
        it.getOutputStream().apply { write("GET $target HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray()); flush() }
        it.getInputStream().bufferedReader().readLine().orEmpty()
    }

    private fun portOf(uri: String) = URI(uri).port

    private fun bind(port: Int) = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
    }

    private fun assertFree(port: Int) = bind(port).close()

    private fun assertFreeSoon(port: Int) {
        val deadline = System.nanoTime() + 15.seconds.inWholeNanoseconds
        while (true) {
            try {
                return assertFree(port)
            } catch (failure: IOException) {
                if (System.nanoTime() > deadline) throw failure
                Thread.sleep(20)
            }
        }
    }

    private fun freePort() = bind(0).use { it.localPort }

    @Test fun `a sign-in gives its code and state and frees the port`() = runBlocking {
        val listener = LoopbackAuthServer.signIn()
        assertTrue(listener.redirectUri, Regex("http://127\\.0\\.0\\.1:\\d+/callback").matches(listener.redirectUri))
        listener.expect("s/1+2=é")
        val reply = request("${listener.redirectUri}?code=a%2Bb%26c%3D+d&state=s%2F1%2B2%3D%C3%A9")
        // The browser can be back before anyone waits.
        val callback = listener.await(5.seconds) as SignInCallback.Authorized
        assertEquals("a+b&c= d", callback.code)
        assertEquals("s/1+2=é", callback.state)
        assertEquals("Authorized", callback.toString())
        assertFree(portOf(listener.redirectUri))

        assertEquals(200, reply.status)
        assertTrue(reply.body.contains("Signed in to Grimoire — you can close this tab"))
        assertFalse(reply.body.contains("a+b"))
        assertEquals(listOf("no-store"), reply.headers["Cache-control"] ?: reply.headers["Cache-Control"])
        assertEquals("no-referrer", reply.headers.entries.single { it.key.equals("Referrer-Policy", true) }.value.single())
        val policy = reply.headers.entries.single { it.key.equals("Content-Security-Policy", true) }.value.single()
        assertTrue(policy.startsWith("default-src 'none'"))
    }

    @Test fun `a refused sign-in gives the error and does not show it`() = runBlocking {
        val listener = LoopbackAuthServer.signIn()
        listener.expect("mine")
        val waiting = async { listener.await(5.seconds) }
        val reply = withContext(Dispatchers.IO) {
            request("${listener.redirectUri}?error=access_denied&error_description=%3Cb%3ENo+thanks%3C%2Fb%3E&state=mine")
        }
        val callback = waiting.await() as SignInCallback.Refused
        assertEquals("access_denied", callback.error)
        assertEquals("<b>No thanks</b>", callback.description)
        assertEquals("Refused", callback.toString())
        assertEquals(200, reply.status)
        assertTrue(reply.body.contains("was not signed in"))
        assertFalse(reply.body.contains("No thanks"))
    }

    @Test fun `other requests do not end the wait`() = runBlocking {
        val listener = LoopbackAuthServer.signIn()
        listener.expect("mine")
        val root = listener.redirectUri.removeSuffix("/callback")
        val callback = listener.redirectUri
        assertEquals(404, request("$root/favicon.ico").status)
        assertEquals(404, request("$root/callback/more?code=1&state=mine").status)
        assertEquals(405, request("$callback?code=1&state=mine", "POST").status)
        assertEquals(405, request("$callback?code=1&state=mine", "HEAD").status)
        assertEquals(400, request(callback).status)
        assertEquals(400, request("$callback?code=1").status)
        assertEquals(400, request("$callback?code=&state=mine").status)
        assertEquals(400, request("$callback?code=1&code=2&state=mine").status)
        assertEquals(400, request("$callback?code=1&state=other").status)
        assertEquals(400, request("$callback?error=access_denied&state=other").status)
        assertEquals(400, request("$callback?error=access_denied").status)
        assertTrue(rawRequest(portOf(callback), "/callback?code=1&state=mine").startsWith("HTTP/1.1 400"))
        assertTrue(rawRequest(portOf(callback), "/callback?code=%zz&state=mine").startsWith("HTTP/1.1 400"))
        assertEquals(200, request("$callback?code=real&state=mine").status)
        assertEquals(400, request("$callback?code=again&state=mine").status)
        assertEquals("real", (listener.await(5.seconds) as SignInCallback.Authorized).code)
    }

    @Test fun `a callback before the state is known is refused`() = runBlocking {
        val listener = LoopbackAuthServer.signIn()
        assertEquals(400, request("${listener.redirectUri}?code=early&state=mine").status)
        assertEquals(400, request("${listener.redirectUri}?error=access_denied&state=mine").status)
        listener.expect("mine")
        assertEquals(200, request("${listener.redirectUri}?code=real&state=mine").status)
        assertEquals("real", (listener.await(5.seconds) as SignInCallback.Authorized).code)
    }

    /** Connections that begin a request and never finish it. */
    private fun stall(port: Int) = List(4) {
        Socket("127.0.0.1", port).apply { getOutputStream().apply { write("GET /call".toByteArray()); flush() } }
    }

    @Test fun `unfinished requests do not hold up the browser or the timeout`() = runBlocking {
        val listener = LoopbackAuthServer.signIn()
        listener.expect("2")
        val signIn = portOf(listener.redirectUri)
        val waiting = stall(signIn)
        assertEquals(200, request("${listener.redirectUri}?code=1&state=2").status)
        assertNotNull(listener.await(5.seconds))
        assertFree(signIn)
        waiting.forEach(Socket::close)

        val signOut = freePort()
        // Long enough to connect before it ends, also on a busy computer.
        LoopbackAuthServer.signOut(signOut, timeout = 3.seconds)
        val lingering = stall(signOut)
        assertFreeSoon(signOut)
        lingering.forEach(Socket::close)
    }

    @Test fun `a timeout, a cancelled wait and a close free the port`() = runBlocking {
        val late = LoopbackAuthServer.signIn()
        assertNull(late.await(50.milliseconds))
        assertFree(portOf(late.redirectUri))

        val cancelled = LoopbackAuthServer.signIn()
        launch(start = CoroutineStart.UNDISPATCHED) { cancelled.await() }.cancelAndJoin()
        assertFree(portOf(cancelled.redirectUri))

        val unused = LoopbackAuthServer.signIn()
        unused.close()
        unused.close()
        assertFree(portOf(unused.redirectUri))
    }

    @Test fun `signing out comes back here once`() {
        val port = freePort()
        val redirect = LoopbackAuthServer.signOut(port)
        assertTrue(redirect.isLoopback)
        assertEquals("http://127.0.0.1:$port/signed-out", redirect.logoutUri)
        assertEquals(404, request("http://127.0.0.1:$port/favicon.ico").status)
        val reply = request(redirect.logoutUri)
        assertEquals(200, reply.status)
        assertTrue(reply.body.contains("Signed out of Grimoire — you can close this tab"))
        assertFreeSoon(port)
        redirect.close()
    }

    @Test fun `signing out without coming back frees the port`() {
        val port = freePort()
        LoopbackAuthServer.signOut(port, timeout = 50.milliseconds)
        assertFreeSoon(port)
        LoopbackAuthServer.signOut(port).close()
        assertFree(port)
    }

    @Test fun `signing out goes to the fallback page when the port is taken`() {
        bind(0).use { other ->
            val redirect = LoopbackAuthServer.signOut(other.localPort)
            assertFalse(redirect.isLoopback)
            assertEquals("https://cloud.grimoireapp.org/signed-out", redirect.logoutUri)
            redirect.close()
            assertEquals("https://example.org/bye", LoopbackAuthServer.signOut(other.localPort, "https://example.org/bye").logoutUri)
            assertFalse("the other program keeps its port", other.isClosed)
        }
        assertEquals(47315, LoopbackAuthServer.SIGN_OUT_PORT)
    }
}
