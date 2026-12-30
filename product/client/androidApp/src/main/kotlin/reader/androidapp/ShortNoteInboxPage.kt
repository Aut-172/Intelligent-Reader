package reader.androidapp

internal data class ShortNoteInboxCheckpoint(
    val epoch: Long,
    val serverRevision: Long,
    val consumedRevision: Long,
    val cursor: String,
)

internal fun validateShortNotePage(
    previous: ShortNoteInboxCheckpoint?,
    batch: ShortNoteFeedBatch,
): ShortNoteInboxCheckpoint {
    val checkpoint = batch.checkpoint
    check(checkpoint.epoch >= 1 && checkpoint.revision >= 0 && checkpoint.cursor.length in 1..2048 &&
        (previous == null || (checkpoint.epoch == previous.epoch &&
            checkpoint.revision >= previous.serverRevision))) { "SYNC_INVALID_RESPONSE" }
    var consumed = previous?.consumedRevision ?: 0L
    check(batch.revisions.size <= 100 && consumed <= checkpoint.revision) { "SYNC_INVALID_RESPONSE" }
    for (revision in batch.revisions) {
        check(revision > 0 && revision <= checkpoint.revision && revision - 1 == consumed) {
            "SYNC_INVALID_RESPONSE"
        }
        consumed = revision
    }
    val changeRevisions = batch.changes.map { it.revision }
    check(changeRevisions == changeRevisions.sorted() && changeRevisions.distinct().size == changeRevisions.size &&
        batch.changes.all { it.revision in batch.revisions && it.entityId.isNotBlank() &&
            (if (it.deleted) it.note == null && it.conflict == null else (it.note == null) != (it.conflict == null)) } &&
        (if (batch.revisions.isEmpty()) consumed == checkpoint.revision else checkpoint.cursor != previous?.cursor)) {
        "SYNC_INVALID_RESPONSE"
    }
    return ShortNoteInboxCheckpoint(checkpoint.epoch, checkpoint.revision, consumed, checkpoint.cursor)
}
