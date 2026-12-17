package io.grimoire.desktop

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.nio.file.Path

internal fun githubStore(data: Path?): CloudSessionStore {
    val account = cloudSessionAccount(data)
    val service = "io.grimoire.desktop.github"
    return if (System.getProperty("os.name").startsWith("Windows")) WindowsCredential("$service.$account")
    else cloudSessionStore(account, service, label = "Grimoire GitHub")
}

// WinCred CREDENTIALW. Keep the credential in Windows Credential Manager, local to this machine.
@Structure.FieldOrder("flags", "type", "target", "comment", "writtenLow", "writtenHigh",
    "sizeBytes", "blob", "persist", "count", "attributes", "alias", "user")
internal class Credential(pointer: Pointer? = null) : Structure(pointer) {
    @JvmField var flags = 0
    @JvmField var type = 1 // CRED_TYPE_GENERIC
    @JvmField var target: WString? = null
    @JvmField var comment: WString? = null
    @JvmField var writtenLow = 0
    @JvmField var writtenHigh = 0
    @JvmField var sizeBytes = 0
    @JvmField var blob: Pointer? = null
    @JvmField var persist = 2 // CRED_PERSIST_LOCAL_MACHINE
    @JvmField var count = 0
    @JvmField var attributes: Pointer? = null
    @JvmField var alias: WString? = null
    @JvmField var user: WString? = null
}

private interface WinCred : StdCallLibrary {
    fun CredReadW(name: WString, type: Int, flags: Int, out: PointerByReference): Boolean
    fun CredWriteW(value: Credential, flags: Int): Boolean
    fun CredDeleteW(name: WString, type: Int, flags: Int): Boolean
    fun CredFree(pointer: Pointer)
}

private class WindowsCredential(service: String) : CloudSessionStore {
    private val api by lazy { Native.load("Advapi32", WinCred::class.java) }
    private val name = WString(service)

    override fun read(): String? {
        val out = PointerByReference()
        if (!api.CredReadW(name, 1, 0, out)) {
            check(Native.getLastError() == 1168) // ERROR_NOT_FOUND
            return null
        }
        return try {
            val value = Credential(out.value).apply { read() }
            require(value.sizeBytes in 1..2560)
            String(value.blob!!.getByteArray(0, value.sizeBytes), Charsets.UTF_8)
        } finally { api.CredFree(out.value) }
    }

    override fun write(payload: String) {
        val bytes = sessionBytes(payload)
        Memory(bytes.size.toLong()).use { memory ->
            memory.write(0, bytes, 0, bytes.size)
            val value = Credential().apply {
                target = name
                user = WString("GitHub")
                sizeBytes = bytes.size
                blob = memory
            }
            check(api.CredWriteW(value, 0))
        }
    }

    override fun clear() {
        check(api.CredDeleteW(name, 1, 0) || Native.getLastError() == 1168)
    }
}
