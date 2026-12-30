package reader.androidapp

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import reader.core.ShortNoteAnchor
import reader.core.ShortNoteAnchorProfile
import reader.core.ShortNoteConflict
import reader.core.ShortNoteFeedChange
import reader.core.ShortNoteUpsert

internal class ShortNoteInbox(context: Context, storageId: String = "primary") : SQLiteOpenHelper(
    context, databaseName(storageId), null, 2,
) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE note_pull_state (
            gateway_origin TEXT NOT NULL, session_id TEXT NOT NULL, device_id TEXT NOT NULL,
            epoch INTEGER NOT NULL, server_revision INTEGER NOT NULL,
            consumed_revision INTEGER NOT NULL, cursor TEXT NOT NULL,
            PRIMARY KEY (gateway_origin, session_id, device_id)
        )""")
        createInbox(db)
    }

    private fun createInbox(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE note_inbox (
            gateway_origin TEXT NOT NULL, session_id TEXT NOT NULL, device_id TEXT NOT NULL,
            entity_id TEXT NOT NULL, revision INTEGER NOT NULL, kind TEXT NOT NULL,
            deleted INTEGER NOT NULL, version_hash TEXT, anchor_profile TEXT,
            anchor_ordinal INTEGER, body TEXT, original_note_id TEXT, base_revision INTEGER,
            source_device_id TEXT, client_created_at TEXT, created_at TEXT,
            PRIMARY KEY (gateway_origin, session_id, device_id, kind, entity_id)
        )""")
        db.execSQL("""CREATE INDEX note_inbox_order ON note_inbox
            (gateway_origin, session_id, device_id, revision, entity_id)""")
        db.execSQL("""CREATE INDEX note_inbox_conflicts ON note_inbox
            (gateway_origin, session_id, device_id, kind, revision DESC, entity_id DESC)""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion == 1 && newVersion == 2) { "Unsupported note inbox schema: $oldVersion -> $newVersion" }
        db.execSQL("ALTER TABLE note_inbox RENAME TO note_inbox_v1")
        db.execSQL("DROP INDEX note_inbox_order")
        createInbox(db)
        db.execSQL("""INSERT INTO note_inbox (
            gateway_origin,session_id,device_id,entity_id,revision,kind,deleted,version_hash,
            anchor_profile,anchor_ordinal,body,original_note_id,base_revision,source_device_id,
            client_created_at,created_at)
            SELECT gateway_origin,session_id,device_id,entity_id,revision,kind,deleted,version_hash,
            anchor_profile,anchor_ordinal,body,original_note_id,base_revision,source_device_id,
            client_created_at,created_at FROM note_inbox_v1""")
        db.execSQL("DROP TABLE note_inbox_v1")
    }

    fun checkpoint(scope: ProgressCredentialScope): ShortNoteInboxCheckpoint? = state(readableDatabase, scope)

    fun pullNext(scope: ProgressCredentialScope, remote: ProgressHttp): ShortNoteInboxCheckpoint {
        require(remote.scope == "${scope.gatewayOrigin}/${scope.sessionId}/${scope.deviceId}") {
            "SYNC_SCOPE_MISMATCH"
        }
        remote.validateSession()
        val cursor = checkpoint(scope)?.cursor
        return applyPage(scope, cursor, remote.pullShortNoteFeedPage(cursor))
    }

    fun applyPage(
        scope: ProgressCredentialScope,
        requestedCursor: String?,
        batch: ShortNoteFeedBatch,
    ): ShortNoteInboxCheckpoint {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val previous = state(db, scope)
            require(requestedCursor == previous?.cursor) { "SYNC_STALE_CURSOR" }
            val next = validateShortNotePage(previous, batch)
            for (change in batch.changes) check(db.insertWithOnConflict(
                "note_inbox", null, change.values(scope), SQLiteDatabase.CONFLICT_REPLACE,
            ) != -1L) { "SYNC_INBOX_WRITE_FAILED" }
            check(db.insertWithOnConflict("note_pull_state", null, ContentValues().apply {
                putScope(scope)
                put("epoch", next.epoch)
                put("server_revision", next.serverRevision)
                put("consumed_revision", next.consumedRevision)
                put("cursor", next.cursor)
            }, SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "SYNC_INBOX_WRITE_FAILED" }
            db.setTransactionSuccessful()
            return next
        } finally {
            db.endTransaction()
        }
    }

    fun entries(scope: ProgressCredentialScope): List<ShortNoteFeedChange> = readableDatabase.rawQuery(
        """SELECT entity_id,revision,kind,deleted,version_hash,anchor_profile,anchor_ordinal,body,
            original_note_id,base_revision,source_device_id,client_created_at,created_at
            FROM note_inbox WHERE gateway_origin=? AND session_id=? AND device_id=?
            ORDER BY revision,entity_id""", scope.args(),
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.change()) } }

    fun recentConflicts(scope: ProgressCredentialScope): List<ShortNoteFeedChange> = readableDatabase.rawQuery(
        """SELECT entity_id,revision,kind,deleted,version_hash,anchor_profile,anchor_ordinal,body,
            original_note_id,base_revision,source_device_id,client_created_at,created_at
            FROM note_inbox WHERE gateway_origin=? AND session_id=? AND device_id=? AND kind='CONFLICT'
            ORDER BY revision DESC,entity_id DESC LIMIT 100""", scope.args(),
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.change()) } }

    private fun state(db: SQLiteDatabase, scope: ProgressCredentialScope): ShortNoteInboxCheckpoint? =
        db.rawQuery("""SELECT epoch,server_revision,consumed_revision,cursor FROM note_pull_state
            WHERE gateway_origin=? AND session_id=? AND device_id=?""", scope.args()).use { cursor ->
            if (!cursor.moveToFirst()) null else ShortNoteInboxCheckpoint(
                cursor.getLong(0), cursor.getLong(1), cursor.getLong(2), cursor.getString(3),
            )
        }

    private fun ShortNoteFeedChange.values(scope: ProgressCredentialScope) = ContentValues().apply {
        putScope(scope)
        put("entity_id", entityId)
        put("revision", revision)
        put("kind", if (conflict == null) "NOTE" else "CONFLICT")
        put("deleted", if (deleted) 1 else 0)
        val upsert = note ?: conflict?.note
        if (upsert != null) {
            put("version_hash", upsert.anchor.documentVersionHash)
            put("anchor_profile", upsert.anchor.anchorProfile.name)
            put("anchor_ordinal", upsert.anchor.anchorOrdinal)
            put("body", upsert.text)
        }
        conflict?.let {
            put("original_note_id", it.originalNoteId)
            put("base_revision", it.baseRevision)
            put("source_device_id", it.sourceDeviceId)
            put("client_created_at", it.clientCreatedAt)
            put("created_at", it.createdAt)
        }
    }

    private fun Cursor.change(): ShortNoteFeedChange {
        val deleted = getInt(3) != 0
        val upsert = if (deleted) null else ShortNoteUpsert(
            ShortNoteAnchor(getString(4), ShortNoteAnchorProfile.valueOf(getString(5)), getInt(6)), getString(7),
        )
        return if (getString(2) == "CONFLICT") ShortNoteFeedChange(
            getLong(1), getString(0), false, conflict = ShortNoteConflict(
                getString(8), getLong(9), getString(10), getString(11), getString(12), requireNotNull(upsert),
            ),
        ) else ShortNoteFeedChange(getLong(1), getString(0), deleted, note = upsert)
    }

    private fun ContentValues.putScope(scope: ProgressCredentialScope) {
        put("gateway_origin", scope.gatewayOrigin)
        put("session_id", scope.sessionId)
        put("device_id", scope.deviceId)
    }

    private fun ProgressCredentialScope.args() = arrayOf(gatewayOrigin, sessionId, deviceId)

    private companion object {
        fun databaseName(storageId: String): String {
            require(storageId.matches(Regex("[a-z0-9-]{1,64}"))) { "Invalid storage ID" }
            return "short-note-inbox-$storageId.db"
        }
    }
}
