package reader.windows.local

import reader.core.ShortNoteAnchor
import reader.core.ShortNoteAnchorProfile
import reader.core.ShortNoteConflict
import reader.core.ShortNoteContract
import reader.core.ShortNoteUpsert
import reader.core.TextBlock
import java.nio.file.Path

data class StagedLocalNote(val localNoteId: String, val upsert: ShortNoteUpsert)
data class MatchedRemoteNote(val upsert: ShortNoteUpsert, val block: Block)
data class MatchedRemoteConflict(val conflict: ShortNoteConflict, val block: Block)

class NoteAnchorAdapter(database: Path) {
    private val storage = Storage(database.normalize())

    fun stageLocalNote(documentId: String, expected: Note): StagedLocalNote? {
        if (expected.stale) return null
        return storage.read { db ->
            db.rows("""SELECT v.format,v.status FROM note n
                JOIN version v ON v.hash=n.version_hash
                JOIN document d ON d.id=v.document_id AND d.current_hash=v.hash
                JOIN content_block b ON b.version_hash=n.version_hash AND b.ordinal=n.ordinal
                WHERE d.id=? AND n.id=? AND n.version_hash=? AND n.ordinal=? AND n.body=?""",
                documentId, expected.id, expected.version, expected.ordinal, expected.text) {
                getString(1) to getString(2)
            }.singleOrNull()?.let { (format, status) ->
                val profile = profile(format) ?: return@let null
                if (status != "READY") return@let null
                val upsert = runCatching {
                    ShortNoteUpsert(ShortNoteAnchor(expected.version, profile, expected.ordinal), expected.text)
                }.getOrNull() ?: return@let null
                StagedLocalNote(expected.id, upsert)
            }
        }
    }

    fun matchRemoteUpsert(documentId: String, schemaVersion: Int, payload: Map<String, Any?>): MatchedRemoteNote? =
        ShortNoteContract.parseUpsert(schemaVersion, payload)?.let { match(documentId, it) }

    fun matchRemoteConflict(documentId: String, schemaVersion: Int, payload: Map<String, Any?>): MatchedRemoteConflict? =
        ShortNoteContract.parseConflict(schemaVersion, payload)?.let { conflict ->
            match(documentId, conflict.note)?.let { MatchedRemoteConflict(conflict, it.block) }
        }

    private fun match(documentId: String, upsert: ShortNoteUpsert): MatchedRemoteNote? = storage.read { db ->
        val anchor = upsert.anchor
        db.rows("""SELECT d.current_hash,v.format,v.status,b.ordinal,b.page,b.heading,b.body FROM document d
            JOIN version v ON v.hash=d.current_hash AND v.document_id=d.id
            JOIN content_block b ON b.version_hash=v.hash AND b.ordinal=?
            WHERE d.id=? AND d.current_hash=?""", anchor.anchorOrdinal, documentId, anchor.documentVersionHash) {
            val localHash = getString(1)
            val profile = profile(getString(2)) ?: return@rows null
            if (getString(3) != "READY") return@rows null
            val block = Block(getInt(4), getObject(5) as? Int, getString(6), getString(7))
            ShortNoteContract.matchBlock(anchor, localHash, profile,
                listOf(TextBlock(block.ordinal, block.heading, block.text)))?.let { MatchedRemoteNote(upsert, block) }
        }
            .singleOrNull()
    }

    private fun profile(format: String): ShortNoteAnchorProfile? = when (format) {
        Format.TEXT.name -> ShortNoteAnchorProfile.TEXT_V1
        Format.MARKDOWN.name -> ShortNoteAnchorProfile.MARKDOWN_V1
        else -> null
    }
}
