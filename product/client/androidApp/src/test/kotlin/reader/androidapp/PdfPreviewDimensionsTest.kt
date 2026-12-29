package reader.androidapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfPreviewDimensionsTest {
    @Test fun keepsSmallPageAndBoundsExtremeDimensions() {
        assertEquals(612 to 792, pdfPreviewDimensions(612, 792))
        listOf(100_000 to 100_000, Int.MAX_VALUE to 1, 1 to Int.MAX_VALUE).forEach { (width, height) ->
            val (boundedWidth, boundedHeight) = pdfPreviewDimensions(width, height)
            assertTrue(boundedWidth in 1..1600)
            assertTrue(boundedHeight in 1..1600)
            assertTrue(boundedWidth.toLong() * boundedHeight <= 2_000_000)
        }
    }

    @Test(expected = PdfPreviewFailure::class)
    fun rejectsInvalidPageSize() {
        pdfPreviewDimensions(0, 792)
    }

    @Test fun rejectsUnknownOversizeAndExcessPages() {
        validatePdfPreviewFileSize(PdfPagePreview.MAX_FILE_BYTES)
        validatePdfPreviewPageCount(PdfPagePreview.MAX_PAGES)
        listOf(-1L, 0L, PdfPagePreview.MAX_FILE_BYTES + 1).forEach { size ->
            assertTrue(runCatching { validatePdfPreviewFileSize(size) }.isFailure)
        }
        listOf(0, PdfPagePreview.MAX_PAGES + 1).forEach { count ->
            assertTrue(runCatching { validatePdfPreviewPageCount(count) }.isFailure)
        }
    }
}
