package io.grimoire.desktop

import io.grimoire.api.model.novel.Chapter
import io.grimoire.reading.*
import io.grimoire.reading.sync.SyncSql
import java.sql.Connection

// A separate header distinguishes book flags from every possible address, including "".
internal fun createChapterProtection(db: Connection) {
    db.execute("""CREATE TABLE IF NOT EXISTS chapter_addresses(
        source_id INTEGER NOT NULL, novel_url TEXT NOT NULL, chapter_url TEXT NOT NULL, header INTEGER DEFAULT 0,
        ever_locked INTEGER DEFAULT 0, permanent TEXT, doubted INTEGER DEFAULT 0, verifying INTEGER DEFAULT 0,
        protected_book INTEGER DEFAULT 0, first_filtered INTEGER DEFAULT 0, retry INTEGER DEFAULT 0,
        owner TEXT, previous_owner TEXT, PRIMARY KEY(source_id,novel_url,header,chapter_url))""")
    // Body rows are interned within the book. Only account-specific rows carry an account.
    db.execute("""CREATE TABLE IF NOT EXISTS chapter_holds(
        id INTEGER PRIMARY KEY AUTOINCREMENT, source_id INTEGER NOT NULL, novel_url TEXT NOT NULL,
        chapter_url TEXT NOT NULL, kind TEXT NOT NULL, reason TEXT NOT NULL, provenance TEXT NOT NULL,
        private INTEGER NOT NULL DEFAULT 0, owner TEXT, snapshot TEXT, body_id INTEGER REFERENCES chapter_holds(id),
        content TEXT, content_version INTEGER, digest TEXT, account TEXT, field TEXT, payload TEXT, cause TEXT,
        stamp TEXT, not_before INTEGER, queued_at INTEGER, rejection TEXT, fallback INTEGER, request_epoch TEXT,
        imported_at INTEGER, UNIQUE(source_id, novel_url, kind, provenance))""")
    db.execute("CREATE INDEX IF NOT EXISTS held_chapters ON chapter_holds(source_id,novel_url,chapter_url)")
    db.execute("CREATE INDEX IF NOT EXISTS held_account ON chapter_holds(account) WHERE account IS NOT NULL")
}

internal fun Chapter.row(index: Int = 0, page: Int = 0) =
    Row(url, Label(name, chapterNumber.toDouble()), locked, uploadDate, translator, tie = index.toLong(), page = page)

internal fun List<Chapter>.rows() = mapIndexed { i, c -> c.row(i) }

internal fun SyncSql.ledger(key: NovelKey): Ledger {
    val facts = mutableMapOf<String, Fact>()
    var ledger = Ledger()
    query("""SELECT chapter_url,header,ever_locked,permanent,doubted,verifying,protected_book,first_filtered,retry
        FROM chapter_addresses WHERE source_id=? AND novel_url=?""", listOf(key.sourceId, key.url)) {
        if (it.long(1) == 1L) ledger = Ledger(facts, it.long(6) == 1L, it.long(7) == 1L, it.long(8) == 1L)
        else facts[it.text(0)!!] = Fact(it.long(2) == 1L, it.text(3)?.let(Reason::valueOf), it.long(4) == 1L, it.long(5) == 1L)
    }
    return ledger.copy(urls = facts)
}

internal fun SyncSql.saveLedger(key: NovelKey, ledger: Ledger, old: Ledger? = null) {
    if (old == ledger) return
    execute("""INSERT OR REPLACE INTO chapter_addresses(source_id,novel_url,chapter_url,header,protected_book,first_filtered,retry)
        VALUES(?,?,'',1,?,?,?)""", listOf(key.sourceId, key.url, ledger.protectedBook, ledger.firstFiltered, ledger.retry))
    for ((url, fact) in ledger.urls) {
        if (old?.urls?.get(url) == fact) continue
        execute("""INSERT INTO chapter_addresses(source_id,novel_url,chapter_url,ever_locked,permanent,doubted,verifying)
            VALUES(?,?,?,?,?,?,?) ON CONFLICT DO UPDATE SET ever_locked=excluded.ever_locked,permanent=excluded.permanent,
            doubted=excluded.doubted,verifying=excluded.verifying""",
            listOf(key.sourceId, key.url, url, fact.everLocked, fact.permanent?.name, fact.doubted, fact.verifying))
    }
}

internal fun Connection.seedChapterProtection(books: List<SavedBook>) {
    val sql = JdbcSyncSql(this)
    val editions = SourceChapters(sql)
    for (book in books) {
        if (book.key.sourceId == 0L || editions.hasNovel(book.key)) continue
        val past = sql.ledger(book.key).copy(firstFiltered = true)
        sql.saveLedger(book.key, checkLinks(book.chapters.rows(), emptyList(), past).onRefusal)
    }
}
