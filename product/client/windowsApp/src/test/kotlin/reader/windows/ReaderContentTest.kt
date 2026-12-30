package reader.windows

import reader.windows.ai.Answer
import reader.windows.ai.Citation
import reader.windows.ai.CitationStatus
import reader.windows.ai.Evidence
import reader.windows.local.Block
import reader.windows.local.Document
import reader.windows.local.Note
import reader.windows.local.Position
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReaderContentTest {
    private val document = Document("doc", "Book", "v2", "READY", null)
    private val blocks = listOf(
        Block(3, 1, "First", "First paragraph"),
        Block(8, 2, "Second", "Second paragraph")
    )

    @Test fun savesOnlyTheBlockUnderTheCaretAndResumesAtItsHeader() {
        val rendered = renderReaderContent(document, blocks, listOf(Note("note", "v2", 3, "memo", false)), Position("v2", 8, false))
        assertNull(rendered.ordinalAt(0))
        assertEquals(3, rendered.ordinalAt(rendered.text.indexOf("[3]")))
        assertEquals(3, rendered.ordinalAt(rendered.text.indexOf("First paragraph") + 5))
        assertEquals(8, rendered.ordinalAt(rendered.text.indexOf("Second paragraph") + 5))
        assertEquals(2, rendered.pageAt(rendered.text.indexOf("Second paragraph") + 5))
        assertNull(rendered.pageAt(rendered.text.indexOf("Notes")))
        assertNull(rendered.ordinalAt(rendered.text.indexOf("Notes")))
        assertEquals(rendered.text.indexOf("[8]"), rendered.resumeOffset(document.version))
    }

    @Test fun refusesToNavigateStaleOrMissingVersionedAnchors() {
        assertNull(renderReaderContent(document, blocks, emptyList(), Position("v1", 8, true)).resumeOffset(document.version))
        assertNull(renderReaderContent(document, blocks, emptyList(), Position("v1", 8, false)).resumeOffset(document.version))
        assertNull(renderReaderContent(document, blocks, emptyList(), Position("v2", 9, false)).resumeOffset(document.version))
    }

    @Test fun locatesSearchHitsWithoutASavedReadingPosition() {
        val rendered = renderReaderContent(document, blocks, emptyList(), null)
        assertEquals(rendered.text.indexOf("[8]"), rendered.offsetAt(8))
        assertNull(rendered.offsetAt(9))
        assertNull(rendered.resumeOffset(document.version))
    }

    @Test fun noteAnchorOpensTheDocumentBlockWithoutChangingResume() {
        val note = Note("note", document.version, 3, "See this paragraph", false)
        val rendered = renderReaderContent(document, blocks, listOf(note), Position(document.version, 8, false))
        assertEquals(rendered.text.indexOf("[3]"), rendered.offsetAt(note.ordinal))
        assertEquals(rendered.text.indexOf("[8]"), rendered.resumeOffset(document.version))
    }

    @Test fun opensOnlyVerifiedCurrentEvidenceWithTheOriginalExcerpt() {
        val evidence = Evidence(document.id, document.version, 8, 7, "paragraph")
        val citation = Citation(evidence.evidenceId, CitationStatus.VERIFIED, evidence)
        val answer = Answer("Demo", listOf(citation))
        assertEquals(evidence, answer.openableEvidence(document))
        assertNull(answer.openableEvidence(document.copy(version = "v3")))
        assertNull(answer.openableEvidence(document.copy(id = "other")))
        assertNull(Answer("Demo", listOf(citation.copy(status = CitationStatus.STALE))).openableEvidence(document))
        assertNull(Answer("Demo", listOf(citation.copy(status = CitationStatus.INVALID))).openableEvidence(document))
        assertTrue(blocks.any(evidence::matches))
        assertFalse(evidence.matches(blocks.last().copy(text = "Second section")))
        assertFalse(evidence.matches(blocks.last().copy(ordinal = 3)))
        assertFalse(evidence.copy(start = -1).matches(blocks.last()))
    }

    @Test fun selectsOnlyTheExactExcerptAndNotHeadingOrNeighboringBlocks() {
        val rendered = renderReaderContent(document, blocks, emptyList(), null)
        val evidence = Evidence(document.id, document.version, 8, 7, "paragraph")
        val exactStart = rendered.text.indexOf("Second paragraph") + 7
        assertEquals(exactStart until exactStart + evidence.text.length, rendered.excerptRange(evidence))
        assertNull(rendered.excerptRange(evidence.copy(text = "paragraph\n")))
        assertNull(rendered.excerptRange(evidence.copy(start = Int.MAX_VALUE)))
        assertNull(rendered.excerptRange(evidence.copy(start = 0, text = "Page 2")))
        assertNull(rendered.excerptRange(evidence.copy(start = 7, text = "different")))
    }

    @Test fun searchPreviewCentersAHitAndCanSelectItWithinTheCurrentBody() {
        val paragraph = "背景。".repeat(60) + "智能阅读器识别中文。"
        val rendered = renderReaderContent(document, listOf(Block(8, null, "Heading only", paragraph)), emptyList(), null)
        val range = requireNotNull(rendered.searchRange(8, "阅读"))
        assertEquals("阅读", rendered.text.substring(range))
        assertTrue(searchPreview(paragraph, "阅读").startsWith("…"))
        assertTrue("阅读" in searchPreview(paragraph, "阅读"))
        assertNull(rendered.searchRange(8, "Heading only"))
        assertNull(rendered.searchRange(9, "阅读"))
    }

    @Test fun searchSelectionAvoidsPartialWordsAndFallsBackForNormalizedHits() {
        assertEquals(8..11, literalSearchMatch("Reading READ notes", "read"))
        assertNull(literalSearchMatch("Reading", "read"))
        assertNull(literalSearchMatch("café", "cafe"))
        assertNull(literalSearchMatch("reader\nnotes", "reader notes"))
        assertEquals(0..11, searchMatch("reader\nnotes", "reader notes"))
        assertEquals("reader notes", searchPreview("reader\nnotes", "reader notes"))
        assertNull(searchMatch("prereader\nnotes", "reader notes"))
        assertNull(searchMatch("reader\nnotebook", "reader notes"))
        assertNull(searchMatch("café", "cafe"))
        assertEquals("a".repeat(84) + "…", searchPreview("a".repeat(84) + "😀!", "missing"))
    }

    @Test fun opensAWhitespaceSeparatedSearchHitInsideTheSourceBlock() {
        val body = "Earlier text. ".repeat(12) + "reader\nnotes" + " Later text."
        val rendered = renderReaderContent(document, listOf(Block(8, null, null, body)), emptyList(), null)
        val range = requireNotNull(rendered.searchRange(8, "reader notes"))
        assertEquals("reader\nnotes", rendered.text.substring(range))
        assertTrue(searchPreview(body, "reader notes").startsWith("…"))
        assertTrue("reader notes" in searchPreview(body, "reader notes"))
    }

    @Test fun indexesMarkdownHeadingChangesAndPagesAtTheirFirstBlock() {
        val headings = listOf(Block(0, null, null, "Intro"), Block(1, null, "Top", "# Top"),
            Block(2, null, "Top", "Paragraph"), Block(3, null, "Top / Section", "## Section"))
        val rendered = renderReaderContent(document, headings, emptyList(), null)
        assertEquals(listOf(OutlineEntry(1, "Top · block 1"), OutlineEntry(3, "Top / Section · block 3")),
            rendered.outline.entries)
        assertEquals(rendered.text.indexOf("[3]"), rendered.offsetAt(rendered.outline.entries.last().ordinal))
        assertEquals(listOf(OutlineEntry(3, "Page 1 · block 3"), OutlineEntry(9, "Page 3 · block 9")),
            documentOutline(listOf(blocks.first(), blocks.last().copy(page = 1), blocks.last().copy(ordinal = 9, page = 3))).entries)
        assertTrue(documentOutline(listOf(headings.first())).entries.isEmpty())
    }

    @Test fun limitsOutlineSizeAndReportsTruncation() {
        val many = List(501) { index -> Block(index, null, "Section $index", "Body") }
        val result = documentOutline(many)
        assertEquals(500, result.entries.size)
        assertEquals(499, result.entries.last().ordinal)
        assertTrue(result.truncated)
        assertFalse(documentOutline(many.take(500)).truncated)
    }
}
