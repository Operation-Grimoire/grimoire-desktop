package io.grimoire.desktop

import io.grimoire.api.source.Source
import io.grimoire.api.source.SourceInfo
import io.grimoire.api.source.feature.WebViewLoginSource
import io.grimoire.api.source.http.HttpSource
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** The website behind a source, for the source browser (login, Cloudflare) and Clear cookies. */
data class SourceWeb(
    val baseUrl: String,
    /** Registrable domain whose cookies belong to this source, e.g. `example.com`. */
    val site: String,
    /** Set when the source supports signing in ([WebViewLoginSource]). */
    val loginUrl: String? = null,
    /** Reaching a URL containing this ends the login; null means the user closes the browser. */
    val loginSuccessUrl: String? = null,
)

/** Reads [source]'s website. Extension getters can fail; such a source simply has no website here. */
fun sourceWeb(source: Source): SourceWeb? {
    val declared = guarded { (source as? HttpSource)?.baseUrl }
        ?: guarded { source.javaClass.getAnnotation(SourceInfo::class.java)?.baseUrl }
    val base = webUrl(declared) ?: return null
    val login = source as? WebViewLoginSource
    return SourceWeb(
        baseUrl = base,
        site = siteOf(base) ?: return null,
        loginUrl = login?.let { webUrl(guarded { it.loginUrl }) },
        loginSuccessUrl = login?.let { guarded { it.loginSuccessUrl } }?.trim()?.takeIf { it.isNotEmpty() && it.length <= 2048 },
    )
}

private fun webUrl(value: String?): String? {
    val url = value?.trim()?.toHttpUrlOrNull() ?: return null
    return url.toString().takeIf { it.length <= 2048 }
}

private inline fun <T> guarded(read: () -> T?): T? = try {
    read()
} catch (fatal: VirtualMachineError) {
    throw fatal
} catch (_: Throwable) {
    null
}
