package reader.windows.sync

import reader.core.ShortNoteAnchor
import reader.core.ShortNoteAnchorProfile
import reader.core.ShortNoteConflict
import reader.core.ShortNoteFeedChange
import reader.core.ShortNoteUpsert
import reader.windows.local.execute
import reader.windows.local.rows
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/** A read-only remote note inbox. It never attaches notes to local documents or sends them. */
internal class NoteSyncInbox(private val path: Path, private val scope: String) {
    init {
        require(scope.isNotBlank()) { "SYNC_SCOPE_REQUIRED" }
        Files.createDirectories(path.toAbsolutePath().parent)
        write { database ->
            database.execute("""CREATE TABLE IF NOT EXISTS note_inbox_checkpoint (
                scope TEXT PRIMARY KEY, epoch INTEGER NOT NULL, server_revision INTEGER NOT NULL,
                consumed_revision INTEGER NOT NULL, cursor TEXT NOT NULL
            )""")
            database.execute("""CREATE TABLE IF NOT EXISTS note_inbox_entry (
                scope TEXT NOT NULL, entity_id TEXT NOT NULL, revision INTEGER NOT NULL,
                kind TEXT NOT NULL, deleted INTEGER NOT NULL,
                version_hash TEXT, anchor_profile TEXT, anchor_ordinal INTEGER, note_text TEXT,
                original_note_id TEXT, base_revision INTEGER, source_device_id TEXT,
                client_created_at TEXT, created_at TEXT, PRIMARY KEY (scope, kind, entity_id)
            )""")
        }
    }

    fun checkpoint(): NotePullCheckpoint? = read(::storedCheckpoint)

    fun entries(limit: Int = 100, onlyConflicts: Boolean = false): List<ShortNoteFeedChange> {
        require(limit in 1..1000) { "SYNC_INBOX_LIMIT" }
        return read { database ->
            database.rows("""SELECT entity_id,revision,kind,deleted,version_hash,anchor_profile,anchor_ordinal,
                note_text,original_note_id,base_revision,source_device_id,client_created_at,created_at
                FROM note_inbox_entry WHERE scope=? AND (?=0 OR kind='SHORT_NOTE_CONFLICT')
                ORDER BY revision DESC,kind,entity_id LIMIT ?""", scope, if (onlyConflicts) 1 else 0, limit, map = ::entry)
        }
    }

    fun pullPage(remote: ProgressHttp): NotePullPage {
        check(remote.scope == scope) { "SYNC_SCOPE_MISMATCH" }
        val previous = checkpoint()
        val page = remote.pullNotes(previous)
        apply(previous, page)
        return page
    }

    /** The caller must pass the checkpoint used to fetch this page. Both data and cursor commit together. */
    fun apply(previous: NotePullCheckpoint?, page: NotePullPage) {
        val next = page.checkpoint
        check(next.scope == scope && (previous == null || previous.scope == scope)) { "SYNC_SCOPE_MISMATCH" }
        check(next.epoch > 0 && next.serverRevision >= 0 && next.consumedRevision in 0..next.serverRevision &&
            next.cursor.length in 1..2048) { "SYNC_INVALID_RESPONSE" }
        check(previous == null || (next.epoch == previous.epoch && next.serverRevision >= previous.serverRevision)) {
            "SYNC_REBASE_REQUIRED"
        }
        val start = previous?.consumedRevision ?: 0L
        check(next.consumedRevision >= start &&
            (next.consumedRevision == start || next.cursor != previous?.cursor)) { "SYNC_INVALID_RESPONSE" }
        var lastRevision = start
        page.changes.forEach { change ->
            check(change.revision > lastRevision && change.revision <= next.consumedRevision) { "SYNC_INVALID_RESPONSE" }
            lastRevision = change.revision
        }
        write { database ->
            check(storedCheckpoint(database) == previous) { "SYNC_CHECKPOINT_MOVED" }
            page.changes.forEach { change -> save(database, change) }
            database.execute("""INSERT INTO note_inbox_checkpoint
                (scope,epoch,server_revision,consumed_revision,cursor) VALUES (?,?,?,?,?)
                ON CONFLICT(scope) DO UPDATE SET epoch=excluded.epoch,server_revision=excluded.server_revision,
                    consumed_revision=excluded.consumed_revision,cursor=excluded.cursor""",
                scope, next.epoch, next.serverRevision, next.consumedRevision, next.cursor)
        }
    }

    private fun storedCheckpoint(database: Connection): NotePullCheckpoint? = database.rows(
        "SELECT epoch,server_revision,consumed_revision,cursor FROM note_inbox_checkpoint WHERE scope=?", scope
    ) { NotePullCheckpoint(scope, getLong(1), getLong(2), getLong(3), getString(4)) }.singleOrNull()

    private fun save(database: Connection, change: ShortNoteFeedChange) {
        val conflict = change.conflict
        val note = change.note ?: conflict?.note
        val anchor = note?.anchor
        database.execute("""INSERT INTO note_inbox_entry
            (scope,entity_id,revision,kind,deleted,version_hash,anchor_profile,anchor_ordinal,note_text,
             original_note_id,base_revision,source_device_id,client_created_at,created_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(scope,kind,entity_id) DO UPDATE SET
                revision=excluded.revision,kind=excluded.kind,deleted=excluded.deleted,
                version_hash=excluded.version_hash,anchor_profile=excluded.anchor_profile,
                anchor_ordinal=excluded.anchor_ordinal,note_text=excluded.note_text,
                original_note_id=excluded.original_note_id,base_revision=excluded.base_revision,
                source_device_id=excluded.source_device_id,client_created_at=excluded.client_created_at,
                created_at=excluded.created_at WHERE excluded.revision > note_inbox_entry.revision""",
            scope, change.entityId, change.revision, if (conflict == null) "SHORT_NOTE" else "SHORT_NOTE_CONFLICT",
            if (change.deleted) 1 else 0, anchor?.documentVersionHash, anchor?.anchorProfile?.name,
            anchor?.anchorOrdinal, note?.text, conflict?.originalNoteId, conflict?.baseRevision,
            conflict?.sourceDeviceId, conflict?.clientCreatedAt, conflict?.createdAt)
    }

    private fun entry(row: ResultSet): ShortNoteFeedChange = with(row) {
        val entityId = getString(1)
        val revision = getLong(2)
        if (getInt(4) == 1) return@with ShortNoteFeedChange(revision, entityId, true)
        val anchor = ShortNoteAnchor(getString(5), ShortNoteAnchorProfile.valueOf(getString(6)), getInt(7))
        val note = ShortNoteUpsert(anchor, getString(8))
        when (getString(3)) {
            "SHORT_NOTE" -> ShortNoteFeedChange(revision, entityId, false, note = note)
            "SHORT_NOTE_CONFLICT" -> ShortNoteFeedChange(revision, entityId, false, conflict = ShortNoteConflict(
                getString(9), getLong(10), getString(11), getString(12), getString(13), note))
            else -> error("SYNC_INBOX_CORRUPT")
        }
    }

    private fun <T> read(block: (Connection) -> T): T = DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { database ->
        database.createStatement().use { it.execute("PRAGMA busy_timeout = 5000") }
        block(database)
    }

    private fun <T> write(block: (Connection) -> T): T = read { database ->
        database.execute("BEGIN IMMEDIATE")
        try {
            val result = block(database)
            database.execute("COMMIT")
            result
        } catch (failure: Throwable) {
            runCatching { database.execute("ROLLBACK") }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }
}
