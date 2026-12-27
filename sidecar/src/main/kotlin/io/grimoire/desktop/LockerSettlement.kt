package io.grimoire.desktop

import io.grimoire.reading.sync.*
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Validate the upload again inside the engine's enqueue transaction, including after mirror collection. */
internal class QueueLockerFile(val validate: (SyncSql) -> Unit) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<QueueLockerFile>
}

/**
 * The report is delivered after the engine commits. Pair the reply with its frozen outbox batch
 * instead, so a crash can only leave either an unanswered push or a durable attachment decision.
 * A repeated push uses the same token and the same edits. Never infer success from an empty hash.
 */
internal class LockerSettlement(
    private val sqlStore: SqlSyncStore,
    private val delegate: SyncRemote,
) : SyncStore by sqlStore, SyncRemote by delegate {
    private data class Answer(val token: String, val results: List<EditResult>)
    @Volatile private var answer: Answer? = null

    private fun PushResponse.track(token: String, edits: List<StampedEdit>): PushResponse {
        answer = if (results.size == edits.size && edits.any { (it.edit as? SyncEdit.PutNovel)?.file != null }) {
            Answer(token, results)
        } else null
        return this
    }

    override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>) =
        delegate.push(deviceId, clientToken, edits).track(clientToken, edits)

    override suspend fun push(
        deviceId: String, clientToken: String, edits: List<StampedEdit>, hiddenLock: StampedHiddenLock?,
        cursor: String?, chapterMarks: ChapterMarks?,
    ) = delegate.push(deviceId, clientToken, edits, hiddenLock, cursor, chapterMarks).track(clientToken, edits)

    override suspend fun <T> transaction(block: suspend SyncTransaction.() -> T): T {
        val pending = answer
        val guard = coroutineContext[QueueLockerFile]
        if (pending == null && guard == null) return sqlStore.transaction(block)
        var consumed = false
        val value = sqlStore.transactionWithSql { sql, tx ->
            guard?.validate?.invoke(sql)
            val batch = pending?.let { reply -> tx.unanswered().filter { it.batch == reply.token } }.orEmpty()
            val result = tx.block()
            if (pending != null && batch.size == pending.results.size && tx.unanswered().none { it.batch == pending.token }) {
                val account = checkNotNull(tx.state()).account
                for ((entry, outcome) in batch.zip(pending.results)) {
                    val edit = entry.edit as? SyncEdit.PutNovel ?: continue
                    val file = edit.file ?: continue
                    if (edit.sourceId == LocalBooks.SOURCE_ID) continue
                    when (outcome) {
                        is EditResult.Accepted -> sql.recordSourceAnswer(account, edit.novelId, file.sha256)
                        is EditResult.Rejected -> if (BookFileRefusal.of(edit.novelId, file, outcome)?.reason ==
                            BookFileRefusal.Reason.FILE_MISSING) {
                            sql.recordSourceAnswer(account, edit.novelId, file.sha256, missing = true)
                        }
                    }
                }
                consumed = true
            }
            result
        }
        if (consumed && answer === pending) answer = null
        return value
    }
}

internal fun SyncSql.recordSourceAnswer(account: String, id: String, hash: String, missing: Boolean = false) {
    val key = listOf(account, id, hash)
    if (missing) {
        execute("""INSERT INTO source_file_requests(account,novelId,sha256,retries) VALUES(?,?,?,1)
            ON CONFLICT(account,novelId,sha256) DO UPDATE SET settled=1""", key)
    } else {
        execute("""INSERT INTO source_file_requests(account,novelId,sha256,settled) VALUES(?,?,?,1)
            ON CONFLICT(account,novelId,sha256) DO UPDATE SET settled=1""", key)
    }
    execute("""UPDATE novel_files SET autoUpload=0,manual=0 WHERE uploadAccount=? AND novelId=? AND sha256=?
        AND EXISTS(SELECT 1 FROM source_file_requests r WHERE r.account=novel_files.uploadAccount
            AND r.novelId=novel_files.novelId AND r.sha256=novel_files.sha256 AND r.settled=1)""", key)
}
