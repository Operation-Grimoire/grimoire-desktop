package io.grimoire.desktop

import io.grimoire.reading.sync.SqlSyncStore
import io.grimoire.reading.sync.SyncClock
import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase

/** What the user can do with a library that was last synced with another account. */
internal enum class AccountSwitchChoice {
    /** Clears the library on this computer and takes the new account's. The one to recommend. */
    REPLACE_LOCAL_LIBRARY,

    /** Sends this library to the new account, merged with what that has. */
    MERGE_INTO_NEW_ACCOUNT,
}

/**
 * The library here was last synced with [previousAccountId], and [accountId] is signed in now.
 * Nothing syncs until the user makes an [AccountSwitchChoice].
 */
internal data class AccountSwitch(
    val previousAccountId: String,
    val accountId: String,
    /** The novels in the library here, imported books included. */
    val novels: Int,
    /** The imported EPUB and TXT books among them. No account has these: replacing the library removes them. */
    val importedBooks: Int,
    /** This computer has custom repositories or installed extensions that may sync with the new account. */
    val localExtensions: Boolean = false,
)

/** Thrown before anything is read from or written to the library for the new account. */
internal class AccountChoiceRequiredException(val switch: AccountSwitch) :
    IllegalStateException("The library on this computer was last synced with another account")

/**
 * Whether a library can sync with [newAccount] without asking. Both apps follow this rule: one that
 * is empty, was never synced, or was last synced with the same account can. Any other holds what
 * belongs to [lastSynced], which must never reach another account unless the user says so.
 */
internal fun needsAccountChoice(libraryIsEmpty: Boolean, lastSynced: String?, newAccount: String): Boolean =
    !libraryIsEmpty && lastSynced != null && lastSynced != newAccount

/**
 * Which account the library belongs to, kept with the library. Every call is part of the sync
 * transaction whose [sql] it is given.
 */
internal class LibraryAccount(private val sql: SyncSql, private val clock: SyncClock = SyncClock.SYSTEM) {
    /**
     * The account the library was last synced with. It stays after a sign-out. A library that synced
     * before this was kept still says it in its sync state.
     */
    fun lastSynced(): String? =
        sql.query("SELECT value FROM settings WHERE name = ?", listOf(LAST_SYNCED)) { it.text(0) }.firstOrNull() ?: syncing()

    /** The account the sync tables hold state of, or null when they are empty. */
    fun syncing(): String? = sql.query("SELECT account FROM sync_state WHERE id = 1") { it.text(0) }.firstOrNull()

    /** This computer's device id, when it is one of [accountId]'s. */
    fun deviceId(accountId: String): String? =
        sql.query("SELECT deviceId FROM sync_state WHERE id = 1 AND account = ?", listOf(accountId)) { it.text(0) }.firstOrNull()

    /** What the user has to decide before [accountId] can sync this library, or null. */
    fun switchTo(accountId: String): AccountSwitch? {
        val last = lastSynced()
        val (novels, imported) = sql.query(
            "SELECT COUNT(*), COALESCE(SUM(source_id = $ANDROID_LOCAL_SOURCE_ID), 0) FROM books WHERE favorite = 1",
        ) { it.long(0)!!.toInt() to it.long(1)!!.toInt() }.single()
        // Shelves are synced too, so a library that has only those is not empty.
        val localExtensions = sql.query(
            "SELECT (SELECT COUNT(*) FROM extension_repositories WHERE builtin=0) + (SELECT COUNT(*) FROM installed_extensions)",
        ) { it.long(0)!! > 0 }.single()
        val empty = novels == 0 && !localExtensions && sql.query("SELECT 1 FROM categories LIMIT 1") { true }.isEmpty()
        return if (last != null && needsAccountChoice(empty, last, accountId)) {
            AccountSwitch(last, accountId, novels, imported, localExtensions)
        } else null
    }

