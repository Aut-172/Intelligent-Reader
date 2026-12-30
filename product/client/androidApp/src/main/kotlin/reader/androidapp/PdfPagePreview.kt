package reader.androidapp

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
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

internal data class PdfPreviewPage(val bitmap: Bitmap, val index: Int, val pageCount: Int, val rendererUid: Int)
internal data class PdfPreviewText(val text: String, val truncated: Boolean)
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
                return PdfPreviewPage(bitmap, index, count, reply.senderUid)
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

    private fun request(uri: Uri, index: Int, operation: Int): PdfRenderReply {
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw PdfPreviewFailure("无法读取所选文件")
        descriptor.use {
            validatePdfPreviewFileSize(it.statSize)
            try {
                Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_CUR)
            } catch (_: Exception) {
                throw PdfPreviewFailure("文件描述符不可定位；未复制文件")
            }
            return requestDescriptor(it, index, operation)
        }
    }

    private fun requestDescriptor(descriptor: ParcelFileDescriptor, index: Int, operation: Int): PdfRenderReply {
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
