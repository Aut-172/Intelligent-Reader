package reader.windows.sync

import com.fasterxml.jackson.databind.ObjectMapper
import reader.core.ReadingProgressContract
import reader.windows.local.Storage
import reader.windows.local.execute
import reader.windows.local.rows
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.util.UUID

internal data class Checkpoint(val epoch: Long, val revision: Long, val cursor: String)
internal data class RemoteProgress(val entityId: String, val revision: Long, val version: String?, val percent: Int?, val deleted: Boolean)
internal data class ProgressBatch(val checkpoint: Checkpoint, val changes: List<RemoteProgress>,
                                  val revisions: List<Long> = changes.map { it.revision })
internal data class RebaseResult(val epoch: Long, val observedCount: Int)
internal data class OutboxItem(val id: String, val document: String, val version: String, val entity: String,
                               val status: String, val body: String, val error: String?, val confirmed: Long?)
internal data class OutboxSummary(val id: String, val version: String, val status: String, val error: String?, val confirmed: Long?)
internal data class ProgressInspection(val operation: OutboxSummary, val queuedPercent: Int, val baseRevision: Long,
                                       val currentLocalVersion: Boolean, val lastObserved: RemoteProgress?)
internal data class ProgressDiagnostic(val inspection: ProgressInspection, val guidance: String)
internal data class ProgressResolution(val operation: OutboxSummary, val epoch: Long, val observedRevision: Long,
                                       val version: String, val ordinal: Int, val localPercent: Int, val remotePercent: Int?)
internal class SyncRejected(val code: String, val conflict: Boolean) : IllegalStateException(code)

internal interface ProgressRemote {
    fun validateSession()
    fun pull(cursor: String?): ProgressBatch
    fun push(id: String, body: String): Long
}

