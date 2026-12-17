package io.grimoire.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Device-local consent is never included in a library backup. */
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
