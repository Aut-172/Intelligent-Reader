package reader.androidapp

import reader.core.ShortNoteAnchor
import reader.core.ShortNoteAnchorProfile
import reader.core.ShortNoteContract
import reader.core.ShortNoteUpsert
import reader.core.TextBlock

internal object LocalShortNoteAdapter {
    private fun profile(document: LocalDocument): ShortNoteAnchorProfile =
        if (document.markdown) ShortNoteAnchorProfile.MARKDOWN_V1 else ShortNoteAnchorProfile.TEXT_V1

    fun upsert(document: LocalDocument, note: EditableNote, blocks: List<TextBlock>): ShortNoteUpsert? {
        if (blocks.singleOrNull { it.ordinal == note.ordinal } == null) return null
        return try {
            ShortNoteUpsert(ShortNoteAnchor(document.fingerprint, profile(document), note.ordinal), note.body)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun match(document: LocalDocument, anchor: ShortNoteAnchor, blocks: List<TextBlock>): TextBlock? =
        ShortNoteContract.matchBlock(anchor, document.fingerprint, profile(document), blocks)
}
