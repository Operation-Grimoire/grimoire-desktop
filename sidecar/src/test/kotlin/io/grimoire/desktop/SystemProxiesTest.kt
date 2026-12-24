package io.grimoire.desktop

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

class SystemProxiesTest {
    private val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.example", 8080))
    private val failed = mutableListOf<URI>()
    private val proxies = SystemProxies(object : ProxySelector() {
        override fun select(uri: URI) = listOf(proxy)
        override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) { failed += uri }
    })

    private fun select(uri: String) = proxies.select(URI(uri)).single()

    @Test
    fun sitesUseTheSystemsProxyAndThisComputerNever() {
        for (site in listOf("https://libgen.li/index.php", "http://192.168.1.5/", "https://127.example.com/", "https://localhost.example/")) {
            assertEquals(site, proxy, select(site))
        }
        for (own in listOf("http://localhost:8787/", "http://127.0.0.1:8787/", "http://[::1]:8787/", "https://sync.localhost/")) {
            assertEquals(own, Proxy.NO_PROXY, select(own))
        }
    }

    @Test
    fun theConnectionToTheProxyIsNotProxiedAgain() {
        assertEquals(Proxy.NO_PROXY, select("socket://proxy.example:8080"))
        val site = URI("https://libgen.li/")
        proxies.connectFailed(site, proxy.address(), IOException("down"))
        assertEquals(listOf(site), failed)
    }
}
