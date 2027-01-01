package io.grimoire.desktop

import io.grimoire.reading.sync.ChapterProgress
import io.grimoire.reading.sync.Choice
import io.grimoire.reading.sync.EARLIEST_FIRST_READ
import io.grimoire.reading.sync.EditResult
import io.grimoire.reading.sync.HiddenLock
import io.grimoire.reading.sync.HiddenLockRecord
import io.grimoire.reading.sync.HiddenLockResult
import io.grimoire.reading.sync.Hlc
import io.grimoire.reading.sync.NovelFile
import io.grimoire.reading.sync.NovelOverrides
import io.grimoire.reading.sync.NovelSnapshot
import io.grimoire.reading.sync.PullResponse
import io.grimoire.reading.sync.PushResponse
import io.grimoire.reading.sync.RecordRef
import io.grimoire.reading.sync.Rejection
import io.grimoire.reading.sync.StampedEdit
import io.grimoire.reading.sync.StampedHiddenLock
import io.grimoire.reading.sync.SyncDevice
import io.grimoire.reading.sync.SyncEdit
import io.grimoire.reading.sync.SyncRecord
import io.grimoire.reading.sync.SyncRemote
import io.grimoire.reading.sync.SyncRemoteException
import io.grimoire.reading.sync.RemoteFailure

/**
 * One account on a sync service, in memory, shared by the installs of a test. It follows the service's
 * rules closely enough to exercise the engines: one sequence, newest stamp wins per field group,
 * membership by revision, deletes as tombstones and the earliest first read. The account's hidden-shelf
 * lock is one value in the same sequence: the newest stamp wins it whole, a stamp too far ahead is
 * refused as `clock_ahead`, and a pull carries it on the page whose range holds its place.
 *
 * This is reading-core's test double of the same name (Operation-Grimoire/grimoire
 * `reading-core/src/test/.../sync/FakeSyncService.kt`), which reading-core does not publish, without
 * its failure injection. The real rules are the service's own: `AndroidDesktopSyncServiceTest` runs
 * the same installs against it.
 */
internal class FakeSyncService(private val clock: () -> Long = System::currentTimeMillis) {
    private val records = HashMap<RecordRef, SyncRecord>()
    private val addedFrom = HashMap<RecordRef, Long>()
    private val stamps = HashMap<Pair<RecordRef, String>, Hlc>()
    private val devices = HashSet<String>()
    private val receipts = HashMap<String, Pair<Pair<List<StampedEdit>, StampedHiddenLock?>, PushResponse>>()
    private var seq = 0L

    /** The account's hidden-shelf lock. */
    var lock: HiddenLockRecord? = null
        private set

    /** Every lock a device sent, in order. */
    val lockPushes = ArrayList<StampedHiddenLock>()

    /** Answers a pushed lock in place of the service's rule, when it returns one. */
    var lockAnswer: (StampedHiddenLock) -> HiddenLockResult? = { null }

    /** Another device set the lock. */
    fun setLock(value: HiddenLock, hlc: Hlc): HiddenLockRecord =
        HiddenLockRecord(value.enabled, value.pin, ++seq, hlc).also { lock = it }

    /** The detail of a refusal of a Book Locker file, such as `file_missing`; null takes the file. As reading-core's. */
    var refuseFile: (NovelFile) -> String? = { null }

    /** The Book Locker deleted the file of [novelId]: the record keeps everything else, under a new place in the sequence. */
    fun clearFile(novelId: String) {
        val ref = RecordRef(io.grimoire.reading.sync.RecordKind.NOVEL, novelId)
        val novel = records[ref] as? SyncRecord.Novel ?: return
        records[ref] = novel.copy(file = null, seq = ++seq)
    }

    /** Every edit the service took, in order: what each device sent. */
    val pushed = ArrayList<SyncEdit>()

    /** While set, a pull brings nothing and stays where it was: what others sent has not arrived yet. */
    var apart = false

