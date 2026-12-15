package io.grimoire.desktop

import com.sun.jna.LastErrorException
import com.sun.jna.platform.win32.Advapi32
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinCrypt
import com.sun.jna.platform.win32.WinNT
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions

/** Encrypts for this user on this computer. Both calls throw [CloudSessionStoreException]. */
internal interface SessionProtection {
    fun protect(plain: ByteArray): ByteArray
    fun unprotect(stored: ByteArray): ByteArray
}

/**
 * A session in an encrypted file that only this user can open. Windows uses it instead of the
 * Credential Manager, whose entries hold 2,560 bytes at most.
 */
internal class ProtectedFileSessionStore(
    private val file: Path,
    private val protection: SessionProtection,
) : CloudSessionStore {
    private val temp = file.resolveSibling("${file.fileName}.tmp")

    @Synchronized
    override fun read(): String? {
        val stored = files("read") {
            try {
                if (Files.size(file) > MAX_FILE_BYTES) throw CloudSessionStoreException.Unreadable("too large")
                Files.readAllBytes(file)
            } catch (_: NoSuchFileException) {
                return null
            }
        }
        val plain = protection.unprotect(stored)
        return try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(plain)).toString()
        } catch (_: CharacterCodingException) {
            throw CloudSessionStoreException.Unreadable("not text")
        }
    }

    @Synchronized
    override fun write(payload: String) {
        val stored = protection.protect(sessionBytes(payload))
        files("write") {
            Files.createDirectories(file.toAbsolutePath().parent)
            Files.deleteIfExists(temp)
            try {
                Files.createFile(temp, *ownerOnly())
                FileChannel.open(temp, WRITE).use { channel ->
                    val bytes = ByteBuffer.wrap(stored)
                    while (bytes.hasRemaining()) channel.write(bytes)
                    channel.force(true)
                }
                replace()
            } finally {
                runCatching { Files.deleteIfExists(temp) }
            }
        }
    }

    @Synchronized
    override fun clear() {
        files("clear") {
            Files.deleteIfExists(temp)
            Files.deleteIfExists(file)
        }
    }

    /** On Windows a virus scanner can hold the old file open for a moment, and then it cannot be replaced. */
    private fun replace() {
        repeat(REPLACE_ATTEMPTS - 1) {
            try {
                Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
                return
            } catch (_: IOException) {
                Thread.sleep(REPLACE_RETRY_MS)
            }
        }
        Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
    }

    private fun ownerOnly(): Array<FileAttribute<*>> {
        val views = file.fileSystem.supportedFileAttributeViews()
        return when {
            "posix" in views -> arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            "acl" in views -> windowsOwnerOnly()?.let { arrayOf(it) } ?: emptyArray()
            else -> emptyArray()
        }
    }

    /**
     * Full access for this user and nobody else. Null when Windows cannot name the user: the file then
     * inherits the access of the user's own profile folder, and is encrypted either way.
     */
    private fun windowsOwnerOnly(): FileAttribute<List<AclEntry>>? = try {
        val user = file.fileSystem.userPrincipalLookupService.lookupPrincipalByName(windowsUser())
        val entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(user)
            .setPermissions(AclEntryPermission.entries.toSet()).build()
        object : FileAttribute<List<AclEntry>> {
            override fun name() = "acl:acl"
            override fun value() = listOf(entry)
        }
    } catch (_: IOException) {
        null
    } catch (_: LastErrorException) {
        null
    }

    private inline fun <T> files(action: String, block: () -> T): T =
        try {
            block()
        } catch (failure: CloudSessionStoreException) {
            throw failure
        } catch (failure: IOException) {
            // Its message has the path, and with it the name of the user.
            throw CloudSessionStoreException.Failed("$action: ${failure.javaClass.simpleName}")
        }

    private companion object {
        const val MAX_FILE_BYTES = 1024L * 1024
        const val REPLACE_ATTEMPTS = 5
        const val REPLACE_RETRY_MS = 50L
    }
}

/** `DOMAIN\name` of the user this process runs as. The bare name can also be the name of the computer. */
internal fun windowsUser(): String {
    val token = WinNT.HANDLEByReference()
    if (!Advapi32.INSTANCE.OpenProcessToken(Kernel32.INSTANCE.GetCurrentProcess(), WinNT.TOKEN_QUERY, token)) {
        throw LastErrorException(Kernel32.INSTANCE.GetLastError())
    }
    try {
        return Advapi32Util.getTokenAccount(token.value).fqn
    } finally {
        Kernel32.INSTANCE.CloseHandle(token.value)
    }
}

/** Windows' own encryption with the signed-in user's key. It never shows a prompt. */
internal object DpapiProtection : SessionProtection {
    override fun protect(plain: ByteArray): ByteArray = withNativeLibrary("DPAPI") {
        try {
            Crypt32Util.cryptProtectData(plain, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN)
        } catch (failure: LastErrorException) {
            throw CloudSessionStoreException.Failed("DPAPI error ${failure.errorCode}")
        }
    }

    override fun unprotect(stored: ByteArray): ByteArray = withNativeLibrary("DPAPI") {
        // Windows takes no empty input, and an empty file is as damaged as any other.
        if (stored.isEmpty()) throw CloudSessionStoreException.Unreadable("empty")
        try {
            Crypt32Util.cryptUnprotectData(stored, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN)
        } catch (failure: LastErrorException) {
            throw CloudSessionStoreException.Unreadable("DPAPI error ${failure.errorCode}")
        }
    }
}
