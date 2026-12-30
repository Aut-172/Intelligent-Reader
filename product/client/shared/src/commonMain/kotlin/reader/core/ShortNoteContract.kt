package reader.core

enum class ShortNoteAnchorProfile { TEXT_V1, MARKDOWN_V1 }

data class ShortNoteAnchor(
    val documentVersionHash: String,
    val anchorProfile: ShortNoteAnchorProfile,
    val anchorOrdinal: Int
) {
    init {
        require(Regex("[0-9a-f]{64}").matches(documentVersionHash)) { "INVALID_NOTE_ANCHOR" }
        require(anchorOrdinal >= 0) { "INVALID_NOTE_ANCHOR" }
    }
}

data class ShortNoteUpsert(val anchor: ShortNoteAnchor, val text: String) {
    init { require(ShortNoteContract.validText(text)) { "INVALID_NOTE_TEXT" } }

    fun payload(): Map<String, Any> = mapOf(
        "documentVersionHash" to anchor.documentVersionHash,
        "text" to text,
        "anchorProfile" to anchor.anchorProfile.name,
        "anchorOrdinal" to anchor.anchorOrdinal
    )
}

data class ShortNoteConflict(
    val originalNoteId: String,
    val baseRevision: Long,
    val sourceDeviceId: String,
    val clientCreatedAt: String,
    val createdAt: String,
    val note: ShortNoteUpsert
) {
    init {
        require(originalNoteId.isNotBlank() && baseRevision >= 0 && sourceDeviceId.isNotBlank() &&
            clientCreatedAt.isNotBlank() && createdAt.isNotBlank()) { "INVALID_NOTE_CONFLICT" }
    }
}

object ShortNoteContract {
    const val SCHEMA_VERSION = 2
    private val hashPattern = Regex("[0-9a-f]{64}")
    private val upsertFields = setOf("documentVersionHash", "text", "anchorProfile", "anchorOrdinal")
    private val conflictFields = upsertFields + setOf(
        "originalNoteId", "baseRevision", "sourceDeviceId", "clientCreatedAt", "createdAt")

    fun parseUpsert(schemaVersion: Int, payload: Map<String, Any?>): ShortNoteUpsert? {
        if (schemaVersion != SCHEMA_VERSION || payload.keys != upsertFields) return null
        val hash = payload["documentVersionHash"] as? String ?: return null
        val text = payload["text"] as? String ?: return null
        val profile = (payload["anchorProfile"] as? String)?.let {
            ShortNoteAnchorProfile.entries.singleOrNull { profile -> profile.name == it }
        } ?: return null
        val ordinal = payload["anchorOrdinal"].asInt() ?: return null
        if (!hashPattern.matches(hash) || ordinal < 0 || !validText(text)) return null
        return ShortNoteUpsert(ShortNoteAnchor(hash, profile, ordinal), text)
    }

    fun parseConflict(schemaVersion: Int, payload: Map<String, Any?>): ShortNoteConflict? {
        if (schemaVersion != SCHEMA_VERSION || payload.keys != conflictFields) return null
        val note = parseUpsert(schemaVersion, payload.filterKeys { it in upsertFields }) ?: return null
        val originalNoteId = (payload["originalNoteId"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val baseRevision = payload["baseRevision"].asLong()?.takeIf { it >= 0 } ?: return null
        val sourceDeviceId = (payload["sourceDeviceId"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val clientCreatedAt = (payload["clientCreatedAt"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        val createdAt = (payload["createdAt"] as? String)?.takeIf { it.isNotBlank() } ?: return null
        return ShortNoteConflict(originalNoteId, baseRevision, sourceDeviceId, clientCreatedAt, createdAt, note)
    }

    fun matchUpsertBlock(
        schemaVersion: Int,
        payload: Map<String, Any?>,
        localVersionHash: String,
        localProfile: ShortNoteAnchorProfile,
        blocks: List<TextBlock>
    ): TextBlock? = parseUpsert(schemaVersion, payload)?.let {
        matchBlock(it.anchor, localVersionHash, localProfile, blocks)
    }

    fun matchConflictBlock(
        schemaVersion: Int,
        payload: Map<String, Any?>,
        localVersionHash: String,
        localProfile: ShortNoteAnchorProfile,
        blocks: List<TextBlock>
    ): TextBlock? = parseConflict(schemaVersion, payload)?.let {
        matchBlock(it.note.anchor, localVersionHash, localProfile, blocks)
    }

    fun matchBlock(
        anchor: ShortNoteAnchor,
        localVersionHash: String,
        localProfile: ShortNoteAnchorProfile,
        blocks: List<TextBlock>
    ): TextBlock? {
        if (anchor.documentVersionHash != localVersionHash || anchor.anchorProfile != localProfile) return null
        return blocks.singleOrNull { it.ordinal == anchor.anchorOrdinal }
    }

    internal fun validText(text: String): Boolean {
        if (text.isBlank()) return false
        var index = 0
        var codePoints = 0
        while (index < text.length) {
            val character = text[index]
            if (character.isHighSurrogate()) {
                if (index + 1 >= text.length || !text[index + 1].isLowSurrogate()) return false
                index++
            } else if (character.isLowSurrogate()) return false
            codePoints++
            if (codePoints > 500) return false
            index++
        }
        return true
    }

    private fun Any?.asInt(): Int? = when (this) {
        is Int -> this
        is Long -> takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
        else -> null
    }

    private fun Any?.asLong(): Long? = when (this) {
        is Int -> toLong()
        is Long -> this
        else -> null
    }
}
