package reader.windows

import java.awt.BasicStroke
import java.awt.Dimension
import java.awt.FileDialog
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Insets
import java.awt.RenderingHints
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.geom.Path2D
import java.nio.file.Path
import javax.swing.BorderFactory
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JFrame
import javax.swing.JScrollBar
import javax.swing.JScrollPane
import javax.swing.plaf.basic.BasicScrollBarUI

fun styleReaderScrollPane(pane: JScrollPane) {
    pane.border = BorderFactory.createLineBorder(ReaderPalette.line)
    pane.background = ReaderPalette.paper
    for (bar in listOf(pane.verticalScrollBar, pane.horizontalScrollBar)) {
        bar.background = ReaderPalette.background
        bar.isFocusable = true
        bar.isOpaque = false
        bar.setUI(ReaderScrollBarUI())
        bar.preferredSize = Dimension(12, 12)
        bar.addFocusListener(object : FocusAdapter() {
            override fun focusGained(event: FocusEvent) = bar.repaint()
            override fun focusLost(event: FocusEvent) = bar.repaint()
        })
    }
}

private class ReaderScrollBarUI : BasicScrollBarUI() {
    override fun createDecreaseButton(orientation: Int): JButton = zeroSizeButton()

    override fun createIncreaseButton(orientation: Int): JButton = zeroSizeButton()

    private fun zeroSizeButton() = JButton().apply {
        preferredSize = Dimension(0, 0)
        minimumSize = Dimension(0, 0)
        maximumSize = Dimension(0, 0)
        isFocusable = false
        isOpaque = false
        border = null
    }

    override fun paintTrack(graphics: Graphics, component: javax.swing.JComponent, bounds: java.awt.Rectangle) {
        graphics.color = ReaderPalette.background
        graphics.fillRect(bounds.x, bounds.y, bounds.width, bounds.height)
    }

    override fun paintThumb(graphics: Graphics, component: javax.swing.JComponent, bounds: java.awt.Rectangle) {
        if (bounds.isEmpty) return
        val painted = graphics.create() as Graphics2D
        try {
            painted.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val vertical = scrollbar.orientation == JScrollBar.VERTICAL
            val thumbX = bounds.x + if (vertical) 3 else 1
            val thumbY = bounds.y + if (vertical) 1 else 3
            val thumbWidth = (bounds.width - if (vertical) 6 else 2).coerceAtLeast(1)
            val thumbHeight = (bounds.height - if (vertical) 2 else 6).coerceAtLeast(1)
            painted.color = when {
                !scrollbar.isEnabled -> ReaderPalette.line
                scrollbar.isFocusOwner -> ReaderPalette.green
                isThumbRollover -> ReaderPalette.green
                else -> ReaderPalette.muted
            }
            painted.fillRoundRect(thumbX, thumbY, thumbWidth, thumbHeight, 8, 8)
            if (scrollbar.isFocusOwner) {
                painted.color = ReaderPalette.green
                painted.stroke = BasicStroke(1f)
                painted.drawRoundRect(bounds.x + 1, bounds.y + 1,
                    (bounds.width - 3).coerceAtLeast(1), (bounds.height - 3).coerceAtLeast(1), 10, 10)
            }
        } finally {
            painted.dispose()
        }
    }
}

fun styleReaderCheckBox(box: JCheckBox) {
    box.font = ReaderPalette.interfaceFont
    box.foreground = ReaderPalette.ink
    box.background = ReaderPalette.paper
    box.isOpaque = false
    box.isContentAreaFilled = false
    box.isFocusPainted = false
    box.isRolloverEnabled = true
    box.iconTextGap = 8
    box.margin = Insets(4, 3, 4, 6)
    val icon = ReaderCheckIcon(box)
    box.icon = icon
    box.selectedIcon = icon
    box.disabledIcon = icon
    box.disabledSelectedIcon = icon
    box.rolloverIcon = icon
    box.rolloverSelectedIcon = icon
}

private class ReaderCheckIcon(private val box: JCheckBox) : Icon {
    override fun getIconWidth(): Int = 22

    override fun getIconHeight(): Int = 22

    override fun paintIcon(component: java.awt.Component, graphics: Graphics, x: Int, y: Int) {
        val painted = graphics.create() as Graphics2D
        try {
            painted.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            if (box.isFocusOwner) {
                painted.color = ReaderPalette.green
                painted.stroke = BasicStroke(1.5f)
                painted.drawRoundRect(x + 1, y + 1, 19, 19, 7, 7)
            }
            painted.color = when {
                !box.isEnabled -> ReaderPalette.background
                box.isSelected -> ReaderPalette.green
                box.model.isRollover -> ReaderPalette.greenTint
                else -> ReaderPalette.paper
            }
            painted.fillRoundRect(x + 3, y + 3, 16, 16, 5, 5)
            painted.color = when {
                !box.isEnabled -> ReaderPalette.line
                box.isSelected -> ReaderPalette.green
                else -> ReaderPalette.line
            }
            painted.stroke = BasicStroke(1.5f)
            painted.drawRoundRect(x + 3, y + 3, 16, 16, 5, 5)
            if (box.isSelected) {
                painted.color = if (box.isEnabled) ReaderPalette.paper else ReaderPalette.muted
                painted.stroke = BasicStroke(2.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                painted.draw(Path2D.Float().apply {
                    moveTo((x + 7).toFloat(), (y + 11).toFloat())
                    lineTo((x + 10).toFloat(), (y + 14).toFloat())
                    lineTo((x + 15).toFloat(), (y + 8).toFloat())
                })
            }
        } finally {
            painted.dispose()
        }
    }
}

fun chooseReaderImport(owner: JFrame, title: String): Path? {
    val dialog = FileDialog(owner, title, FileDialog.LOAD)
    try {
        dialog.isMultipleMode = false
        dialog.isVisible = true
        val name = dialog.file ?: return null
        return dialog.directory?.let { Path.of(it, name) } ?: Path.of(name)
    } finally {
        dialog.dispose()
    }
}
