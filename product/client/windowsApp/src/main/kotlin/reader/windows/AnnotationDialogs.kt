package reader.windows

import reader.windows.local.Note
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextArea
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.WindowConstants
import javax.swing.border.EmptyBorder

internal enum class AnnotationAction { LOCATE, EDIT, DELETE }
internal data class AnnotationRequest(val note: Note, val action: AnnotationAction)

internal fun confirmDeleteAnnotation(owner: JFrame): Boolean {
    val dialog = annotationDialog(owner, "删除批注")
    var confirmed = false
    val cancel = annotationButton("取消") { dialog.dispose() }
    val delete = annotationButton("确认删除", primary = true) {
        confirmed = true
        dialog.dispose()
    }
    dialog.contentPane.add(JLabel("这条本地批注将被永久删除。原文不会改变。").apply {
        font = ReaderPalette.interfaceFont
        foreground = ReaderPalette.muted
    }, BorderLayout.CENTER)
    dialog.contentPane.add(annotationActions(cancel, delete), BorderLayout.SOUTH)
    dialog.rootPane.defaultButton = cancel
    dialog.showCentered(owner, Dimension(420, 175), cancel)
    return confirmed
}

internal fun editAnnotationDialog(owner: JFrame, quote: String?, existing: String? = null): String? {
    val title = if (existing == null) "添加批注" else "编辑批注"
    val dialog = annotationDialog(owner, title)
    val editor = annotationArea(6).apply { text = existing.orEmpty(); isEditable = true }
    val message = JLabel("批注保存在本地").apply { foreground = ReaderPalette.muted; font = ReaderPalette.interfaceFont }
    var result: String? = null
    val save = annotationButton("保存批注", primary = true) {
        val body = editor.text.trim()
        if (body.isEmpty()) {
            message.text = "请先输入批注正文。"
            editor.requestFocusInWindow()
        } else {
            result = body
            dialog.dispose()
        }
    }
    val body = annotationPanel().apply {
        if (quote != null) add(annotationSection("选中文字", annotationArea(2).apply { text = quote }), BorderLayout.NORTH)
        add(annotationSection("批注正文", editor), BorderLayout.CENTER)
    }
    dialog.contentPane.add(body, BorderLayout.CENTER)
    dialog.contentPane.add(annotationPanel().apply {
        add(message, BorderLayout.CENTER)
        add(annotationActions(annotationButton("取消") { dialog.dispose() }, save), BorderLayout.EAST)
    }, BorderLayout.SOUTH)
    dialog.rootPane.defaultButton = save
    dialog.showCentered(owner, Dimension(540, if (quote == null) 290 else 380), editor)
    return result
}

internal fun browseAnnotations(owner: JFrame, notes: List<Note>, initialId: String?): AnnotationRequest? {
    if (notes.isEmpty()) return null
    val dialog = annotationDialog(owner, "阅读批注")
    val entries = notes.map { presentAnnotation(it.text) }
    val list = JList(entries.mapIndexed { index, entry ->
        "${index + 1} · ${entry.body.replace(Regex("\\s+"), " ").trim().take(35)}"
    }.toTypedArray()).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        font = ReaderPalette.interfaceFont
        background = ReaderPalette.paper
        foreground = ReaderPalette.ink
        selectionBackground = ReaderPalette.greenTint
        selectionForeground = ReaderPalette.green
        fixedCellHeight = 35
        accessibleContext.accessibleName = "批注列表"
    }
    val quote = annotationArea(2)
    val body = annotationArea(7)
    val excerpt = annotationSection("原文摘录", quote)
    fun showSelected() {
        val entry = entries.getOrNull(list.selectedIndex) ?: return
        excerpt.isVisible = entry.quote != null
        quote.text = entry.quote.orEmpty()
        body.text = entry.body
        quote.caretPosition = 0
        body.caretPosition = 0
    }
    list.addListSelectionListener { if (!it.valueIsAdjusting) showSelected() }
    list.selectedIndex = notes.indexOfFirst { it.id == initialId }.coerceAtLeast(0)
    list.ensureIndexIsVisible(list.selectedIndex)

    var result: AnnotationRequest? = null
    fun finish(action: AnnotationAction) {
        val note = notes.getOrNull(list.selectedIndex) ?: return
        result = AnnotationRequest(note, action)
        dialog.dispose()
    }
    dialog.contentPane.add(annotationPanel().apply {
        add(annotationScroll(list).apply { preferredSize = Dimension(195, 0) }, BorderLayout.WEST)
        add(annotationPanel().apply {
            add(excerpt, BorderLayout.NORTH)
            add(annotationSection("批注正文", body), BorderLayout.CENTER)
        }, BorderLayout.CENTER)
    }, BorderLayout.CENTER)
    val locate = annotationButton("回到原文", primary = true) { finish(AnnotationAction.LOCATE) }
    dialog.contentPane.add(annotationActions(
        annotationButton("关闭") { dialog.dispose() },
        annotationButton("删除") { finish(AnnotationAction.DELETE) },
        annotationButton("编辑") { finish(AnnotationAction.EDIT) }, locate), BorderLayout.SOUTH)
    dialog.rootPane.defaultButton = locate
    dialog.showCentered(owner, Dimension(700, 425), list)
    return result
}

