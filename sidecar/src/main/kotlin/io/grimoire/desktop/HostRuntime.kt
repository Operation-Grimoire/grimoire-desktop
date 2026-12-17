package io.grimoire.desktop

import java.util.Properties

/** Generated from the same catalog values that resolve the host's dependencies. */
object HostRuntime {
    private val properties = Properties().apply {
        checkNotNull(HostRuntime::class.java.getResourceAsStream("/host.properties")).use(::load)
    }
    val githubClient: String = properties.getProperty("github.client", "")
    val aptabaseKey: String = properties.getProperty("aptabase.key", "")
    val apiVersion: String = checkNotNull(properties.getProperty("api.version"))
    val jsonCoordinate: String = checkNotNull(properties.getProperty("json.coordinate"))

    /** Legacy build property. Sign-in is available independently of this flag. */
    val cloudAuth: Boolean = checkNotNull(properties.getProperty("cloud.auth")).toBooleanStrict()
}
