package reader.windows

import reader.windows.ai.DemoRag
import reader.windows.ai.Evidence
import reader.windows.local.Block
import reader.windows.local.Document
import reader.windows.local.LocalLibrary
import reader.windows.local.Note
import reader.windows.local.Position
import reader.windows.local.SearchHit
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JFileChooser
import javax.swing.JFrame
import javax.swing.ImageIcon
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSplitPane
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.SwingWorker

internal fun openDesktopReader() = SwingUtilities.invokeLater { DesktopReader().show() }

private class DesktopReader {
    private val window = JFrame("Intelligent Reader — Local workspace")
    private val list = JList<String>().apply { selectionMode = ListSelectionModel.SINGLE_SELECTION }
    private val content = JTextArea().apply { isEditable = false; lineWrap = true; wrapStyleWord = true }
    private val status = JLabel("Opening local library…")
    private val query = JTextField(18)
    private val searchAll = JCheckBox("All documents")
    private val buttons = mutableListOf<JButton>()
    private var documents = emptyList<Document>()
    private var loading = false
    private var selectingSearchHit = false
    private var displayedDocument: Document? = null
    private var displayedContent: ReaderContent? = null
    private var readerRequest = 0
    private lateinit var savePositionButton: JButton
    private lateinit var resumeButton: JButton
    private lateinit var cancelDemoButton: JButton
    private var demoQuery: DemoQueryState? = null

    fun show() {
        val bar = JPanel(GridLayout(2, 1))
        val navigation = JPanel(FlowLayout(FlowLayout.LEADING))
        val actions = JPanel(FlowLayout(FlowLayout.LEADING))
        bar.add(navigation)
        bar.add(actions)
        fun button(label: String, panel: JPanel = navigation, action: () -> Unit) {
            val control = JButton(label)
            control.addActionListener { action() }
            buttons += control
            panel.add(control)
        }
        button("Import") { chooseImport() }
        button("Refresh") { refresh() }
        button("Read document") { selected()?.let(::read) }
        button("Retry parsing") { retryParsing() }
        button("Outline", actions) { showOutline() }
        button("Preview PDF page", actions) { previewPdfPage() }
        navigation.add(query)
        navigation.add(searchAll)
        button("Search") {
            val phrase = query.text
            val scope = if (searchAll.isSelected) null else selected()?.id
            load { library -> library.search(phrase, scope) }.then { hits ->
                showSearchResults(hits, phrase)
            }
        }
        savePositionButton = JButton("Save position").also { control ->
            buttons += control
            actions.add(control)
            control.addActionListener {
                val document = displayedDocument ?: return@addActionListener
                val ordinal = displayedContent?.ordinalAt(content.caretPosition) ?: run {
                    status.text = "Click a document block before saving a position."
                    return@addActionListener
                }
                load { library -> library.savePosition(document.id, document.version, ordinal) }.then {
                    if (selected() == document && displayedDocument == document) {
                        displayedContent = displayedContent?.copy(position = Position(document.version, ordinal, false))
                        status.text = "Saved block $ordinal."
                    }
                }
            }
        }
        resumeButton = JButton("Resume").also { control ->
            buttons += control
            actions.add(control)
            control.addActionListener {
                displayedContent?.resumeOffset(displayedDocument?.version)?.let { content.caretPosition = it }
            }
        }
        button("Add note", actions) addNote@{
            val document = selected() ?: return@addNote
            val ordinal = JOptionPane.showInputDialog(window, "Block number:")?.toIntOrNull() ?: return@addNote
            val text = JOptionPane.showInputDialog(window, "Reading note:") ?: return@addNote
            load { library -> library.saveNote(document.id, document.version, ordinal, text) }.then { read(document) }
        }
        button("Edit note", actions) editNote@{
            val document = selected() ?: return@editNote
            load { library -> library.notes(document.id).filter { !it.stale && it.version == document.version } }
                .then { notes -> editNote(document, notes) }
        }
        button("Delete note", actions) deleteNote@{
            val document = selected() ?: return@deleteNote
            load { library -> library.notes(document.id).filter { !it.stale && it.version == document.version } }
                .then { notes -> deleteNote(document, notes) }
        }
        button("Go to note", actions) goToNote@{
            val document = displayedDocument?.takeIf { it == selected() } ?: run {
                status.text = "Open a document to view its notes."
                return@goToNote
            }
            load { library -> library.notes(document.id).filter { !it.stale && it.version == document.version } }
                .then { notes -> goToNote(document, notes) }
        }
        button("Demo ask", actions) { selected()?.let(::askDemo) }
        cancelDemoButton = JButton("Cancel demo query").also { control ->
            control.isEnabled = false
            control.addActionListener { cancelDemoQuery() }
            actions.add(control)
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
        list.addListSelectionListener { event ->
            if (!event.valueIsAdjusting && !selectingSearchHit) {
                clearReader("Select a document to read.")
                if (!loading) selected()?.let(::read)
            }
        }
        updateReaderActions()
        window.defaultCloseOperation = JFrame.DISPOSE_ON_CLOSE
        window.contentPane.add(bar, BorderLayout.NORTH)
        window.contentPane.add(JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JScrollPane(list), JScrollPane(content)).apply {
            dividerLocation = 240
        }, BorderLayout.CENTER)
        window.contentPane.add(status, BorderLayout.SOUTH)
        window.minimumSize = Dimension(840, 500)
        window.pack()
        window.setLocationByPlatform(true)
        window.isVisible = true
        refresh()
    }

