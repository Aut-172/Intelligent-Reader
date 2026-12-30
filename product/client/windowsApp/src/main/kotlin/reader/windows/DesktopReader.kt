package reader.windows

import reader.windows.ai.DemoRag
import reader.windows.ai.CitationStatus
import reader.windows.ai.Evidence
import reader.windows.local.Block
import reader.windows.local.Document
import reader.windows.local.LocalLibrary
import reader.windows.local.Note
import reader.windows.local.OcrEngine
import reader.windows.local.Position
import reader.windows.local.SearchHit
import reader.windows.local.TesseractOcr
import reader.windows.semantic.SemanticSearch
import reader.windows.sync.NoteSyncInbox
import reader.windows.sync.configuredSyncRemote
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridLayout
import java.awt.Insets
import java.awt.Rectangle
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.nio.file.Path
import java.nio.file.Files
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.DefaultListCellRenderer
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.ImageIcon
import javax.swing.JLabel
import javax.swing.JLayeredPane
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.JTextPane
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.SwingWorker
import javax.swing.Timer
import javax.swing.border.EmptyBorder
import javax.swing.text.DefaultHighlighter
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants

internal object ReaderPalette {
    val background = Color(0xF8F4EC)
    val paper = Color(0xFFFDF8)
    val ink = Color(0x302E29)
    val muted = Color(0x5B594F)
    val green = Color(0x245E55)
    val greenTint = Color(0xE3EEE7)
    val line = Color(0xD4CCBD)
    val interfaceFont = Font(ReaderFonts.family, Font.PLAIN, 14)
    val readingFont = Font(ReaderFonts.family, Font.PLAIN, 19)
}

internal fun openDesktopReader(mode: DesktopLaunchMode = DesktopLaunchMode.LIBRARY) = SwingUtilities.invokeLater {
    try {
        DesktopReader(mode.database(), mode == DesktopLaunchMode.OFFLINE_DEMO).show()
    } catch (_: Exception) {
        showDesktopStartupError()
    }
}

