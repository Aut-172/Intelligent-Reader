package reader.windows

import reader.windows.local.Document
import reader.windows.local.LocalLibrary
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Point
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.SwingWorker
import javax.swing.Timer

internal class PdfOriginalView(
    database: Path,
    private val document: Document,
    private val onPageChanged: (Int) -> Unit = {},
    private val onError: (String) -> Unit = {}
) : JPanel(BorderLayout()) {
    private val library = LocalLibrary(database)
    private val imageLabel = JLabel().apply { horizontalAlignment = JLabel.CENTER }
    private val scroll = JScrollPane(imageLabel).apply {
        viewport.background = ReaderPalette.paper
        verticalScrollBar.unitIncrement = 36
        horizontalScrollBar.unitIncrement = 36
        isWheelScrollingEnabled = false
    }
    private val pageLabel = JLabel("第 1 页")
    private val zoom = JComboBox(arrayOf("适合整页", "适合宽度", "125%", "150%", "200%")).apply {
        accessibleContext.accessibleName = "原始 PDF 缩放"
    }
    private val resizeTimer = Timer(220) { if (isShowing && currentPage > 0) renderCurrent(false) }.apply {
        isRepeats = false
    }
    private var pageCount = 0
    private var generation = 0
    private var closed = false
    private var pendingBottom = false
    var currentPage: Int = 0
        private set

    init {
        background = ReaderPalette.paper
        val controls = JPanel(FlowLayout(FlowLayout.LEADING, 8, 4)).apply {
            background = ReaderPalette.paper
            add(JButton("上一页").apply { addActionListener { open(currentPage - 1, true) } })
            add(JButton("下一页").apply { addActionListener { open(currentPage + 1) } })
            add(pageLabel)
            add(JLabel("缩放"))
            add(zoom)
        }
        add(controls, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
        zoom.addActionListener { if (currentPage > 0) renderCurrent(false) }
        scroll.viewport.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) { resizeTimer.restart() }
        })
        scroll.addMouseWheelListener { event ->
            if (currentPage == 0) return@addMouseWheelListener
            val bar = if (event.isShiftDown) scroll.horizontalScrollBar else scroll.verticalScrollBar
            val delta = event.wheelRotation * bar.unitIncrement * event.scrollAmount.coerceAtLeast(1)
            val limit = (bar.maximum - bar.visibleAmount).coerceAtLeast(0)
            val next = (bar.value + delta).coerceIn(0, limit)
            if (bar === scroll.verticalScrollBar && next == bar.value && delta != 0) {
                if (delta > 0) open(currentPage + 1) else open(currentPage - 1, true)
            } else bar.value = next
            event.consume()
        }
    }

    fun open(page: Int) = open(page, false)

    private fun open(page: Int, atBottom: Boolean) {
        if (closed || page !in 1..500 || pageCount > 0 && page > pageCount) return
        currentPage = page
        pendingBottom = atBottom
        renderCurrent(true)
    }

    private fun renderCurrent(resetScroll: Boolean) {
        if (closed || currentPage == 0) return
        val requestedPage = currentPage
        val viewport = scroll.viewport.extentSize
        val width = (viewport.width.takeIf { it > 0 } ?: 900).coerceAtLeast(100) - 16
        val height = (viewport.height.takeIf { it > 0 } ?: 700).coerceAtLeast(100) - 16
        val zoomFactor = when (zoom.selectedIndex) {
            2 -> 1.25
            3 -> 1.5
            4 -> 2.0
            else -> 1.0
        }
        val targetWidth = (width * zoomFactor).toInt().coerceIn(1, 4096)
        val targetHeight = if (zoom.selectedIndex == 0) height.coerceIn(1, 4096) else 4096
        val previousScroll = if (resetScroll) null else Point(scroll.horizontalScrollBar.value, scroll.verticalScrollBar.value)
        val request = ++generation
        pageLabel.text = "第 $requestedPage 页${if (pageCount > 0) " / $pageCount" else ""} · 加载中…"
        object : SwingWorker<Pair<Int, BufferedImage>, Unit>() {
            override fun doInBackground(): Pair<Int, BufferedImage> {
                val count = library.pdfPageCount(document.id, document.version)
                require(requestedPage <= count) { "PDF_PAGE_OUT_OF_RANGE" }
                return count to library.pdfPage(document.id, document.version, requestedPage, targetWidth, targetHeight)
            }

            override fun done() {
                val result = try { get() } catch (error: Exception) {
                    if (!closed && request == generation) {
                        pageLabel.text = "第 $requestedPage 页 · 无法加载"
                        onError(error.cause?.message ?: error.message ?: "INVALID_PDF")
                    }
                    return
                }
                val rendered = result.second
                if (closed || request != generation) {
                    rendered.flush()
                    return
                }
                releaseImage()
                pageCount = result.first
                imageLabel.icon = ImageIcon(rendered)
                imageLabel.preferredSize = Dimension(rendered.width + 16, rendered.height + 16)
                imageLabel.revalidate()
                pageLabel.text = "第 $requestedPage 页 / $pageCount"
                if (previousScroll != null) scroll.viewport.viewPosition = previousScroll
                else scroll.viewport.viewPosition = Point(0, if (pendingBottom) rendered.height else 0)
                onPageChanged(requestedPage)
            }
        }.execute()
    }

    fun close() {
        closed = true
        generation++
        resizeTimer.stop()
        releaseImage()
    }

    private fun releaseImage() {
        (imageLabel.icon as? ImageIcon)?.image?.flush()
        imageLabel.icon = null
    }
}
