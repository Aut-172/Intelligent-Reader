package reader.androidapp

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.Instant
import java.util.UUID
import reader.core.ReadingProgressContract

internal enum class ProgressOutboxStatus { QUEUED, BLOCKED, ACKED }

internal data class ProgressOutboxItem(
    val scope: ProgressCredentialScope,
    val operationId: String,
    val bindingId: String,
    val documentId: String,
    val preview: ReadingProgressPreview,
    val syncEpoch: Long,
    val baseRevision: Long,
    val entityBaseRevision: Long,
    val clientCreatedAt: String,
    val status: ProgressOutboxStatus,
    val confirmedRevision: Long?,
    val errorCode: String?,
)

internal class ProgressOutbox(context: Context, storageId: String = "primary") : SQLiteOpenHelper(
    context, databaseName(storageId), null, 1,
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE progress_outbox (
            sequence INTEGER PRIMARY KEY AUTOINCREMENT,
            operation_id TEXT NOT NULL UNIQUE,
            gateway_origin TEXT NOT NULL,
            session_id TEXT NOT NULL,
            device_id TEXT NOT NULL,
            binding_id TEXT NOT NULL,
            document_id TEXT NOT NULL,
            entity_id TEXT NOT NULL,
            version_hash TEXT NOT NULL,
            progress_percent INTEGER NOT NULL CHECK(progress_percent BETWEEN 0 AND 100),
            sync_epoch INTEGER NOT NULL CHECK(sync_epoch >= 1),
            base_revision INTEGER NOT NULL CHECK(base_revision >= 0),
            entity_base_revision INTEGER NOT NULL CHECK(entity_base_revision BETWEEN 0 AND base_revision),
            client_created_at TEXT NOT NULL,
            status TEXT NOT NULL CHECK(status IN ('QUEUED','BLOCKED','ACKED')),
            confirmed_revision INTEGER,
            error_code TEXT
        )""")
        db.execSQL("""CREATE UNIQUE INDEX progress_outbox_active_entity
            ON progress_outbox(gateway_origin,session_id,device_id,entity_id)
            WHERE status IN ('QUEUED','BLOCKED')""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Unsupported progress outbox schema: $oldVersion -> $newVersion")
    }

    fun enqueue(
        scope: ProgressCredentialScope,
        bindingId: String,
        documentId: String,
        preview: ReadingProgressPreview,
        syncEpoch: Long,
        baseRevision: Long,
        entityBaseRevision: Long,
        operationId: String = UUID.randomUUID().toString(),
        clientCreatedAt: String? = null,
    ): ProgressOutboxItem {
        require(canonicalUuid(bindingId) && canonicalUuid(documentId) && canonicalUuid(operationId)) {
            "Invalid local or operation ID"
        }
        require(preview.entityId == ReadingProgressContract.entityId(preview.documentVersionHash) &&
            preview.progressPercent in 0..100) { "Invalid progress preview" }
        require(syncEpoch >= 1 && baseRevision >= 0 && entityBaseRevision in 0..baseRevision) {
            "Invalid sync checkpoint"
        }
        if (clientCreatedAt != null) require(validTimestamp(clientCreatedAt)) { "Invalid creation time" }
        return writableDatabase.transaction {
            val active = findActive(this, scope, preview.entityId)
            if (active != null) {
                require(active.bindingId == bindingId && active.documentId == documentId &&
                    active.preview == preview && active.syncEpoch == syncEpoch &&
                    active.baseRevision == baseRevision && active.entityBaseRevision == entityBaseRevision &&
                    (clientCreatedAt == null || active.clientCreatedAt == clientCreatedAt)) {
                    "SYNC_OPERATION_ALREADY_ACTIVE"
                }
                require(findById(this, operationId) == null || active.operationId == operationId) {
                    "SYNC_OPERATION_ID_REUSED"
                }
                return@transaction active
            }
            require(findById(this, operationId) == null) { "SYNC_OPERATION_ID_REUSED" }
            pruneAcknowledged(this, 1)
            check(countRows(this) < MAX_ROWS) { "SYNC_OUTBOX_FULL" }
            val values = ContentValues().apply {
                put("operation_id", operationId)
                put("gateway_origin", scope.gatewayOrigin)
                put("session_id", scope.sessionId)
                put("device_id", scope.deviceId)
                put("binding_id", bindingId)
                put("document_id", documentId)
                put("entity_id", preview.entityId)
                put("version_hash", preview.documentVersionHash)
                put("progress_percent", preview.progressPercent)
                put("sync_epoch", syncEpoch)
                put("base_revision", baseRevision)
                put("entity_base_revision", entityBaseRevision)
                put("client_created_at", clientCreatedAt ?: Instant.now().toString())
                put("status", ProgressOutboxStatus.QUEUED.name)
            }
            insertOrThrow("progress_outbox", null, values)
            requireNotNull(findById(this, operationId))
        }
    }

    fun get(scope: ProgressCredentialScope, operationId: String): ProgressOutboxItem? =
        readableDatabase.rawQuery("$SELECT WHERE operation_id=? AND gateway_origin=? AND session_id=? AND device_id=?",
            arrayOf(operationId, scope.gatewayOrigin, scope.sessionId, scope.deviceId)).use { cursor ->
            if (cursor.moveToFirst()) cursor.item() else null
        }

    fun pending(scope: ProgressCredentialScope): List<ProgressOutboxItem> =
        readableDatabase.rawQuery("""$SELECT WHERE gateway_origin=? AND session_id=? AND device_id=?
            AND status IN ('QUEUED','BLOCKED') ORDER BY sequence""",
            arrayOf(scope.gatewayOrigin, scope.sessionId, scope.deviceId)).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.item()) }
        }

    fun ack(scope: ProgressCredentialScope, operationId: String, confirmedRevision: Long): Boolean {
        require(confirmedRevision > 0) { "Invalid confirmed revision" }
        return writableDatabase.transaction {
            val item = findScoped(this, scope, operationId)
            if (item == null || item.status != ProgressOutboxStatus.QUEUED ||
                confirmedRevision <= item.entityBaseRevision) return@transaction false
            val changed = updateState(this, scope, operationId, "QUEUED", "ACKED",
                confirmedRevision = confirmedRevision) == 1
            if (changed) pruneAcknowledged(this, 0)
            changed
        }
    }

    fun block(scope: ProgressCredentialScope, operationId: String, errorCode: String): Boolean {
        require(errorCode.matches(Regex("[A-Z][A-Z0-9_]{0,63}"))) { "Invalid error code" }
        return writableDatabase.transaction {
            updateState(this, scope, operationId, "QUEUED", "BLOCKED", errorCode = errorCode) == 1
        }
    }

    fun retry(scope: ProgressCredentialScope, operationId: String): Boolean = writableDatabase.transaction {
        updateState(this, scope, operationId, "BLOCKED", "QUEUED") == 1
    }

    fun discard(scope: ProgressCredentialScope, operationId: String): Boolean = writableDatabase.transaction {
        delete("progress_outbox", """operation_id=? AND gateway_origin=? AND session_id=? AND device_id=?
            AND status IN ('QUEUED','BLOCKED')""",
            arrayOf(operationId, scope.gatewayOrigin, scope.sessionId, scope.deviceId)) == 1
    }

    private fun updateState(
        db: SQLiteDatabase, scope: ProgressCredentialScope, operationId: String,
        expected: String, next: String, confirmedRevision: Long? = null, errorCode: String? = null,
    ): Int = db.update("progress_outbox", ContentValues().apply {
        put("status", next)
        if (confirmedRevision == null) putNull("confirmed_revision") else put("confirmed_revision", confirmedRevision)
        if (errorCode == null) putNull("error_code") else put("error_code", errorCode)
    }, "operation_id=? AND gateway_origin=? AND session_id=? AND device_id=? AND status=?",
        arrayOf(operationId, scope.gatewayOrigin, scope.sessionId, scope.deviceId, expected))

    private fun findActive(db: SQLiteDatabase, scope: ProgressCredentialScope, entityId: String): ProgressOutboxItem? =
        db.rawQuery("""$SELECT WHERE gateway_origin=? AND session_id=? AND device_id=? AND entity_id=?
            AND status IN ('QUEUED','BLOCKED')""",
            arrayOf(scope.gatewayOrigin, scope.sessionId, scope.deviceId, entityId)).use { cursor ->
            if (cursor.moveToFirst()) cursor.item() else null
        }

    private fun findScoped(db: SQLiteDatabase, scope: ProgressCredentialScope, operationId: String): ProgressOutboxItem? =
        db.rawQuery("$SELECT WHERE operation_id=? AND gateway_origin=? AND session_id=? AND device_id=?",
            arrayOf(operationId, scope.gatewayOrigin, scope.sessionId, scope.deviceId)).use { cursor ->
            if (cursor.moveToFirst()) cursor.item() else null
        }

    private fun findById(db: SQLiteDatabase, operationId: String): ProgressOutboxItem? =
        db.rawQuery("$SELECT WHERE operation_id=?", arrayOf(operationId)).use { cursor ->
            if (cursor.moveToFirst()) cursor.item() else null
        }

    private fun pruneAcknowledged(db: SQLiteDatabase, incoming: Int) {
        val excess = countRows(db) + incoming - MAX_ROWS
        if (excess > 0) db.execSQL("""DELETE FROM progress_outbox WHERE sequence IN
            (SELECT sequence FROM progress_outbox WHERE status='ACKED' ORDER BY sequence LIMIT $excess)""")
    }

    private fun countRows(db: SQLiteDatabase): Int =
        db.rawQuery("SELECT COUNT(*) FROM progress_outbox", null).use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }

    private fun Cursor.item(): ProgressOutboxItem = ProgressOutboxItem(
        (if (getString(1).startsWith("http://"))
            ProgressCredentialScope.loopbackLab(getString(1), getString(2), getString(3))
        else ProgressCredentialScope(getString(1), getString(2), getString(3))), getString(0),
        getString(4), getString(5), ReadingProgressPreview(getString(6), getString(7), getInt(8)),
        getLong(9), getLong(10), getLong(11), getString(12), ProgressOutboxStatus.valueOf(getString(13)),
        if (isNull(14)) null else getLong(14), if (isNull(15)) null else getString(15),
    )

    private companion object {
        const val MAX_ROWS = 256
        const val SELECT = """SELECT operation_id,gateway_origin,session_id,device_id,binding_id,document_id,
            entity_id,version_hash,progress_percent,sync_epoch,base_revision,entity_base_revision,
            client_created_at,status,confirmed_revision,error_code FROM progress_outbox"""

        fun databaseName(storageId: String): String {
            require(storageId.matches(Regex("[a-z0-9-]{1,64}"))) { "Invalid storage ID" }
            return "progress-outbox-$storageId.db"
        }

        fun canonicalUuid(value: String): Boolean =
            try { UUID.fromString(value).toString() == value } catch (_: IllegalArgumentException) { false }

        fun validTimestamp(value: String): Boolean = value.length in 20..40 &&
            try { Instant.parse(value).toString() == value } catch (_: Exception) { false }
    }
}

private inline fun <T> SQLiteDatabase.transaction(action: SQLiteDatabase.() -> T): T {
    beginTransaction()
    try {
        val result = action()
        setTransactionSuccessful()
        return result
    } finally {
        endTransaction()
    }
}
