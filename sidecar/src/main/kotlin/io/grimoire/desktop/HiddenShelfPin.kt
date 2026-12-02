package io.grimoire.desktop

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal object HiddenShelfPin {
    private const val ROUNDS = 600_000
    private val random = SecureRandom()
    private val encoder = Base64.getEncoder()
    private val decoder = Base64.getDecoder()

    fun isValid(pin: String): Boolean = pin.length in 6..12 && pin.all { it in '0'..'9' }

    fun hash(pin: String): String {
        require(isValid(pin)) { "Use 6 to 12 digits for the hidden shelves PIN" }
        val salt = ByteArray(16).also(random::nextBytes)
        return "${encoder.encodeToString(salt)}:${encoder.encodeToString(derive(pin, salt))}"
    }

    fun matches(pin: String, record: String): Boolean {
        if (!isValid(pin)) return false
        val (salt, expected) = record.split(':', limit = 2)
        return MessageDigest.isEqual(decoder.decode(expected), derive(pin, decoder.decode(salt)))
    }

    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, ROUNDS, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }
}
