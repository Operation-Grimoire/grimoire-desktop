package io.grimoire.desktop

import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference

/** A session in the desktop's keyring (GNOME Keyring, KWallet, KeePassXC) through `libsecret`. [label] is the name it shows. */
internal class SecretServiceSessionStore(
    private val service: String,
    private val account: String,
    private val label: String = CLOUD_SESSION_LABEL,
) : CloudSessionStore {
    @Synchronized
    override fun read(): String? = keyring { api, schema, attributes, error ->
        val found = api.secret.secret_password_lookupv_sync(schema, attributes, null, error)
        api.check(error, "read")
        if (found == null) {
            api.refuseHidden(schema, attributes, error, "read")
            return null
        }
        try {
            found.getString(0, "UTF-8").ifEmpty { throw CloudSessionStoreException.Unreadable("empty") }
        } finally {
            api.secret.secret_password_free(found)
        }
    }

    @Synchronized
    override fun write(payload: String) {
        val text = sessionBytes(payload).let { it.copyOf(it.size + 1) }
        keyring { api, schema, attributes, error ->
            // The keyring replaces the entry with the same attributes in one step.
            val stored = api.secret.secret_password_storev_sync(schema, attributes, "default", label, text, null, error)
            api.check(error, "write")
            if (stored == 0) throw CloudSessionStoreException.Locked("write")
        }
    }

    @Synchronized
    override fun clear() = keyring { api, schema, attributes, error ->
        val removed = api.secret.secret_password_clearv_sync(schema, attributes, null, error)
        api.check(error, "clear")
        if (removed == 0) api.refuseHidden(schema, attributes, error, "clear")
    }

    private inline fun <T> keyring(block: (LinuxApi, Pointer, Pointer, PointerByReference) -> T): T = withNativeLibrary("libsecret") {
        val api = LinuxApi.loaded
        val attributes = api.table("service" to api.glib.g_intern_string(service), "account" to api.glib.g_intern_string(account))
        try {
            block(api, api.schema, attributes, PointerByReference())
        } finally {
            api.glib.g_hash_table_unref(attributes)
        }
    }

    private class LinuxApi private constructor() {
        val glib: GLib = Native.load("libglib-2.0.so.0", GLib::class.java)
        val secret: Secret = Native.load("libsecret-1.so.0", Secret::class.java)
        private val hash: Function = NativeLibrary.getInstance("libglib-2.0.so.0").getFunction("g_str_hash")
        private val equal: Function = NativeLibrary.getInstance("libglib-2.0.so.0").getFunction("g_str_equal")
        private val unref: Function = NativeLibrary.getInstance("libgobject-2.0.so.0").getFunction("g_object_unref")

        /**
         * Both attributes are text, which is type 0. Entries are found by them and not by the schema's name:
         * GNOME Keyring finds none by that name while it is locked, and the session would look gone.
         */
        val schema: Pointer = table("service" to null, "account" to null).let { types ->
            try {
                secret.secret_schema_newv(CLOUD_SESSION_SERVICE, DONT_MATCH_NAME, types)
            } finally {
                glib.g_hash_table_unref(types)
            }
        }

        /** The table keeps the pointers only, so the texts are interned: GLib never frees those. */
        fun table(vararg entries: Pair<String, Pointer?>): Pointer {
            val result = glib.g_hash_table_new(hash, equal)
            entries.forEach { (key, value) -> glib.g_hash_table_insert(result, glib.g_intern_string(key), value) }
            return result
        }

        /** Throws the failure in [error], if there is one, by its kind and number and without its message. */
        fun check(error: PointerByReference, action: String) {
            val failure = error.value ?: return
            val domain = glib.g_quark_to_string(failure.getInt(0)).orEmpty()
            val code = failure.getInt(4)
            glib.g_error_free(failure)
            error.value = null
            val detail = "$action: $domain $code"
            throw when {
                domain == "secret-error" && code == SECRET_IS_LOCKED -> CloudSessionStoreException.Locked(detail)
                domain == "g-io-error-quark" && code == IO_CANCELLED -> CloudSessionStoreException.Locked(detail)
                domain == "secret-error" -> CloudSessionStoreException.Failed(detail)
                // Anything else is the message bus: no bus, nobody on it who keeps secrets, or no answer.
                else -> CloudSessionStoreException.Unavailable(detail)
            }
        }

        /** An entry in a keyring that stayed locked looks like no entry, until it is searched for without opening it. */
        fun refuseHidden(schema: Pointer, attributes: Pointer, error: PointerByReference, action: String) {
            val found = secret.secret_password_searchv_sync(schema, attributes, 0, null, error)
            if (found != null) glib.g_list_free_full(found, unref)
            check(error, action)
            if (found != null) throw CloudSessionStoreException.Locked(action)
        }

        companion object {
            val loaded by lazy { LinuxApi() }
        }
    }

    internal interface GLib : Library {
        fun g_intern_string(text: String): Pointer
        fun g_hash_table_new(hash: Pointer, equal: Pointer): Pointer
        fun g_hash_table_insert(table: Pointer, key: Pointer, value: Pointer?): Int
        fun g_hash_table_unref(table: Pointer)
        fun g_list_free_full(list: Pointer, free: Pointer)
        fun g_quark_to_string(quark: Int): String?
        fun g_error_free(error: Pointer)
    }

    internal interface Secret : Library {
        fun secret_schema_newv(name: String, flags: Int, attributeTypes: Pointer): Pointer
        fun secret_password_lookupv_sync(schema: Pointer, attributes: Pointer, cancellable: Pointer?, error: PointerByReference): Pointer?
        fun secret_password_storev_sync(schema: Pointer, attributes: Pointer, collection: String, label: String, password: ByteArray,
            cancellable: Pointer?, error: PointerByReference): Int
        fun secret_password_clearv_sync(schema: Pointer, attributes: Pointer, cancellable: Pointer?, error: PointerByReference): Int
        fun secret_password_searchv_sync(schema: Pointer, attributes: Pointer, flags: Int, cancellable: Pointer?, error: PointerByReference): Pointer?
        fun secret_password_free(password: Pointer)
    }

    private companion object {
        const val DONT_MATCH_NAME = 2
        const val SECRET_IS_LOCKED = 2
        const val IO_CANCELLED = 19
    }
}
