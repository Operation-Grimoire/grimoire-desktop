package io.grimoire.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Consent on this device is never included in a library backup. */
internal class ShelfVerification(private val file: Path, private val pin: () -> String?) {
    private var pending: Pair<String, String>? = null

    private fun enrolled(): String? {
        val record = pin() ?: return null
        return record.takeIf { runCatching { Files.readString(file) }.getOrNull() == sha256(it.toByteArray()) }
    }

    @Synchronized fun enabled() = enrolled() != null

    @Synchronized fun configure(enabled: Boolean, unlocked: Boolean) {
        pending = null
        if (!enabled) Files.deleteIfExists(file)
        else {
            check(unlocked)
            Files.writeString(file, sha256(checkNotNull(pin()).toByteArray()))
        }
    }

    /**
     * The PIN here changed from [before] to [after]: re-hashed, replaced here, or taken from another device.
     * Biometric unlock stays on for a PIN this computer had it on for, and goes with a removed PIN.
     */
    @Synchronized fun rebind(before: String?, after: String?) {
        pending = null
        if (after == null) Files.deleteIfExists(file)
        else if (before != null && runCatching { Files.readString(file) }.getOrNull() == sha256(before.toByteArray())) {
            Files.writeString(file, sha256(after.toByteArray()))
        }
    }

    @Synchronized fun challenge(): String? {
        pending = enrolled()?.let { UUID.randomUUID().toString() to it }
        return pending?.first
    }

    @Synchronized fun consume(id: String): Boolean {
        val value = pending ?: return false
        pending = null
        return id == value.first && value.second == enrolled()
    }
}
