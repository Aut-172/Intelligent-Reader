package reader.androidapp

import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SharedMemory
import android.system.OsConstants
import java.util.concurrent.Executors

internal class PdfRenderService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (message.what != RENDER || message.replyTo == null) return@Handler false
        val descriptor = message.data.getParcelable<ParcelFileDescriptor>("descriptor")
        val index = message.data.getInt("index", -1)
        val replyTo = message.replyTo
        val watchdog = Runnable { Process.killProcess(Process.myPid()) }
        handler.postDelayed(watchdog, 10_000)
        worker.execute {
            val reply = try {
                if (descriptor == null) throw PdfPreviewFailure("文件描述符无效")
                render(descriptor, index)
            } catch (failure: Exception) {
                Bundle().apply {
                    putString("error", if (failure is PdfPreviewFailure) failure.message else "PDF 无法读取或文件已损坏；未复制文件")
                }
            } catch (_: OutOfMemoryError) {
                Bundle().apply { putString("error", "内存不足；无法预览此页") }
            }
            handler.post {
                handler.removeCallbacks(watchdog)
                try {
                    replyTo.send(Message.obtain(null, RENDER).apply { data = reply })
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
    }
}
