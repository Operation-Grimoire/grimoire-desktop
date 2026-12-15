package io.grimoire.desktop

import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncSqlRow
import java.sql.Connection
import java.sql.ResultSet
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/**
 * Sync's view of the desktop database. A sync transaction is a [LocalLibrary] write transaction on
 * the library's one JDBC connection, so the records, the queue and the library rows change together
 * or not at all, and no other library call runs in between.
 */
internal class DesktopSyncDatabase(private val library: LocalLibrary) : SyncSqlDatabase {
    override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T =
        library.syncWrite { connection -> runNow { block(JdbcSyncSql(connection)) } }
}

/** Statements on one JDBC connection, inside the transaction that holds it. */
internal class JdbcSyncSql(private val connection: Connection) : SyncSql {
    override fun execute(sql: String, args: List<Any?>) {
        connection.prepareStatement(sql).use { statement ->
            args.forEachIndexed { at, arg -> statement.setObject(at + 1, arg) }
            statement.execute()
        }
    }

    override fun <T> query(sql: String, args: List<Any?>, read: (SyncSqlRow) -> T): List<T> =
        connection.prepareStatement(sql).use { statement ->
            args.forEachIndexed { at, arg -> statement.setObject(at + 1, arg) }
            statement.executeQuery().use { rows ->
                val row = Row(rows)
                buildList { while (rows.next()) add(read(row)) }
            }
        }

    private class Row(private val rows: ResultSet) : SyncSqlRow {
        override fun text(column: Int): String? = rows.getString(column + 1)
        override fun long(column: Int): Long? = rows.getLong(column + 1).takeUnless { rows.wasNull() }
        override fun double(column: Int): Double? = rows.getDouble(column + 1).takeUnless { rows.wasNull() }
    }
}

/**
 * Runs [block] to its end on this thread. The library lock is a JVM monitor and cannot be held
 * across a suspension; the store and the mirror only call SQL, so a block never suspends.
 */
private fun <T> runNow(block: suspend () -> T): T {
    var outcome: Result<T>? = null
    block.startCoroutine(Continuation(EmptyCoroutineContext) { outcome = it })
    return checkNotNull(outcome) { "A sync transaction suspended" }.getOrThrow()
}