private class DesktopReader(private val database: Path, private val offlineDemo: Boolean) {
    private val window = JFrame(if (offlineDemo) "Intelligent Reader — Offline demo" else "Intelligent Reader — Local workspace")
    private val list = JList<String>().apply { selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val content = JTextPane().apply { isEditable = false }
    private val annotationButton = JButton("添加批注")
    private val annotationTimer = Timer(150) { updateAnnotationAction() }.apply { isRepeats = false }
    private val annotationPainter = DefaultHighlighter.DefaultHighlightPainter(Color(0xF4E6BB))
    private val status = JLabel("Opening local library…")
    private val readingTitle = JLabel("阅读 · Reader")
    private val readingHint = JLabel("选择书架中的文档，开始阅读")
    private val shelfCount = JLabel("本地书籍")
    private val query = JTextField(18)
    private val searchAll = JCheckBox("All documents")
    private val buttons = mutableListOf<JButton>()
    private var documents = emptyList<Document>()
    private var loading = false
    private var selectingSearchHit = false
    private var displayedDocument: Document? = null
    private var displayedContent: ReaderContent? = null
    private var displayedPage: ReadingPage? = null
    private var displayedNotes = emptyList<Note>()
    private var displayedHighlights = emptyList<AnnotationHighlight>()
    private var readerRequest = 0
    private lateinit var savePositionButton: JButton
    private lateinit var resumeButton: JButton
    private lateinit var cancelDemoButton: JButton
    private var demoQuery: DemoQueryState? = null
    private var modelsSelected: Path? = null
    private var ocrSelected: OcrEngine? = null
    private var ocrSettings: Map<String, String>? = null

    fun show() {
        val bar = JPanel(BorderLayout()).apply { background = ReaderPalette.paper }
        val heading = JLabel("智能阅读器  /  Intelligent Reader").apply {
            font = ReaderPalette.interfaceFont.deriveFont(Font.BOLD, 19f)
            foreground = ReaderPalette.ink
            border = EmptyBorder(15, 24, 9, 24)
        }
        val navigation = JPanel(FlowLayout(FlowLayout.LEADING, 9, 7)).apply {
            background = ReaderPalette.paper
            border = EmptyBorder(0, 16, 3, 16)
        }
        val actions = JPanel(FlowLayout(FlowLayout.LEADING, 8, 6)).apply {
            background = ReaderPalette.paper
            border = EmptyBorder(0, 16, 0, 16)
        }
        val searchRow = JPanel(FlowLayout(FlowLayout.LEADING, 9, 7)).apply {
            background = ReaderPalette.paper
            border = EmptyBorder(0, 16, 4, 16)
        }
        bar.add(heading, BorderLayout.NORTH)
        bar.add(JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = ReaderPalette.paper
            add(navigation)
            add(searchRow)
        }, BorderLayout.CENTER)
        bar.add(JScrollPane(actions, JScrollPane.VERTICAL_SCROLLBAR_NEVER,
            JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED).apply {
            styleReaderScrollPane(this)
            border = BorderFactory.createMatteBorder(1, 0, 1, 0, ReaderPalette.line)
            preferredSize = Dimension(0, 59)
            horizontalScrollBar.unitIncrement = 24
        }, BorderLayout.SOUTH)
        fun button(label: String, panel: JPanel = navigation, action: () -> Unit): JButton {
            val control = JButton(label).apply { styleButton(this, label == "Search") }
            control.addActionListener { action() }
            buttons += control
            panel.add(control)
            return control
        }
        button("Import") { chooseImport() }
        if (offlineDemo && demoReadingSamples(System.getProperty("jpackage.app-path")).isNotEmpty()) {
            button("载入语义演示样例") { importDemoReadingSamples() }
        }
        if (offlineDemo && demoScanSample(System.getProperty("jpackage.app-path")) != null) {
            button("载入扫描演示样例") { importDemoScanSample() }
        }
        button("Refresh") { refresh() }
        button("Read document") { selected()?.let(::read) }
        button("重试解析 / OCR", actions) { retryParsing() }
        button("Outline", actions) { showOutline() }
        button("Preview PDF page", actions) { previewPdfPage() }
        button("扫描识别设置", actions) { configureOcr() }
        searchRow.add(JLabel("搜索 · Search").apply {
            font = ReaderPalette.interfaceFont
            foreground = ReaderPalette.muted
            labelFor = query
        })
        query.apply {
            font = ReaderPalette.interfaceFont
            background = ReaderPalette.background
            foreground = ReaderPalette.ink
            border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(ReaderPalette.line),
                EmptyBorder(7, 10, 7, 10))
            accessibleContext.accessibleDescription = "Search phrase for selected or all documents"
        }
        searchRow.add(query)
        searchAll.apply {
            font = ReaderPalette.interfaceFont
            background = ReaderPalette.paper
            foreground = ReaderPalette.ink
            styleReaderCheckBox(this)
        }
        searchRow.add(searchAll)
        button("Search", searchRow) {
            val phrase = query.text
            val scope = if (searchAll.isSelected) null else selected()?.id
            load { library -> library.search(phrase, scope) }.then { hits ->
                showSearchResults(hits, phrase)
            }
        }
        button("语义检索", searchRow) { searchSemantically() }
        query.addActionListener { buttons.firstOrNull { it.text == "Search" }?.doClick() }
        savePositionButton = JButton("Save position").also { control ->
            styleButton(control)
            buttons += control
            actions.add(control)
            control.addActionListener {
                val document = displayedDocument ?: return@addActionListener
                val ordinal = displayedContent?.ordinalAt(content.caretPosition) ?: run {
                    status.text = "Click the reading text before saving a position."
                    return@addActionListener
                }
                load { library -> library.savePosition(document.id, document.version, ordinal) }.then {
                    if (selected() == document && displayedDocument == document) {
                        displayedContent = displayedContent?.copy(position = Position(document.version, ordinal, false))
                        status.text = "Reading position saved."
                    }
                }
            }
        }
        resumeButton = JButton("Resume").also { control ->
            styleButton(control)
            buttons += control
            actions.add(control)
            control.addActionListener {
                displayedContent?.resumeOffset(displayedDocument?.version)?.let { content.caretPosition = it }
            }
        }
        val decreaseText = button("A−", actions) { changeReadingSize(-1) }
        val increaseText = button("A+", actions) { changeReadingSize(1) }
        listOf(decreaseText to "Decrease reading text size", increaseText to "Increase reading text size")
            .forEach { (control, name) ->
                control.accessibleContext.accessibleName = name
                control.toolTipText = name
            }
        annotationButton.apply {
            styleButton(this, true)
            isVisible = false
            isFocusable = false
            toolTipText = "为选中文字添加批注（Ctrl+Shift+M）"
            addActionListener { addAnnotation() }
        }
        window.layeredPane.add(annotationButton, JLayeredPane.POPUP_LAYER, 0)
        content.addCaretListener {
            annotationButton.isVisible = false
            annotationTimer.restart()
        }
        content.addFocusListener(object : FocusAdapter() {
            override fun focusGained(event: FocusEvent) { annotationTimer.restart() }
            override fun focusLost(event: FocusEvent) { annotationButton.isVisible = false }
        })
        content.inputMap.put(javax.swing.KeyStroke.getKeyStroke("ctrl shift M"), "annotate-selection")
        content.actionMap.put("annotate-selection", object : javax.swing.AbstractAction() {
            override fun actionPerformed(event: java.awt.event.ActionEvent) { addAnnotation() }
        })
        button("批注") { showAnnotations() }
        content.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(event: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(event) || event.clickCount != 1 ||
                    content.selectionStart != content.selectionEnd || displayedHighlights.isEmpty()) return
                val offset = content.viewToModel2D(event.point)
                val caret = content.modelToView2D(offset) ?: return
                val next = if (event.x < caret.x) offset - 1 else offset
                val start = content.modelToView2D(next.coerceAtLeast(0)) ?: return
                val limit = content.modelToView2D((next + 1).coerceAtMost(content.document.length)) ?: return
                if (next < 0 || event.y < start.y || event.y >= start.maxY || event.x < start.x ||
                    (start.y == limit.y && event.x >= limit.x) ||
                    (start.y != limit.y && event.x >= start.x + content.getFontMetrics(content.font).height)) return
                displayedHighlights.firstOrNull { next in it.range }?.let { showAnnotations(it.note.id) }
            }
        })
        if (!offlineDemo) {
            if (System.getenv("READER_ALLOW_SYNC") == "true") {
                button("Note inbox (lab)", actions) { showNoteInbox() }
            }
            button("Demo ask", actions) { selected()?.let(::askDemo) }
            cancelDemoButton = JButton("Cancel demo query").also { control ->
                styleButton(control)
                control.isEnabled = false
                control.addActionListener { cancelDemoQuery() }
                actions.add(control)
            }
        }
        button("Replace version", actions) { selected()?.let(::chooseImport) }
        button("Export notes", actions) exportNotes@{
            val document = selected() ?: return@exportNotes
            val picker = JFileChooser().apply {
                dialogTitle = "Export notes for ${document.title}"
                selectedFile = java.io.File("reading-notes.md")
            }
            if (picker.showSaveDialog(window) == JFileChooser.APPROVE_OPTION) {
                val destination = picker.selectedFile.toPath()
                load { library -> exportNotes(library.notes(document.id), destination) }.then {
                    status.text = "Exported notes to $destination"
                }
            }
        }
        list.apply {
            font = ReaderPalette.interfaceFont
            background = ReaderPalette.paper
            foreground = ReaderPalette.ink
            fixedCellHeight = 57
            border = EmptyBorder(6, 8, 6, 8)
            cellRenderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(source: JList<*>?, value: Any?, index: Int,
                                                          selected: Boolean, focus: Boolean): java.awt.Component {
                    super.getListCellRendererComponent(source, value, index, selected, focus)
                    text = "<html><b>${escapeHtml(documents.getOrNull(index)?.title ?: value.toString())}</b><br>" +
                        "<span style='font-size:11px'>${escapeHtml(documents.getOrNull(index)?.status ?: "")}</span></html>"
                    background = if (selected) ReaderPalette.greenTint else ReaderPalette.paper
                    foreground = if (selected) ReaderPalette.green else ReaderPalette.ink
                    border = EmptyBorder(8, 12, 8, 8)
                    return this
                }
            }
            accessibleContext.accessibleName = "Local document shelf"
        }
        list.addListSelectionListener { event ->
            if (!event.valueIsAdjusting && !selectingSearchHit) {
                clearReader("Select a document to read.")
                if (!loading) selected()?.let(::read)
            }
        }
        updateReaderActions()
        window.defaultCloseOperation = JFrame.DISPOSE_ON_CLOSE
        window.contentPane.background = ReaderPalette.background
        window.contentPane.add(bar, BorderLayout.NORTH)
        val shelf = JPanel(BorderLayout()).apply {
            background = ReaderPalette.paper
            border = BorderFactory.createMatteBorder(0, 0, 0, 1, ReaderPalette.line)
            add(JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                background = ReaderPalette.paper
                border = EmptyBorder(20, 20, 12, 14)
                add(JLabel("我的书架").apply {
                    font = ReaderPalette.interfaceFont.deriveFont(Font.BOLD, 17f)
                    foreground = ReaderPalette.ink
                    alignmentX = 0f
                })
                add(shelfCount.apply {
                    font = ReaderPalette.interfaceFont.deriveFont(12f)
                    foreground = ReaderPalette.muted
                    alignmentX = 0f
                })
            }, BorderLayout.NORTH)
            add(JScrollPane(list).apply { styleReaderScrollPane(this); border = null }, BorderLayout.CENTER)
        }
        val page = JPanel(BorderLayout()).apply {
            background = ReaderPalette.paper
            border = BorderFactory.createLineBorder(ReaderPalette.line)
            add(JPanel(BorderLayout()).apply {
                background = ReaderPalette.paper
                add(JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                background = ReaderPalette.paper
                border = EmptyBorder(25, 34, 15, 34)
                add(readingTitle.apply {
                    font = ReaderPalette.interfaceFont.deriveFont(Font.BOLD, 20f)
                    foreground = ReaderPalette.ink
                    alignmentX = 0f
                })
                add(readingHint.apply {
                    font = ReaderPalette.interfaceFont.deriveFont(12f)
                    foreground = ReaderPalette.muted
                    alignmentX = 0f
                })
                }, BorderLayout.CENTER)
            }, BorderLayout.NORTH)
            content.apply {
                font = ReaderPalette.readingFont
                foreground = ReaderPalette.ink
                background = ReaderPalette.paper
                caretColor = ReaderPalette.green
                selectionColor = ReaderPalette.greenTint
                selectedTextColor = ReaderPalette.ink
                margin = Insets(16, 34, 34, 34)
                accessibleContext.accessibleName = "Document reading text"
                editorKit = javax.swing.text.StyledEditorKit()
            }
            add(JScrollPane(content).apply {
                styleReaderScrollPane(this)
                border = null
                viewport.background = ReaderPalette.paper
                viewport.addChangeListener { if (annotationButton.isVisible) updateAnnotationAction() }
                verticalScrollBar.unitIncrement = 22
            }, BorderLayout.CENTER)
        }
        val readingArea = JPanel(BorderLayout()).apply {
            background = ReaderPalette.background
            border = EmptyBorder(20, 32, 20, 32)
            add(page, BorderLayout.CENTER)
            addComponentListener(object : ComponentAdapter() {
                override fun componentResized(event: ComponentEvent) {
                    val side = maxOf(24, (width - 820) / 2)
                    border = EmptyBorder(20, side, 20, side)
                }
            })
        }
        window.contentPane.add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, shelf, readingArea).apply {
            border = null
            dividerSize = 5
            dividerLocation = 245
            resizeWeight = 0.0
        }, BorderLayout.CENTER)
        status.apply {
            font = ReaderPalette.interfaceFont.deriveFont(12f)
            foreground = ReaderPalette.muted
            background = ReaderPalette.paper
            isOpaque = true
            border = EmptyBorder(8, 24, 8, 24)
            accessibleContext.accessibleName = "Local workspace status"
        }
        window.contentPane.add(status, BorderLayout.SOUTH)
        window.minimumSize = Dimension(840, 550)
        window.size = Dimension(1160, 760)
        window.setLocationByPlatform(true)
        window.isVisible = true
        refresh()
    }

    private fun selected() = documents.getOrNull(list.selectedIndex)

    private fun updateAnnotationAction() {
        annotationButton.isVisible = false
        if (loading || !content.hasFocus() || displayedDocument != selected() ||
            displayedPage?.selection(content.selectionStart, content.selectionEnd) == null) return
        val viewport = content.visibleRect
        val caret = content.modelToView2D(content.caret.dot)?.bounds ?: return
        if (!caret.intersects(viewport) && !viewport.contains(caret.location)) return
        val size = annotationButton.preferredSize
        if (viewport.width < size.width || viewport.height < size.height) return
        val x = caret.x.coerceIn(viewport.x, viewport.x + viewport.width - size.width)
        val below = caret.y + caret.height + 6
        val y = (if (below + size.height <= viewport.y + viewport.height) below else caret.y - size.height - 6)
            .coerceIn(viewport.y, viewport.y + viewport.height - size.height)
        annotationButton.bounds = SwingUtilities.convertRectangle(content, Rectangle(x, y, size.width, size.height),
            window.layeredPane)
        annotationButton.isVisible = true
    }

    private fun addAnnotation() {
        if (loading) return
        val document = displayedDocument?.takeIf { it == selected() } ?: return
        val selection = displayedPage?.selection(content.selectionStart, content.selectionEnd) ?: return
        val note = editAnnotationDialog(window, selection.quote) ?: return
        val saved = annotationText(selection, note)
        if (saved.length > 8_000) { status.text = "Annotation is too long."; return }
        load { library -> library.saveNote(document.id, document.version, selection.ordinal, saved) }
            .then { note -> if (selected() == document) read(document, selection.ordinal, note = note) }
    }

    private fun changeReadingSize(delta: Int) {
        val document = content.styledDocument
        var offset = 0
        while (offset < document.length) {
            val element = document.getCharacterElement(offset)
            val size = StyleConstants.getFontSize(element.attributes)
            val next = minOf(element.endOffset, document.length)
            val attributes = SimpleAttributeSet().apply { StyleConstants.setFontSize(this, (size + delta).coerceIn(14, 30)) }
            document.setCharacterAttributes(offset, next - offset, attributes, false)
            offset = next
        }
    }

    private fun styleButton(control: JButton, primary: Boolean = false) {
        control.font = ReaderPalette.interfaceFont
        control.isFocusPainted = true
        control.background = if (primary) ReaderPalette.green else ReaderPalette.paper
        control.foreground = if (primary) Color.WHITE else ReaderPalette.green
        control.border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(ReaderPalette.line),
            EmptyBorder(7, 11, 7, 11))
        control.isOpaque = true
    }

    private fun escapeHtml(text: String) = text.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;")

    private fun previewPdfPage() {
        val document = selected() ?: return
        val currentPage = displayedContent?.takeIf { displayedDocument == document }
            ?.let { it.pageAt(content.caretPosition) }
        val page = JOptionPane.showInputDialog(window, "PDF page number (1–500):", currentPage ?: 1)
            ?.toString()?.toIntOrNull() ?: return
        previewPdfPage(document, page)
    }

    private fun previewPdfPage(document: Document, page: Int) {
        if (page !in 1..500) {
            status.text = "PDF_PAGE_OUT_OF_RANGE"
            return
        }
        load { library -> library.pdfPage(document.id, document.version, page) }.then { image ->
            try {
                if (selected() == document && window.isDisplayable) {
                    val label = JLabel(ImageIcon(image))
                    val panel = JPanel(BorderLayout()).apply {
                        add(JLabel("Original local PDF · page $page · page only; no coordinate highlight"), BorderLayout.NORTH)
                        add(JScrollPane(label).apply { styleReaderScrollPane(this); preferredSize = Dimension(850, 650) },
                            BorderLayout.CENTER)
                    }
                    try {
                        JOptionPane.showMessageDialog(window, panel, "PDF page preview", JOptionPane.PLAIN_MESSAGE)
                    } finally {
                        label.icon = null
                    }
                }
            } finally {
                image.flush()
            }
        }
    }

    private fun retryParsing() {
        val document = displayedDocument?.takeIf { it == selected() } ?: run {
            status.text = "Open a document to check whether it can be retried."
            return
        }
        if (displayedContent?.anchors?.isNotEmpty() != false ||
            (document.status != "FAILED" && document.degradation != "OCR_REQUIRED")) {
            status.text = "Retry is available only for failed or OCR-required documents with no indexed text."
            return
        }
        val needsOcr = document.degradation == "OCR_REQUIRED"
        if (needsOcr && !(ocrSelected ?: TesseractOcr.fromEnvironment()).available && !configureOcr()) return
        if (JOptionPane.showConfirmDialog(window,
                if (needsOcr) "使用已配置的引擎识别本地副本？不会修改原 PDF。"
                else "从本地副本重试解析？不会替换已有索引内容。",
                "重试解析 / OCR", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return
        load { library ->
            library.retryUnindexed(document.id, document.version)
            processPending(library)
            library.documents()
        }.then { results -> showDocuments(results) }
    }

    private fun showOutline() {
        val document = displayedDocument?.takeIf { it == selected() }
        val outline = displayedContent?.outline
        if (document == null || outline == null) {
            status.text = "Open a document to view its outline."
            return
        }
        if (outline.entries.isEmpty()) {
            status.text = "No Markdown sections or indexed PDF pages in this document."
            return
        }
        val choices = outline.entries.map { it.copy(label = it.label.replace(Regex(" · block [0-9]+$"), "")) }.toTypedArray()
        val prompt = if (outline.truncated) "Select an entry (first ${choices.size} shown):" else "Select an entry to open its text:"
        val choice = JOptionPane.showInputDialog(window, prompt, "Document outline", JOptionPane.PLAIN_MESSAGE,
            null, choices, choices.first()) as? OutlineEntry ?: return
        if (selected() == document) read(document, choice.ordinal)
    }

    private fun askDemo(document: Document) {
        if (loading) return
        if (System.getenv("READER_ALLOW_DEMO_AI") != "true") {
            status.text = "Demo AI is disabled."
            return
        }
        val fields = JPanel(GridLayout(0, 1))
        val phraseInput = JTextField(query.text, 32)
        val questionInput = JTextField(32)
        val acrossBooks = JCheckBox("Search across the bookshelf", searchAll.isSelected).apply {
            font = ReaderPalette.interfaceFont
            styleReaderCheckBox(this)
        }
        fields.add(JLabel("Search phrase for selecting evidence"))
        fields.add(phraseInput)
        fields.add(acrossBooks)
        fields.add(JLabel("Question (demo only)"))
        fields.add(questionInput)
        if (JOptionPane.showConfirmDialog(window, fields, "Prepare demo question", JOptionPane.OK_CANCEL_OPTION) !=
            JOptionPane.OK_OPTION) return
        val phrase = phraseInput.text.trim()
        val question = questionInput.text.trim()
        val allBooks = acrossBooks.isSelected
        if (phrase.length !in 1..200 || question.length !in 1..600) {
            status.text = "Enter a search phrase (1–200) and a question (1–600)."
            return
        }
        demoQuery = null
        cancelDemoButton.isEnabled = false
        load { library ->
            var queryId: String? = null
            val titles = library.documents().associate { it.id to it.title }
            val rag = DemoRag(library, demoGateway(loopbackOnly = true))
            val accepted: (String) -> Unit = { id ->
                    queryId = id
                    SwingUtilities.invokeLater {
                        if (window.isDisplayable) {
                            demoQuery = DemoQueryState(id)
                            cancelDemoButton.isEnabled = true
                            status.text = "Demo query accepted: $id"
                        }
                    }
            }
            val approve: (List<Evidence>) -> Boolean = { excerpts ->
                var approved = false
                val preview = excerpts.joinToString("\n\n") { "${titles[it.documentId] ?: "Local source"}:\n${it.text}" }
                SwingUtilities.invokeAndWait {
                    if (window.isDisplayable) approved = JOptionPane.showConfirmDialog(window,
                        demoText("Send once to the local mock gateway? Titles shown below stay on this device.\n\nQuestion:\n$question\n\n$preview"),
                        "Confirm evidence transfer", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) == JOptionPane.YES_OPTION
                }
                approved
            }
            val answer = if (allBooks) rag.askAcross(phrase, question, accepted, approve)
                else rag.ask(document.id, phrase, question, accepted) { it.belongsTo(document) && approve(listOf(it)) }
            answer to queryId
        }.then(onFailure = { failure ->
            val active = demoQuery
            active?.finish()
            cancelDemoButton.isEnabled = false
            status.text = when {
                active?.cancelStatus == "cancelled" || failure.message == "AI_QUERY_CANCELLED" ->
                    "Demo query cancelled: ${active?.id.orEmpty()}"
                active?.cancelPending == true -> "Demo query ended; cancel confirmation pending: ${active.id}"
                active?.cancellationUnconfirmed == true -> "Demo query ended; cancellation unconfirmed: ${active.id}"
                else -> "Demo query failed: ${failure.message ?: "unknown error"}"
            }
        }) { (answer, id) ->
            demoQuery?.finish()
            cancelDemoButton.isEnabled = false
            if (answer == null) {
                status.text = "Nothing sent: no matching evidence for this version, or consent not granted."
            } else if (window.isDisplayable) {
                val text = buildString {
                    appendLine(answer.text)
                    appendLine("\nCitations checked on this device:")
                    if (answer.citations.isEmpty()) appendLine("No citations returned.")
                    answer.citations.forEach { citation ->
                        val anchor = citation.evidence?.let { evidence -> documents.find { it.id == evidence.documentId }?.title }
                        appendLine("${citation.status}${anchor?.let { " · $it" }.orEmpty()}")
                    }
                    appendLine("\nQuery ID: $id")
                }
                status.text = "Demo query completed: $id"
                val sources = answer.citations.mapNotNull { citation ->
                    val evidence = citation.evidence?.takeIf { citation.status == CitationStatus.VERIFIED }
                        ?: return@mapNotNull null
                    val source = documents.find { evidence.belongsTo(it) } ?: return@mapNotNull null
                    CitationChoice(source, evidence)
                }.toTypedArray()
                if (sources.isEmpty()) {
                    JOptionPane.showMessageDialog(window, demoText(text), "Demo answer", JOptionPane.PLAIN_MESSAGE)
                } else {
                    val actions = arrayOf("Open source…", "Close")
                    val choice = JOptionPane.showOptionDialog(window, demoText(text), "Demo answer",
                        JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, actions, actions[1])
                    if (choice == 0) {
                        val source = if (sources.size == 1) sources[0] else JOptionPane.showInputDialog(window,
                            "Choose a locally verified source", "Open source", JOptionPane.PLAIN_MESSAGE,
                            null, sources, sources[0]) as? CitationChoice
                        source?.let(::openCitation)
                    }
                }
            }
        }
    }

    private fun openCitation(choice: CitationChoice) {
        val index = documents.indexOf(choice.document)
        if (index < 0) return
        selectingSearchHit = true
        try {
            list.selectedIndex = index
            list.ensureIndexIsVisible(index)
        } finally {
            selectingSearchHit = false
        }
        read(choice.document, choice.evidence.ordinal, choice.evidence)
    }

    private data class CitationChoice(val document: Document, val evidence: Evidence) {
        override fun toString(): String = document.title
    }

    private fun cancelDemoQuery() {
        val active = demoQuery ?: return
        if (!active.requestCancel()) return
        cancelDemoButton.isEnabled = false
        status.text = "Requesting cancellation: ${active.id}"
        object : SwingWorker<String, Nothing>() {
            override fun doInBackground(): String = demoGateway(loopbackOnly = true).cancel(active.id)

            override fun done() {
                val result = runCatching { get() }
                result.onSuccess(active::confirmCancel).onFailure { active.cancelUnconfirmed() }
                if (!window.isDisplayable || demoQuery !== active) return
                result.onSuccess { outcome ->
                    status.text = when (outcome) {
                        "cancelled" -> "Demo query cancelled: ${active.id}"
                        "completed" -> "Demo query already completed; cancellation did not take effect: ${active.id}"
                        else -> "Demo query already failed; cancellation did not take effect: ${active.id}"
                    }
                }.onFailure { failure ->
                    status.text = "Cancellation unconfirmed for ${active.id}: ${failure.cause?.message ?: failure.message}"
                }
                cancelDemoButton.isEnabled = demoQuery === active && active.canCancel
            }
        }.execute()
    }

    private fun demoText(text: String) = JScrollPane(JTextArea(text, 12, 56).apply {
        isEditable = false
        lineWrap = true
        wrapStyleWord = true
        caretPosition = 0
    })

    private fun showAnnotations(initialId: String? = null) {
        if (loading) return
        val document = displayedDocument?.takeIf { it == selected() } ?: run {
            status.text = "请先打开文档。"
            return
        }
        if (displayedNotes.isEmpty()) {
            status.text = "还没有批注。选中正文即可添加。"
            return
        }
        val request = browseAnnotations(window, displayedNotes, initialId) ?: return
        val note = request.note
        when (request.action) {
            AnnotationAction.LOCATE -> read(document, note.ordinal, note = note)
            AnnotationAction.EDIT -> {
                val entry = presentAnnotation(note.text)
                val body = editAnnotationDialog(window, entry.quote, entry.body) ?: return
                val text = entry.withBody(body)
                if (text.length > 8_000) { status.text = "批注过长。"; return }
                load { library -> library.editNote(document.id, note, text) }
                    .then { updated -> if (selected() == document) read(document, updated.ordinal, note = updated) }
            }
            AnnotationAction.DELETE -> {
                if (JOptionPane.showConfirmDialog(window, "永久删除这条本地批注？", "删除批注",
                        JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.YES_OPTION) return
                load { library -> library.deleteNote(document.id, note) }
                    .then { if (selected() == document) read(document, note.ordinal) }
            }
        }
    }

    private fun chooseImport(replace: Document? = null) {
        val path = chooseReaderImport(window, if (replace == null) "导入本地文档" else "替换文档版本") ?: return
        if (replace != null && JOptionPane.showConfirmDialog(window,
                "Use ${path.fileName} as the current version of ${replace.title}?\n" +
                    "Notes and reading positions stay linked to their original version.",
                "Replace document version", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return
        importDocument(path, replace)
    }

    private fun importDocument(path: Path, replace: Document? = null) {
        load { library ->
            val imported = library.import(path, replace?.id, replace?.version)
            processPending(library)
            imported.id to library.documents()
        }.then { (importedId, results) -> showDocuments(results, importedId) }
    }

    private fun importDemoScanSample() {
        if (!offlineDemo) return
        val sample = demoScanSample(System.getProperty("jpackage.app-path"))
        if (sample == null) {
            status.text = "缺少扫描演示样例，请完整解压便携包。"
            return
        }
        importDocument(sample)
    }

    private fun importDemoReadingSamples() {
        if (!offlineDemo) return
        val samples = demoReadingSamples(System.getProperty("jpackage.app-path"))
        if (samples.isEmpty()) {
            status.text = "缺少演示样例，请完整解压便携包。"
            return
        }
        load { library ->
            val imported = samples.map { library.import(it) }
            processPending(library)
            imported.first().id to library.documents()
        }.then { (firstId, results) ->
            searchAll.isSelected = true
            showDocuments(results, firstId)
        }
    }

    private fun showSearchResults(hits: List<SearchHit>, phrase: String) {
        if (hits.isEmpty()) {
            status.text = "No matching text."
            return
        }
        val choices = hits.map { hit ->
            SearchChoice(hit, documents.firstOrNull { it.id == hit.documentId }?.title ?: "Unlisted document",
                searchPreview(hit.block.text, phrase))
        }.toTypedArray()
        val results = JList(choices).apply {
            selectionMode = ListSelectionModel.SINGLE_SELECTION
            selectedIndex = 0
            font = ReaderPalette.interfaceFont
            background = ReaderPalette.paper
            foreground = ReaderPalette.ink
            selectionBackground = ReaderPalette.greenTint
            selectionForeground = ReaderPalette.green
            fixedCellHeight = 54
            accessibleContext.accessibleName = "Search results in local documents"
            cellRenderer = object : DefaultListCellRenderer() {
                override fun getListCellRendererComponent(source: JList<*>?, value: Any?, index: Int,
                                                          selected: Boolean, focus: Boolean): java.awt.Component {
                    super.getListCellRendererComponent(source, value, index, selected, focus)
                    val result = value as SearchChoice
                    val pageLabel = result.hit.block.page?.let { " · 第 $it 页" }.orEmpty()
                    text = "<html><b>${escapeHtml(result.title)}$pageLabel</b><br>" +
                        "${escapeHtml(result.snippet)}</html>"
                    background = if (selected) ReaderPalette.greenTint else ReaderPalette.paper
                    foreground = if (selected) ReaderPalette.green else ReaderPalette.ink
                    border = EmptyBorder(7, 12, 7, 12)
                    return this
                }
            }
        }
        val previewOriginal = JCheckBox("同时打开 PDF 原页").apply {
            styleReaderCheckBox(this)
            toolTipText = "从本地只读副本预览命中页；不会改写原文件。"
        }
        fun updatePreviewOption() {
            previewOriginal.isEnabled = results.selectedValue?.hit?.block?.page?.let { it in 1..500 } == true
            if (!previewOriginal.isEnabled) previewOriginal.isSelected = false
        }
        updatePreviewOption()
        results.addListSelectionListener { if (!it.valueIsAdjusting) updatePreviewOption() }
        val panel = JPanel(BorderLayout(0, 10)).apply {
            background = ReaderPalette.paper
            add(JLabel("搜索结果 · Search results (${choices.size})").apply {
                font = ReaderPalette.interfaceFont.deriveFont(Font.BOLD, 17f)
                foreground = ReaderPalette.ink
            }, BorderLayout.NORTH)
            add(JScrollPane(results).apply { styleReaderScrollPane(this); preferredSize = Dimension(560, 300) }, BorderLayout.CENTER)
            add(previewOriginal, BorderLayout.SOUTH)
        }
        if (JOptionPane.showConfirmDialog(window, panel, "Search results", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return
        val choice = results.selectedValue ?: return
        val hit = choice.hit
        val index = documents.indexOfFirst { it.id == hit.documentId && it.version == hit.version }
        if (index < 0) {
            status.text = "Document changed. Refresh and search again."
            return
        }
        selectingSearchHit = true
        try {
            list.selectedIndex = index
            list.ensureIndexIsVisible(index)
        } finally {
            selectingSearchHit = false
        }
        val previewPage = hit.block.page?.takeIf { previewOriginal.isSelected && it in 1..500 }
        read(documents[index], hit.block.ordinal, searchPhrase = phrase, previewPage = previewPage)
    }

    private fun read(document: Document, targetOrdinal: Int? = null, evidence: Evidence? = null,
                     searchPhrase: String? = null, note: Note? = null, previewPage: Int? = null) {
        clearReader("Loading document…")
        val request = readerRequest
        load { library ->
            fun verifyVersion() {
                require(library.documents().any { it.id == document.id && it.version == document.version }) {
                    "DOCUMENT_VERSION_CHANGED_REFRESH"
                }
            }
            verifyVersion()
            val blocks = library.blocks(document.id)
            val notes = library.notes(document.id).filter { !it.stale && it.version == document.version }
            val position = library.position(document.id)
            verifyVersion()
            if (note != null) library.requireCurrentNote(document.id, document.version, note)
            val page = renderReadingPage(document, blocks, position, ReaderPalette.ink, ReaderPalette.green,
                ReaderPalette.muted, ReaderPalette.paper)
            val rendered = page.content
            require(note == null || rendered.offsetAt(note.ordinal) != null) { "NOTE_CHANGED_REFRESH" }
            val excerpt = evidence?.takeIf { it.belongsTo(document) }?.let(page::excerptRange)
            require(evidence == null || excerpt != null) {
                "CITATION_CHANGED_REFRESH"
            }
            val match = if (targetOrdinal != null && searchPhrase != null) rendered.searchRange(targetOrdinal, searchPhrase) else null
            val highlights = notes.mapNotNull { entry -> page.annotationRange(entry)?.let { AnnotationHighlight(entry, it) } }
            DisplayedReading(page, excerpt ?: match ?: note?.let(page::annotationRange), notes, highlights)
        }.then { (page, selection, notes, highlights) ->
            if (readerRequest == request && selected() == document) {
                val rendered = page.content
                displayedDocument = document
                displayedContent = rendered
                displayedPage = page
                displayedNotes = notes
                displayedHighlights = highlights
                readingTitle.text = document.title
                readingHint.text = "${documentStatusLabel(document, rendered.anchors.isNotEmpty())}  ·  本地阅读" +
                    if (notes.isEmpty()) "" else "  ·  ${notes.size} 条批注"
                content.styledDocument = page.styled
                content.highlighter.removeAllHighlights()
                highlights.forEach { content.highlighter.addHighlight(it.range.first, it.range.last + 1, annotationPainter) }
                val targetOffset = targetOrdinal?.let(rendered::offsetAt)
                content.caretPosition = targetOffset ?: 0
                selection?.let { range ->
                    content.select(range.first, range.last + 1)
                    content.requestFocusInWindow()
                }
                status.text = when {
                    selection != null && evidence != null -> "Opened verified excerpt."
                    selection != null && note != null -> "已定位到批注选区。"
                    selection != null -> "Opened search match."
                    searchPhrase != null && targetOffset != null ->
                        "Opened result; match not highlighted (index text normalization)."
                    targetOffset != null -> "Opened reading location."
                    targetOrdinal != null -> "Reading location is no longer available."
                    rendered.position?.let { it.stale || it.version != document.version } == true ->
                        "Saved reading position belongs to an older version."
                    rendered.resumeOffset(document.version) != null -> "Select Resume to return to your saved position."
                    document.degradation == "OCR_REQUIRED" && rendered.anchors.isEmpty() ->
                        "扫描件暂无可读文字。点击「重试解析 / OCR」配置并识别本地副本。"
                    else -> "Local workspace"
                }
                if (previewPage != null && targetOffset != null) previewPdfPage(document, previewPage)
            }
        }
    }

    private fun clearReader(message: String) {
        readerRequest++
        displayedDocument = null
        displayedContent = null
        displayedPage = null
        displayedNotes = emptyList()
        displayedHighlights = emptyList()
        readingTitle.text = "阅读 · Reader"
        readingHint.text = "选择书架中的文档，开始阅读"
        content.text = message
        updateAnnotationAction()
        if (::savePositionButton.isInitialized) updateReaderActions()
    }

    private fun updateReaderActions() {
        savePositionButton.isEnabled = !loading && displayedContent?.anchors?.isNotEmpty() == true
        resumeButton.isEnabled = !loading && displayedContent?.resumeOffset(displayedDocument?.version) != null
        updateAnnotationAction()
    }

    private fun refresh() = load { library ->
        processPending(library)
        library.documents()
    }.then { results -> showDocuments(results) }

    private fun processPending(library: LocalLibrary) {
        val engine = ocrSelected ?: TesseractOcr.fromEnvironment()
        while (library.processNext(engine)) Unit
    }

    private fun configureOcr(): Boolean {
        val settings = ocrSettings ?: System.getenv()
        val executable = JTextField(settings["READER_OCR_TESSERACT"].orEmpty(), 36)
        val data = JTextField(settings["READER_OCR_TESSDATA"].orEmpty(), 36)
        val language = JTextField(settings["READER_OCR_LANG"] ?: "eng", 36)
        fun pathRow(field: JTextField, directories: Boolean) = JPanel(BorderLayout(6, 0)).apply {
            add(field, BorderLayout.CENTER)
            add(JButton("浏览…").apply {
                addActionListener {
                    if (directories) {
                        val picker = JFileChooser().apply { fileSelectionMode = JFileChooser.DIRECTORIES_ONLY }
                        if (picker.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) field.text = picker.selectedFile.absolutePath
                    } else {
                        chooseReaderImport(window, "选择可信本机 OCR 程序")?.let { field.text = it.toString() }
                    }
                }
            }, BorderLayout.EAST)
        }
        val form = JPanel(GridLayout(0, 1, 0, 4)).apply {
            add(JLabel("仅选择已信任的本机 OCR 引擎；路径只在此会话使用。"))
            add(JLabel("Tesseract 程序"))
            add(pathRow(executable, false))
            add(JLabel("语言模型目录（tessdata）"))
            add(pathRow(data, true))
            add(JLabel("语言，例如 eng 或 chi_sim+eng"))
            add(language)
        }
        if (JOptionPane.showConfirmDialog(window, form, "扫描识别设置", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) {
            return false
        }
        val candidate = mapOf(
            "READER_OCR_TESSERACT" to executable.text.trim(),
            "READER_OCR_TESSDATA" to data.text.trim(),
            "READER_OCR_LANG" to language.text.trim()
        )
        val engine = TesseractOcr.fromEnvironment(candidate)
        if (!engine.available) {
            status.text = "OCR 设置未保存：请检查程序、语言模型目录和语言。"
            return false
        }
        ocrSelected = engine
        ocrSettings = candidate
        status.text = "本机 OCR 已就绪；可导入扫描 PDF，或重试尚无索引的文档。"
        return true
    }

    private fun showDocuments(results: List<Document>, preferredId: String? = null) {
        val previous = selected()?.id
        documents = results
        shelfCount.text = "${results.size} 本书 · 本地保存"
        list.setListData(results.map { "${it.title} (${documentStatusLabel(it)})" }.toTypedArray())
        val index = documentSelectionIndex(results, preferredId, previous)
        if (results.isNotEmpty()) list.selectedIndex = index else clearReader("Import a TXT, Markdown, or PDF file to start.")
    }

    private fun searchSemantically() {
        val phrase = query.text.trim()
        if (phrase.isEmpty() || phrase.length > 256) {
            status.text = "请输入 1–256 字的语义检索问题。"
            return
        }
        val scope = if (searchAll.isSelected) null else selected()?.id ?: run {
            status.text = "请先选择当前文档，或启用跨文档检索。"
            return
        }
        val model = modelsSelected ?: semanticModelFolder() ?: return
        val index = database.resolveSibling("${database.fileName}.semantic.db")
        load {
            SemanticSearch.open(database, model, index).use { service ->
                service.indexCurrent(scope)
                service.search(phrase, scope).map { SearchHit(it.documentId, it.version, it.block) }
            }
        }.then(onFailure = {
            modelsSelected = null
            status.text = "语义检索失败。请确认模型文件完整，并先导入可索引的文档。"
        }) { hits ->
            modelsSelected = model
            status.text = "本机语义检索：${hits.size} 条结果，未发送文档或查询。"
            showSearchResults(hits, phrase)
        }
    }

    private fun semanticModelFolder(): Path? {
        val packaged = System.getProperty("jpackage.app-path")?.let { Path.of(it).parent }
            ?.resolve("app/semantic-model")
        if (packaged != null && Files.isDirectory(packaged)) return packaged
        val picker = JFileChooser().apply {
            dialogTitle = "选择本机语义模型文件夹"
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        }
        return if (picker.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) picker.selectedFile.toPath() else null
    }

    private fun showNoteInbox() {
        val choices = arrayOf("View saved conflicts", "Pull one page and view", "Cancel")
        val choice = JOptionPane.showOptionDialog(window,
            "The sync lab uses the configured local gateway. It does not send notes or change your library.",
            "Note inbox (lab)", JOptionPane.DEFAULT_OPTION, JOptionPane.INFORMATION_MESSAGE, null, choices, choices[0])
        if (choice !in 0..1) return
        load {
            val remote = configuredSyncRemote()
            val inbox = NoteSyncInbox(database, remote.scope)
            val checkpoint = if (choice == 1) inbox.pullPage(remote).checkpoint else inbox.checkpoint()
            val conflicts = inbox.entries(limit = 100, onlyConflicts = true)
            val progress = checkpoint?.let { "Saved revision ${it.consumedRevision} of ${it.serverRevision}." }
                ?: "No note page has been pulled yet."
            buildString {
                appendLine(progress)
                appendLine("Showing up to 100 saved conflict copies. No notes were attached.")
                if (conflicts.isEmpty()) appendLine("No saved conflicts.")
                conflicts.forEach { entry ->
                    val conflict = checkNotNull(entry.conflict)
                    appendLine()
                    appendLine("Revision ${entry.revision} — note conflict")
                    appendLine("Base revision ${conflict.baseRevision} · ${conflict.createdAt}")
                    appendLine(conflict.note.text)
                }
            }
        }.then(onFailure = { failure ->
            status.text = when (failure.message) {
                "SYNC_REBASE_REQUIRED", "SYNC_EPOCH_MISMATCH" -> "Sync epoch changed; existing inbox kept."
                else -> "Could not open the note inbox. Check the local sync-lab configuration."
            }
        }) { text ->
            val preview = JTextArea(text, 20, 62).apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                caretPosition = 0
            }
            JOptionPane.showMessageDialog(window, JScrollPane(preview), "Note inbox (lab)", JOptionPane.PLAIN_MESSAGE)
        }
    }

    private fun <T> load(operation: (LocalLibrary) -> T) = Pending(operation)

    private inner class Pending<T>(private val operation: (LocalLibrary) -> T) {
        fun then(success: (T) -> Unit) = then(null, success)

        fun then(onFailure: ((Throwable) -> Unit)?, success: (T) -> Unit) {
            if (loading) return
            loading = true
            status.text = "Working locally…"
            buttons.forEach { it.isEnabled = false }
            list.isEnabled = false
            object : SwingWorker<T, Nothing>() {
                override fun doInBackground(): T = operation(LocalLibrary(database))
                override fun done() {
                    loading = false
                    buttons.forEach { it.isEnabled = true }
                    list.isEnabled = true
                    runCatching { get() }.onSuccess {
                        status.text = "Local workspace"
                        success(it)
                    }.onFailure {
                        val failure = it.cause ?: it
                        if (onFailure != null) onFailure(failure)
                        else status.text = (failure as? IllegalArgumentException)?.message ?: "Local operation failed."
                    }
                    updateReaderActions()
                }
            }.execute()
        }
    }
}

internal fun documentSelectionIndex(documents: List<Document>, preferredId: String?, previousId: String?): Int =
    documents.indexOfFirst { it.id == preferredId }.takeIf { it >= 0 }
        ?: documents.indexOfFirst { it.id == previousId }.takeIf { it >= 0 }
        ?: 0

internal fun documentStatusLabel(document: Document, hasIndexedText: Boolean? = null): String = when {
    document.status == "FAILED" -> "解析失败"
    document.status == "QUEUED" -> "等待解析"
    document.degradation == "OCR_REQUIRED" && hasIndexedText == true -> "部分扫描页待识别"
    document.degradation == "OCR_REQUIRED" -> "扫描页待识别"
    document.degradation == "EMPTY_TEXT" -> "没有可提取文字"
    document.status == "READY" -> "可阅读"
    else -> "本地文档"
}

internal class DemoQueryState(val id: String) {
    var cancelPending = false
        private set
    var cancelStatus: String? = null
        private set
    var cancellationUnconfirmed = false
        private set
    private var finished = false
    val canCancel: Boolean get() = !finished && !cancelPending && cancelStatus == null

    fun requestCancel(): Boolean {
        if (!canCancel) return false
        cancelPending = true
        cancellationUnconfirmed = false
        return true
    }

    fun confirmCancel(status: String) {
        require(status in setOf("cancelled", "completed", "failed"))
        cancelPending = false
        cancelStatus = status
        cancellationUnconfirmed = false
    }

    fun cancelUnconfirmed() {
        cancelPending = false
        cancellationUnconfirmed = true
    }

    fun finish() {
        finished = true
    }
}

internal data class BlockAnchor(val ordinal: Int, val start: Int, val bodyStart: Int, val end: Int)

internal data class ReaderContent(val text: String, val anchors: List<BlockAnchor>, val position: Position?,
                                  val outline: DocumentOutline, val pages: Map<Int, Int>) {
    fun ordinalAt(offset: Int): Int? = anchors.firstOrNull { offset >= it.start && offset < it.end }?.ordinal

    fun pageAt(offset: Int): Int? = ordinalAt(offset)?.let(pages::get)

    fun offsetAt(ordinal: Int): Int? = anchors.firstOrNull { it.ordinal == ordinal }?.start

    fun searchRange(ordinal: Int, phrase: String): IntRange? {
        val anchor = anchors.firstOrNull { it.ordinal == ordinal } ?: return null
        val body = text.substring(anchor.bodyStart, anchor.end - 1)
        return searchMatch(body, phrase)?.let { (anchor.bodyStart + it.first)..(anchor.bodyStart + it.last) }
    }

    fun excerptRange(evidence: Evidence): IntRange? {
        val anchor = anchors.firstOrNull { it.ordinal == evidence.ordinal } ?: return null
        val bodyLength = anchor.end - anchor.bodyStart - 1
        if (evidence.text.isEmpty() || evidence.start !in 0..(bodyLength - evidence.text.length)) return null
        val start = anchor.bodyStart + evidence.start
        return if (text.regionMatches(start, evidence.text, 0, evidence.text.length))
            start until start + evidence.text.length else null
    }

    fun resumeOffset(version: String?): Int? = position?.takeIf { !it.stale && it.version == version }
        ?.let { saved -> offsetAt(saved.ordinal) }
}

private data class SearchChoice(val hit: SearchHit, val title: String, val snippet: String) {
    override fun toString(): String = "${title.take(50)} · $snippet"
}

private data class AnnotationHighlight(val note: Note, val range: IntRange)
private data class DisplayedReading(val page: ReadingPage, val selection: IntRange?, val notes: List<Note>,
                                    val highlights: List<AnnotationHighlight>)

internal fun annotationText(selection: ReadingSelection, note: String): String =
    "Quote: ${selection.quote}\nRange: ${selection.start}–${selection.end}\n\n$note"

internal fun renderReaderContent(document: Document, blocks: List<Block>, notes: List<Note>, position: Position?): ReaderContent {
    val anchors = mutableListOf<BlockAnchor>()
    val text = buildString {
        appendLine("${document.title} — ${document.status}${document.degradation?.let { " ($it)" }.orEmpty()}")
        for (block in blocks) {
            appendLine()
            val start = length
            appendLine("[${block.ordinal}] ${block.page?.let { "Page $it" } ?: block.heading.orEmpty()}")
            val bodyStart = length
            appendLine(block.text)
            anchors += BlockAnchor(block.ordinal, start, bodyStart, length)
        }
        if (notes.isNotEmpty()) appendLine("\nNotes")
        notes.forEach { appendLine("[${it.ordinal}${if (it.stale) ", stale" else ""}] ${it.text}") }
    }
    return ReaderContent(text, anchors, position, documentOutline(blocks), blocks.mapNotNull { block ->
        block.page?.let { block.ordinal to it }
    }.toMap())
}