private fun annotationDialog(owner: JFrame, title: String) = JDialog(owner, title, true).apply {
    defaultCloseOperation = WindowConstants.DISPOSE_ON_CLOSE
    contentPane = annotationPanel().apply {
        isOpaque = true
        background = ReaderPalette.paper
        border = EmptyBorder(18, 20, 18, 20)
        add(JLabel(title).apply {
            font = ReaderPalette.interfaceFont.deriveFont(Font.BOLD, 20f)
            foreground = ReaderPalette.ink
        }, BorderLayout.NORTH)
    }
    rootPane.registerKeyboardAction({ dispose() }, KeyStroke.getKeyStroke("ESCAPE"),
        JComponent.WHEN_IN_FOCUSED_WINDOW)
}

private fun JDialog.showCentered(owner: JFrame, size: Dimension, focus: JComponent) {
    contentPane.preferredSize = size
    pack()
    setLocationRelativeTo(owner)
    java.awt.EventQueue.invokeLater { focus.requestFocusInWindow() }
    isVisible = true
}

private fun annotationPanel() = JPanel(BorderLayout(12, 10)).apply { isOpaque = false }

private fun annotationArea(rowCount: Int) = JTextArea(rowCount, 24).apply {
    isEditable = false
    lineWrap = true
    wrapStyleWord = true
    font = ReaderPalette.interfaceFont.deriveFont(15f)
    background = ReaderPalette.background
    foreground = ReaderPalette.ink
    caretColor = ReaderPalette.green
    selectionColor = ReaderPalette.greenTint
    selectedTextColor = ReaderPalette.ink
    border = EmptyBorder(8, 11, 8, 11)
}

private fun annotationScroll(component: JComponent) = JScrollPane(component).apply {
    border = BorderFactory.createLineBorder(ReaderPalette.line)
    styleReaderScrollPane(this)
}

private fun annotationSection(label: String, area: JTextArea) = annotationPanel().apply {
    add(JLabel(label).apply {
        font = ReaderPalette.interfaceFont.deriveFont(Font.BOLD)
        foreground = ReaderPalette.green
        labelFor = area
    }, BorderLayout.NORTH)
    add(annotationScroll(area), BorderLayout.CENTER)
}

private fun annotationActions(vararg buttons: JButton) = JPanel(FlowLayout(FlowLayout.TRAILING, 7, 0)).apply {
    isOpaque = false
    buttons.forEach { add(it) }
}

private fun annotationButton(label: String, primary: Boolean = false, action: () -> Unit) = JButton(label).apply {
    font = ReaderPalette.interfaceFont
    foreground = if (primary) Color.WHITE else ReaderPalette.green
    background = if (primary) ReaderPalette.green else ReaderPalette.paper
    border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(ReaderPalette.line, 1, true),
        EmptyBorder(7, 13, 7, 13))
    isOpaque = true
    addActionListener { action() }
}
