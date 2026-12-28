package io.grimoire.desktop

import io.grimoire.reading.sync.SyncSql
import io.grimoire.reading.sync.SyncSqlDatabase
import io.grimoire.reading.sync.SyncSqlRow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.ResultSet

/**
 * Sync's view of the desktop database. A sync transaction is a [LocalLibrary] write transaction on
 * the library's one JDBC connection, so the records, the queue and the library rows change together
 * or not at all, and no other library call runs in between.
 *
 * The library lock is a JVM monitor, held by the thread that took it. The block runs to its end
 * on that thread, inside [runBlocking]: if it suspends, the thread waits for it with the lock held
 * and the transaction open, and it commits or rolls back only when the block is done. The block
 * must not call [LocalLibrary] from another thread, which would wait for the lock; the store and
 * the mirror only run SQL on the connection they are given. The block is a child of the caller:
 * cancelling the caller cancels it, and the transaction rolls back.
 */
internal class DesktopSyncDatabase(private val library: LocalLibrary) : SyncSqlDatabase {
    override suspend fun <T> transaction(block: suspend (SyncSql) -> T): T = withContext(Dispatchers.IO) {
        val caller = Job(coroutineContext[Job])
        try {
            library.syncWrite { connection -> runBlocking(caller) { block(JdbcSyncSql(connection)) } }
        } finally {
            caller.complete()
        }
    }
}

/** Statements on one JDBC connection, inside the transaction that holds it. */
internal class JdbcSyncSql(internal val connection: Connection) : SyncSql {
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
