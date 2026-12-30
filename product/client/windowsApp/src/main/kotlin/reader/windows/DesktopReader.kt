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
import java.awt.CardLayout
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
import javax.swing.JLabel
import javax.swing.JLayeredPane
import javax.swing.JList
import javax.swing.JMenuItem
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JPopupMenu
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
    val background = Color(0xFAF2E8)
    val paper = Color(0xFFF9F1)
    val ink = Color(0x302E29)
    val muted = Color(0x5B594F)
    val green = Color(0x875028)
    val greenTint = Color(0xF4DFC6)
    val line = Color(0xDCC7B2)
    val interfaceFont = Font(ReaderFonts.family, Font.PLAIN, 16)
    val readingFont = Font(ReaderFonts.family, Font.PLAIN, 20)
}

internal fun openDesktopReader(mode: DesktopLaunchMode = DesktopLaunchMode.LIBRARY) = SwingUtilities.invokeLater {
    try {
        DesktopReader(mode.database(), mode == DesktopLaunchMode.OFFLINE_DEMO).show()
    } catch (_: Exception) {
        showDesktopStartupError()
    }
}

private class DesktopReader(private val database: Path, private val offlineDemo: Boolean) {
    private val window = JFrame(if (offlineDemo) "智能阅读器 — 离线演示" else "智能阅读器 — 本地工作区")
    private val list = JList<String>().apply { selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val content = JTextPane().apply { isEditable = false }
    private val annotationButton = JButton("添加批注")
    private val annotationTimer = Timer(150) { updateAnnotationAction() }.apply { isRepeats = false }
    private val annotationPainter = DefaultHighlighter.DefaultHighlightPainter(Color(0xF4E6BB))
    private val status = JLabel("正在打开本地书架…")
    private val shelfCount = JLabel("本地书籍")
    private val query = JTextField(23)
    private val searchAll = JCheckBox("跨文档")
    private val searchCounter = JLabel("0/0 结果")
    private val previousHit = JButton("↑")
    private val nextHit = JButton("↓")
    private var searchHits = emptyList<SearchHit>()
    private var searchIndex = -1
    private var activeSearch: String? = null
    private var semanticResults = false
    private val semanticPainter = DefaultHighlighter.DefaultHighlightPainter(Color(0xFBE4C7))
    private val readerCards = JPanel(CardLayout())
    private val originalContainer = JPanel(BorderLayout())
    private var originalView: PdfOriginalView? = null
    private val pdfControls = JPanel(FlowLayout(FlowLayout.LEADING, 8, 4))
    private var originalMode = false
    private var originalPage = 1
    private val markdownSources = mutableMapOf<Pair<String, String>, Path>()
    private val chatPanel = JPanel(BorderLayout(0, 10))
    private val chatHistory = JTextArea()
    private val chatSources = JPanel(FlowLayout(FlowLayout.LEADING, 6, 2))
    private val chatQuestion = JTextField()
    private val chatAcross = JCheckBox("跨文档选取证据")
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
        mapOf("yes" to "是", "no" to "否", "ok" to "确定", "cancel" to "取消").forEach { (key, label) ->
            javax.swing.UIManager.put("OptionPane.${key}ButtonText", label)
        }
        val bar = JPanel(BorderLayout()).apply { background = ReaderPalette.paper }
        val heading = JLabel("阅读").apply {
            font = ReaderPalette.interfaceFont.deriveFont(Font.BOLD, 19f)
            foreground = ReaderPalette.ink
            border = EmptyBorder(15, 24, 9, 24)
        }
        val navigation = JPanel(FlowLayout(FlowLayout.LEADING, 9, 7)).apply {
            background = ReaderPalette.paper
            border = EmptyBorder(0, 16, 3, 16)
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
        fun button(label: String, panel: JPanel, action: () -> Unit): JButton {
            val control = JButton(label).apply { styleButton(this, label == "查找") }
            control.addActionListener { action() }
            buttons += control
            panel.add(control)
            return control
        }
        fun menu(label: String): JPopupMenu {
            val popup = JPopupMenu().apply { background = ReaderPalette.paper }
            button(label, navigation) { }.apply {
                addActionListener { popup.show(this, 0, height) }
            }
            return popup
        }
        fun item(menu: JPopupMenu, label: String, action: () -> Unit) {
            menu.add(JMenuItem(label).apply {
                font = ReaderPalette.interfaceFont
                addActionListener { if (!loading) action() }
            })
        }
        val fileMenu = menu("文件")
        val readingMenu = menu("阅读")
        val notesMenu = menu("批注")
        item(fileMenu, "导入文件…") { chooseImport() }
        if (offlineDemo && demoReadingSamples(System.getProperty("jpackage.app-path")).isNotEmpty()) {
            item(fileMenu, "载入语义演示样例") { importDemoReadingSamples() }
        }
        if (offlineDemo && demoScanSample(System.getProperty("jpackage.app-path")) != null) {
            item(fileMenu, "载入扫描演示样例") { importDemoScanSample() }
        }
        item(fileMenu, "刷新书架") { refresh() }
        item(fileMenu, "重试解析或扫描识别") { retryParsing() }
        item(fileMenu, "扫描识别设置") { configureOcr() }
        item(readingMenu, "查看目录") { showOutline() }
        searchRow.add(JLabel("搜索").apply {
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
            accessibleContext.accessibleDescription = "输入当前文档或跨文档的搜索词"
        }
        searchRow.add(query)
        searchAll.apply {
            font = ReaderPalette.interfaceFont
            background = ReaderPalette.paper
            foreground = ReaderPalette.ink
            styleReaderCheckBox(this)
        }
        searchRow.add(searchAll)
        val find = button("查找", searchRow) {
            val phrase = query.text.trim()
            val scope = if (searchAll.isSelected) null else selected()?.id ?: return@button
            if (phrase.isEmpty()) return@button
            load { library -> library.search(phrase, scope) }.then { hits ->
                showSearchResults(hits, phrase)
            }
        }
        button("语义检索", searchRow) { searchSemantically() }
        query.addActionListener { find.doClick() }
        searchRow.add(searchCounter.apply { font = ReaderPalette.interfaceFont })
        listOf(previousHit to -1, nextHit to 1).forEach { (control, step) ->
            styleButton(control)
            control.toolTipText = if (step < 0) "上一个结果" else "下一个结果"
            control.addActionListener { openSearchHit(searchIndex + step) }
            searchRow.add(control)
        }
        query.document.addDocumentListener(object : javax.swing.event.DocumentListener {
            override fun insertUpdate(event: javax.swing.event.DocumentEvent) = resetSearch()
            override fun removeUpdate(event: javax.swing.event.DocumentEvent) = resetSearch()
            override fun changedUpdate(event: javax.swing.event.DocumentEvent) = resetSearch()
        })
        searchAll.addActionListener { resetSearch() }
        savePositionButton = JButton("保存阅读位置").also { control ->
            styleButton(control)
            buttons += control
            item(readingMenu, control.text) { control.doClick() }
            control.addActionListener {
                val document = displayedDocument ?: return@addActionListener
                val ordinal = displayedContent?.ordinalAt(content.caretPosition) ?: run {
                    status.text = "请先在阅读区点击要保存的位置。"
                    return@addActionListener
                }
                load { library -> library.savePosition(document.id, document.version, ordinal) }.then {
                    if (selected() == document && displayedDocument == document) {
                        displayedContent = displayedContent?.copy(position = Position(document.version, ordinal, false))
                        status.text = "已保存阅读位置。"
                    }
                }
            }
        }
        resumeButton = JButton("返回已保存的位置").also { control ->
            styleButton(control)
            buttons += control
            item(readingMenu, control.text) { control.doClick() }
            control.addActionListener {
                displayedContent?.resumeOffset(displayedDocument?.version)?.let { content.caretPosition = it }
            }
        }
        item(readingMenu, "缩小字号") { changeReadingSize(-1) }
        item(readingMenu, "放大字号") { changeReadingSize(1) }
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
        item(notesMenu, "查看本文批注") { showAnnotations() }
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
                item(notesMenu, "批注同步收件箱（实验）") { showNoteInbox() }
            }
        }
        button("智能问答", navigation) {
            chatPanel.isVisible = !chatPanel.isVisible
            if (chatPanel.isVisible) {
                chatAcross.isSelected = searchAll.isSelected
                chatQuestion.requestFocusInWindow()
            }
        }
        cancelDemoButton = JButton("取消问答").also { control ->
            styleButton(control)
            control.isEnabled = false
            control.addActionListener { cancelDemoQuery() }
        }
        item(fileMenu, "替换文档版本…") { selected()?.let(::chooseImport) }
        item(notesMenu, "导出批注…") exportNotes@{
            val document = selected() ?: return@exportNotes
            val picker = JFileChooser().apply {
                dialogTitle = "导出批注：${document.title}"
                selectedFile = java.io.File("reading-notes.md")
            }
            if (picker.showSaveDialog(window) == JFileChooser.APPROVE_OPTION) {
                val destination = picker.selectedFile.toPath()
                load { library -> exportNotes(library.notes(document.id), destination) }.then {
                    status.text = "已导出批注：$destination"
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
                        "<span style='font-size:11px'>${documents.getOrNull(index)?.let { documentStatusLabel(it) }.orEmpty()}</span></html>"
                    background = if (selected) ReaderPalette.greenTint else ReaderPalette.paper
                    foreground = if (selected) ReaderPalette.green else ReaderPalette.ink
                    border = EmptyBorder(8, 12, 8, 8)
                    return this
                }
            }
            accessibleContext.accessibleName = "本地书架"
        }
        list.addListSelectionListener { event ->
            if (!event.valueIsAdjusting && !selectingSearchHit) {
                if (!searchAll.isSelected) resetSearch()
                clearReader("请选择书架中的文档。")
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
                    font = ReaderPalette.interfaceFont.deriveFont(14f)
                    foreground = ReaderPalette.muted
                    alignmentX = 0f
                })
            }, BorderLayout.NORTH)
            add(JScrollPane(list).apply { styleReaderScrollPane(this); border = null }, BorderLayout.CENTER)
        }
        val page = JPanel(BorderLayout()).apply {
            background = ReaderPalette.paper
            border = BorderFactory.createLineBorder(ReaderPalette.line)
            pdfControls.background = ReaderPalette.paper
            pdfControls.isVisible = false
            pdfControls.border = EmptyBorder(3, 12, 3, 12)
            button("文本模式", pdfControls) { showTextMode() }
            button("原页模式", pdfControls) { previewPdfPage() }
            add(pdfControls, BorderLayout.NORTH)
            content.apply {
                font = ReaderPalette.readingFont
                foreground = ReaderPalette.ink
                background = ReaderPalette.paper
                caretColor = ReaderPalette.green
                selectionColor = ReaderPalette.greenTint
                selectedTextColor = ReaderPalette.ink
                margin = Insets(16, 34, 34, 34)
                accessibleContext.accessibleName = "文档正文"
                editorKit = javax.swing.text.StyledEditorKit()
            }
            readerCards.add(JScrollPane(content).apply {
                styleReaderScrollPane(this)
                border = null
                viewport.background = ReaderPalette.paper
                viewport.addChangeListener { if (annotationButton.isVisible) updateAnnotationAction() }
                verticalScrollBar.unitIncrement = 22
            }, "text")
            readerCards.add(originalContainer, "original")
            add(readerCards, BorderLayout.CENTER)
        }
        val readingArea = JPanel(BorderLayout()).apply {
            background = ReaderPalette.background
            border = EmptyBorder(20, 32, 20, 32)
            add(page, BorderLayout.CENTER)
            addComponentListener(object : ComponentAdapter() {
                override fun componentResized(event: ComponentEvent) {
                    val side = maxOf(24, (width - 960) / 2)
                    border = EmptyBorder(20, side, 20, side)
                }
            })
        }
        val workspace = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, shelf, readingArea).apply {
            border = null
            dividerSize = 5
            dividerLocation = 245
            resizeWeight = 0.0
        }
        configureChatPanel()
        window.contentPane.add(JPanel(BorderLayout()).apply {
            add(workspace, BorderLayout.CENTER)
            add(chatPanel, BorderLayout.EAST)
        }, BorderLayout.CENTER)
        status.apply {
            font = ReaderPalette.interfaceFont.deriveFont(14f)
            foreground = ReaderPalette.muted
            background = ReaderPalette.paper
            isOpaque = true
            border = EmptyBorder(8, 24, 8, 24)
            accessibleContext.accessibleName = "本地工作区状态"
        }
        window.contentPane.add(status, BorderLayout.SOUTH)
        window.minimumSize = Dimension(1000, 620)
        window.size = Dimension(1380, 820)
        window.setLocationByPlatform(true)
        window.isVisible = true
        refresh()
    }

    private fun selected() = documents.getOrNull(list.selectedIndex)

    private fun configureChatPanel() {
        chatPanel.background = ReaderPalette.paper
        chatPanel.border = BorderFactory.createMatteBorder(0, 1, 0, 0, ReaderPalette.line)
        chatPanel.preferredSize = Dimension(390, 0)
        chatPanel.isVisible = false
        chatHistory.isEditable = false
        chatHistory.lineWrap = true
        chatHistory.wrapStyleWord = true
        chatHistory.font = ReaderPalette.interfaceFont
        chatHistory.background = ReaderPalette.background
        chatHistory.foreground = ReaderPalette.ink
        chatHistory.border = EmptyBorder(10, 10, 10, 10)
        chatPanel.add(JLabel("智能问答").apply {
            font = ReaderPalette.interfaceFont.deriveFont(Font.BOLD, 18f)
            foreground = ReaderPalette.ink
            border = EmptyBorder(14, 14, 6, 14)
        }, BorderLayout.NORTH)
        chatPanel.add(JScrollPane(chatHistory).apply { styleReaderScrollPane(this) }, BorderLayout.CENTER)
        val form = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = ReaderPalette.paper
            border = EmptyBorder(8, 12, 12, 12)
            add(JLabel("问题（也用于本地证据检索）："))
            add(chatQuestion)
            add(chatAcross)
            val ask = JButton("提问").apply { styleButton(this, true) }
            ask.addActionListener { submitChatQuestion() }
            add(ask)
            add(cancelDemoButton)
            if (!offlineDemo && System.getenv("READER_ALLOW_LIVE_PILOT") == "true") add(JButton("连接诊断（固定样本）").apply {
                styleButton(this)
                isEnabled = !offlineDemo && System.getenv("READER_ALLOW_LIVE_PILOT") == "true"
                toolTipText = "仅发送固定合成样本；不使用上方输入、文档或本地检索结果"
                addActionListener { startLivePilot(this) }
            })
            add(chatSources)
        }
        chatQuestion.font = ReaderPalette.interfaceFont
        chatQuestion.background = ReaderPalette.background
        chatQuestion.foreground = ReaderPalette.ink
        chatQuestion.border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(ReaderPalette.line),
            EmptyBorder(9, 10, 9, 10))
        chatQuestion.accessibleContext.accessibleDescription = "输入问题；留空时复用顶部搜索词，本地检索证据后确认发送"
        chatQuestion.addActionListener { submitChatQuestion() }
        chatAcross.font = ReaderPalette.interfaceFont
        chatAcross.background = ReaderPalette.paper
        styleReaderCheckBox(chatAcross)
        chatPanel.add(form, BorderLayout.SOUTH)
    }

    private fun submitChatQuestion() {
        if (loading) return
        val question = resolveChatQuestion(chatQuestion.text, query.text)
        if (question.isBlank()) {
            chatHistory.append("\n请输入问题，或先填写顶部搜索词。\n")
            return
        }
        if (offlineDemo) {
            chatHistory.append("\n离线演示模式不连接问答网关。\n")
            return
        }
        val document = selected() ?: run {
            chatHistory.append("\n请先选择书架中的文档。\n")
            return
        }
        val keyword = query.text.trim().ifEmpty { question }
        askDocumentWithInputs(document, keyword, question, chatAcross.isSelected)
    }

    private fun startLivePilot(button: JButton) {
        button.isEnabled = false
        chatHistory.append("\n真实问答试点：正在检查本机网关并获取固定样本预览…\n")
        object : SwingWorker<Pair<LivePilotClient, com.fasterxml.jackson.databind.JsonNode>, Unit>() {
            override fun doInBackground(): Pair<LivePilotClient, com.fasterxml.jackson.databind.JsonNode> {
                val client = LivePilotClient()
                val readiness = client.readiness()
                check(readiness.path("code").asText() == "PILOT_PREVIEW_AVAILABLE") {
                    "试点未就绪：${readiness.path("code").asText()}"
                }
                return client to client.preview()
            }

            override fun done() {
                val prepared = try { get() } catch (failure: Exception) {
                    val gate = failure.cause?.message?.takeIf { it.matches(Regex("试点未就绪：PILOT_[A-Z_]+")) }
                    chatHistory.append("${gate ?: "真实问答试点未就绪；请检查本机网关及试点配置。"}\n")
                    button.isEnabled = true
                    return
                }
                val (client, preview) = prepared
                val request = preview.path("request")
                val evidence = request.path("evidence")
                if (request.path("model").asText() != "gpt-6-sol" ||
                    request.path("question").asText() != "How many test lanterns were counted?" ||
                    evidence.size() != 1 || evidence[0].path("id").asText() != "e1" ||
                    evidence[0].path("text").asText() != "The fictional test team counted five lanterns." ||
                    preview.path("attemptId").asText().isBlank()) {
                    chatHistory.append("固定样本预览不符合预期，已拒绝真实请求。\n")
                    button.isEnabled = true
                    return
                }
                val summary = JTextArea("用途：仅验证真实模型问答连通性，不发送打开的文档、输入的问题或检索证据。\n" +
                    "本机网关：${client.endpoint}/run\n" +
                    "上游目标：https://cf.api.fan/v1/responses\n" +
                    "模型：${request.path("model").asText()}\n" +
                    "固定问题：${request.path("question").asText()}\n" +
                    "固定证据 e1：${evidence[0].path("text").asText()}\n\n" +
                    "确认后才会发送一次固定合成样本；可能产生真实费用。")
                summary.isEditable = false
                summary.lineWrap = true
                summary.wrapStyleWord = true
                summary.font = ReaderPalette.interfaceFont
                summary.background = ReaderPalette.paper
                summary.foreground = ReaderPalette.ink
                summary.border = EmptyBorder(12, 12, 12, 12)
                val decision = JOptionPane.showOptionDialog(window, JScrollPane(summary).apply {
                    preferredSize = Dimension(550, 250)
                    styleReaderScrollPane(this)
                }, "真实问答试点：确认固定样本", JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE,
                    null, arrayOf("确认发送", "取消"), "取消")
                if (decision != 0) {
                    chatHistory.append("已取消真实请求，未发送样本。\n")
                    button.isEnabled = true
                    return
                }
                chatHistory.append("正在执行一次固定样本真实问答…\n")
                object : SwingWorker<com.fasterxml.jackson.databind.JsonNode, Unit>() {
                    override fun doInBackground() = client.run(preview.path("attemptId").asText())
                    override fun done() {
                        try {
                            val result = get()
                            if (result.path("status").asText() == "COMPLETED") {
                                val refs = result.path("citationRefs")
                                val verified = refs.isArray && refs.size() == 1 && refs[0].asText() == "e1"
                                if (verified) chatHistory.append("真实问答：${result.path("answer").asText()}\n" +
                                    "引用已核验：e1（固定合成证据）\n")
                                else chatHistory.append("引用未通过客户端核验，已隐藏答案。\n")
                            } else chatHistory.append("真实问答未完成：${result.path("status").asText()}\n")
                        } catch (_: Exception) {
                            chatHistory.append("真实问答请求失败，请检查本机网关。\n")
                        } finally {
                            button.isEnabled = true
                        }
                    }
                }.execute()
            }
        }.execute()
    }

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
        if (saved.length > 8_000) { status.text = "批注过长。"; return }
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
        val document = displayedDocument ?: return
        val currentPage = if (originalMode) originalPage else displayedContent?.pageAt(content.caretPosition) ?: 1
        previewPdfPage(document, currentPage)
    }

    private fun previewPdfPage(document: Document, page: Int) {
        if (page !in 1..500) {
            status.text = "无法打开该页。"
            return
        }
        if (displayedDocument != document) return
        val view = originalView ?: PdfOriginalView(database, document,
            onPageChanged = { originalPage = it },
            onError = { status.text = "无法打开 PDF 页面：$it" }).also {
            originalView = it
            originalContainer.add(it, BorderLayout.CENTER)
            originalContainer.revalidate()
        }
        originalMode = true
        annotationButton.isVisible = false
        (readerCards.layout as CardLayout).show(readerCards, "original")
        status.text = "本地 PDF 原页；切换到文本模式可选字和批注。"
        view.open(page)
    }

    private fun showTextMode() {
        originalMode = false
        originalView?.close()
        originalView = null
        originalContainer.removeAll()
        (readerCards.layout as CardLayout).show(readerCards, "text")
    }

    private fun retryParsing() {
        val document = displayedDocument?.takeIf { it == selected() } ?: run {
            status.text = "请先打开要重试解析的文档。"
            return
        }
        if (displayedContent?.anchors?.isNotEmpty() != false ||
            (document.status != "FAILED" && document.degradation != "OCR_REQUIRED")) {
            status.text = "仅可重试解析失败或待扫描识别的文档。"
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
            status.text = "请先打开文档。"
            return
        }
        if (outline.entries.isEmpty()) {
            status.text = "此文档没有可用的章节或已索引的页面。"
            return
        }
        val choices = outline.entries.map { it.copy(label = it.label.replace(Regex(" · block [0-9]+$"), "")) }.toTypedArray()
        val prompt = if (outline.truncated) "请选择目录条目（仅显示前 ${choices.size} 条）：" else "请选择要打开的目录条目："
        val choice = JOptionPane.showInputDialog(window, prompt, "文档目录", JOptionPane.PLAIN_MESSAGE,
            null, choices, choices.first()) as? OutlineEntry ?: return
        if (selected() == document) read(document, choice.ordinal)
    }

    private fun askDocumentWithInputs(document: Document, phrase: String, question: String, allBooks: Boolean) {
        if (loading) return
        if (phrase.length !in 1..200 || question.length !in 1..600) {
            chatHistory.append("问题最多 200 字（同时用于本地证据检索）。\n")
            return
        }
        chatHistory.append("\n问题：$question\n正在本地选取证据…\n")
        chatSources.removeAll()
        chatSources.revalidate()
        chatSources.repaint()
        demoQuery = null
        cancelDemoButton.isEnabled = false
        val model = modelsSelected ?: System.getProperty("jpackage.app-path")?.let { Path.of(it).parent }
            ?.resolve("app/semantic-model")?.takeIf { Files.isDirectory(it) }
        load { library ->
            val titles = library.documents().associate { it.id to it.title }
            val rag = DemoRag(library, documentGateway()) { _, scope ->
                if (model == null) emptyList() else {
                    val index = database.resolveSibling("${database.fileName}.semantic.db")
                    SemanticSearch.open(database, model, index).use { semantic ->
                        semantic.indexCurrent(scope)
                        semantic.search(question, scope, 20).map { SearchHit(it.documentId, it.version, it.block) }
                    }
                }
            }
            val accepted: (String) -> Unit = { id ->
                SwingUtilities.invokeLater {
                    if (window.isDisplayable) {
                        demoQuery = DemoQueryState(id)
                        cancelDemoButton.isEnabled = true
                        status.text = "本机网关已接收问答，正在等待模型回答。"
                    }
                }
            }
            val approve: (List<Evidence>) -> Boolean = { excerpts ->
                var approved = false
                val preview = excerpts.joinToString("\n\n") { "${titles[it.documentId] ?: "本地来源"}：\n${it.text}" }
                SwingUtilities.invokeAndWait {
                    if (window.isDisplayable) approved = JOptionPane.showConfirmDialog(window,
                        demoText("同意后，本机网关会把以下问题和摘录发送到 cf.api.fan 进行真实问答，可能产生费用。不会发送文件、文件名或索引。\n\n问题：\n$question\n\n$preview"),
                        "确认发送证据", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) == JOptionPane.YES_OPTION
                }
                approved
            }
            if (allBooks) rag.askAcross(phrase, question, accepted, approve)
            else rag.ask(document.id, phrase, question, accepted) { it.belongsTo(document) && approve(listOf(it)) }
        }.then(onFailure = { failure ->
            val active = demoQuery
            active?.finish()
            cancelDemoButton.isEnabled = false
            val message = when {
                active?.cancelStatus == "cancelled" || failure.message == "AI_QUERY_CANCELLED" -> "本轮问答已取消。"
                active?.cancelPending == true || active?.cancellationUnconfirmed == true -> "问答结束，取消状态未确认。"
                failure.message == "ACCESS_TOKEN_REQUIRED" -> "未连接本机问答网关，请用本机演示启动脚本打开应用。"
                failure.message == "AI_CREATE_FAILED_503" -> "真实模型未配置，请检查本机网关的密钥和设置。"
                else -> "真实问答未完成，请检查本机网关和网络连接后重试。"
            }
            chatHistory.append("$message\n")
        }) { answer ->
            demoQuery?.finish()
            cancelDemoButton.isEnabled = false
            if (answer == null) {
                chatHistory.append("未发送：未确认，或未找到证据。可在顶部搜索框填入原文关键词后重试。\n")
            } else if (window.isDisplayable) {
                chatHistory.append("智能回答：\n${answer.text}\n")
                val sources = answer.citations.mapNotNull { citation ->
                    val evidence = citation.evidence?.takeIf { citation.status == CitationStatus.VERIFIED }
                        ?: return@mapNotNull null
                    val source = documents.find { evidence.belongsTo(it) } ?: return@mapNotNull null
                    CitationChoice(source, evidence)
                }
                chatHistory.append("本机核验通过 ${sources.size}/${answer.citations.size} 条引用。\n")
                sources.forEachIndexed { index, source ->
                    chatSources.add(JButton("引用 ${index + 1}").apply {
                        styleButton(this)
                        toolTipText = source.document.title
                        addActionListener { if (!loading) openCitation(source) }
                    })
                }
                chatSources.revalidate()
                chatSources.repaint()
            }
            chatHistory.caretPosition = chatHistory.document.length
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
        status.text = "正在请求取消问答。"
        object : SwingWorker<String, Nothing>() {
            override fun doInBackground(): String = documentGateway().cancel(active.id)

            override fun done() {
                val result = runCatching { get() }
                result.onSuccess(active::confirmCancel).onFailure { active.cancelUnconfirmed() }
                if (!window.isDisplayable || demoQuery !== active) return
                result.onSuccess { outcome ->
                    status.text = when (outcome) {
                        "cancelled" -> "问答已取消。"
                        "completed" -> "问答已经完成，未执行取消。"
                        else -> "问答已经失败，未执行取消。"
                    }
                }.onFailure {
                    status.text = "未能确认取消状态。"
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
                if (!confirmDeleteAnnotation(window)) return
                load { library -> library.deleteNote(document.id, note) }
                    .then { if (selected() == document) read(document, note.ordinal) }
            }
        }
    }

    private fun chooseImport(replace: Document? = null) {
        val path = chooseReaderImport(window, if (replace == null) "导入本地文档" else "替换文档版本") ?: return
        if (replace != null && JOptionPane.showConfirmDialog(window,
                "将 ${path.fileName} 设为 ${replace.title} 的当前版本？\n批注和阅读位置仍关联原版本。",
                "替换文档版本", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return
        importDocument(path, replace)
    }

    private fun importDocument(path: Path, replace: Document? = null) {
        load { library ->
            val imported = library.import(path, replace?.id, replace?.version)
            processPending(library)
            imported to library.documents()
        }.then { (imported, results) ->
            if (path.fileName.toString().endsWith(".md", ignoreCase = true)) {
                path.toAbsolutePath().normalize().parent?.let { markdownSources[imported.id to imported.version] = it }
            }
            showDocuments(results, imported.id)
        }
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

    private fun showSearchResults(hits: List<SearchHit>, phrase: String, semantic: Boolean = false) {
        if (query.text.trim() != phrase) return
        searchHits = hits
        activeSearch = phrase
        semanticResults = semantic
        searchIndex = -1
        updateSearchControls()
        if (hits.isEmpty()) status.text = "没有找到匹配的内容。"
        else openSearchHit(0)
    }

    private fun resetSearch() {
        searchHits = emptyList()
        activeSearch = null
        semanticResults = false
        searchIndex = -1
        updateSearchControls()
    }

    private fun updateSearchControls() {
        searchCounter.text = "${searchIndex + 1}/${searchHits.size} 结果"
        previousHit.isEnabled = !loading && searchIndex > 0
        nextHit.isEnabled = !loading && searchIndex in 0 until searchHits.lastIndex
    }

    private fun openSearchHit(resultIndex: Int) {
        if (loading) return
        val hit = searchHits.getOrNull(resultIndex) ?: return
        val bookIndex = documents.indexOfFirst { it.id == hit.documentId && it.version == hit.version }
        if (bookIndex < 0) {
            resetSearch()
            status.text = "文档版本已变化，请刷新书架后重新搜索。"
            return
        }
        searchIndex = resultIndex
        updateSearchControls()
        selectingSearchHit = true
        try {
            list.selectedIndex = bookIndex
            list.ensureIndexIsVisible(bookIndex)
        } finally {
            selectingSearchHit = false
        }
        read(documents[bookIndex], hit.block.ordinal, searchPhrase = if (semanticResults) null else activeSearch,
            semanticHit = semanticResults,
            previewPage = hit.block.page?.takeIf { originalMode })
    }

    private fun read(document: Document, targetOrdinal: Int? = null, evidence: Evidence? = null,
                     searchPhrase: String? = null, note: Note? = null, previewPage: Int? = null,
                     semanticHit: Boolean = false) {
        clearReader("正在打开文档…")
        val request = readerRequest
        val markdownBase = markdownSources[document.id to document.version]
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
                ReaderPalette.muted, ReaderPalette.paper, markdownBaseDir = markdownBase)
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
                pdfControls.isVisible = document.title.endsWith(".pdf", ignoreCase = true)
                content.styledDocument = page.styled
                content.highlighter.removeAllHighlights()
                val semanticRange = targetOrdinal?.takeIf { semanticHit }?.let(rendered::blockBodyRange)
                semanticRange?.let { content.highlighter.addHighlight(it.first, it.last + 1, semanticPainter) }
                highlights.forEach { content.highlighter.addHighlight(it.range.first, it.range.last + 1, annotationPainter) }
                val targetOffset = semanticRange?.first ?: targetOrdinal?.let(rendered::offsetAt)
                content.caretPosition = targetOffset ?: 0
                selection?.let { range ->
                    content.select(range.first, range.last + 1)
                    content.requestFocusInWindow()
                }
                status.text = when {
                    selection != null && evidence != null -> "已定位到核验通过的引用。"
                    selection != null && note != null -> "已定位到批注选区。"
                    selection != null -> "已定位到匹配原文。"
                    semanticHit && semanticRange != null -> "已标出语义检索命中段落（不代表原词匹配）。"
                    searchPhrase != null && targetOffset != null ->
                        "已定位到结果段落。"
                    targetOffset != null -> "已定位到阅读位置。"
                    targetOrdinal != null -> "此阅读位置已失效。"
                    rendered.position?.let { it.stale || it.version != document.version } == true ->
                        "已保存的阅读位置属于旧版本。"
                    rendered.resumeOffset(document.version) != null -> "可从「阅读」菜单返回已保存的位置。"
                    document.degradation == "OCR_REQUIRED" && rendered.anchors.isEmpty() ->
                        "扫描件暂无可读文字。可从「文件」菜单重试扫描识别，或直接打开原页。"
                    else -> "本地阅读"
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
        pdfControls.isVisible = false
        showTextMode()
        content.text = message
        updateAnnotationAction()
        if (::savePositionButton.isInitialized) updateReaderActions()
    }

    private fun updateReaderActions() {
        savePositionButton.isEnabled = !loading && displayedContent?.anchors?.isNotEmpty() == true
        resumeButton.isEnabled = !loading && displayedContent?.resumeOffset(displayedDocument?.version) != null
        updateSearchControls()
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
        if (results.isNotEmpty()) list.selectedIndex = index else clearReader("请导入文本文档、Markdown 或 PDF 文件。")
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
            showSearchResults(hits, phrase, semantic = true)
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
            status.text = "正在处理…"
            buttons.forEach { it.isEnabled = false }
            updateSearchControls()
            list.isEnabled = false
            object : SwingWorker<T, Nothing>() {
                override fun doInBackground(): T = operation(LocalLibrary(database))
                override fun done() {
                    loading = false
                    buttons.forEach { it.isEnabled = true }
                    list.isEnabled = true
                    runCatching { get() }.onSuccess {
                        status.text = "本地工作区"
                        success(it)
                    }.onFailure {
                        val failure = it.cause ?: it
                        if (onFailure != null) onFailure(failure)
                        else status.text = "操作未完成，请检查文档及相关设置。"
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

internal fun resolveChatQuestion(question: String, search: String): String =
    question.trim().ifEmpty { search.trim() }

internal data class ReaderContent(val text: String, val anchors: List<BlockAnchor>, val position: Position?,
                                  val outline: DocumentOutline, val pages: Map<Int, Int>) {
    fun ordinalAt(offset: Int): Int? = anchors.firstOrNull { offset >= it.start && offset < it.end }?.ordinal

    fun pageAt(offset: Int): Int? = ordinalAt(offset)?.let(pages::get)

    fun offsetAt(ordinal: Int): Int? = anchors.firstOrNull { it.ordinal == ordinal }?.start

    fun blockBodyRange(ordinal: Int): IntRange? {
        val anchor = anchors.firstOrNull { it.ordinal == ordinal } ?: return null
        val body = text.substring(anchor.bodyStart, anchor.end).trimEnd('\n')
        return if (body.isEmpty()) null else anchor.bodyStart until anchor.bodyStart + body.length
    }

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
