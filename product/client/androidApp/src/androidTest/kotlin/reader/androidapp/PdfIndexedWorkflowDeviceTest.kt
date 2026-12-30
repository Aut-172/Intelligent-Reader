package reader.androidapp

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.Build
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test

class PdfIndexedWorkflowDeviceTest {
    @Test fun importedPagesPersistAndIndexedHitOpensOnlyItsCurrentPrivatePreview() {
        assumeTrue("positive native PDF indexing requires API 35", Build.VERSION.SDK_INT == 35)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val store = TrustedPdfStore(context)
        val labels = listOf("Amber preface", "Cobalt waypoint", "Silver ending")
        val bytes = syntheticPdf(labels)
        val id = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong())
        var activity: PdfPreviewActivity? = null
        try {
            val privateUri = requireNotNull(TrustedPdfStore(context).open(id))
            assertTrue(File(requireNotNull(privateUri.path)).canonicalPath.startsWith(
                File(context.filesDir, "trusted-pdf").canonicalPath + File.separator
            ))
            val sha256 = pdfIndexPrivateSha256(privateUri)
            val extractor = PdfIndexExtraction(context)
            val pages = (0 until labels.size).map { pageIndex ->
                extractor.extractPage(privateUri, pageIndex).also { extracted ->
                    assertEquals(pageIndex, extracted.pageIndex)
                    assertEquals(labels.size, extracted.pageCount)
                    assertFalse(extracted.truncated)
                    assertTrue(extracted.text.contains(labels[pageIndex]))
                    labels.filterIndexed { index, _ -> index != pageIndex }.forEach { other ->
                        assertFalse(extracted.text.contains(other))
                    }
                }.text
            }
            PdfTextIndex(context).use { index ->
                assertTrue(index.replace(id, sha256, pages.size, pages.asSequence()))
            }
            assertEquals(privateUri, TrustedPdfStore(context).open(id))
            PdfTextIndex(context).use { reopened ->
                val hits = reopened.search(id, sha256, "Cobalt waypoint")
                assertEquals(listOf(1), hits.map { it.pageIndex })
                assertTrue(hits.single().snippet.contains("Cobalt waypoint"))
            }

            activity = instrumentation.startActivitySync(
                Intent(context, PdfPreviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as PdfPreviewActivity
            val opened = requireNotNull(activity)
            val savedList = field<LinearLayout>(opened, "savedList")
            val row = (0 until savedList.childCount).map { savedList.getChildAt(it) }
                .filterIsInstance<LinearLayout>().single {
                    (it.getChildAt(0) as Button).text.contains(id.take(8))
                }
            instrumentation.runOnMainSync { (row.getChildAt(0) as Button).performClick() }
            val message = field<TextView>(opened, "message")
            awaitUi(instrumentation, "private PDF first page") {
                message.text.contains("第 1 / 3 页 · 私有 PDF 副本")
            }
            val query = field<EditText>(opened, "indexQuery")
            val search = field<Button>(opened, "indexSearch")
            val results = field<LinearLayout>(opened, "indexResults")
            val status = field<TextView>(opened, "indexStatus")
            instrumentation.runOnMainSync {
                query.setText("Cobalt waypoint")
                assertTrue(search.isEnabled)
                search.performClick()
            }
            awaitUi(instrumentation, "one indexed result") {
                results.childCount == 1 && status.text.contains("命中 1 页")
            }
            instrumentation.runOnMainSync {
                assertTrue((results.getChildAt(0) as Button).text.contains("第 2 页"))
                (results.getChildAt(0) as Button).performClick()
            }
            awaitUi(instrumentation, "indexed preview target") {
                message.text.contains("第 2 / 3 页 · 私有 PDF 副本")
            }
            assertEquals(1, TrustedPdfStore(context).readingPage(id))

            val previous = field<Button>(opened, "previous")
            instrumentation.runOnMainSync { previous.performClick() }
            awaitUi(instrumentation, "first page before stale-hit check") {
                message.text.contains("第 1 / 3 页 · 私有 PDF 副本")
            }
            instrumentation.runOnMainSync { search.performClick() }
            awaitUi(instrumentation, "stale-hit candidate") {
                results.childCount == 1 && status.text.contains("命中 1 页")
            }
            File(requireNotNull(privateUri.path)).writeBytes(syntheticPdf(listOf("Changed page", "Changed target", "Changed end")))
            val changedSha256 = pdfIndexPrivateSha256(privateUri)
            assertNotEquals(sha256, changedSha256)
            PdfTextIndex(context).use { index ->
                assertTrue(index.search(id, changedSha256, "Cobalt waypoint").isEmpty())
            }
            instrumentation.runOnMainSync { (results.getChildAt(0) as Button).performClick() }
            awaitUi(instrumentation, "version guard rejection") {
                status.text.contains("PDF 内容已改变；请重建索引") && results.childCount == 0
            }
            instrumentation.runOnMainSync {
                assertTrue(message.text.contains("第 1 / 3 页 · 私有 PDF 副本"))
            }
            assertEquals(0, TrustedPdfStore(context).readingPage(id))
        } finally {
            activity?.let { opened -> instrumentation.runOnMainSync { opened.finish() } }
            PdfTextIndex(context).use { it.delete(id) }
            assertTrue(store.remove(id))
        }
    }

    private fun syntheticPdf(labels: List<String>): ByteArray {
        val document = PdfDocument()
        return try {
            labels.forEachIndexed { index, label ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(320, 480, index + 1).create())
                page.canvas.drawText(label, 20f, 50f, Paint().apply { textSize = 22f })
                document.finishPage(page)
            }
            ByteArrayOutputStream().also { document.writeTo(it) }.toByteArray()
        } finally {
            document.close()
        }
    }

    private inline fun <reified T> field(activity: PdfPreviewActivity, name: String): T =
        PdfPreviewActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T

    private fun awaitUi(instrumentation: Instrumentation, description: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < deadline) {
            instrumentation.waitForIdleSync()
            var ready = false
            instrumentation.runOnMainSync { ready = condition() }
            if (ready) return
            Thread.sleep(30)
        }
        fail("Timed out waiting for $description")
    }
}
