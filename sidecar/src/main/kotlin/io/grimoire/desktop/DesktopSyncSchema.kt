package io.grimoire.desktop

import io.grimoire.reading.sync.SyncSchema
import java.sql.Connection

/**
 * The tables sync adds to the desktop database: reading-core's store ([SyncSchema]) and the
 * tables the desktop mirror and the Book Locker keep. Nothing reads or writes them until sync is set up on this computer.
 * Every statement is `IF NOT EXISTS`, so running them again changes nothing.
 */
internal object DesktopSyncSchema {
    const val ABSENT_MARKS = """CREATE TABLE IF NOT EXISTS sync_absent_marks(
        novel_id TEXT NOT NULL, chapter_url TEXT NOT NULL, at INTEGER NOT NULL, epoch TEXT,
        wall INTEGER NOT NULL, counter INTEGER NOT NULL, device TEXT NOT NULL,
        PRIMARY KEY(novel_id,chapter_url))"""
    // Kept across sign-out, scoped to the exact attachment requested by this account.
    const val SOURCE_REQUESTS = """CREATE TABLE IF NOT EXISTS source_file_requests(
        account TEXT NOT NULL, novelId TEXT NOT NULL, sha256 TEXT NOT NULL,
        retries INTEGER NOT NULL DEFAULT 0, settled INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY(account,novelId,sha256))"""
    val statements: List<String> = SyncSchema.statements + listOf(
        ABSENT_MARKS,
        SOURCE_REQUESTS,
        // These decisions belong to one account on this computer. A missing sibling is
        // not a dismissal and stops mattering as soon as the actual Desktop slot arrives.
        "CREATE TABLE IF NOT EXISTS local_extension_dismissals(kind TEXT, id TEXT, PRIMARY KEY(kind,id))",
        "CREATE TABLE IF NOT EXISTS extension_sibling_probes(repo_id TEXT PRIMARY KEY NOT NULL)",
        // Library rows that changed and are not yet queued as edits. Triggers only insert; sync
        // deletes the rows it has queued. A row is named by its key, not a row id: `books` has a
        // composite key, and chapters live in its metadata.
        """
        CREATE TABLE IF NOT EXISTS sync_changes (
            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
            kind TEXT NOT NULL,
            field TEXT NOT NULL,
            at INTEGER NOT NULL,
            source_id INTEGER,
            novel_url TEXT,
            chapter_url TEXT,
            category_id INTEGER
        )
        """,
        // The notes of one row, for a library that is queued in chunks.
        "CREATE INDEX IF NOT EXISTS sync_changes_row ON sync_changes (source_id, novel_url, chapter_url)",
        // The sync id (cat_…) of each category row that has one. Row ids differ between devices.
        """
        CREATE TABLE IF NOT EXISTS sync_category_rows (
            local_id INTEGER PRIMARY KEY NOT NULL,
            id TEXT NOT NULL UNIQUE
        )
        """,
        // Per account, the imported books whose file this computer saw in the Book Locker (`cloud`), and those
        // whose file left it or was deleted from it (`local`): those stay on this computer until a person
        // uploads them again. As Android's `book_locker_files`.
        """
        CREATE TABLE IF NOT EXISTS book_locker_files (
            account TEXT NOT NULL,
            novelId TEXT NOT NULL,
            state TEXT NOT NULL,
            PRIMARY KEY (account, novelId)
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS novel_files (
            novelId TEXT PRIMARY KEY NOT NULL,
            source_id INTEGER NOT NULL,
            novel_url TEXT NOT NULL,
            sha256 TEXT NOT NULL, size INTEGER NOT NULL,
            format TEXT NOT NULL, mediaType TEXT NOT NULL, fileName TEXT,
            autoUpload INTEGER NOT NULL DEFAULT 0,
            uploadAccount TEXT,
            manual INTEGER NOT NULL DEFAULT 0,
            storedAs TEXT,
            UNIQUE(source_id, novel_url),
            FOREIGN KEY(source_id, novel_url) REFERENCES books(source_id, novel_url) ON DELETE CASCADE ON UPDATE CASCADE
        )
        """,
        // What each chapter of a source EPUB is known by, so that another edition of the file finds the same chapters
        // again: the hash of its letters and of its pictures, its titles one to a line, whether the book lists it, and
        // what else is known of it (stamps of sync's records of it, "sent again", when the reader last decided).
        // A chapter the file no longer has but was read keeps an `absent:` address and is not listed.
        """
        CREATE TABLE IF NOT EXISTS source_chapter_identities (
            source_id INTEGER NOT NULL,
            novel_url TEXT NOT NULL,
            chapter_url TEXT NOT NULL,
            text TEXT NOT NULL DEFAULT '',
            pictures TEXT NOT NULL DEFAULT '',
            titles TEXT NOT NULL DEFAULT '',
            listed INTEGER NOT NULL DEFAULT 1,
            others TEXT NOT NULL DEFAULT '',
            PRIMARY KEY (source_id, novel_url, chapter_url),
            FOREIGN KEY (source_id, novel_url) REFERENCES books(source_id, novel_url) ON UPDATE CASCADE ON DELETE CASCADE
        )
        """,
        CREATE_EPUB_NUMBERS,
        CREATE_EPUB_MOVES,
        CREATE_NUMBERED_MARKS,
        CREATE_SYNC_DEVICES,
        // The chapters the user marked read or unread by a command, and when: a mark another device made
        // before it can still arrive after it (see [DesktopLibraryMirror]). The last command counts.
        """
        CREATE TABLE IF NOT EXISTS sync_read_requests (
            source_id INTEGER NOT NULL,
            novel_url TEXT NOT NULL,
            chapter_url TEXT NOT NULL,
            read INTEGER NOT NULL,
            at INTEGER NOT NULL,
            PRIMARY KEY (source_id, novel_url, chapter_url)
        )
        """,
        // The chapters another device read on in while they were open here: their place is written on leaving.
        """
        CREATE TABLE IF NOT EXISTS sync_held_places (
            source_id INTEGER NOT NULL,
            novel_url TEXT NOT NULL,
            chapter_url TEXT NOT NULL,
            PRIMARY KEY (source_id, novel_url, chapter_url)
        )
        """,
        // One account owns the mirror at a time. A previously mirrored book returning to the
        // library must not seed its retained values as though this were its first sign-in.
        """
        CREATE TABLE IF NOT EXISTS sync_reentry (
            source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, repair INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY (source_id, novel_url),
            FOREIGN KEY (source_id, novel_url) REFERENCES books(source_id, novel_url) ON UPDATE CASCADE ON DELETE CASCADE
        )
        """,
        // A restore can retract a record while its book is absent. An empty URL denotes the resume.
        """
        CREATE TABLE IF NOT EXISTS sync_retractions (
            novel_id TEXT NOT NULL, chapter_url TEXT NOT NULL, chapter_id TEXT NOT NULL, PRIMARY KEY(novel_id, chapter_url)
        )
        """,
        // Never insert a remote open into opened_history. Its triggers and backup readers are local only.
        """
        CREATE TABLE IF NOT EXISTS sync_history (
            id INTEGER PRIMARY KEY AUTOINCREMENT, source_id INTEGER NOT NULL, novel_url TEXT NOT NULL,
            chapter_url TEXT NOT NULL, opened_at INTEGER NOT NULL, seq INTEGER NOT NULL, service_at INTEGER NOT NULL,
            previous_last_read INTEGER NOT NULL, dismissed INTEGER NOT NULL DEFAULT 0,
            UNIQUE(source_id, novel_url),
            FOREIGN KEY (source_id, novel_url) REFERENCES books(source_id, novel_url) ON UPDATE CASCADE ON DELETE CASCADE
        )
        """,
    ).map { it.trimIndent() }

    fun create(db: Connection) = statements.forEach { db.execute(it) }
}
