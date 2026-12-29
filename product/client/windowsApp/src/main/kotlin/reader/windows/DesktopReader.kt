package reader.windows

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
        navigation.add(query)
        navigation.add(searchAll)
        button("Search") {
            val phrase = query.text
            val scope = if (searchAll.isSelected) null else selected()?.id
            load { library -> library.search(phrase, scope) }.then { hits ->
                showSearchResults(hits)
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

    private fun chooseImport(replace: Document? = null) {
        val picker = JFileChooser().apply { if (replace != null) dialogTitle = "Replace version of ${replace.title}" }
        if (picker.showOpenDialog(window) != JFileChooser.APPROVE_OPTION) return
        if (replace != null && JOptionPane.showConfirmDialog(window,
                "Use ${picker.selectedFile.name} as the current version of ${replace.title}?\n" +
                    "Notes and reading positions stay linked to their original version.",
                "Replace document version", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return
        val path = picker.selectedFile.toPath()
        load { library ->
            library.import(path, replace?.id, replace?.version)
            while (library.processNext()) Unit
            library.documents()
        }.then(::showDocuments)
    }

    private fun showSearchResults(hits: List<SearchHit>) {
        if (hits.isEmpty()) {
            status.text = "No matching text."
            return
        }
        val choices = hits.map { hit ->
            SearchChoice(hit, documents.firstOrNull { it.id == hit.documentId }?.title ?: "Unlisted document")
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
        read(documents[index], hit.block.ordinal)
    }

    private fun read(document: Document, targetOrdinal: Int? = null) {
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
            renderReaderContent(document, blocks, notes, position)
        }.then { rendered ->
            if (readerRequest == request && selected() == document) {
                displayedDocument = document
                displayedContent = rendered
                content.text = rendered.text
                val targetOffset = targetOrdinal?.let(rendered::offsetAt)
                content.caretPosition = targetOffset ?: 0
                status.text = when {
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
    }.then(::showDocuments)

    private fun showDocuments(results: List<Document>) {
        val previous = selected()?.id
        documents = results
        list.setListData(results.map { "${it.title} (${it.status})" }.toTypedArray())
        val index = results.indexOfFirst { it.id == previous }.takeIf { it >= 0 } ?: 0
        if (results.isNotEmpty()) list.selectedIndex = index else clearReader("Import a TXT, Markdown, or PDF file to start.")
    }

    private fun <T> load(operation: (LocalLibrary) -> T) = Pending(operation)

    private inner class Pending<T>(private val operation: (LocalLibrary) -> T) {
        fun then(success: (T) -> Unit) {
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
                        status.text = (it.cause as? IllegalArgumentException)?.message ?: "Local operation failed."
                    }
                    updateReaderActions()
                }
            }.execute()
        }
    }
}

internal data class BlockAnchor(val ordinal: Int, val start: Int, val end: Int)

internal data class ReaderContent(val text: String, val anchors: List<BlockAnchor>, val position: Position?) {
    fun ordinalAt(offset: Int): Int? = anchors.firstOrNull { offset >= it.start && offset < it.end }?.ordinal

    fun offsetAt(ordinal: Int): Int? = anchors.firstOrNull { it.ordinal == ordinal }?.start

    fun resumeOffset(version: String?): Int? = position?.takeIf { !it.stale && it.version == version }
        ?.let { saved -> offsetAt(saved.ordinal) }
}

private data class SearchChoice(val hit: SearchHit, val title: String) {
    override fun toString(): String {
        val snippet = hit.block.text.take(85).replace(Regex("\\s+"), " ").trim()
        return "${title.take(50)} · [${hit.block.ordinal}] $snippet"
    }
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
            appendLine(block.text)
            anchors += BlockAnchor(block.ordinal, start, length)
        }
        if (notes.isNotEmpty()) appendLine("\nNotes")
        notes.forEach { appendLine("[${it.ordinal}${if (it.stale) ", stale" else ""}] ${it.text}") }
    }
    return ReaderContent(text, anchors, position)
}
