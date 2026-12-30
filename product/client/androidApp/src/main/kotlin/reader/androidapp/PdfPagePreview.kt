package reader.androidapp

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SharedMemory
import android.system.Os
import android.system.OsConstants
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

internal data class PdfPreviewPage(val bitmap: Bitmap, val index: Int, val pageCount: Int, val rendererUid: Int, val pageWidth: Int, val pageHeight: Int)
internal data class PdfPreviewText(val text: String, val truncated: Boolean)
internal data class PdfLocationMatches(val matches: List<List<RectF>>, val truncated: Boolean)
private data class PdfRenderReply(val data: Bundle, val senderUid: Int)

internal class PdfPagePreview(private val context: Context) {
    fun render(uri: Uri, index: Int): PdfPreviewPage {
        val reply = request(uri, index, PdfRenderService.RENDER)
        val memory = reply.data.getParcelable<SharedMemory>("image")
            ?: throw PdfPreviewFailure("隔离渲染结果无效")
        memory.use {
            val width = reply.data.getInt("width")
            val height = reply.data.getInt("height")
            val (boundedWidth, boundedHeight) = pdfPreviewDimensions(width, height)
            if (width != boundedWidth || height != boundedHeight ||
                width.toLong() * height * 4 != memory.size.toLong()
            ) throw PdfPreviewFailure("隔离渲染结果尺寸无效")
            val pageWidth = reply.data.getInt("pageWidth")
            val pageHeight = reply.data.getInt("pageHeight")
            if (pdfPreviewDimensions(pageWidth, pageHeight) != (width to height)) {
                throw PdfPreviewFailure("隔离渲染结果页面尺寸无效")
            }
            val count = reply.data.getInt("count")
            validatePdfPreviewPageCount(count)
            if (index !in 0 until count || reply.data.getInt("index") != index) {
                throw PdfPreviewFailure("隔离渲染结果无效")
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val buffer = memory.mapReadOnly()
                try {
                    bitmap.copyPixelsFromBuffer(buffer)
                } finally {
                    SharedMemory.unmap(buffer)
                }
                return PdfPreviewPage(bitmap, index, count, reply.senderUid, pageWidth, pageHeight)
            } catch (failure: Throwable) {
                bitmap.recycle()
                throw failure
            }
        }
    }

    fun text(uri: Uri, index: Int): PdfPreviewText {
        if (Build.VERSION.SDK_INT < 35) throw PdfPreviewFailure("本机文字仅支持 Android 15（API 35）及以上")
        val reply = request(uri, index, PdfRenderService.TEXT)
        val count = reply.data.getInt("count")
        validatePdfPreviewPageCount(count)
        if (index !in 0 until count || reply.data.getInt("index") != index) {
            throw PdfPreviewFailure("隔离文字结果页码无效")
        }
        val text = reply.data.getString("text") ?: throw PdfPreviewFailure("隔离文字结果无效")
        if (text.length > MAX_TEXT_CHARS) throw PdfPreviewFailure("隔离文字结果过长")
        return PdfPreviewText(text, reply.data.getBoolean("truncated"))
    }

    internal fun indexPage(uri: Uri, index: Int): PdfIndexPage {
        if (Build.VERSION.SDK_INT < 35) throw PdfPreviewFailure("本机索引文字仅支持 Android 15（API 35）及以上")
        if (index !in 0 until MAX_PAGES) throw PdfPreviewFailure("页码超出范围")
        val reply = request(uri, index, PdfRenderService.INDEX_PAGE)
        val data = reply.data
        if (data.keySet() != setOf("index", "count", "text", "truncated")) {
            throw PdfPreviewFailure("隔离索引文字结果无效")
        }
        val pageIndex = data.get("index") as? Int ?: throw PdfPreviewFailure("隔离索引文字结果无效")
        val pageCount = data.get("count") as? Int ?: throw PdfPreviewFailure("隔离索引文字结果无效")
        val text = data.get("text") as? String ?: throw PdfPreviewFailure("隔离索引文字结果无效")
        val truncated = data.get("truncated") as? Boolean ?: throw PdfPreviewFailure("隔离索引文字结果无效")
        return validatePdfIndexPage(index, pageIndex, pageCount, text, truncated)
    }

