package reader.core

data class ShortNoteFeedChange(
    val revision: Long,
    val entityId: String,
    val deleted: Boolean,
    val note: ShortNoteUpsert? = null,
    val conflict: ShortNoteConflict? = null
) {
    init {
        require(revision > 0 && entityId.isNotBlank() &&
            (if (deleted) note == null && conflict == null else (note == null) != (conflict == null))) {
            "INVALID_NOTE_CHANGE"
        }
    }
}

object ShortNoteChangeFeed {
    private val legacyFields = setOf("documentVersionHash", "text")
    private val legacyHash = Regex("[0-9a-f]{64}")

    fun parse(
        revision: Long,
        entityType: String,
        entityId: String,
        deleted: Boolean,
        payload: Map<String, Any?>
    ): ShortNoteFeedChange? {
        if (entityType != "SHORT_NOTE" && entityType != "SHORT_NOTE_CONFLICT") return null
        require(revision > 0 && entityId.isNotBlank()) { "INVALID_NOTE_CHANGE" }
        if (entityType == "SHORT_NOTE_CONFLICT") {
            require(!deleted) { "INVALID_NOTE_CHANGE" }
            val conflict = ShortNoteContract.parseConflict(ShortNoteContract.SCHEMA_VERSION, payload)
            require(conflict != null) { "INVALID_NOTE_CHANGE" }
            return ShortNoteFeedChange(revision, entityId, false, conflict = conflict)
        }
        if (deleted) {
            require(payload.isEmpty()) { "INVALID_NOTE_CHANGE" }
            return ShortNoteFeedChange(revision, entityId, true)
        }
        if (payload.keys == legacyFields) {
            val hash = payload["documentVersionHash"] as? String
            val text = payload["text"] as? String
            require(hash != null && legacyHash.matches(hash) && text != null && ShortNoteContract.validText(text)) {
                "INVALID_NOTE_CHANGE"
            }
            return null
        }
        val note = ShortNoteContract.parseUpsert(ShortNoteContract.SCHEMA_VERSION, payload)
        require(note != null) { "INVALID_NOTE_CHANGE" }
        return ShortNoteFeedChange(revision, entityId, false, note = note)
    }
}
