package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PdfShelfLabelsTest {
    @Test fun onlyDuplicateNamesReceiveStableIdSuffixes() {
        val first = "12345678-0000-0000-0000-000000000001"
        val second = "87654321-0000-0000-0000-000000000002"
        val unique = "aaaaaaaa-0000-0000-0000-000000000003"
        val fallback = "bbbbbbbb-0000-0000-0000-000000000004"
        val names = mapOf(first to "Notes.pdf", second to "Notes.pdf", unique to "Other.pdf",
            fallback to "PDF bbbbbbbb")
        val labels = pdfShelfLabels(listOf(first, second, unique, fallback), names::getValue)

        assertEquals("Notes.pdf · 12345678", labels[first])
        assertEquals("Notes.pdf · 87654321", labels[second])
        assertEquals("Other.pdf", labels[unique])
        assertEquals("PDF bbbbbbbb", labels[fallback])
        assertEquals(labels[first], pdfShelfLabels(listOf(second, fallback, first, unique), names::getValue)[first])
        assertEquals("Notes.pdf", pdfShelfLabels(listOf(first, unique), names::getValue)[first])
    }

    @Test fun extendsPrefixWhenIdsOrExistingNamesWouldCollide() {
        val first = "12345678-0000-0000-0000-000000000001"
        val second = "12345678-1000-0000-0000-000000000002"
        val unique = "aaaaaaaa-0000-0000-0000-000000000003"
        val names = mapOf(first to "Notes.pdf", second to "Notes.pdf", unique to "Notes.pdf · 12345678-0")
        val labels = pdfShelfLabels(listOf(first, second, unique), names::getValue)

        assertEquals("Notes.pdf · 12345678-00", labels[first])
        assertEquals("Notes.pdf · 12345678-1", labels[second])
        assertEquals("Notes.pdf · 12345678-0", labels[unique])
        assertNotEquals(labels[first], labels[second])
    }
}
