package reader.androidapp

import android.content.Intent
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfPreviewDeviceTest {
    @Test fun savesRequestedPageBeforeRenderingFinishes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("pdf-rotation-", ".pdf", context.cacheDir)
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
        var activity: PdfPreviewActivity? = null
        try {
            activity = instrumentation.startActivitySync(
                Intent(context, PdfPreviewActivity::class.java)
                    .setData(Uri.fromFile(file))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as PdfPreviewActivity
            val next = PdfPreviewActivity::class.java.getDeclaredField("next").apply {
                isAccessible = true
            }.get(activity) as Button
            val deadline = System.currentTimeMillis() + 5_000
            val enabled = AtomicBoolean(false)
            while (!enabled.get() && System.currentTimeMillis() < deadline) {
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync { enabled.set(next.isEnabled) }
                Thread.sleep(20)
            }
            assertTrue("first page did not render", enabled.get())
            instrumentation.runOnMainSync {
                next.performClick()
                val saved = Bundle()
                PdfPreviewActivity::class.java.getDeclaredMethod("onSaveInstanceState", Bundle::class.java).apply {
                    isAccessible = true
                }.invoke(activity, saved)
                assertEquals(1, saved.getInt("pdf_page"))
            }
        } finally {
            activity?.let { current -> instrumentation.runOnMainSync { current.finish() } }
            file.delete()
        }
    }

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
            val renderer = PdfPagePreview(context)
            val first = renderer.render(Uri.fromFile(file), 0)
            try {
                assertEquals(2, first.pageCount)
                assertEquals(0, first.index)
                assertEquals(320, first.bitmap.width)
                assertEquals(480, first.bitmap.height)
                assertNotEquals("PDF rendering must use an isolated UID", context.applicationInfo.uid, first.rendererUid)
            } finally {
                first.bitmap.recycle()
            }
            val second = renderer.render(Uri.fromFile(file), 1)
            try {
                assertEquals(1, second.index)
                assertNotEquals(context.applicationInfo.uid, second.rendererUid)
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