internal class ProgressSync(database: Path, private val scope: String, private val device: UUID,
                            private val remote: ProgressRemote, private val clock: Clock = Clock.systemUTC()) {
    private val storage = Storage(database)
    private val mapper = ObjectMapper()

    fun queue(documentId: String, expectedEntityRevision: Long): OutboxSummary = storage.write { database ->
        queue(database, documentId, expectedEntityRevision)
    }

    private fun queue(database: Connection, documentId: String, expectedEntityRevision: Long): OutboxSummary {
        val checkpoint = requireNotNull(pullState(database)) { "SYNC_PULL_FIRST" }.checkpoint
        val reading = readingPosition(database, documentId)
        val (version, ordinal, total) = reading
        val entity = progressEntity(version)
        val observed = observedRevision(database, entity)
        require(observed?.deleted != true) { REMOTE_PROGRESS_DELETED }
        val known = observed?.revision ?: 0L
        require(expectedEntityRevision == known) { "SYNC_REMOTE_REVISION_CHANGED" }
        require(database.rows("SELECT id FROM progress_outbox WHERE scope=? AND entity_id=? AND status IN ('QUEUED','BLOCKED')",
            scope, entity) { getString(1) }.isEmpty()) { "SYNC_OPERATION_ALREADY_ACTIVE" }
        val id = UUID.randomUUID().toString()
        val body = mapper.writeValueAsString(linkedMapOf(
            "deviceId" to device.toString(), "syncEpoch" to checkpoint.epoch, "baseRevision" to checkpoint.revision,
            "operations" to listOf(linkedMapOf(
                "operationId" to id, "entityType" to "READING_PROGRESS", "entityId" to entity,
                "operationType" to "UPSERT", "baseRevision" to known, "syncEpoch" to checkpoint.epoch,
                "payloadSchemaVersion" to 1, "payload" to linkedMapOf("documentVersionHash" to version,
                    "progressPercent" to percent(ordinal, total)), "clientCreatedAt" to Instant.now(clock).toString()
            ))
        ))
        database.execute("""INSERT INTO progress_outbox (id,scope,document_id,version_hash,entity_id,status,body)
            VALUES (?,?,?,?,?,'QUEUED',?)""", id, scope, documentId, version, entity, body)
        return OutboxSummary(id, version, "QUEUED", null, null)
    }

    fun resolution(id: String): ProgressResolution = storage.read { database -> resolution(database, id) }

    fun resolve(id: String, expected: ProgressResolution): OutboxSummary = storage.write { database ->
        require(resolution(database, id) == expected) { "SYNC_RESOLUTION_CHANGED" }
        val item = find(database, id)
        check(database.execute("""UPDATE progress_outbox SET status='DISCARDED' WHERE id=? AND scope=?
            AND status='BLOCKED' AND error_code='REVISION_CONFLICT'""", id, scope) == 1) { "SYNC_RESOLUTION_CHANGED" }
        queue(database, item.document, expected.observedRevision)
    }

    private fun resolution(database: Connection, id: String): ProgressResolution {
        val item = find(database, id)
        require(item.status == "BLOCKED" && item.error == "REVISION_CONFLICT") { "SYNC_NOT_REVISION_CONFLICT" }
        val checkpoint = requireNotNull(pullState(database)) { "SYNC_PULL_FIRST" }.checkpoint
        val payload = mapper.readTree(item.body)
        val operation = payload.at("/operations/0")
        require(payload.path("syncEpoch").longValue() == checkpoint.epoch &&
            operation.path("syncEpoch").longValue() == checkpoint.epoch) { "SYNC_EPOCH_CHANGED" }
        val reading = readingPosition(database, item.document)
        require(reading.first == item.version && progressEntity(reading.first) == item.entity &&
            operation.path("entityId").asText() == item.entity &&
            operation.at("/payload/documentVersionHash").asText() == item.version) { "SYNC_LOCAL_VERSION_CHANGED" }
        require(database.rows("""SELECT 1 FROM progress_outbox WHERE scope=? AND document_id=? AND id<>?
            AND status IN ('QUEUED','BLOCKED') LIMIT 1""", scope, item.document, id) { getInt(1) }.isEmpty()) {
            "SYNC_OPERATION_ALREADY_ACTIVE"
        }
        val observed = database.rows("""SELECT revision,version_hash,percent,deleted FROM remote_progress
            WHERE scope=? AND entity_id=?""", scope, item.entity) {
            RemoteProgress(item.entity, getLong(1), getString(2), (getObject(3) as? Number)?.toInt(), getBoolean(4))
        }.singleOrNull() ?: throw IllegalArgumentException("SYNC_NEWER_PROGRESS_REQUIRED")
        require(!observed.deleted) { REMOTE_PROGRESS_DELETED }
        require(observed.version == item.version) { "SYNC_REMOTE_VERSION_CHANGED" }
        require(observed.revision > operation.path("baseRevision").longValue()) { "SYNC_NEWER_PROGRESS_REQUIRED" }
        return ProgressResolution(summary(item), checkpoint.epoch, observed.revision, reading.first, reading.second,
            percent(reading.second, reading.third), observed.percent)
    }

    private fun readingPosition(database: Connection, documentId: String): Triple<String, Int, Int> =
        database.rows("""SELECT document.current_hash, reading_state.ordinal,
            (SELECT count(*) FROM content_block WHERE version_hash=document.current_hash)
            FROM document JOIN reading_state ON reading_state.document_id=document.id
                AND reading_state.version_hash=document.current_hash WHERE document.id=?""", documentId) {
            Triple(getString(1), getInt(2), getInt(3))
        }.singleOrNull() ?: throw IllegalArgumentException("CURRENT_READING_POSITION_REQUIRED")

    private fun percent(ordinal: Int, total: Int) = ReadingProgressContract.percent(ordinal, total)

    fun pull(): ProgressBatch {
        val previous = storage.read(::pullState)
        val cursor = previous?.takeIf { it.consumedRevision != null }?.checkpoint?.cursor
        remote.validateSession()
        val batch = remote.pull(cursor)
        val next = batch.checkpoint
        val head = previous?.checkpoint
        check(head == null || (head.epoch == next.epoch && head.revision <= next.revision)) { "SYNC_REBASE_REQUIRED" }
        var consumed = previous?.consumedRevision ?: 0L
        for (revision in batch.revisions) {
            check(revision > 0 && revision - 1 == consumed && revision <= next.revision) { "SYNC_INVALID_RESPONSE" }
            consumed = revision
        }
        check(if (batch.revisions.isEmpty()) consumed == next.revision else next.cursor != cursor) { "SYNC_INVALID_RESPONSE" }
        storage.write { database ->
            check(pullState(database) == previous) { "SYNC_CHECKPOINT_MOVED" }
            batch.changes.forEach { saveRemote(database, it) }
            saveCheckpoint(database, next, consumed)
        }
        return batch
    }

    fun rebase(): RebaseResult {
        val previous = storage.read { database ->
            checkNoActiveOperations(database)
            requireNotNull(pullState(database)) { "SYNC_PULL_FIRST" }
        }
        remote.validateSession()
        val changes = mutableListOf<RemoteProgress>()
        var lastRevision = 0L
        var replay: Checkpoint? = null
        repeat(MAX_REBASE_PAGES) {
            val batch = remote.pull(replay?.cursor)
            val next = batch.checkpoint
            check(next.epoch > previous.checkpoint.epoch) { "SYNC_NEW_EPOCH_REQUIRED" }
            check(next.revision >= (replay?.revision ?: previous.checkpoint.revision) &&
                (replay == null || next.epoch == replay?.epoch)) { "SYNC_REPLAY_CHANGED" }
            for (revision in batch.revisions) {
                check(revision > 0 && revision - 1 == lastRevision && revision <= next.revision) { "SYNC_REPLAY_INCOMPLETE" }
                lastRevision = revision
            }
            changes += batch.changes
            if (lastRevision == next.revision) return applyRebase(previous, next, changes)
            check(batch.revisions.isNotEmpty() && next.cursor != replay?.cursor) { "SYNC_REPLAY_INCOMPLETE" }
            replay = next
        }
        error("SYNC_REPLAY_LIMIT")
    }

    fun push(id: String): OutboxSummary {
        val pending = storage.write { database ->
            val item = find(database, id)
            if (item.status != "QUEUED") return@write item
            if (observedRevision(database, item.entity)?.deleted == true) {
                return@write block(database, id, REMOTE_PROGRESS_DELETED)
            }
            val latest = database.rows("SELECT current_hash FROM document WHERE id=?", item.document) { getString(1) }.singleOrNull()
            require(item.version == latest) { "SYNC_LOCAL_VERSION_CHANGED" }
            item
        }
        if (pending.status != "QUEUED") return summary(pending)
        remote.validateSession()
        val confirmed = try {
            remote.push(pending.id, pending.body)
        } catch (rejected: SyncRejected) {
            if (!rejected.conflict) throw rejected
            return storage.write { database ->
                summary(block(database, id, rejected.code))
            }
        }
        val sent = mapper.readTree(pending.body)
        val percent = sent.at("/operations/0/payload/progressPercent").intValue()
        return storage.write { database ->
            if (pullState(database)?.checkpoint?.epoch == sent.path("syncEpoch").longValue()) {
                saveRemote(database, RemoteProgress(pending.entity, confirmed, pending.version, percent, false))
            }
            database.execute("""UPDATE progress_outbox SET status='ACKED',confirmed_revision=?,error_code=NULL
                WHERE id=? AND scope=? AND status<>'ACKED'""", confirmed, id, scope)
            summary(find(database, id))
        }
    }

    fun discard(id: String): OutboxSummary = storage.write { database ->
        database.execute("UPDATE progress_outbox SET status='DISCARDED' WHERE id=? AND scope=? AND status IN ('QUEUED','BLOCKED')", id, scope)
        summary(find(database, id))
    }

    fun outbox(): List<OutboxSummary> = storage.read { database ->
        database.rows("$SELECT_OUTBOX WHERE scope=? ORDER BY rowid", scope, map = ::item).map(::summary)
    }

    fun activeDiagnostics(): List<ProgressDiagnostic> = storage.read { database ->
        database.rows("$SELECT_INSPECTION WHERE o.scope=? AND o.status IN ('QUEUED','BLOCKED') ORDER BY o.rowid",
            scope, map = ::inspection).map { ProgressDiagnostic(it, it.guidance()) }
    }

    fun inspect(id: String): ProgressInspection = storage.read { database ->
        requireNotNull(database.rows("$SELECT_INSPECTION WHERE o.scope=? AND o.id=?", scope, id,
            map = ::inspection).singleOrNull()) { "SYNC_OPERATION_NOT_FOUND" }
    }

    private fun inspection(row: ResultSet): ProgressInspection = with(row) {
        val operation = OutboxSummary(getString(1), getString(2), getString(3), getString(4),
            (getObject(5) as? Number)?.toLong())
        val payload = mapper.readTree(getString(6)).at("/operations/0")
        val observed = getString(8)?.let { entity ->
            RemoteProgress(entity, getLong(9), getString(10), getObject(11) as? Int, getBoolean(12))
        }
        ProgressInspection(operation, payload.at("/payload/progressPercent").intValue(),
            payload.path("baseRevision").longValue(), operation.version == getString(7), observed)
    }

    fun observed(): List<RemoteProgress> = storage.read { database ->
        database.rows("SELECT entity_id,revision,version_hash,percent,deleted FROM remote_progress WHERE scope=? ORDER BY revision", scope) {
            RemoteProgress(getString(1), getLong(2), getString(3), getObject(4) as? Int, getBoolean(5))
        }
    }

    private fun pullState(database: Connection) = database.rows(
        "SELECT epoch,server_revision,cursor,consumed_revision FROM progress_checkpoint WHERE scope=?", scope
    ) {
        PullState(Checkpoint(getLong(1), getLong(2), getString(3)), (getObject(4) as? Number)?.toLong())
    }.singleOrNull()

    private fun saveCheckpoint(database: Connection, checkpoint: Checkpoint, consumed: Long) {
        database.execute("""INSERT INTO progress_checkpoint(scope,epoch,server_revision,cursor,consumed_revision) VALUES(?,?,?,?,?)
            ON CONFLICT(scope) DO UPDATE SET epoch=excluded.epoch,server_revision=excluded.server_revision,
                cursor=excluded.cursor,consumed_revision=excluded.consumed_revision""",
            scope, checkpoint.epoch, checkpoint.revision, checkpoint.cursor, consumed)
    }

    private fun applyRebase(previous: PullState, next: Checkpoint, changes: List<RemoteProgress>): RebaseResult =
        storage.write { database ->
            check(pullState(database) == previous) { "SYNC_CHECKPOINT_MOVED" }
            checkNoActiveOperations(database)
            val rebuilt = changes.associateBy { it.entityId }
            val deleted = database.rows("SELECT entity_id,revision FROM remote_progress WHERE scope=? AND deleted=1", scope) {
                getString(1) to getLong(2)
            }
            check(deleted.all { (entity, revision) ->
                rebuilt[entity]?.let { it.deleted && it.revision >= revision } == true
            }) { "SYNC_REPLAY_MISSING_DELETION" }
            database.execute("DELETE FROM remote_progress WHERE scope=?", scope)
            changes.forEach { saveRemote(database, it) }
            saveCheckpoint(database, next, next.revision)
            RebaseResult(next.epoch, rebuilt.size)
        }

    private fun checkNoActiveOperations(database: Connection) {
        check(database.rows("SELECT 1 FROM progress_outbox WHERE scope=? AND status IN ('QUEUED','BLOCKED') LIMIT 1", scope) {
            getInt(1)
        }.isEmpty()) { "SYNC_REBASE_ACTIVE_OUTBOX" }
    }

    private fun find(database: Connection, id: String) = requireNotNull(database.rows("$SELECT_OUTBOX WHERE scope=? AND id=?", scope, id,
        map = ::item).singleOrNull()) { "SYNC_OPERATION_NOT_FOUND" }

    private fun observedRevision(database: Connection, entity: String) = database.rows(
        "SELECT revision,deleted FROM remote_progress WHERE scope=? AND entity_id=?", scope, entity
    ) { ObservedRevision(getLong(1), getBoolean(2)) }.singleOrNull()

    private fun block(database: Connection, id: String, code: String): OutboxItem {
        database.execute("""UPDATE progress_outbox SET status='BLOCKED',error_code=?
            WHERE id=? AND scope=? AND status='QUEUED'""", code, id, scope)
        return find(database, id)
    }

    private fun saveRemote(database: Connection, progress: RemoteProgress) {
        database.execute("""INSERT INTO remote_progress(scope,entity_id,revision,version_hash,percent,deleted) VALUES(?,?,?,?,?,?)
            ON CONFLICT(scope,entity_id) DO UPDATE SET revision=excluded.revision,
              version_hash=COALESCE(excluded.version_hash,remote_progress.version_hash),percent=excluded.percent,deleted=excluded.deleted
            WHERE excluded.revision > remote_progress.revision""", scope, progress.entityId, progress.revision, progress.version,
            progress.percent, progress.deleted)
    }

    private data class PullState(val checkpoint: Checkpoint, val consumedRevision: Long?)
    private data class ObservedRevision(val revision: Long, val deleted: Boolean)

    private companion object {
        const val REMOTE_PROGRESS_DELETED = "SYNC_REMOTE_PROGRESS_DELETED"
        const val MAX_REBASE_PAGES = 100
        const val SELECT_OUTBOX = "SELECT id,document_id,version_hash,entity_id,status,body,error_code,confirmed_revision FROM progress_outbox"
        const val SELECT_INSPECTION = """SELECT o.id,o.version_hash,o.status,o.error_code,o.confirmed_revision,o.body,
            d.current_hash,r.entity_id,r.revision,r.version_hash,r.percent,r.deleted
            FROM progress_outbox o LEFT JOIN document d ON d.id=o.document_id
            LEFT JOIN remote_progress r ON r.scope=o.scope AND r.entity_id=o.entity_id"""
        fun item(row: java.sql.ResultSet) = OutboxItem(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
            row.getString(5), row.getString(6), row.getString(7), (row.getObject(8) as? Number)?.toLong())
        fun summary(item: OutboxItem) = OutboxSummary(item.id, item.version, item.status, item.error, item.confirmed)
    }
}

internal fun progressEntity(version: String): String = ReadingProgressContract.entityId(version)

private fun ProgressInspection.guidance(): String = when {
    !currentLocalVersion -> "SYNC_LOCAL_VERSION_CHANGED: inspect ${operation.id}; discard explicitly after review. Restore a current reading position before queueing again."
    lastObserved?.deleted == true -> "SYNC_REMOTE_PROGRESS_DELETED: inspect ${operation.id}; review the remote deletion before explicitly discarding. Do not requeue this tombstone."
    operation.status == "BLOCKED" && operation.error == "REVISION_CONFLICT" ->
        "REVISION_CONFLICT: pull, inspect ${operation.id}, then resolve ${operation.id} only after reviewing both positions."
    operation.status == "BLOCKED" -> "BLOCKED ${operation.error}: inspect ${operation.id}; discard only after reviewing the failure."
    lastObserved != null && lastObserved.revision != baseRevision ->
        "SYNC_REMOTE_REVISION_CHANGED: inspect ${operation.id}; review the newer observed revision before any explicit push."
    else -> "QUEUED: inspect ${operation.id} before an explicit push; this local snapshot does not verify the gateway's current state."
}
