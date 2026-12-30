package reader.androidapp

import android.content.Intent
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrustedPdfStoreDeviceTest {
    private fun syntheticPdf(pageCount: Int = 1): ByteArray {
        val document = PdfDocument()
        return try {
            repeat(pageCount) { index ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(240, 320, index + 1).create())
                document.finishPage(page)
            }
            ByteArrayOutputStream().also { document.writeTo(it) }.toByteArray()
        } finally {
            document.close()
        }
    }

    @Test fun resumesOnlyImportedPdfAndClearsPositionOnRemoval() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val store = TrustedPdfStore(context)
        val bytes = syntheticPdf(2)
        val firstId = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong())
        val secondId = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong())
        var activity: PdfPreviewActivity? = null
        try {
            activity = instrumentation.startActivitySync(
                Intent(context, PdfPreviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as PdfPreviewActivity
            openSavedPdf(instrumentation, requireNotNull(activity), firstId)
            awaitPage(instrumentation, requireNotNull(activity), 1)
            val next = PdfPreviewActivity::class.java.getDeclaredField("next").apply { isAccessible = true }
                .get(activity) as Button
            instrumentation.runOnMainSync {
                next.performClick()
                assertEquals(0, TrustedPdfStore(context).readingPage(firstId))
            }
            awaitPage(instrumentation, requireNotNull(activity), 2)
            assertEquals(1, TrustedPdfStore(context).readingPage(firstId))
            assertEquals(0, TrustedPdfStore(context).readingPage(secondId))

            instrumentation.runOnMainSync { activity?.finish() }
            activity = instrumentation.startActivitySync(
                Intent(context, PdfPreviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as PdfPreviewActivity
            openSavedPdf(instrumentation, requireNotNull(activity), firstId)
            awaitPage(instrumentation, requireNotNull(activity), 2)

            context.getSharedPreferences("trusted-pdf-pages", 0).edit().putInt(firstId, 400).commit()
            instrumentation.runOnMainSync { activity?.finish() }
            activity = instrumentation.startActivitySync(
                Intent(context, PdfPreviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as PdfPreviewActivity
            openSavedPdf(instrumentation, requireNotNull(activity), firstId)
            awaitPage(instrumentation, requireNotNull(activity), 1)
            assertEquals(0, TrustedPdfStore(context).readingPage(firstId))
            instrumentation.runOnMainSync {
                val saved = Bundle()
                PdfPreviewActivity::class.java.getDeclaredMethod("onSaveInstanceState", Bundle::class.java).apply {
                    isAccessible = true
                }.invoke(activity, saved)
                assertEquals(0, saved.getInt("pdf_page"))
            }
        } finally {
            activity?.let { current -> instrumentation.runOnMainSync { current.finish() } }
            assertTrue(store.remove(firstId))
            assertEquals(0, TrustedPdfStore(context).readingPage(firstId))
            assertFalse(context.getSharedPreferences("trusted-pdf-pages", 0).contains(firstId))
            assertTrue(store.remove(secondId))
        }
    }

    private fun openSavedPdf(instrumentation: android.app.Instrumentation, activity: PdfPreviewActivity, id: String) {
        val list = PdfPreviewActivity::class.java.getDeclaredField("savedList").apply { isAccessible = true }
            .get(activity) as LinearLayout
        val row = (0 until list.childCount).map { list.getChildAt(it) }
            .filterIsInstance<LinearLayout>().first { (it.getChildAt(0) as Button).text.contains(id.take(8)) }
        instrumentation.runOnMainSync { (row.getChildAt(0) as Button).performClick() }
    }

    private fun awaitPage(instrumentation: android.app.Instrumentation, activity: PdfPreviewActivity, number: Int) {
        val message = PdfPreviewActivity::class.java.getDeclaredField("message").apply { isAccessible = true }
            .get(activity) as TextView
        val shown = AtomicBoolean(false)
        val deadline = System.currentTimeMillis() + 8_000
        while (!shown.get() && System.currentTimeMillis() < deadline) {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                shown.set(message.text.contains("第 $number / 2 页 · 私有 PDF 副本"))
            }
            Thread.sleep(30)
        }
        assertTrue("page $number did not render", shown.get())
    }

    @Test fun publishesValidatedSnapshotAndReopensFromNewActivity() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val store = TrustedPdfStore(context)
        val bytes = syntheticPdf()
        val id = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong(), "  Reading Notes.pdf  ")
        var activity: PdfPreviewActivity? = null
        try {
            assertTrue(TrustedPdfStore(context).entries().contains(id))
            assertEquals("Reading Notes.pdf", TrustedPdfStore(context).displayName(id))
            val reopened = TrustedPdfStore(context).open(id)
            assertNotNull(reopened)
            val preview = PdfPagePreview(context).render(reopened!!, 0)
            try {
                assertEquals(1, preview.pageCount)
                assertNotEquals(context.applicationInfo.uid, preview.rendererUid)
            } finally {
                preview.bitmap.recycle()
            }
            activity = instrumentation.startActivitySync(
                Intent(context, PdfPreviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as PdfPreviewActivity
            val list = PdfPreviewActivity::class.java.getDeclaredField("savedList").apply { isAccessible = true }
                .get(activity) as LinearLayout
            val row = (0 until list.childCount).map { list.getChildAt(it) }
                .filterIsInstance<LinearLayout>().first {
                    (it.getChildAt(0) as Button).text == "打开 Reading Notes.pdf"
                }
            instrumentation.runOnMainSync { (row.getChildAt(0) as Button).performClick() }
            val message = PdfPreviewActivity::class.java.getDeclaredField("message").apply { isAccessible = true }
                .get(activity) as TextView
            val deadline = System.currentTimeMillis() + 8_000
            val opened = AtomicBoolean(false)
            while (!opened.get() && System.currentTimeMillis() < deadline) {
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync { opened.set(message.text.contains("私有 PDF 副本")) }
                Thread.sleep(30)
            }
            assertTrue("saved PDF did not reopen in the activity", opened.get())
        } finally {
            activity?.let { opened -> instrumentation.runOnMainSync { opened.finish() } }
            assertTrue(store.remove(id))
            assertFalse(context.getSharedPreferences("trusted-pdf-names", 0).contains(id))
        }
    }

    @Test fun duplicateNamedCopiesOpenAndRemoveById() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val store = TrustedPdfStore(context)
        val bytes = syntheticPdf(2)
        val baselineCount = store.entries().size
        val name = "Shelf ${UUID.randomUUID()}.pdf"
        val firstId = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong(), name)
        val secondId = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong(), name)
        val labels = pdfShelfLabels(store.entries(), store::displayName)
        var activity: PdfPreviewActivity? = null
        try {
            activity = instrumentation.startActivitySync(
                Intent(context, PdfPreviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as PdfPreviewActivity
            val list = PdfPreviewActivity::class.java.getDeclaredField("savedList").apply { isAccessible = true }
                .get(activity) as LinearLayout
            val savedId = PdfPreviewActivity::class.java.getDeclaredField("savedId").apply { isAccessible = true }
            fun row(label: String): LinearLayout = (0 until list.childCount).map { list.getChildAt(it) }
                .filterIsInstance<LinearLayout>().single { (it.getChildAt(0) as Button).text == "打开 $label" }

            instrumentation.runOnMainSync {
                assertEquals(baselineCount + 2, list.childCount)
                assertNotEquals(labels.getValue(firstId), labels.getValue(secondId))
                (row(labels.getValue(secondId)).getChildAt(0) as Button).performClick()
                assertEquals(secondId, savedId.get(activity))
            }
            awaitPage(instrumentation, requireNotNull(activity), 1)
            instrumentation.runOnMainSync {
                (row(labels.getValue(firstId)).getChildAt(1) as Button).performClick()
                assertEquals(baselineCount + 1, list.childCount)
                assertEquals(secondId, savedId.get(activity))
                assertNotNull(store.open(secondId))
                (row(name).getChildAt(1) as Button).performClick()
                assertEquals(null, savedId.get(activity))
                assertEquals(null, store.open(secondId))
                assertEquals(baselineCount, (0 until list.childCount).count { list.getChildAt(it) is LinearLayout })
            }
        } finally {
            activity?.let { current -> instrumentation.runOnMainSync { current.finish() } }
            store.remove(firstId)
            store.remove(secondId)
        }
    }

    @Test fun rejectsInvalidAndInterruptedCopiesWithoutPublishedEntry() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = TrustedPdfStore(context)
        val before = store.entries()
        val beforeNames = context.getSharedPreferences("trusted-pdf-names", 0).all
        val bytes = syntheticPdf()
        assertTrue(runCatching {
            store.publish(ByteArrayInputStream(bytes), bytes.size.toLong() - 1, "Failed.pdf")
        }.isFailure)
        assertTrue(runCatching { store.publish(ByteArrayInputStream("not PDF".toByteArray()), 7) }.isFailure)
        assertTrue(runCatching { store.publish(ByteArrayInputStream(bytes), PdfPagePreview.MAX_FILE_BYTES + 1) }.isFailure)
        val interrupted = object : InputStream() {
            override fun read(): Int = throw IOException("simulated source failure")
        }
        assertTrue(runCatching { store.publish(interrupted, bytes.size.toLong()) }.isFailure)
        assertTrue(runCatching {
            store.importFromSaf(Uri.parse("content://other.provider/document/1"))
        }.isFailure)
        assertEquals(before, store.entries())
        assertEquals(beforeNames, context.getSharedPreferences("trusted-pdf-names", 0).all)
        assertFalse(context.filesDir.resolve("trusted-pdf").listFiles()
            .orEmpty().any { it.name.startsWith(".pending-") })
        assertFalse(TrustedPdfStore.isTrustedLocalPdfUri(Uri.fromFile(context.filesDir)))
        assertFalse(TrustedPdfStore.isTrustedLocalPdfUri(Uri.parse("content://other.provider/document/1")))
    }

    @Test fun cleansLateAbandonedCopiesWithoutRemovingPublishedPdf() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = TrustedPdfStore(context)
        val directory = File(context.filesDir, "trusted-pdf")
        val bytes = syntheticPdf()
        val id = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong())
        var firstPending: File? = null
        var secondPending: File? = null
        try {
            store.cleanupAbandoned()
            firstPending = File.createTempFile(".pending-", ".tmp", directory)
            firstPending.writeText("abandoned after first cleanup")
            store.cleanupAbandoned()
            assertFalse(firstPending.exists())

            secondPending = File.createTempFile(".pending-", ".tmp", directory)
            secondPending.writeText("abandoned before next import")
            val nextId = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong())
            try {
                assertFalse(secondPending.exists())
                assertNotNull(store.open(id))
                assertNotNull(store.open(nextId))
            } finally {
                assertTrue(store.remove(nextId))
            }
        } finally {
            firstPending?.delete()
            secondPending?.delete()
            assertTrue(store.remove(id))
        }
    }

    @Test fun bookmarksAreBoundedIsolatedAndCleanedWithPrivateCopies() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = TrustedPdfStore(context)
        val bytes = syntheticPdf(21)
        val firstId = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong())
        val secondId = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong())
        val preferences = context.getSharedPreferences("trusted-pdf-bookmarks", 0)
        try {
            assertFalse(store.addBookmark("not-an-id", 0))
            assertFalse(store.addBookmark(firstId, -1))
            assertFalse(store.addBookmark(firstId, PdfPagePreview.MAX_PAGES))
            repeat(20) { assertTrue(store.addBookmark(firstId, it)) }
            assertFalse(store.addBookmark(firstId, 20))
            assertEquals((0 until 20).toList(), TrustedPdfStore(context).bookmarkedPages(firstId))
            assertTrue(store.bookmarkedPages(secondId).isEmpty())
            assertTrue(store.removeBookmark(firstId, 0))
            assertTrue(store.addBookmark(firstId, 20))
            assertTrue(store.addBookmark(secondId, 1))
            assertTrue(store.remove(firstId))
            assertFalse(preferences.contains(firstId))
            assertTrue(store.bookmarkedPages(firstId).isEmpty())
            assertEquals(listOf(1), store.bookmarkedPages(secondId))
            assertTrue(File(context.filesDir, "trusted-pdf/$secondId.pdf").delete())
            store.cleanupAbandoned()
            assertFalse(preferences.contains(secondId))
        } finally {
            store.remove(firstId)
            store.remove(secondId)
        }
    }

    @Test fun bookmarkButtonsJumpAndPersistAcrossActivityReopen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val store = TrustedPdfStore(context)
        val bytes = syntheticPdf(2)
        val id = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong())
        var activity: PdfPreviewActivity? = null
        try {
            activity = instrumentation.startActivitySync(
                Intent(context, PdfPreviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as PdfPreviewActivity
            openSavedPdf(instrumentation, requireNotNull(activity), id)
            awaitPage(instrumentation, requireNotNull(activity), 1)
            val bookmark = PdfPreviewActivity::class.java.getDeclaredField("bookmarkButton").apply { isAccessible = true }
            val list = PdfPreviewActivity::class.java.getDeclaredField("bookmarkList").apply { isAccessible = true }
            val next = PdfPreviewActivity::class.java.getDeclaredField("next").apply { isAccessible = true }
            instrumentation.runOnMainSync {
                (bookmark.get(activity) as Button).performClick()
                assertEquals("书签 · 第 1 页", ((list.get(activity) as LinearLayout).getChildAt(0) as Button).text)
                (next.get(activity) as Button).performClick()
            }
            awaitPage(instrumentation, requireNotNull(activity), 2)
            instrumentation.runOnMainSync {
                ((list.get(activity) as LinearLayout).getChildAt(0) as Button).performClick()
            }
            awaitPage(instrumentation, requireNotNull(activity), 1)
            instrumentation.runOnMainSync { activity?.finish() }
            activity = instrumentation.startActivitySync(
                Intent(context, PdfPreviewActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as PdfPreviewActivity
            openSavedPdf(instrumentation, requireNotNull(activity), id)
            awaitPage(instrumentation, requireNotNull(activity), 1)
            instrumentation.runOnMainSync {
                assertEquals(1, (list.get(activity) as LinearLayout).childCount)
                assertEquals("取消本页书签", (bookmark.get(activity) as Button).text)
                (bookmark.get(activity) as Button).performClick()
                assertEquals(0, (list.get(activity) as LinearLayout).childCount)
            }
            assertTrue(store.bookmarkedPages(id).isEmpty())
        } finally {
            activity?.let { current -> instrumentation.runOnMainSync { current.finish() } }
            store.remove(id)
        }
    }

    @Test fun oldCopiesAndStaleNamesFallBackWithoutChangingPdfFiles() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = TrustedPdfStore(context)
        val names = context.getSharedPreferences("trusted-pdf-names", 0)
        val bytes = syntheticPdf()
        val oldId = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong())
        val staleId = store.publish(ByteArrayInputStream(bytes), bytes.size.toLong(), "Removed.pdf")
        try {
            assertEquals("PDF ${oldId.take(8)}", TrustedPdfStore(context).displayName(oldId))
            names.edit().putString(oldId, "content://private/path.pdf").commit()
            assertEquals("PDF ${oldId.take(8)}", store.displayName(oldId))
            assertTrue(File(context.filesDir, "trusted-pdf/$staleId.pdf").delete())
            store.cleanupAbandoned()
            assertFalse(names.contains(staleId))
            assertNotNull(store.open(oldId))
        } finally {
            store.remove(oldId)
            store.remove(staleId)
        }
    }
}
