package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import reader.core.ShortNoteAnchor
import reader.core.ShortNoteAnchorProfile
import reader.core.ShortNoteContract
import reader.core.TextParser

class LocalShortNoteAdapterTest {
    private val raw = "\uFEFF\uFEFF# First\n\nSecond"
    private val hash = validatedImportFingerprint(raw.toByteArray(), markdown = true)
    private val document = LocalDocument("local", "Example", true, hash)
    private val blocks = TextParser.parse(raw, markdown = true)
    private val note = EditableNote("note-1", 1, "My note")

    @Test fun mapsCurrentMarkdownNoteToV2AnchorAndExactBlock() {
        val upsert = LocalShortNoteAdapter.upsert(document, note, blocks)!!
        assertEquals(ShortNoteAnchor(hash, ShortNoteAnchorProfile.MARKDOWN_V1, 1), upsert.anchor)
        assertEquals("My note", upsert.text)
        assertEquals(blocks[1], LocalShortNoteAdapter.match(document, upsert.anchor, blocks))
        assertEquals(upsert, ShortNoteContract.parseUpsert(2, upsert.payload()))
        assertEquals(null, blocks[0].heading)
        assertEquals("\uFEFF# First", blocks[0].text)
    }

    @Test fun mapsPlainTextAndRejectsInvalidLocalNotes() {
        val plain = document.copy(markdown = false)
        assertEquals(ShortNoteAnchorProfile.TEXT_V1,
            LocalShortNoteAdapter.upsert(plain, note, blocks)!!.anchor.anchorProfile)
        assertNull(LocalShortNoteAdapter.upsert(document, note.copy(ordinal = 9), blocks))
        assertNull(LocalShortNoteAdapter.upsert(document, note.copy(body = " "), blocks))
        assertNull(LocalShortNoteAdapter.upsert(document, note.copy(body = "a".repeat(501)), blocks))
        assertNull(LocalShortNoteAdapter.upsert(document, note.copy(body = "\uD800"), blocks))
        assertNull(LocalShortNoteAdapter.upsert(document.copy(fingerprint = "bad"), note, blocks))
    }

    @Test fun refusesVersionProfileOrdinalAndLegacyMismatch() {
        val anchor = LocalShortNoteAdapter.upsert(document, note, blocks)!!.anchor
        assertNull(LocalShortNoteAdapter.match(document.copy(fingerprint = "0".repeat(64)), anchor, blocks))
        assertNull(LocalShortNoteAdapter.match(document.copy(markdown = false), anchor, blocks))
        assertNull(LocalShortNoteAdapter.match(document, anchor.copy(anchorOrdinal = 5), blocks))
        assertNull(LocalShortNoteAdapter.match(document, anchor, blocks + blocks[1]))
        assertNull(ShortNoteContract.parseUpsert(1, mapOf("text" to "legacy")))
    }
}