    /** While set, each edit counts as made when it arrives, as the first sign-in of an earlier version had it. */
    var stamped = false
    var onPush: (String, List<StampedEdit>) -> Unit = { _, _ -> }
    var refuse: (SyncEdit) -> Boolean = { false }
    var afterPush: () -> Unit = {}
    var pageSize = Int.MAX_VALUE
    var beforePull: (String?) -> Unit = {}

    fun record(ref: RecordRef): SyncRecord? = records[ref]

    /** Every record that is not deleted. */
    fun live(): Map<RecordRef, SyncRecord> = records.filterValues { it !is SyncRecord.Deleted }

    /** A record written by a client this test does not run, such as an older or a broken one. */
    fun insert(record: SyncRecord) {
        records[record.ref] = when (record) {
            is SyncRecord.Novel -> record.copy(seq = ++seq)
            is SyncRecord.Category -> record.copy(seq = ++seq)
            is SyncRecord.ChapterState -> record.copy(seq = ++seq)
            is SyncRecord.Resume -> record.copy(seq = ++seq)
            is SyncRecord.Deleted -> record.copy(seq = ++seq)
            is SyncRecord.Repo -> record.copy(seq = ++seq)
            is SyncRecord.Source -> record.copy(seq = ++seq)
            is SyncRecord.Other -> record.copy(seq = ++seq)
        }
    }

    val remote = object : SyncRemote {
        override suspend fun register(deviceId: String, device: SyncDevice) {
            devices += deviceId
        }

        override suspend fun push(deviceId: String, clientToken: String, edits: List<StampedEdit>): PushResponse =
            push(deviceId, clientToken, edits, null)

        override suspend fun push(
            deviceId: String,
            clientToken: String,
            edits: List<StampedEdit>,
            hiddenLock: StampedHiddenLock?,
        ): PushResponse {
            if (deviceId !in devices) throw SyncRemoteException(RemoteFailure.DEVICE_NOT_REGISTERED)
            onPush(clientToken, edits)
            val receipt = receipts[clientToken]
            if (receipt != null && receipt.first != edits to hiddenLock) throw SyncRemoteException(RemoteFailure.TOKEN_MISMATCH)
            if (receipt != null) return receipt.second
            // A malformed lock costs the whole push, as on the service.
            if (hiddenLock != null && !hiddenLock.lock.isValid) throw SyncRemoteException(RemoteFailure.INVALID, "hiddenLock")
            // As the service does: one value out of its limits fails the whole push, and nothing is taken.
            for ((edit) in edits) {
                val (title, number) = when (edit) {
                    is SyncEdit.PutChapterState -> edit.chapterTitle to edit.chapterNumber
                    is SyncEdit.PutResume -> edit.chapterTitle to edit.chapterNumber
                    else -> null to null
                }
                if (title != null && (title.isBlank() || title.codePointCount(0, title.length) > 500)) {
                    throw SyncRemoteException(RemoteFailure.INVALID, "chapterTitle")
                }
                if (number != null && number !in 0.0..1_000_000_000.0) throw SyncRemoteException(RemoteFailure.INVALID, "chapterNumber")
            }
            val now = clock()
            pushed += edits.map { it.edit }
            hiddenLock?.let { lockPushes += it }
            return PushResponse(edits.map { apply(it, now) }, now, hiddenLock?.let { applyLock(it, now) })
                .also { receipts[clientToken] = (edits to hiddenLock) to it }
                .also { afterPush() }
        }

        override suspend fun pull(deviceId: String, cursor: String?, limit: Int): PullResponse {
            if (deviceId !in devices) throw SyncRemoteException(RemoteFailure.DEVICE_NOT_REGISTERED)
            val head = seq
            val from = cursor?.split('.')?.get(2)?.toLong() ?: 0L
            if (apart) return PullResponse(emptyList(), "c1.1.$from", true, clock(), null)
            val waiting = records.values.filter { it.seq in (from + 1)..head }.sortedBy { it.seq }
            beforePull(cursor)
            val changes = waiting.take(minOf(limit, pageSize))
            val next = if (changes.size < waiting.size) changes.last().seq else head
            // The lock comes with the page whose range holds its place in the sequence.
            val held = lock?.takeIf { it.seq in (from + 1)..next }
            return PullResponse(changes, "c1.1.$next", next == head, clock(), held)
        }
    }

