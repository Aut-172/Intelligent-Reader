package reader.androidapp

import android.content.Intent
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfPreviewDeviceTest {
    @Test fun nativeLocationIsBoundedToRequestedPageAndMatchesPreviewGeometry() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("pdf-location-", ".pdf", context.cacheDir)
        val document = PdfDocument()
        try {
            repeat(2) { index ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(320, 480, index + 1).create())
                if (index == 0) page.canvas.drawText("Needle here", 20f, 50f, Paint().apply { textSize = 22f })
                document.finishPage(page)
            }
            file.outputStream().use { document.writeTo(it) }
        } finally {
            document.close()
        }
        try {
            val preview = PdfPagePreview(context)
            val uri = Uri.fromFile(file)
            val rendered = preview.render(uri, 0)
            try {
                assertEquals(320, rendered.pageWidth)
                assertEquals(480, rendered.pageHeight)
                if (Build.VERSION.SDK_INT >= 35) {
                    val hits = preview.search(uri, "Needle")
                    assertEquals(listOf(0), hits.pages)
                    assertEquals(2, hits.scannedPages)
                    assertTrue(!hits.truncated)
                    assertTrue(preview.search(uri, "Missing").pages.isEmpty())
                    val found = preview.locate(uri, 0, "Needle", rendered.pageWidth, rendered.pageHeight)
                    assertTrue(found.matches.isNotEmpty())
                    assertTrue(found.matches.first().any { it.left >= 0 && it.right <= 320 && it.top < 50 && it.bottom > 30 })
                    assertTrue(preview.locate(uri, 1, "Needle", 320, 480).matches.isEmpty())
                    assertTrue(runCatching { preview.locate(uri, 0, "Needle", 321, 480) }.isFailure)
                    assertTrue(runCatching { preview.locate(uri, 2, "Needle", 320, 480) }.isFailure)
                } else {
                    assertTrue(runCatching { preview.search(uri, "Needle") }.exceptionOrNull() is PdfPreviewFailure)
                    assertTrue(runCatching { preview.locate(uri, 0, "Needle", 320, 480) }.exceptionOrNull() is PdfPreviewFailure)
                }
            } finally {
                rendered.bitmap.recycle()
            }
        } finally {
            file.delete()
        }
    }

    @Test fun locationBoundsClipAndStopAtLimits() {
        val result = boundedPdfPageMatches(sequenceOf(
            listOf(RectF(-10f, 20f, 40f, 60f), RectF(Float.NaN, 0f, 1f, 1f)),
            listOf(RectF(500f, 0f, 600f, 10f))
        ), 320, 480)
        assertEquals(1, result.matches.size)
        assertEquals(RectF(0f, 20f, 40f, 60f), result.matches.first().first())
        val many = boundedPdfPageMatches(generateSequence { listOf(RectF(1f, 2f, 3f, 4f)) }, 320, 480)
        assertEquals(PdfPagePreview.MAX_LOCATION_MATCHES, many.matches.size)
        assertTrue(many.truncated)
    }

    @Test fun locationImageUsesBitmapScaleAndFitCenterMatrix() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val bitmap = android.graphics.Bitmap.createBitmap(160, 240, android.graphics.Bitmap.Config.ARGB_8888)
            val view = PdfLocationImageView(instrumentation.targetContext).apply {
                adjustViewBounds = true
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                setImageBitmap(bitmap)
                setPageSize(320, 480, 160, 240)
                measure(android.view.View.MeasureSpec.makeMeasureSpec(480, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(720, android.view.View.MeasureSpec.EXACTLY))
                layout(0, 0, 480, 720)
            }
            assertEquals(75f, view.locationTop(RectF(20f, 50f, 80f, 65f)), 0.1f)
            view.showLocation(listOf(RectF(20f, 50f, 80f, 65f)))
            val output = android.graphics.Bitmap.createBitmap(480, 720, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(output))
            assertTrue(android.graphics.Color.alpha(output.getPixel(45, 85)) > 0)
            assertEquals(0, android.graphics.Color.alpha(output.getPixel(45, 120)))
            output.recycle()
            view.setImageDrawable(null)
            bitmap.recycle()
        }
    }

    @Test fun locationButtonClearsOnPageChangeOrFallsBackOnApi34() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("pdf-location-ui-", ".pdf", context.cacheDir)
        val document = PdfDocument()
        try {
            repeat(2) { index ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(320, 480, index + 1).create())
                if (index == 0) {
                    val paint = Paint().apply { textSize = 22f }
                    page.canvas.drawText("Needle here", 20f, 50f, paint)
                    page.canvas.drawText("Needle again", 20f, 100f, paint)
                }
                document.finishPage(page)
            }
            file.outputStream().use { document.writeTo(it) }
        } finally {
            document.close()
        }
        var activity: PdfPreviewActivity? = null
        try {
            activity = instrumentation.startActivitySync(Intent(context, PdfPreviewActivity::class.java)
                .setData(Uri.fromFile(file)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as PdfPreviewActivity
            val button = PdfPreviewActivity::class.java.getDeclaredField("locationButton").apply { isAccessible = true }.get(activity) as Button
            val previousLocation = PdfPreviewActivity::class.java.getDeclaredField("previousLocation").apply { isAccessible = true }.get(activity) as Button
            val input = PdfPreviewActivity::class.java.getDeclaredField("locationInput").apply { isAccessible = true }.get(activity) as EditText
            val status = PdfPreviewActivity::class.java.getDeclaredField("locationStatus").apply { isAccessible = true }.get(activity) as TextView
            val next = PdfPreviewActivity::class.java.getDeclaredField("next").apply { isAccessible = true }.get(activity) as Button
            val deadline = System.currentTimeMillis() + 5_000
            while (!next.isEnabled && System.currentTimeMillis() < deadline) {
                instrumentation.waitForIdleSync()
                Thread.sleep(20)
            }
            assertTrue("page did not render", next.isEnabled)
            if (Build.VERSION.SDK_INT < 35) {
                assertTrue(!button.isEnabled)
                assertTrue(!previousLocation.isEnabled)
                assertTrue(status.text.contains("API 35"))
            } else {
                instrumentation.runOnMainSync { input.setText("Needle"); button.performClick() }
                val locationDeadline = System.currentTimeMillis() + 15_000
                while (!status.text.contains("本页匹配") && System.currentTimeMillis() < locationDeadline) {
                    instrumentation.waitForIdleSync()
                    Thread.sleep(20)
                }
                assertTrue("location did not complete: ${status.text}", status.text.contains("本页匹配"))
                instrumentation.runOnMainSync {
                    assertTrue(previousLocation.isEnabled)
                    assertTrue(status.text.toString(), status.text.contains("1 / 2"))
                    previousLocation.performClick()
                    assertTrue(status.text.toString(), status.text.contains("2 / 2"))
                    button.performClick()
                    assertTrue(status.text.contains("1 / 2"))
                    next.performClick()
                    assertEquals("", status.text.toString())
                    assertTrue(!button.isEnabled)
                    assertTrue(!previousLocation.isEnabled)
                }
            }
        } finally {
            activity?.let { current -> instrumentation.runOnMainSync { current.finish() } }
            file.delete()
        }
    }

    @Test fun nativeTextIsExplicitSinglePageAndUnavailableBeforeApi35() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("pdf-text-", ".pdf", context.cacheDir)
        val document = PdfDocument()
        try {
            repeat(2) { index ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(320, 480, index + 1).create())
                if (index == 0) page.canvas.drawText("Native page one", 20f, 50f, Paint().apply { textSize = 20f })
                document.finishPage(page)
            }
            file.outputStream().use { document.writeTo(it) }
        } finally {
            document.close()
        }
        try {
            val preview = PdfPagePreview(context)
            if (Build.VERSION.SDK_INT >= 35) {
                assertTrue(preview.text(Uri.fromFile(file), 0).text.contains("Native page one"))
                assertTrue(preview.text(Uri.fromFile(file), 1).text.isBlank())
                assertTrue(runCatching { preview.text(Uri.fromFile(file), 2) }.isFailure)
            } else {
                assertTrue(runCatching { preview.text(Uri.fromFile(file), 0) }.exceptionOrNull() is PdfPreviewFailure)
                val rendered = preview.render(Uri.fromFile(file), 0)
                try {
                    assertEquals(2, rendered.pageCount)
                } finally {
                    rendered.bitmap.recycle()
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test fun nativeTextReplyIsBounded() {
        val result = boundedPdfPageText(sequenceOf("a".repeat(PdfPagePreview.MAX_TEXT_CHARS + 100), "secret"))
        assertEquals(PdfPagePreview.MAX_TEXT_CHARS, result.text.length)
        assertTrue(result.truncated)
        assertTrue(!result.text.contains("secret"))
        assertTrue(boundedPdfPageText(sequenceOf("  ", "hello")).text == "hello")
        val surrogate = boundedPdfPageText(sequenceOf("a".repeat(PdfPagePreview.MAX_TEXT_CHARS - 1) + "😀tail"))
        assertEquals(PdfPagePreview.MAX_TEXT_CHARS - 1, surrogate.text.length)
        assertTrue(surrogate.truncated)
        assertTrue(!Character.isHighSurrogate(surrogate.text.last()))
        val delimiter = boundedPdfPageText(sequenceOf("a".repeat(PdfPagePreview.MAX_TEXT_CHARS - 1), "next"))
        assertEquals(PdfPagePreview.MAX_TEXT_CHARS - 1, delimiter.text.length)
        assertTrue(delimiter.truncated)
        assertTrue(!delimiter.text.endsWith("\n"))
    }

    @Test fun textButtonReportsUnavailableOrNoTextAndClearsOnPageChange() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("pdf-empty-text-", ".pdf", context.cacheDir)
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
                Intent(context, PdfPreviewActivity::class.java).setData(Uri.fromFile(file))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as PdfPreviewActivity
            val button = PdfPreviewActivity::class.java.getDeclaredField("textButton").apply { isAccessible = true }
                .get(activity) as Button
            val status = PdfPreviewActivity::class.java.getDeclaredField("textStatus").apply { isAccessible = true }
                .get(activity) as TextView
            val next = PdfPreviewActivity::class.java.getDeclaredField("next").apply { isAccessible = true }
                .get(activity) as Button
            val deadline = System.currentTimeMillis() + 5_000
            while (!button.isEnabled && System.currentTimeMillis() < deadline) {
                instrumentation.waitForIdleSync()
                Thread.sleep(20)
            }
            assertTrue("page did not render", button.isEnabled)
            instrumentation.runOnMainSync { button.performClick() }
            val expected = if (Build.VERSION.SDK_INT >= 35) "没有可提取的文字" else "本机文字不可用"
            while (!status.text.contains(expected) && System.currentTimeMillis() < deadline + 10_000) {
                instrumentation.waitForIdleSync()
                Thread.sleep(20)
            }
            assertTrue("missing text status", status.text.contains(expected))
            instrumentation.runOnMainSync {
                next.performClick()
                assertEquals("", status.text.toString())
            }
        } finally {
            activity?.let { current -> instrumentation.runOnMainSync { current.finish() } }
            file.delete()
        }
    }

    @Test fun explicitPageJumpRespectsRenderedCountAndNavigationState() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File.createTempFile("pdf-jump-", ".pdf", context.cacheDir)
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
            val input = PdfPreviewActivity::class.java.getDeclaredField("pageInput").apply {
                isAccessible = true
            }.get(activity) as EditText
            val jump = PdfPreviewActivity::class.java.getDeclaredField("goToPage").apply {
                isAccessible = true
            }.get(activity) as Button
            val message = PdfPreviewActivity::class.java.getDeclaredField("message").apply {
                isAccessible = true
            }.get(activity) as TextView
            val ready = AtomicBoolean(false)
            val deadline = System.currentTimeMillis() + 5_000
            while (!ready.get() && System.currentTimeMillis() < deadline) {
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync { ready.set(jump.isEnabled) }
                Thread.sleep(20)
            }
            assertTrue("first page did not render", ready.get())
            instrumentation.runOnMainSync {
                input.setText("3")
                jump.performClick()
                assertEquals("请输入 1–2 的页码；当前页未改变", message.text.toString())
                assertTrue(jump.isEnabled)
                input.setText("2")
                jump.performClick()
                assertTrue(!jump.isEnabled)
            }
            ready.set(false)
            val renderDeadline = System.currentTimeMillis() + 5_000
            while (!ready.get() && System.currentTimeMillis() < renderDeadline) {
                instrumentation.waitForIdleSync()
                instrumentation.runOnMainSync {
                    ready.set(jump.isEnabled && message.text.toString().startsWith("第 2 / 2 页"))
                }
                Thread.sleep(20)
            }
            assertTrue("requested page did not render", ready.get())
        } finally {
            activity?.let { current -> instrumentation.runOnMainSync { current.finish() } }
            file.delete()
        }
    }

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
