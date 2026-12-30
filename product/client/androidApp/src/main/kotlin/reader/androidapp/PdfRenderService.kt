package reader.androidapp

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import android.os.SystemClock
import android.system.OsConstants
import java.util.concurrent.Executors

internal class PdfRenderService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if ((message.what != RENDER && message.what != TEXT && message.what != LOCATE && message.what != SEARCH && message.what != INDEX_PAGE) || message.replyTo == null) return@Handler false
        val operation = message.what
        val descriptor = message.data.getParcelable<ParcelFileDescriptor>("descriptor")
        val index = message.data.getInt("index", -1)
        val query = message.data.getString("query") ?: ""
        val replyTo = message.replyTo
        val watchdog = Runnable { Process.killProcess(Process.myPid()) }
        handler.postDelayed(watchdog, 10_000)
        worker.execute {
            val reply = try {
                if (descriptor == null) throw PdfPreviewFailure("文件描述符无效")
                when (operation) {
                    TEXT -> text(descriptor, index)
                    INDEX_PAGE -> indexPage(descriptor, index)
                    LOCATE -> locate(descriptor, index, query)
                    SEARCH -> search(descriptor, query)
                    else -> render(descriptor, index)
                }
            } catch (failure: Exception) {
                Bundle().apply {
                    putString("error", if (failure is PdfPreviewFailure) failure.message else if (operation == INDEX_PAGE) "本页索引文字不可用" else if (operation == SEARCH) "全文查找不可用；预览仍可使用" else if (operation == LOCATE) "本页定位不可用；预览仍可使用" else if (operation == TEXT) "本页文字不可用；预览仍可使用" else "PDF 无法读取或文件已损坏；未复制文件")
                }
            } catch (_: LinkageError) {
                Bundle().apply { putString("error", "本机文字或定位接口不可用；预览仍可使用") }
            } catch (_: OutOfMemoryError) {
                Bundle().apply { putString("error", if (operation == INDEX_PAGE) "内存不足；本页索引文字不可用" else if (operation == SEARCH) "内存不足；全文查找不可用" else if (operation == LOCATE) "内存不足；本页定位不可用" else if (operation == TEXT) "内存不足；本页文字不可用" else "内存不足；无法预览此页") }
            }
            handler.post {
                handler.removeCallbacks(watchdog)
                try {
                    replyTo.send(Message.obtain(null, operation).apply { data = reply })
                } catch (_: Exception) { } finally {
                    reply.getParcelable<SharedMemory>("image")?.close()
                }
            }
        }
        true
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun text(descriptor: ParcelFileDescriptor, index: Int): Bundle {
        if (Build.VERSION.SDK_INT < 35) {
            descriptor.close()
            throw PdfPreviewFailure("本机文字仅支持 Android 15（API 35）及以上")
        }
        val renderer = try {
            validatePdfPreviewFileSize(descriptor.statSize)
            PdfRenderer(descriptor)
        } catch (failure: Throwable) {
            descriptor.close()
            throw failure
        }
        renderer.use {
            val count = renderer.pageCount
            validatePdfPreviewPageCount(count)
            if (index !in 0 until count) throw PdfPreviewFailure("页码超出范围")
            renderer.openPage(index).use { page ->
                val result = boundedPdfPageText(page.getTextContents().asSequence().map { it.text })
                return Bundle().apply {
                    putString("text", result.text)
                    putBoolean("truncated", result.truncated)
                    putInt("index", index)
                    putInt("count", count)
                }
            }
        }
    }

    private fun indexPage(descriptor: ParcelFileDescriptor, index: Int): Bundle {
        if (Build.VERSION.SDK_INT < 35) {
            descriptor.close()
            throw PdfPreviewFailure("本机索引文字仅支持 Android 15（API 35）及以上")
        }
        val renderer = try {
            validatePdfPreviewFileSize(descriptor.statSize)
            PdfRenderer(descriptor)
        } catch (failure: Throwable) {
            descriptor.close()
            throw failure
        }
        renderer.use {
            val count = renderer.pageCount
            validatePdfPreviewPageCount(count)
            if (index !in 0 until count) throw PdfPreviewFailure("页码超出范围")
            renderer.openPage(index).use { page ->
                val result = boundedPdfIndexText(page.getTextContents().asSequence().map { it.text }, SystemClock::elapsedRealtime)
                return Bundle().apply {
                    putString("text", result.text)
                    putBoolean("truncated", result.truncated)
                    putInt("index", index)
                    putInt("count", count)
                }
            }
        }
    }

    private fun locate(descriptor: ParcelFileDescriptor, index: Int, query: String): Bundle {
        if (Build.VERSION.SDK_INT < 35) {
            descriptor.close()
            throw PdfPreviewFailure("本机页内定位仅支持 Android 15（API 35）及以上")
        }
        val renderer = try {
            validatePdfLocationQuery(query)
            validatePdfPreviewFileSize(descriptor.statSize)
            PdfRenderer(descriptor)
        } catch (failure: Throwable) {
            descriptor.close()
            throw failure
        }
        renderer.use {
            val count = renderer.pageCount
            validatePdfPreviewPageCount(count)
            if (index !in 0 until count) throw PdfPreviewFailure("页码超出范围")
            renderer.openPage(index).use { page ->
                val matches = boundedPdfPageMatches(page.searchText(query).asSequence().map { it.bounds }, page.width, page.height)
                return Bundle().apply {
                    putParcelableArrayList("matches", ArrayList(matches.matches.map { bounds ->
                        Bundle().apply { putFloatArray("bounds", bounds.flatMap { listOf(it.left, it.top, it.right, it.bottom) }.toFloatArray()) }
                    }))
                    putBoolean("truncated", matches.truncated)
                    putInt("pageWidth", page.width)
                    putInt("pageHeight", page.height)
                    putInt("index", index)
                    putInt("count", count)
                }
            }
        }
    }

    private fun search(descriptor: ParcelFileDescriptor, query: String): Bundle {
        if (Build.VERSION.SDK_INT < 35) {
            descriptor.close()
            throw PdfPreviewFailure("本机全文查找仅支持 Android 15（API 35）及以上")
        }
        val renderer = try {
            validatePdfLocationQuery(query)
            validatePdfPreviewFileSize(descriptor.statSize)
            PdfRenderer(descriptor)
        } catch (failure: Throwable) {
            descriptor.close()
            throw failure
        }
        renderer.use {
            val hits = scanPdfDocument(renderer.pageCount, SystemClock::elapsedRealtime) { index ->
                renderer.openPage(index).use { page -> page.searchText(query).isNotEmpty() }
            }
            return Bundle().apply {
                putIntArray("pages", hits.pages.toIntArray())
                putInt("scanned", hits.scannedPages)
                putInt("count", hits.pageCount)
            }
        }
    }

    private fun render(descriptor: ParcelFileDescriptor, index: Int): Bundle {
        val renderer = try {
            validatePdfPreviewFileSize(descriptor.statSize)
            PdfRenderer(descriptor)
        } catch (failure: Throwable) {
            descriptor.close()
            throw failure
        }
        renderer.use {
            val count = renderer.pageCount
            validatePdfPreviewPageCount(count)
            if (index !in 0 until count) throw PdfPreviewFailure("页码超出范围")
            renderer.openPage(index).use { page ->
                val (width, height) = pdfPreviewDimensions(page.width, page.height)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val memory = SharedMemory.create("pdf-preview-page", width * height * 4)
                    try {
                        val buffer = memory.mapReadWrite()
                        try {
                            bitmap.copyPixelsToBuffer(buffer)
                        } finally {
                            SharedMemory.unmap(buffer)
                        }
                        if (!memory.setProtect(OsConstants.PROT_READ)) throw PdfPreviewFailure("隔离渲染结果保护失败")
                        return Bundle().apply {
                            putParcelable("image", memory)
                            putInt("width", width)
                            putInt("height", height)
                            putInt("pageWidth", page.width)
                            putInt("pageHeight", page.height)
                            putInt("count", count)
                            putInt("index", index)
                        }
                    } catch (failure: Throwable) {
                        memory.close()
                        throw failure
                    }
                } finally {
                    bitmap.recycle()
                }
            }
        }
    }

    companion object {
        internal const val RENDER = 1
        internal const val TEXT = 2
        internal const val LOCATE = 3
        internal const val SEARCH = 4
        internal const val INDEX_PAGE = 5
    }
}

