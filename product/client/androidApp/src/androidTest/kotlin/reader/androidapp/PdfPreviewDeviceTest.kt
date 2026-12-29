package reader.androidapp

import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfPreviewDeviceTest {
    @Test fun rendersPagesAndRejectsCorruptFileWithoutImport() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("pdf-preview-", ".pdf", context.cacheDir)
        val corrupt = File.createTempFile("pdf-corrupt-", ".pdf", context.cacheDir)
        try {
            val document = PdfDocument()
            try {
                repeat(2) { index ->
                    val page = document.startPage(PdfDocument.PageInfo.Builder(320, 480, index + 1).create())
                    document.finishPage(page)
                }
                file.outputStream().use { document.writeTo(it) }
            } finally {
                document.close()
            }
            corrupt.writeText("not a PDF")
            val renderer = PdfPagePreview(context.contentResolver)
            val first = renderer.render(Uri.fromFile(file), 0)
            try {
                assertEquals(2, first.pageCount)
                assertEquals(0, first.index)
                assertEquals(320, first.bitmap.width)
                assertEquals(480, first.bitmap.height)
            } finally {
                first.bitmap.recycle()
            }
            val second = renderer.render(Uri.fromFile(file), 1)
            try {
                assertEquals(1, second.index)
            } finally {
                second.bitmap.recycle()
            }
            assertTrue(runCatching { renderer.render(Uri.fromFile(file), 2) }.isFailure)
            assertTrue(runCatching { renderer.render(Uri.fromFile(corrupt), 0) }.isFailure)
        } finally {
            file.delete()
            corrupt.delete()
        }
    }
}
