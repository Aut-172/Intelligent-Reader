package reader.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ShortNoteContractTest {
    private val hash = "a".repeat(64)
    private val anchor = ShortNoteAnchor(hash, ShortNoteAnchorProfile.TEXT_V1, 1)
    private val payload = ShortNoteUpsert(anchor, "A note 😀").payload()

    @Test fun emitsAndParsesOnlyTheV2UpsertFields() {
        assertEquals(setOf("documentVersionHash", "text", "anchorProfile", "anchorOrdinal"), payload.keys)
        assertEquals(ShortNoteUpsert(anchor, "A note 😀"), ShortNoteContract.parseUpsert(2, payload))
        assertEquals(ShortNoteUpsert(anchor.copy(anchorProfile = ShortNoteAnchorProfile.MARKDOWN_V1), "A note 😀"),
            ShortNoteContract.parseUpsert(2, payload + ("anchorProfile" to "MARKDOWN_V1")))
        assertNull(ShortNoteContract.parseUpsert(1, payload))
        assertNull(ShortNoteContract.parseUpsert(2, mapOf("documentVersionHash" to hash, "text" to "legacy")))
    }

    @Test fun rejectsUnknownOrMalformedAnchorsWithoutGuessing() {
        listOf(
            payload + ("anchorProfile" to "PDF_V1"),
            payload + ("anchorProfile" to "OCR_V1"),
            payload + ("anchorProfile" to "text_v1"),
            payload + ("anchorProfile" to null),
            payload + ("anchorOrdinal" to -1),
            payload + ("anchorOrdinal" to 1.0),
            payload + ("anchorOrdinal" to "1"),
            payload + ("anchorOrdinal" to Long.MAX_VALUE),
            payload + ("documentVersionHash" to "A".repeat(64)),
            payload + ("documentVersionHash" to "a".repeat(63)),
            payload + ("extra" to "not allowed"),
            payload - "text"
        ).forEach { assertNull(ShortNoteContract.parseUpsert(2, it)) }
        assertEquals(anchor, ShortNoteContract.parseUpsert(2, payload + ("anchorOrdinal" to 1L))?.anchor)
        assertEquals("INVALID_NOTE_ANCHOR", assertFailsWith<IllegalArgumentException> {
            ShortNoteAnchor(hash, ShortNoteAnchorProfile.TEXT_V1, -1)
        }.message)
    }

    @Test fun countsUnicodeCodePointsAndRejectsInvalidText() {
        val max = "😀".repeat(500)
        assertEquals(max, ShortNoteContract.parseUpsert(2, payload + ("text" to max))?.text)
        listOf("", " \n\t", "😀".repeat(501), "\uD83D", "\uDE00", "x\uD83Dy").forEach {
            assertNull(ShortNoteContract.parseUpsert(2, payload + ("text" to it)))
            assertEquals("INVALID_NOTE_TEXT", assertFailsWith<IllegalArgumentException> {
                ShortNoteUpsert(anchor, it)
            }.message)
        }
    }

    @Test fun parsesConflictProvenanceWithTheSameStrictAnchor() {
        val conflict = payload + mapOf(
            "originalNoteId" to "note-1", "baseRevision" to 7L,
            "sourceDeviceId" to "device-1", "clientCreatedAt" to "2026-01-01T00:00:00Z",
            "createdAt" to "2026-01-02T00:00:00Z")
        assertEquals(ShortNoteConflict("note-1", 7, "device-1", "2026-01-01T00:00:00Z",
            "2026-01-02T00:00:00Z", ShortNoteUpsert(anchor, "A note 😀")),
            ShortNoteContract.parseConflict(2, conflict))
        assertNull(ShortNoteContract.parseConflict(1, conflict))
        assertNull(ShortNoteContract.parseConflict(2, conflict - "createdAt"))
        assertNull(ShortNoteContract.parseConflict(2, conflict + ("baseRevision" to -1)))
        assertNull(ShortNoteContract.parseConflict(2, conflict + ("anchorProfile" to "PDF_V1")))
        assertNull(ShortNoteContract.parseConflict(2, conflict + ("unexpected" to true)))
        assertNull(ShortNoteContract.parseUpsert(2, conflict))
        val blocks = TextParser.parse("first\n\nsecond", false)
        assertEquals(blocks[1], ShortNoteContract.matchConflictBlock(2, conflict, hash,
            ShortNoteAnchorProfile.TEXT_V1, blocks))
        assertNull(ShortNoteContract.matchConflictBlock(1, conflict, hash,
            ShortNoteAnchorProfile.TEXT_V1, blocks))
        assertNull(ShortNoteContract.matchConflictBlock(2, conflict - "sourceDeviceId", hash,
            ShortNoteAnchorProfile.TEXT_V1, blocks))
    }

    @Test fun attachesOnlyToUniqueExistingOrdinalOfExactVersionAndProfile() {
        val blocks = TextParser.parse("first\n\nsecond", false)
        assertEquals(blocks[1], ShortNoteContract.matchBlock(anchor, hash, ShortNoteAnchorProfile.TEXT_V1, blocks))
        assertEquals(blocks[1], ShortNoteContract.matchUpsertBlock(2, payload, hash,
            ShortNoteAnchorProfile.TEXT_V1, blocks))
        assertNull(ShortNoteContract.matchUpsertBlock(1, payload, hash,
            ShortNoteAnchorProfile.TEXT_V1, blocks))
        assertNull(ShortNoteContract.matchUpsertBlock(1, mapOf("documentVersionHash" to hash,
            "text" to "legacy"), hash, ShortNoteAnchorProfile.TEXT_V1, blocks))
        assertNull(ShortNoteContract.matchBlock(anchor, "b".repeat(64), ShortNoteAnchorProfile.TEXT_V1, blocks))
        assertNull(ShortNoteContract.matchBlock(anchor, hash, ShortNoteAnchorProfile.MARKDOWN_V1, blocks))
        assertNull(ShortNoteContract.matchBlock(anchor.copy(anchorOrdinal = 2), hash,
            ShortNoteAnchorProfile.TEXT_V1, blocks))
        assertNull(ShortNoteContract.matchBlock(anchor, hash, ShortNoteAnchorProfile.TEXT_V1, emptyList()))
        assertNull(ShortNoteContract.matchBlock(anchor, hash, ShortNoteAnchorProfile.TEXT_V1,
            listOf(blocks[1], blocks[1])))
        val markdown = TextParser.parse("# heading\nbody", true)
        assertEquals(markdown[0], ShortNoteContract.matchUpsertBlock(2,
            payload + mapOf("anchorProfile" to "MARKDOWN_V1", "anchorOrdinal" to 0), hash,
            ShortNoteAnchorProfile.MARKDOWN_V1, markdown))
    }
}