internal fun boundedPdfPageMatches(matches: Sequence<List<RectF>>, width: Int, height: Int): PdfLocationMatches {
    pdfPreviewDimensions(width, height)
    val result = ArrayList<List<RectF>>()
    var rectCount = 0
    var truncated = false
    for (match in matches) {
        val bounds = ArrayList<RectF>()
        for (rect in match) {
            if (!listOf(rect.left, rect.top, rect.right, rect.bottom).all { it.isFinite() }) continue
            val clipped = RectF(rect)
            if (!clipped.intersect(0f, 0f, width.toFloat(), height.toFloat())) continue
            if (rectCount + bounds.size >= PdfPagePreview.MAX_LOCATION_RECTS) {
                truncated = true
                break
            }
            bounds.add(clipped)
        }
        if (bounds.isNotEmpty()) {
            if (result.size >= PdfPagePreview.MAX_LOCATION_MATCHES) {
                truncated = true
                break
            }
            result.add(bounds)
            rectCount += bounds.size
        }
        if (truncated) break
    }
    return PdfLocationMatches(result, truncated)
}

internal fun boundedPdfPageText(parts: Sequence<String>): PdfPreviewText {
    val output = StringBuilder()
    for (part in parts) {
        if (part.isBlank()) continue
        if (output.isNotEmpty()) {
            if (output.length >= PdfPagePreview.MAX_TEXT_CHARS - 1) return PdfPreviewText(output.toString(), true)
            output.append('\n')
        }
        val remaining = PdfPagePreview.MAX_TEXT_CHARS - output.length
        if (remaining <= 0) return PdfPreviewText(output.toString(), true)
        var end = minOf(part.length, remaining)
        if (end < part.length && end > 0 && Character.isHighSurrogate(part[end - 1]) && Character.isLowSurrogate(part[end])) end--
        if (end == 0) return PdfPreviewText(output.toString(), true)
        output.append(part, 0, end)
        if (end < part.length) return PdfPreviewText(output.toString(), true)
    }
    return PdfPreviewText(output.toString().trim(), false)
}
