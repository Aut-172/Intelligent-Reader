package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrustedPdfDisplayNameTest {
    @Test fun acceptsShortFileLabelsAndTrimsEdges() {
        assertEquals("Reading Notes.pdf", TrustedPdfStore.validatedPdfDisplayName("  Reading Notes.pdf  "))
        assertEquals("a".repeat(120), TrustedPdfStore.validatedPdfDisplayName("a".repeat(120)))
    }

    @Test fun rejectsPathsUrisControlsAndOversizedLabels() {
        listOf(
            null, "", "   ", ".", "..", "../notes.pdf", "folder\\notes.pdf",
            "content://provider/document", "C:notes.pdf", "notes\n.pdf", "notes\u202E.pdf",
            "notes\u2028.pdf", "notes\uD800.pdf",
            "a".repeat(121)
        ).forEach { assertNull(TrustedPdfStore.validatedPdfDisplayName(it)) }
    }
}
