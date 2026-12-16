package io.grimoire.desktop

import org.json.JSONObject
import java.nio.file.Path
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The keyring entry that holds the source cookie key. It is never the sign-in's entry. */
internal const val SOURCE_COOKIE_KEY_SERVICE = "io.grimoire.desktop.source-cookie-key"

/** The name a keyring shows for the source cookie key. */
internal const val SOURCE_COOKIE_KEY_LABEL = "Grimoire source cookies key"

/**
 * The keyring entry for the source cookie key of the library in [data] (the `--data` folder, or null for
 * the installed app). It is scoped like the sign-in ([cloudSessionAccount]) but under a service of its own,
 * so a cookie key and a session never replace or remove each other.
 */
internal fun sourceCookieKeyStore(
    data: Path?,
    localData: Path = localDataDirectory(),
    osName: String = System.getProperty("os.name"),
): CloudSessionStore =
    cloudSessionStore(cloudSessionAccount(data), SOURCE_COOKIE_KEY_SERVICE, localData, osName, SOURCE_COOKIE_KEY_LABEL)

/**
 * A key kept only in this process. Cookies sealed with it outlive a store but not a restart; it serves the
 * tests and anything that opens a cookie store without a keyring of its own.
 */
internal class ProcessCookieKeyStore : CloudSessionStore {
    private var text: String? = null

    @Synchronized override fun read(): String? = text

    @Synchronized override fun write(payload: String) {
        text = String(sessionBytes(payload), Charsets.UTF_8)
    }

    @Synchronized override fun clear() {
        text = null
    }

    companion object {
        val shared = ProcessCookieKeyStore()
    }
}

/** Why a cookie file could not be opened. The names are fixed categories, never anything from the file. */
internal class CookieFileException(val category: String) : Exception(category)

/**
 * AES-256-GCM for the cookie file: a fresh random 96-bit IV for every write, a 128-bit tag, and the
 * format name as associated data, so a file of another kind or version cannot pass for this one.
 */
internal object SourceCookieCipher {
    const val FORMAT = "grimoire-source-cookies"
    const val VERSION = 2
    const val ALGORITHM = "AES-256-GCM"
    private const val KEY_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private val associated = "$FORMAT/$VERSION/$ALGORITHM".toByteArray(Charsets.US_ASCII)
    private val random = SecureRandom()

    fun newKey(): SecretKey = SecretKeySpec(ByteArray(KEY_BYTES).also(random::nextBytes), "AES")

    /** The key as the keyring keeps it. */
    fun encodeKey(key: SecretKey): String = Base64.getEncoder().encodeToString(key.encoded)

    /** The key from the keyring's text, or null when the text is not a 256-bit key. */
    fun decodeKey(text: String): SecretKey? = runCatching { Base64.getDecoder().decode(text.trim()) }.getOrNull()
        ?.takeIf { it.size == KEY_BYTES }?.let { SecretKeySpec(it, "AES") }

    /** True when [root] is a sealed file rather than the plaintext of version 1. */
    fun isSealed(root: JSONObject): Boolean = root.optString("format") == FORMAT

    fun seal(key: SecretKey, plain: String): JSONObject {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(associated)
        val sealed = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val encoder = Base64.getEncoder()
        return JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("cipher", ALGORITHM)
            .put("iv", encoder.encodeToString(iv))
            .put("data", encoder.encodeToString(sealed))
    }

    /** The plaintext of [root]. Throws [CookieFileException] when it is not this format or fails its tag. */
    fun open(key: SecretKey, root: JSONObject): String {
        if (root.optInt("version") != VERSION || root.optString("cipher") != ALGORITHM) throw CookieFileException("unknown format")
        val decoder = Base64.getDecoder()
        val iv = runCatching { decoder.decode(root.getString("iv")) }.getOrNull()
        val sealed = runCatching { decoder.decode(root.getString("data")) }.getOrNull()
        if (iv == null || iv.size != IV_BYTES || sealed == null || sealed.size < TAG_BITS / 8) throw CookieFileException("malformed")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(associated)
        val plain = try {
            cipher.doFinal(sealed)
        } catch (_: AEADBadTagException) {
            throw CookieFileException("authentication failed")
        }
        return String(plain, Charsets.UTF_8)
    }
}
