package reader.androidapp

import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfIndexExtractionDeviceTest {
    @Test fun extractsOnlyRequestedPageThroughIsolatedService() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("pdf-index-", ".pdf", context.cacheDir)
        val document = PdfDocument()
        try {
            repeat(2) { index ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(320, 480, index + 1).create())
                page.canvas.drawText(if (index == 0) "Alpha unique" else "Beta unique", 20f, 50f,
                    Paint().apply { textSize = 22f })
                document.finishPage(page)
            }
            file.outputStream().use { document.writeTo(it) }
        } finally {
            document.close()
        }
        try {
            val extractor = PdfIndexExtraction(context)
            val uri = Uri.fromFile(file)
            if (Build.VERSION.SDK_INT < 35) {
                assertTrue(runCatching { extractor.extractPage(uri, 0) }.isFailure)
            } else {
                val first = extractor.extractPage(uri, 0)
                val second = extractor.extractPage(uri, 1)
                assertEquals(0, first.pageIndex)
                assertEquals(1, second.pageIndex)
                assertEquals(2, first.pageCount)
                assertEquals(2, second.pageCount)
                assertTrue(first.text.contains("Alpha unique"))
                assertFalse(first.text.contains("Beta unique"))
                assertTrue(second.text.contains("Beta unique"))
                assertFalse(first.truncated)
                assertFalse(second.truncated)
                assertTrue(runCatching { extractor.extractPage(uri, 2) }.isFailure)
            }
        } finally {
            file.delete()
        }
    }
}
