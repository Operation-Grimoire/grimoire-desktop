package io.grimoire.desktop

import java.io.IOException
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Keeps one signed-in session between starts, as one opaque text of a few KiB.
 *
 * Every call blocks, and may wait for the person to unlock their keyring, so call it on
 * `Dispatchers.IO`. Failures are [CloudSessionStoreException]s, which never hold any of the text.
 */
internal interface CloudSessionStore {
    /** The stored session, or null when there is none. It never deletes one it cannot read. */
    fun read(): String?

    /** Replaces the stored session as a whole: after a failure or a crash the old one is still there. */
    fun write(payload: String)

    /** Removes the stored session, readable or not. Does nothing when there is none. */
    fun clear()
}

/**
 * Why the session could not be read, written or removed. The messages are fixed texts and a system error
 * code. There is no cause, because a library's own message is not ours to vouch for.
 */
internal sealed class CloudSessionStoreException(message: String) : IOException(message) {
    /** This computer has no secret storage that answers, for example Linux without a keyring. */
    class Unavailable(detail: String) : CloudSessionStoreException("No secret storage is available ($detail)")

    /** The storage is there but stayed locked, or the person refused access. Asking again later can work. */
    class Locked(detail: String) : CloudSessionStoreException("The secret storage is locked or refused access ($detail)")

    /**
     * Something is stored, but it is damaged or belongs to another user or computer. To recover,
     * [CloudSessionStore.clear] it and sign in again.
     */
    class Unreadable(detail: String) : CloudSessionStoreException("The stored session cannot be read ($detail)")

    /** Any other failure. */
    class Failed(detail: String) : CloudSessionStoreException("The secret storage failed ($detail)")
}

internal const val CLOUD_SESSION_SERVICE = "io.grimoire.desktop.cloud-session"

/** The name a keyring shows for the sign-in. */
internal const val CLOUD_SESSION_LABEL = "Grimoire sign-in"

/**
 * The store entry for the library in [data], the folder given with `--data`. The installed app, with
 * no such folder, keeps `default`. Any other folder gets an entry of its own, so a second copy of the
 * app never restores, replaces or revokes the session of the installed one.
 */
internal fun cloudSessionAccount(data: Path?): String {
    if (data == null) return "default"
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(data.toAbsolutePath().normalize().toString().toByteArray(Charsets.UTF_8))
    return "data-" + digest.take(16).joinToString("") { "%02x".format(it) }
}

/**
 * The store of this operating system: the Keychain on macOS, a DPAPI-protected file in [localData] on
 * Windows, and the Secret Service elsewhere. [account] separates sessions that must not share an entry.
 * Opening a store touches nothing; a missing keyring shows at the first call.
 */
internal fun cloudSessionStore(
    account: String = "default",
    service: String = CLOUD_SESSION_SERVICE,
    localData: Path = localDataDirectory(),
    osName: String = System.getProperty("os.name"),
    label: String = CLOUD_SESSION_LABEL,
): CloudSessionStore {
    require(account.isNotEmpty() && account.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) { "Unsuitable account name" }
    return when {
        osName.startsWith("Windows") -> ProtectedFileSessionStore(localData.resolve("$service.$account.bin"), DpapiProtection)
        osName.startsWith("Mac") -> KeychainSessionStore(service, account, label)
        else -> SecretServiceSessionStore(service, account, label)
    }
}

/** Not the roaming `APPDATA` of the library: a session belongs to one computer. Only Windows keeps a file in it. */
internal fun localDataDirectory(): Path =
    Paths.get(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "GrimoireDesktop")

/** The bytes to store. A NUL would end the text early in the Secret Service, so no store takes one. */
internal fun sessionBytes(payload: String): ByteArray {
    require(payload.isNotEmpty() && '\u0000' !in payload) { "A session must be text without NUL characters" }
    return payload.toByteArray(Charsets.UTF_8)
}

/** Runs [block] with a native library. One that is missing or does not load means the storage is not there. */
internal inline fun <T> withNativeLibrary(name: String, block: () -> T): T =
    try {
        block()
    } catch (failure: LinkageError) {
        throw CloudSessionStoreException.Unavailable("$name: ${failure.javaClass.simpleName}")
    }
