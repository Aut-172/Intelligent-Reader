package reader.androidapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.widget.ImageView

internal class PdfLocationImageView(context: Context) : ImageView(context) {
    private val highlight = Paint().apply { color = Color.argb(110, 255, 180, 0); style = Paint.Style.FILL }
    private var pageWidth = 0
    private var pageHeight = 0
    private var bitmapWidth = 0
    private var bitmapHeight = 0
    private var bounds: List<RectF> = emptyList()

    fun setPageSize(pageWidth: Int, pageHeight: Int, bitmapWidth: Int, bitmapHeight: Int) {
        this.pageWidth = pageWidth
        this.pageHeight = pageHeight
        this.bitmapWidth = bitmapWidth
        this.bitmapHeight = bitmapHeight
        clearLocation()
    }

    fun showLocation(bounds: List<RectF>) {
        this.bounds = bounds
        invalidate()
    }

    fun clearLocation() {
        bounds = emptyList()
        invalidate()
    }

    fun locationTop(rect: RectF): Float {
        val point = floatArrayOf(rect.left * bitmapWidth / pageWidth, rect.top * bitmapHeight / pageHeight)
        imageMatrix.mapPoints(point)
        return point[1]
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (pageWidth <= 0 || pageHeight <= 0 || bounds.isEmpty()) return
        canvas.save()
        canvas.concat(imageMatrix)
        canvas.scale(bitmapWidth.toFloat() / pageWidth, bitmapHeight.toFloat() / pageHeight)
        bounds.forEach { canvas.drawRect(it, highlight) }
        canvas.restore()
    }
}
