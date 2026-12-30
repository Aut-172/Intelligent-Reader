package reader.windows

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.windows.local.LocalLibrary
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AnnotationTextTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun presentsSelectedQuoteAndMultilineBody() {
        val stored = "Quote: 你好\n世界\nRange: 4–9\n\n第一行\n第二行"
        val presented = presentAnnotation(stored)

        assertEquals("你好\n世界", presented.quote)
        assertEquals("第一行\n第二行", presented.body)
        assertEquals("Quote: 你好\n世界\nRange: 4–9\n\n新正文\n继续", presented.withBody("新正文\n继续"))
    }

    @Test fun keepsRepeatedMarkersInBodyWhenEditing() {
        val stored = "Quote: abc\nRange: 1–4\n\nFirst\nRange: 0–3\n\nSecond"
        val presented = presentAnnotation(stored)

        assertEquals("abc", presented.quote)
        assertEquals("First\nRange: 0–3\n\nSecond", presented.body)
        assertEquals("Quote: abc\nRange: 1–4\n\nEdited", presented.withBody("Edited"))
    }

    @Test fun usesUtf16LengthForSupplementaryCharacters() {
        val stored = "Quote: A😀B\nRange: 2–6\n\nEmoji"

        assertEquals("A😀B", presentAnnotation(stored).quote)
        assertEquals("Quote: A😀B\nRange: 2–6\n\nChanged", presentAnnotation(stored).withBody("Changed"))
    }

    @Test fun acceptsRangeLikeLinesInsideAQuote() {
        val quote = "Example\nRange: 3–6\n\nThe next line"
        val stored = "Quote: $quote\nRange: 5–${5 + quote.length}\n\nMy annotation"
        val annotation = presentAnnotation(stored)
        assertEquals(quote, annotation.quote)
        assertEquals("My annotation", annotation.body)
    }

    @Test fun leavesOrdinaryAndMalformedNotesUntouched() {
        val notes = listOf(
            "A legacy note\nwith multiple lines",
            "Quote: remembered text without a range",
            "Quote: abc\nRange: 0–2\n\nBody",
            "Quote: abc\nRange: 4–4\n\nBody",
            "Quote: abc\nRange: 99999999999999999999–100000000000000000000\n\nBody",
            "Quote: abc\nRange: 0–3\nBody",
            "Quote: abc\nRange: 0–2\n\nBody\nRange: 0–3\n\nMore",
        )
        for (note in notes) {
            val presented = presentAnnotation(note)
            assertNull(presented.quote)
            assertEquals(note, presented.body)
            assertEquals("Replacement", presented.withBody("Replacement"))
        }
    }

    @Test fun reopensAndEditsBodyWithoutMovingThePersistedAnchor() {
        val root = folder.root.toPath()
        val database = root.resolve("reader.db")
        val source = root.resolve("chapter.md").apply { Files.writeString(this, "# Chapter\n\n**原文**，再次引用原文。") }
        val library = LocalLibrary(database)
        val document = library.import(source)
        while (library.processNext()) Unit
        val page = renderReadingPage(document, library.blocks(document.id), null)
        val start = page.content.text.lastIndexOf("原文")
        val selection = requireNotNull(page.selection(start, start + "原文".length))
        val range = start until start + "原文".length
        val saved = library.saveNote(document.id, document.version, selection.ordinal,
            annotationText(selection, "第一行\nSecond line"))

        val reopened = LocalLibrary(database)
        val stored = reopened.notes(document.id).single()
        assertEquals(saved, stored)
        val presented = presentAnnotation(stored.text)
        assertEquals("原文", presented.quote)
        assertEquals("第一行\nSecond line", presented.body)
        val edited = reopened.editNote(document.id, stored, presented.withBody("修订版\nEdited"))

        val refreshed = LocalLibrary(database)
        val current = refreshed.notes(document.id).single()
        assertEquals(edited, current)
        assertEquals("修订版\nEdited", presentAnnotation(current.text).body)
        assertEquals(range, renderReadingPage(document, refreshed.blocks(document.id), null).annotationRange(current))
    }
}