    private fun applyLock(sent: StampedHiddenLock, now: Long): HiddenLockResult {
        lockAnswer(sent)?.let { return it }
        if (sent.hlc.wallMillis > now + Hlc.MAX_AHEAD_MILLIS) return HiddenLockResult.Rejected(Rejection.CLOCK_AHEAD, now)
        val current = lock
        return when {
            current == null || sent.hlc > current.hlc ->
                HiddenLockResult.Accepted(EditResult.Outcome.APPLIED, setLock(sent.lock, sent.hlc))
            current.hlc == sent.hlc -> HiddenLockResult.Accepted(EditResult.Outcome.ALREADY_APPLIED, current)
            else -> HiddenLockResult.Accepted(EditResult.Outcome.SUPERSEDED, current)
        }
    }

    private enum class Group {
        CHANGED, SAME, LOST;

        infix fun and(other: Group) = when {
            this == CHANGED || other == CHANGED -> CHANGED
            this == LOST || other == LOST -> LOST
            else -> SAME
        }
    }

    private fun apply(sent: StampedEdit, now: Long): EditResult {
        val edit = sent.edit
        if (refuse(edit)) return EditResult.Rejected(Rejection.QUOTA_EXCEEDED, now)
        val stamp = if (stamped) Hlc(now, 0, sent.hlc.deviceId) else sent.hlc
        if (stamp.wallMillis > now + Hlc.MAX_AHEAD_MILLIS) return EditResult.Rejected(Rejection.CLOCK_AHEAD, now)
        val ref = edit.target
        val before = records[ref]
        var group = if (before == null) Group.CHANGED else Group.SAME

        fun <T> newest(field: String, current: T, value: T, set: (T) -> Unit) {
            val at = stamps[ref to field]
            group = group and when {
                at == null || stamp > at -> {
                    set(value)
                    stamps[ref to field] = stamp
                    Group.CHANGED
                }
                current == value -> Group.SAME
                else -> Group.LOST
            }
        }

        val after: SyncRecord = when (edit) {
            is SyncEdit.PutRepo, is SyncEdit.PutSource, is SyncEdit.PutChapterMarks -> error("Not advertised by this fixture")
            is SyncEdit.PutNovel -> {
                var novel = before as? SyncRecord.Novel
                    ?: SyncRecord.Novel(edit.novelId, edit.sourceId, edit.novelUrl, false, 0, seq = 0, hlc = stamp)
                edit.membership?.takeIf { it.inLibrary != novel.inLibrary }?.let { choice ->
                    val current = choice.baseRevision >= novel.membershipRevision
                    val removalWins = !choice.inLibrary && choice.baseRevision >= (addedFrom[ref] ?: 0)
                    group = group and if (current || removalWins) {
                        novel = novel.copy(inLibrary = choice.inLibrary, membershipRevision = novel.membershipRevision + 1)
                        if (choice.inLibrary) addedFrom[ref] = choice.baseRevision
                        Group.CHANGED
                    } else Group.LOST
                }
                edit.snapshot?.let { value -> newest<NovelSnapshot?>("snapshot", novel.snapshot, value) { novel = novel.copy(snapshot = it) } }
                edit.overrides?.let { value -> newest<NovelOverrides?>("overrides", novel.overrides, value) { novel = novel.copy(overrides = it) } }
                edit.category?.let { value ->
                    newest("category", novel.categoryId, (value as? Choice.Set)?.value) { novel = novel.copy(categoryId = it) }
                }
                edit.rating?.let { value ->
                    newest("rating", novel.rating, (value as? Choice.Set)?.value) { novel = novel.copy(rating = it) }
                }
                edit.file?.let { file ->
                    val held = novel.file
                    val detail = refuseFile(file)
                        ?: "invalid_file".takeIf { held != null && held.sha256 == file.sha256 && (held.size != file.size || held.format != file.format) }
                    if (detail != null) {
                        val reason = if (detail == "book_storage") Rejection.QUOTA_EXCEEDED else Rejection.ID_MISMATCH
                        return EditResult.Rejected(reason, detail = detail)
                    }
                    newest<NovelFile?>("file", novel.file, file) { novel = novel.copy(file = it) }
                }
                novel
            }
            is SyncEdit.PutCategory -> {
                // A delete is final: a later rename is answered with the deletion.
                if (before is SyncRecord.Deleted) return EditResult.Accepted(EditResult.Outcome.SUPERSEDED, before)
                var category = before as? SyncRecord.Category ?: SyncRecord.Category(
                    edit.categoryId, edit.name ?: return EditResult.Rejected(Rejection.CATEGORY_NAME_REQUIRED), 0, false, 0, stamp,
                )
                edit.name?.let { value -> newest("name", category.name, value) { category = category.copy(name = it) } }
                edit.order?.let { value -> newest("order", category.order, value) { category = category.copy(order = it) } }
                edit.hidden?.let { value -> newest("hidden", category.hidden, value) { category = category.copy(hidden = it) } }
                category
            }
            is SyncEdit.DeleteCategory -> {
                if (before !is SyncRecord.Deleted) group = Group.CHANGED
                SyncRecord.Deleted(ref, 0, stamp)
            }
            is SyncEdit.PutChapterState -> {
                val first = edit.firstReadAt
                if (first != null && (first < EARLIEST_FIRST_READ || first > stamp.wallMillis)) {
                    return EditResult.Rejected(Rejection.INVALID_FIRST_READ)
                }
                var chapter = before as? SyncRecord.ChapterState
                    ?: SyncRecord.ChapterState(edit.chapterId, edit.novelId, edit.chapterUrl, false, seq = 0, hlc = stamp)
                edit.read?.let { value -> newest("read", chapter.read, value.read) { chapter = chapter.copy(read = it) } }
                edit.progress?.let { value -> newest<ChapterProgress?>("progress", chapter.progress, value) { chapter = chapter.copy(progress = it) } }
                if (first != null && (chapter.firstReadAt ?: Long.MAX_VALUE) > first) {
                    chapter = chapter.copy(firstReadAt = first)
                    group = Group.CHANGED
                }
                // One field group. An edit whose reading state lost does not set it either.
                if ((edit.chapterTitle != null || edit.chapterNumber != null) && group != Group.LOST) {
                    newest("label", chapter.chapterTitle to chapter.chapterNumber, edit.chapterTitle to edit.chapterNumber) {
                        chapter = chapter.copy(chapterTitle = it.first, chapterNumber = it.second)
                    }
                }
                chapter
            }
            is SyncEdit.PutResume -> {
                val value = SyncRecord.Resume(
                    edit.novelId, edit.chapterId, edit.anchor, 0, stamp, edit.chapterTitle, edit.chapterNumber,
                )
                var resume = before as? SyncRecord.Resume ?: value
                newest("resume", resume.copy(seq = 0, hlc = stamp), value) { resume = it }
                resume
            }
        }
        return when (group) {
            Group.CHANGED -> {
                val stored = after.at(++seq, checkNotNull(Hlc.newest(before?.hlc, stamp)))
                records[ref] = stored
                EditResult.Accepted(EditResult.Outcome.APPLIED, stored)
            }
            Group.SAME -> EditResult.Accepted(EditResult.Outcome.ALREADY_APPLIED, checkNotNull(before))
            Group.LOST -> EditResult.Accepted(EditResult.Outcome.SUPERSEDED, checkNotNull(before))
        }
    }

    private fun SyncRecord.at(seq: Long, hlc: Hlc): SyncRecord = when (this) {
        is SyncRecord.Novel -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Category -> copy(seq = seq, hlc = hlc)
        is SyncRecord.ChapterState -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Resume -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Deleted -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Repo -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Source -> copy(seq = seq, hlc = hlc)
        is SyncRecord.Other -> copy(seq = seq, hlc = hlc)
    }
}
