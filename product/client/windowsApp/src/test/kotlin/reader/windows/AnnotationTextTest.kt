package reader.windows

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AnnotationTextTest {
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
}