    fun locate(uri: Uri, index: Int, query: String, pageWidth: Int, pageHeight: Int): PdfLocationMatches {
        if (Build.VERSION.SDK_INT < 35) throw PdfPreviewFailure("本机页内定位仅支持 Android 15（API 35）及以上")
        validatePdfLocationQuery(query)
        val reply = request(uri, index, PdfRenderService.LOCATE, query)
        val count = reply.data.getInt("count")
        validatePdfPreviewPageCount(count)
        if (index !in 0 until count || reply.data.getInt("index") != index ||
            reply.data.getInt("pageWidth") != pageWidth || reply.data.getInt("pageHeight") != pageHeight
        ) throw PdfPreviewFailure("隔离定位结果页面无效")
        val bundles = reply.data.getParcelableArrayList<Bundle>("matches")
            ?: throw PdfPreviewFailure("隔离定位结果无效")
        if (bundles.size > MAX_LOCATION_MATCHES) throw PdfPreviewFailure("隔离定位结果过多")
        var rectCount = 0
        val matches = bundles.map { bundle ->
            val values = bundle.getFloatArray("bounds") ?: throw PdfPreviewFailure("隔离定位边界无效")
            if (values.isEmpty() || values.size % 4 != 0 || values.size > MAX_LOCATION_RECTS * 4) {
                throw PdfPreviewFailure("隔离定位边界无效")
            }
            rectCount += values.size / 4
            if (rectCount > MAX_LOCATION_RECTS) throw PdfPreviewFailure("隔离定位边界过多")
            values.toList().chunked(4).map { (left, top, right, bottom) ->
                if (!listOf(left, top, right, bottom).all { it.isFinite() } ||
                    left < 0 || top < 0 || right > pageWidth || bottom > pageHeight || left >= right || top >= bottom
                ) throw PdfPreviewFailure("隔离定位边界无效")
                RectF(left, top, right, bottom)
            }
        }
        return PdfLocationMatches(matches, reply.data.getBoolean("truncated"))
    }

    fun search(uri: Uri, query: String): PdfDocumentHits {
        if (Build.VERSION.SDK_INT < 35) throw PdfPreviewFailure("本机全文查找仅支持 Android 15（API 35）及以上")
        validatePdfLocationQuery(query)
        val reply = request(uri, 0, PdfRenderService.SEARCH, query)
        val count = reply.data.getInt("count")
        validatePdfPreviewPageCount(count)
        val scanned = reply.data.getInt("scanned", -1)
        val pages = reply.data.getIntArray("pages") ?: throw PdfPreviewFailure("隔离查找结果无效")
        if (scanned !in 0..count || pages.size > MAX_DOCUMENT_HITS ||
            pages.any { it !in 0 until scanned } || pages.toList() != pages.distinct().sorted()
        ) throw PdfPreviewFailure("隔离查找结果无效")
        return PdfDocumentHits(pages.toList(), scanned, count)
    }

