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

private fun Fact.union(other: Fact): Fact {
    val restriction = permanent ?: other.permanent
    return Fact(everLocked || other.everLocked, restriction, doubted || other.doubted,
        restriction == null && (verifying || other.verifying))
}

/** Before a spelling change, combine evidence on both spellings and isolate conflicting owners. */
internal fun Connection.guardRekey(from: NovelKey, to: NovelKey, map: (String) -> String?) {
    if (from.sourceId == 0L || query("SELECT 1 FROM sqlite_master WHERE name='chapter_addresses'") { true }.isEmpty()) return
    val source = storedBook(from) ?: return
    val sql = JdbcSyncSql(this)
    if (SourceChapters(sql).hasNovel(from)) return
    val target = storedBook(to)
    val a = checkLinks(source.chapters.rows(), emptyList(), sql.ledger(from)).onRefusal
    val b = checkLinks(target?.chapters.orEmpty().rows(), emptyList(), sql.ledger(to)).onRefusal
    val facts = b.urls.toMutableMap()
    for ((url, fact) in a.urls) {
        val dest = map(url) ?: continue
        facts[dest] = fact.union(facts[dest] ?: Fact())
    }
    val combined = Ledger(facts, a.protectedBook || b.protectedBook, a.firstFiltered || b.firstFiltered, a.retry || b.retry)
    sql.saveLedger(to, combined, sql.ledger(to))
    if (from == to) {
        for (c in source.chapters) {
            val next = map(c.url)
            if (next != c.url) require(listOf(c.url, next).none { facts[it]?.let { f -> f.permanent != null || f.verifying } == true })
        }
        return
    }
    if (combined.protectedBook) {
        val destinations = target?.chapters.orEmpty().associateBy { it.url }
        val conflicts = source.chapters.filter { c ->
            val dest = map(c.url)
            val fact = facts[dest]
            fact?.permanent != null || fact?.verifying == true || destinations[dest]?.let { it != c } == true
        }.mapTo(hashSetOf()) { it.url }
        if (conflicts.isNotEmpty()) detach(source, conflicts)
        val unsafe = destinations.keys.filterTo(hashSetOf()) { facts[it]?.permanent != null || facts[it]?.verifying == true }
        if (target != null && unsafe.isNotEmpty()) detach(target, unsafe)
    }
    // Keep the old ledger too. A later re-add under that spelling must still remember its history.
    // Resolve exact body duplicates before moving their referring snapshots.
    val args = arrayOf<Any>(to.sourceId, to.url, from.sourceId, from.url)
    query("""SELECT a.id,b.id FROM chapter_holds a JOIN chapter_holds b ON a.digest=b.digest
        AND a.content_version=b.content_version AND a.content=b.content WHERE a.kind='body' AND b.kind='body'
        AND b.source_id=? AND b.novel_url=? AND a.source_id=? AND a.novel_url=?""", *args) {
        it.getLong(1) to it.getLong(2)
    }.forEach { (old, kept) ->
        execute("UPDATE chapter_holds SET body_id=? WHERE body_id=?", kept, old)
        execute("DELETE FROM chapter_holds WHERE id=?", old)
    }
    execute("""UPDATE OR IGNORE chapter_holds SET source_id=?,novel_url=?
        WHERE source_id=? AND novel_url=?""", *args)
    execute("DELETE FROM chapter_holds WHERE source_id=? AND novel_url=?", from.sourceId, from.url)
}
