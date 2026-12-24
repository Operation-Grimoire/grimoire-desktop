package io.grimoire.desktop

import java.io.IOException
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/**
 * The system's proxy settings, which the app turns on when it starts the engine, so sites are reached the way the source
 * browser reaches them. Two requests always go straight to their address:
 * - one to this computer, such as the port a local proxy listens on;
 * - a plain socket. The HTTP client has chosen the proxy by then, and Java would send the connection to an HTTP proxy
 *   through the system's SOCKS proxy as well.
 */
internal class SystemProxies(private val system: ProxySelector) : ProxySelector() {
    override fun select(uri: URI): List<Proxy> =
        if (uri.scheme.equals("socket", ignoreCase = true) || isThisComputer(uri.host)) listOf(Proxy.NO_PROXY) else system.select(uri)

    override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) = system.connectFailed(uri, address, failure)

    companion object {
        /** Before the first HTTP client is built, as each keeps the selector it was built with. */
        fun install() {
            val system = getDefault() ?: return
            if (system !is SystemProxies) setDefault(SystemProxies(system))
        }

        private fun isThisComputer(host: String?): Boolean {
            val name = host?.removeSurrounding("[", "]")?.lowercase() ?: return false
            return name == "localhost" || name.endsWith(".localhost") || name == "::1" || name.matches(LOOPBACK_V4)
        }

        private val LOOPBACK_V4 = Regex("""127(\.\d{1,3}){3}""")
    }
}