    private fun selected() = documents.getOrNull(list.selectedIndex)

    private fun previewPdfPage() {
        val document = selected() ?: return
        val currentPage = displayedContent?.takeIf { displayedDocument == document }
            ?.let { it.pageAt(content.caretPosition) }
        val page = JOptionPane.showInputDialog(window, "PDF page number (1–500):", currentPage ?: 1)
            ?.toString()?.toIntOrNull() ?: return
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
                        add(JScrollPane(label).apply { preferredSize = Dimension(850, 650) }, BorderLayout.CENTER)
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
        if (JOptionPane.showConfirmDialog(window,
                "Retry parsing this version from the local copy? Existing indexed blocks will not be replaced.",
                "Retry parsing", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return
        load { library ->
            library.retryUnindexed(document.id, document.version)
            while (library.processNext()) Unit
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
        val choices = outline.entries.toTypedArray()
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
        fields.add(JLabel("Search phrase for this document"))
        fields.add(phraseInput)
        fields.add(JLabel("Question (demo only)"))
        fields.add(questionInput)
        if (JOptionPane.showConfirmDialog(window, fields, "Prepare demo question", JOptionPane.OK_CANCEL_OPTION) !=
            JOptionPane.OK_OPTION) return
        val phrase = phraseInput.text.trim()
        val question = questionInput.text.trim()
        if (phrase.length !in 1..200 || question.length !in 1..600) {
            status.text = "Enter a search phrase (1–200) and a question (1–600)."
            return
        }
        demoQuery = null
        cancelDemoButton.isEnabled = false
        load { library ->
            var queryId: String? = null
            val answer = DemoRag(library, demoGateway(loopbackOnly = true)).ask(document.id, phrase, question,
                onAccepted = { id ->
                    queryId = id
                    SwingUtilities.invokeLater {
                        if (window.isDisplayable) {
                            demoQuery = DemoQueryState(id)
                            cancelDemoButton.isEnabled = true
                            status.text = "Demo query accepted: $id"
                        }
                    }
                }) { evidence ->
                if (evidence.version != document.version) return@ask false
                var approved = false
                SwingUtilities.invokeAndWait {
                    if (window.isDisplayable) approved = JOptionPane.showConfirmDialog(window,
                        demoText("Send once to the local demo gateway?\n\nQuestion:\n$question\n\n" +
                            "One excerpt (block ${evidence.ordinal}, version ${evidence.version.take(12)}):\n${evidence.text}"),
                        "Confirm evidence transfer", JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE) == JOptionPane.YES_OPTION
                }
                approved
            }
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
                        val anchor = citation.evidence?.let { "; block ${it.ordinal}, version ${it.version.take(12)}" }.orEmpty()
                        appendLine("${citation.status}$anchor")
                    }
                    appendLine("\nQuery ID: $id")
                }
                status.text = "Demo query completed: $id"
                val evidence = answer.openableEvidence(document)
                if (evidence == null) {
                    JOptionPane.showMessageDialog(window, demoText(text), "Demo answer", JOptionPane.PLAIN_MESSAGE)
                } else {
                    val actions = arrayOf("Open cited block", "Close")
                    val choice = JOptionPane.showOptionDialog(window, demoText(text), "Demo answer",
                        JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, actions, actions[1])
                    if (choice == 0 && selected() == document) read(document, evidence.ordinal, evidence)
                }
            }
        }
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

    private fun editNote(document: Document, notes: List<Note>) {
        if (notes.isEmpty()) {
            status.text = "No editable notes for the current version."
            return
        }
        val choices = notes.map(::NoteChoice).toTypedArray()
        val choice = JOptionPane.showInputDialog(window, "Select a note to edit:", "Edit note",
            JOptionPane.PLAIN_MESSAGE, null, choices, choices.first()) as? NoteChoice ?: return
        val editor = JTextArea(choice.note.text, 6, 40).apply { lineWrap = true; wrapStyleWord = true }
        if (JOptionPane.showConfirmDialog(window, JScrollPane(editor), "Edit note", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return
        val text = editor.text
        load { library -> library.editNote(document.id, choice.note, text) }.then { read(document, choice.note.ordinal) }
    }

    private fun goToNote(document: Document, notes: List<Note>) {
        if (notes.isEmpty()) {
            status.text = "No notes for the current version."
            return
        }
        val choices = notes.map(::NoteChoice).toTypedArray()
        val choice = JOptionPane.showInputDialog(window, "Select a note to open its block:", "Go to note",
            JOptionPane.PLAIN_MESSAGE, null, choices, choices.first()) as? NoteChoice ?: return
        if (selected() == document && displayedDocument == document) read(document, choice.note.ordinal, note = choice.note)
    }

    private fun deleteNote(document: Document, notes: List<Note>) {
        if (notes.isEmpty()) {
            status.text = "No notes to delete for the current version."
            return
        }
        val choices = notes.map(::NoteChoice).toTypedArray()
        val choice = JOptionPane.showInputDialog(window, "Select a local note to delete:", "Delete note",
            JOptionPane.PLAIN_MESSAGE, null, choices, choices.first()) as? NoteChoice ?: return
        if (JOptionPane.showConfirmDialog(window, "Permanently delete this local note?\n\n$choice",
                "Confirm note deletion", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) != JOptionPane.YES_OPTION) return
        if (selected() != document) return
        load({ library -> library.deleteNote(document.id, choice.note) }).then { read(document, choice.note.ordinal) }
    }

    private fun chooseImport(replace: Document? = null) {
        val picker = JFileChooser().apply { if (replace != null) dialogTitle = "Replace version of ${replace.title}" }
        if (picker.showOpenDialog(window) != JFileChooser.APPROVE_OPTION) return
        if (replace != null && JOptionPane.showConfirmDialog(window,
                "Use ${picker.selectedFile.name} as the current version of ${replace.title}?\n" +
                    "Notes and reading positions stay linked to their original version.",
                "Replace document version", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return
        val path = picker.selectedFile.toPath()
        load { library ->
            val imported = library.import(path, replace?.id, replace?.version)
            while (library.processNext()) Unit
            imported.id to library.documents()
        }.then { (importedId, results) -> showDocuments(results, importedId) }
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
        val choice = JOptionPane.showInputDialog(window, "Select a result to open its source block:", "Search results",
            JOptionPane.PLAIN_MESSAGE, null, choices, choices.first()) as? SearchChoice ?: return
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
        read(documents[index], hit.block.ordinal, searchPhrase = phrase)
    }

    private fun read(document: Document, targetOrdinal: Int? = null, evidence: Evidence? = null,
                     searchPhrase: String? = null, note: Note? = null) {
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
            val notes = library.notes(document.id)
            val position = library.position(document.id)
            verifyVersion()
            if (note != null) library.requireCurrentNote(document.id, document.version, note)
            val rendered = renderReaderContent(document, blocks, notes, position)
            require(note == null || rendered.offsetAt(note.ordinal) != null) { "NOTE_CHANGED_REFRESH" }
            val excerpt = evidence?.takeIf { it.belongsTo(document) }?.let(rendered::excerptRange)
            require(evidence == null || excerpt != null) {
                "CITATION_CHANGED_REFRESH"
            }
            val match = if (targetOrdinal != null && searchPhrase != null) rendered.searchRange(targetOrdinal, searchPhrase) else null
            rendered to (excerpt ?: match)
        }.then { (rendered, selection) ->
            if (readerRequest == request && selected() == document) {
                displayedDocument = document
                displayedContent = rendered
                content.text = rendered.text
                val targetOffset = targetOrdinal?.let(rendered::offsetAt)
                content.caretPosition = targetOffset ?: 0
                selection?.let { range ->
                    content.select(range.first, range.last + 1)
                    content.requestFocusInWindow()
                }
                status.text = when {
                    selection != null && evidence != null -> "Opened verified excerpt in block $targetOrdinal."
                    selection != null -> "Opened search match in block $targetOrdinal."
                    searchPhrase != null && targetOffset != null ->
                        "Opened result block $targetOrdinal; match not highlighted (index text normalization)."
                    targetOffset != null -> "Opened block $targetOrdinal."
                    targetOrdinal != null -> "Result block is no longer available."
                    rendered.position?.let { it.stale || it.version != document.version } == true ->
                        "Saved block ${rendered.position?.ordinal} belongs to an older version."
                    rendered.resumeOffset(document.version) != null -> "Saved block ${rendered.position?.ordinal}; select Resume to return."
                    else -> "Local workspace"
                }
            }
        }
    }

    private fun clearReader(message: String) {
        readerRequest++
        displayedDocument = null
        displayedContent = null
        content.text = message
        if (::savePositionButton.isInitialized) updateReaderActions()
    }

    private fun updateReaderActions() {
        savePositionButton.isEnabled = !loading && displayedContent?.anchors?.isNotEmpty() == true
        resumeButton.isEnabled = !loading && displayedContent?.resumeOffset(displayedDocument?.version) != null
    }

    private fun refresh() = load { library ->
        while (library.processNext()) Unit
        library.documents()
    }.then { results -> showDocuments(results) }

    private fun showDocuments(results: List<Document>, preferredId: String? = null) {
        val previous = selected()?.id
        documents = results
        list.setListData(results.map { "${it.title} (${it.status})" }.toTypedArray())
        val index = documentSelectionIndex(results, preferredId, previous)
        if (results.isNotEmpty()) list.selectedIndex = index else clearReader("Import a TXT, Markdown, or PDF file to start.")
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
                override fun doInBackground(): T = operation(LocalLibrary(databasePath()))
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
    override fun toString(): String = "${title.take(50)} · [${hit.block.ordinal}] $snippet"
}

private data class NoteChoice(val note: Note) {
    override fun toString(): String = "[${note.ordinal}] ${note.text.take(85).replace(Regex("\\s+"), " ").trim()}"
}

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
