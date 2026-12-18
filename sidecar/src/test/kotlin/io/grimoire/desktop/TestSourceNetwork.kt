package io.grimoire.desktop

import io.grimoire.api.network.SourceHttpPlatform
import io.grimoire.api.network.SourceNetwork
import okhttp3.CookieJar

/** An HttpSource builds its client from the host's platform, which a process installs once; tests share this one. */
@Synchronized
internal fun installTestSourceNetwork() {
    runCatching {
        SourceNetwork.install(object : SourceHttpPlatform {
            override val cookieJar = CookieJar.NO_COOKIES
            override val userAgent = "Test"
        })
    }
}