    /**
     * Makes the library [accountId]'s, from before the first of it is sent. Sync state of another
     * account goes: its queue and its records say nothing about this one's.
     */
    suspend fun claim(accountId: String) {
        val syncing = syncing()
        if ((syncing ?: lastSynced())?.let { it != accountId } == true) {
            leave()
            // For this account it is a first sign-in: what this computer said or heard in the other one counts for nothing.
            LastKnown.clear(sql)
            // Its categories get ids of their own there.
            sql.execute("DELETE FROM sync_category_rows")
            SignIns.clear(sql)
            SourceChapters.forgetDecisions(sql)
            SourceChapters.forgetChanges(sql)
            RetainedPlaces.clear(sql)
            OutsideLibrary.forgetAccount(sql)
            sql.execute("DELETE FROM settings WHERE name = ?", listOf(DesktopLibraryMirror.SIGNED_OUT_AT))
        }
        sql.execute(
            "INSERT INTO settings (name, value) VALUES (?, ?) ON CONFLICT(name) DO UPDATE SET value = excluded.value",
            listOf(LAST_SYNCED, accountId),
        )
    }

    /**
     * Takes the library out of sync: no triggers, no notes and empty sync tables. The library itself
     * and [lastSynced] stay. If sync starts again, it starts as a first sync.
     */
    suspend fun leave() {
        val last = lastSynced()
        DesktopLibraryMirror(clock = clock).uninstall(sql)
        sql.execute("DELETE FROM local_extension_dismissals")
        sql.execute("DELETE FROM extension_sibling_probes")
        sql.execute("DELETE FROM settings WHERE name IN ('extension_sync','extension_replace','sync_endpoint')")
        sql.execute("DELETE FROM locker_rest")
        sql.execute("UPDATE locker_queue SET reason=NULL,synced=0")
        sql.execute("DELETE FROM sync_history")
        sql.execute("DELETE FROM chapter_holds WHERE account IS NOT NULL")
        sql.execute("DELETE FROM sync_reentry")
        sql.execute("DELETE FROM sync_absent_marks")
        sql.execute("DELETE FROM sync_retractions")
        // `clear` in this transaction, so that the triggers and the tables go together or not at all.
        SqlSyncStore(object : SyncSqlDatabase {
            override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = block(sql)
        }).clear()
        if (last != null) sql.execute("INSERT OR IGNORE INTO settings (name, value) VALUES (?, ?)", listOf(LAST_SYNCED, last))
        // The hidden category PIN stays, and the lock sync held goes with the tables: the next account's first
        // sync takes its own lock, or sends this PIN when it has none.
        sql.execute("DELETE FROM settings WHERE name = ?", listOf(HiddenShelfLock.BINDING))
        // Kept offers belong to the account that signed out and are never carried to another.
        sql.execute("DELETE FROM kept_places")
        // Clear adopted-resume provenance so a subsequent sign-in never confuses it with a new account.
        sql.execute(
            "UPDATE books SET metadata = json_remove(metadata, '$.resumeAdopted', '$.resumeServiceAt') " +
                "WHERE json_extract(metadata, '$.resumeAdopted') = 1 OR json_extract(metadata, '$.resumeServiceAt') IS NOT NULL",
        )
    }

    /**
     * Empties the library for [accountId]'s: the novels with their chapters, read state and queued
     * downloads, the shelves and the reading history. The original files of imported books stay in
     * the data folder: a book the new account has comes back with its file, with no download. Call
     * [LocalLibrary.forgetPositions] when the transaction is done.
     */
    suspend fun replaceLibrary(accountId: String) {
        // First, or every row that goes would be noted as a removal.
        leave()
        // Everything kept for a book goes with its row.
        sql.execute("DELETE FROM chapter_holds")
        sql.execute("DELETE FROM books")
        sql.execute("DELETE FROM categories")
        sql.execute("DELETE FROM sync_category_rows")
        // Nothing of it is left here to compare with what the account was known to have.
        LastKnown.clear(sql)
        RetainedPlaces.clear(sql)
        sql.execute("DELETE FROM opened_history")
        claim(accountId)
        sql.execute("INSERT OR REPLACE INTO settings VALUES('extension_replace','1')")
    }

    private companion object {
        const val LAST_SYNCED = "last_synced_account"
    }
}
