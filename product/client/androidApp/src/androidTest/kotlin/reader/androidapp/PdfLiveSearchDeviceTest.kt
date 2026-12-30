package reader.androidapp

import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@SdkSuppress(minSdkVersion = 35)
class PdfLiveSearchDeviceTest {
    @Test fun searchesAcrossPagesAndLocatesTargetOnHitPage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("pdf-live-search-", ".pdf", context.cacheDir)
        try {
            val document = PdfDocument()
            try {
                listOf("Quartz beacon first", "Unrelated middle", "Quartz beacon target")
                    .forEachIndexed { index, text ->
                        val page = document.startPage(PdfDocument.PageInfo.Builder(320, 480, index + 1).create())
                        page.canvas.drawText(text, 20f, 50f, Paint().apply { textSize = 22f })
                        document.finishPage(page)
                    }
                file.outputStream().use { document.writeTo(it) }
            } finally {
                document.close()
            }

            val preview = PdfPagePreview(context)
            val uri = Uri.fromFile(file)
            val hits = preview.search(uri, "Quartz beacon")
            assertEquals(3, hits.pageCount)
            assertEquals(3, hits.scannedPages)
            assertFalse(hits.truncated)
            assertEquals(listOf(0, 2), hits.pages)
            assertEquals(3, hits.pages.last() + 1)
            assertTrue(preview.search(uri, "Absent phrase").pages.isEmpty())

            val target = preview.render(uri, hits.pages.last())
            try {
                assertEquals(2, target.index)
                val location = preview.locate(uri, target.index, "Quartz beacon", target.pageWidth, target.pageHeight)
                assertTrue(location.matches.isNotEmpty())
                assertFalse(location.truncated)
            } finally {
                target.bitmap.recycle()
            }
        } finally {
            file.delete()
        }
    }
}
