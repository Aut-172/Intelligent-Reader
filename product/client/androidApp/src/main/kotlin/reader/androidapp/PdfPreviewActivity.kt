package reader.androidapp

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executors

class PdfPreviewActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var message: TextView
    private lateinit var image: ImageView
    private lateinit var previous: Button
    private lateinit var next: Button
    private var selected: Uri? = null
    private var bitmap: Bitmap? = null
    private var page = 0
    private var pageCount = 0
    private var requestedPage: Int? = null
    private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 24)
        }
        content.addView(TextView(this).apply {
            text = "可信本地 PDF · 仅逐页预览，不导入、不 OCR；不支持任意第三方 PDF"
            textSize = 18f
        })
        content.addView(Button(this).apply {
            text = "选择本机 PDF…"
            setOnClickListener { pickPdf() }
        })
        message = TextView(this).apply { text = "请选择可信文件；不复制到应用，不保存授权或文档。"; textSize = 17f }
        content.addView(message)
        previous = Button(this).apply { text = "上一页"; setOnClickListener { show(page - 1) } }
        next = Button(this).apply { text = "下一页"; setOnClickListener { show(page + 1) } }
        content.addView(previous)
        content.addView(next)
        image = ImageView(this).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER }
        content.addView(image, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(ScrollView(this).apply { addView(content) })
        updateNavigation()
        selected = savedInstanceState?.getParcelable("pdf_uri") ?: intent.data
        page = savedInstanceState?.getInt("pdf_page") ?: 0
        selected?.let { show(page) }
    }

    private fun pickPdf() {
        val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/pdf"
            putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        }
        try {
            startActivityForResult(picker, PICK_PDF)
        } catch (_: ActivityNotFoundException) {
            message.text = "系统文件选择器不可用；未预览"
        }
    }

    @Deprecated("Android activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_PDF) return
        if (resultCode != RESULT_OK || data?.data == null) {
            message.text = "未选择 PDF；预览未改变"
            return
        }
        val uri = data.data ?: return
        if (uri.scheme != "content" || uri.authority !in LOCAL_DOCUMENT_AUTHORITIES) {
            message.text = "仅接受系统本机存储、下载或媒体提供方；未预览"
            return
        }
        selected = uri
        page = 0
        pageCount = 0
        clearImage()
        show(0)
    }

    private fun show(index: Int) {
        val uri = selected ?: return
        if (pageCount != 0 && index !in 0 until pageCount) return
        val request = ++generation
        requestedPage = index
        clearImage()
        previous.isEnabled = false
        next.isEnabled = false
        message.text = "正在本机渲染第 ${index + 1} 页…"
        worker.execute {
            val result = try {
                Result.success(PdfPagePreview(contentResolver).render(uri, index))
            } catch (failure: Exception) {
                Result.failure(failure)
            } catch (_: OutOfMemoryError) {
                Result.failure(PdfPreviewFailure("内存不足；无法预览此页"))
            }
            runOnUiThread {
                val rendered = result.getOrNull()
                if (isDestroyed || request != generation) {
                    rendered?.bitmap?.recycle()
                    return@runOnUiThread
                }
                if (rendered == null) {
                    requestedPage = null
                    message.text = when (val failure = result.exceptionOrNull()) {
                        is PdfPreviewFailure -> failure.message
                        is SecurityException -> "没有读取权限或 PDF 受保护；请重新选择可信本地文件"
                        is IllegalArgumentException -> "文件描述符不可定位或 PDF 无效；未复制文件"
                        else -> "PDF 无法读取、描述符不可定位或文件已损坏；未复制文件"
                    }
                } else {
                    clearImage()
                    bitmap = rendered.bitmap
                    image.setImageBitmap(rendered.bitmap)
                    page = rendered.index
                    pageCount = rendered.pageCount
                    requestedPage = null
                    message.text = "第 ${page + 1} / $pageCount 页 · 仅临时预览"
                }
                updateNavigation()
            }
        }
    }

    private fun updateNavigation() {
        previous.isEnabled = pageCount > 0 && page > 0
        next.isEnabled = pageCount > 0 && page + 1 < pageCount
    }

    private fun clearImage() {
        image.setImageDrawable(null)
        bitmap?.recycle()
        bitmap = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelable("pdf_uri", selected)
        outState.putInt("pdf_page", requestedPage ?: page)
    }

    override fun onDestroy() {
        generation++
        worker.shutdownNow()
        clearImage()
        super.onDestroy()
    }

    companion object {
        private const val PICK_PDF = 1
        private val LOCAL_DOCUMENT_AUTHORITIES = setOf(
            "com.android.externalstorage.documents",
            "com.android.providers.downloads.documents",
            "com.android.providers.media.documents"
        )
    }
}