    private fun request(uri: Uri, index: Int, operation: Int, query: String? = null): PdfRenderReply {
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw PdfPreviewFailure("无法读取所选文件")
        descriptor.use {
            validatePdfPreviewFileSize(it.statSize)
            try {
                Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_CUR)
            } catch (_: Exception) {
                throw PdfPreviewFailure("文件描述符不可定位；未复制文件")
            }
            return requestDescriptor(it, index, operation, query)
        }
    }

    private fun requestDescriptor(descriptor: ParcelFileDescriptor, index: Int, operation: Int, query: String? = null): PdfRenderReply {
        val bound = CountDownLatch(1)
        val replies = ArrayBlockingQueue<PdfRenderReply>(1)
        var accepting = true
        fun offerReply(reply: PdfRenderReply) {
            synchronized(replies) {
                if (!accepting || !replies.offer(reply)) reply.data.getParcelable<SharedMemory>("image")?.close()
            }
        }
        var remote: Messenger? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                remote = Messenger(binder)
                bound.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                remote = null
                bound.countDown()
                offerReply(PdfRenderReply(Bundle().apply { putString("error", "隔离渲染进程已断开") }, -1))
            }

            override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        }
        try {
            if (!context.bindService(Intent(context, PdfRenderService::class.java), connection, Context.BIND_AUTO_CREATE)) {
                throw PdfPreviewFailure("无法启动隔离渲染进程")
            }
            if (!bound.await(3, TimeUnit.SECONDS)) throw PdfPreviewFailure("隔离渲染进程连接超时")
            val service = remote ?: throw PdfPreviewFailure("隔离渲染进程不可用")
            val handler = Handler(Looper.getMainLooper()) { message ->
                offerReply(PdfRenderReply(message.data, message.sendingUid))
                true
            }
            val request = Message.obtain(null, operation).apply {
                data = Bundle().apply {
                    putParcelable("descriptor", descriptor)
                    putInt("index", index)
                    query?.let { putString("query", it) }
                }
                replyTo = Messenger(handler)
            }
            try {
                service.send(request)
            } catch (_: RemoteException) {
                throw PdfPreviewFailure("隔离渲染进程已断开")
            } finally {
                request.recycle()
            }
            val reply = replies.poll(12, TimeUnit.SECONDS) ?: throw PdfPreviewFailure("隔离渲染超时；未预览")
            reply.data.getString("error")?.let { throw PdfPreviewFailure(it) }
            if (reply.senderUid == context.applicationInfo.uid || reply.senderUid < 0) {
                reply.data.getParcelable<SharedMemory>("image")?.close()
                throw PdfPreviewFailure("隔离渲染结果无效")
            }
            return reply
        } finally {
            synchronized(replies) {
                accepting = false
                replies.poll()?.data?.getParcelable<SharedMemory>("image")?.close()
            }
            try {
                context.unbindService(connection)
            } catch (_: IllegalArgumentException) { }
        }
    }

    companion object {
        internal const val MAX_FILE_BYTES = 25L * 1024 * 1024
        internal const val MAX_PAGES = 500
        internal const val MAX_TEXT_CHARS = 4096
        internal const val MAX_LOCATION_QUERY = 120
        internal const val MAX_LOCATION_MATCHES = 100
        internal const val MAX_LOCATION_RECTS = 256
    }
}

internal fun validatePdfLocationQuery(query: String) {
    if (query.isBlank() || query.length > PdfPagePreview.MAX_LOCATION_QUERY) {
        throw PdfPreviewFailure("请输入 1–${PdfPagePreview.MAX_LOCATION_QUERY} 字符的页内文字")
    }
}

internal fun pdfPreviewDimensions(width: Int, height: Int): Pair<Int, Int> {
    if (width <= 0 || height <= 0) throw PdfPreviewFailure("PDF 页面尺寸无效")
    val scale = minOf(1.0, 1600.0 / maxOf(width, height), sqrt(2_000_000.0 / (width.toDouble() * height)))
    return maxOf(1, (width * scale).toInt()) to maxOf(1, (height * scale).toInt())
}

internal fun validatePdfPreviewFileSize(size: Long) {
    if (size <= 0 || size > PdfPagePreview.MAX_FILE_BYTES) {
        throw PdfPreviewFailure("文件大小未知、为空或超过 25 MiB；未预览")
    }
}

internal fun validatePdfPreviewPageCount(count: Int) {
    if (count !in 1..PdfPagePreview.MAX_PAGES) throw PdfPreviewFailure("PDF 须为 1–500 页；未预览")
}

internal class PdfPreviewFailure(message: String) : Exception(message)
