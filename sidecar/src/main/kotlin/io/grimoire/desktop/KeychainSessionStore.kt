package io.grimoire.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference

/** A session as a generic password in the macOS login keychain. [label] is the name Keychain Access shows. */
internal class KeychainSessionStore(
    private val service: String,
    private val account: String,
    private val label: String = CLOUD_SESSION_LABEL,
) : CloudSessionStore {
    @Synchronized
    override fun read(): String? = keychain { api ->
        val found = PointerByReference()
        val status = api.security.SecItemCopyMatching(
            item(kSecReturnData to api.cfTrue), found)
        if (status == NOT_FOUND) return null
        check(status, "read")
        val data = found.value ?: throw CloudSessionStoreException.Unreadable("no data")
        try {
            val length = api.foundation.CFDataGetLength(data).toInt()
            if (length == 0) throw CloudSessionStoreException.Unreadable("empty")
            String(api.foundation.CFDataGetBytePtr(data).getByteArray(0, length), Charsets.UTF_8)
        } finally {
            api.foundation.CFRelease(data)
        }
    }

    @Synchronized
    override fun write(payload: String) {
        val bytes = sessionBytes(payload)
        keychain { api ->
            val data = own(api.foundation.CFDataCreate(null, bytes, NativeLong(bytes.size.toLong())))
            // An update replaces the value in one step. Deleting and adding could lose the session between the two.
            val updated = api.security.SecItemUpdate(item(), dictionary(kSecValueData to data))
            if (updated != NOT_FOUND) return check(updated, "update")
            check(api.security.SecItemAdd(item(kSecAttrLabel to string(label), kSecValueData to data), null), "add")
        }
    }

    @Synchronized
    override fun clear() = keychain { api ->
        val status = api.security.SecItemDelete(item())
        if (status != NOT_FOUND) check(status, "clear")
    }

    private fun check(status: Int, action: String) {
        when (status) {
            0 -> Unit
            USER_CANCELED, AUTH_FAILED, INTERACTION_NOT_ALLOWED -> throw CloudSessionStoreException.Locked("$action: $status")
            NOT_AVAILABLE, NO_DEFAULT_KEYCHAIN -> throw CloudSessionStoreException.Unavailable("$action: $status")
            else -> throw CloudSessionStoreException.Failed("$action: $status")
        }
    }

    private inline fun <T> keychain(block: Call.(MacApi) -> T): T = withNativeLibrary("Keychain") {
        val call = Call(MacApi.loaded)
        try {
            call.block(call.api)
        } finally {
            call.release()
        }
    }

    /** The Core Foundation objects of one call, all released at its end. */
    private inner class Call(val api: MacApi) {
        private val owned = ArrayList<Pointer>()

        fun own(created: Pointer?): Pointer =
            created?.also(owned::add) ?: throw CloudSessionStoreException.Failed("out of memory")

        fun string(value: String): Pointer = own(api.foundation.CFStringCreateWithCString(null, value, UTF8_ENCODING))

        fun dictionary(vararg entries: Pair<String, Pointer>): Pointer {
            val result = own(api.foundation.CFDictionaryCreateMutable(null, NativeLong(0), api.keyCallbacks, api.valueCallbacks))
            entries.forEach { (key, value) -> api.foundation.CFDictionarySetValue(result, api.constant(key), value) }
            return result
        }

        /** This store's item, as a query or with the attributes of a new one. */
        fun item(vararg more: Pair<String, Pointer>): Pointer = dictionary(
            "kSecClass" to api.constant("kSecClassGenericPassword"),
            "kSecAttrService" to string(service),
            "kSecAttrAccount" to string(account),
            *more,
        )

        fun release() = owned.asReversed().forEach(api.foundation::CFRelease)
    }

    private class MacApi private constructor() {
        val foundation: CoreFoundation = Native.load("CoreFoundation", CoreFoundation::class.java)
        val security: Security = Native.load("Security", Security::class.java)
        private val foundationSymbols = NativeLibrary.getInstance("CoreFoundation")
        private val securitySymbols = NativeLibrary.getInstance("Security")

        val keyCallbacks: Pointer = foundationSymbols.getGlobalVariableAddress("kCFTypeDictionaryKeyCallBacks")
        val valueCallbacks: Pointer = foundationSymbols.getGlobalVariableAddress("kCFTypeDictionaryValueCallBacks")
        val cfTrue: Pointer = foundationSymbols.getGlobalVariableAddress("kCFBooleanTrue").getPointer(0)

        fun constant(name: String): Pointer = securitySymbols.getGlobalVariableAddress(name).getPointer(0)

        companion object {
            val loaded by lazy { MacApi() }
        }
    }

    internal interface CoreFoundation : Library {
        fun CFStringCreateWithCString(allocator: Pointer?, text: String, encoding: Int): Pointer?
        fun CFDataCreate(allocator: Pointer?, bytes: ByteArray, length: NativeLong): Pointer?
        fun CFDataGetLength(data: Pointer): NativeLong
        fun CFDataGetBytePtr(data: Pointer): Pointer
        fun CFDictionaryCreateMutable(allocator: Pointer?, capacity: NativeLong, keys: Pointer, values: Pointer): Pointer?
        fun CFDictionarySetValue(dictionary: Pointer, key: Pointer, value: Pointer)
        fun CFRelease(value: Pointer)
    }

    internal interface Security : Library {
        fun SecItemCopyMatching(query: Pointer, result: PointerByReference): Int
        fun SecItemAdd(attributes: Pointer, result: PointerByReference?): Int
        fun SecItemUpdate(query: Pointer, changes: Pointer): Int
        fun SecItemDelete(query: Pointer): Int
    }

    private companion object {
        const val kSecReturnData = "kSecReturnData"
        const val kSecValueData = "kSecValueData"
        const val kSecAttrLabel = "kSecAttrLabel"
        const val UTF8_ENCODING = 0x08000100

        const val NOT_FOUND = -25300
        const val USER_CANCELED = -128
        const val AUTH_FAILED = -25293
        const val INTERACTION_NOT_ALLOWED = -25308
        const val NOT_AVAILABLE = -25291
        const val NO_DEFAULT_KEYCHAIN = -25307
    }
}
