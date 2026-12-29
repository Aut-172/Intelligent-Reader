package reader.windows

import reader.windows.local.Document
import reader.windows.local.LocalLibrary
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.JButton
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
    private val buttons = mutableListOf<JButton>()
    private var documents = emptyList<Document>()
    private var loading = false

    fun show() {
        val bar = JPanel(FlowLayout(FlowLayout.LEADING))
        fun button(label: String, action: () -> Unit) {
            val control = JButton(label)
            control.addActionListener { action() }
            buttons += control
            bar.add(control)
        }
        button("Import") {
            val picker = JFileChooser()
            if (picker.showOpenDialog(window) == JFileChooser.APPROVE_OPTION) {
                val path = picker.selectedFile.toPath()
                load { library ->
                    library.import(path)
                    while (library.processNext()) Unit
                    library.documents()
                }.then(::showDocuments)
            }
        }
        button("Refresh") { refresh() }
        bar.add(query)
        button("Search") {
            val phrase = query.text
            val scope = selected()?.id
            load { library -> library.search(phrase, scope) }.then { hits ->
                content.text = hits.joinToString("\n\n") { hit -> "[${hit.block.ordinal}] ${hit.block.text}" }.ifEmpty { "No matching text." }
            }
        }
        button("Add note") addNote@{
            val document = selected() ?: return@addNote
            val ordinal = JOptionPane.showInputDialog(window, "Block number:")?.toIntOrNull() ?: return@addNote
            val text = JOptionPane.showInputDialog(window, "Reading note:") ?: return@addNote
            load { library -> library.saveNote(document.id, document.version, ordinal, text) }.then { read(document) }
        }
        button("Export notes") exportNotes@{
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
        list.addListSelectionListener { event -> if (!event.valueIsAdjusting && !loading) selected()?.let(::read) }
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

    private fun read(document: Document) = load { library ->
        val notes = library.notes(document.id)
        buildString {
            appendLine("${document.title} — ${document.status}${document.degradation?.let { " ($it)" }.orEmpty()}")
            for (block in library.blocks(document.id)) {
                appendLine("\n[${block.ordinal}] ${block.page?.let { "Page $it" } ?: block.heading.orEmpty()}")
                appendLine(block.text)
            }
            if (notes.isNotEmpty()) appendLine("\nNotes")
            notes.forEach { appendLine("[${it.ordinal}${if (it.stale) ", stale" else ""}] ${it.text}") }
        }
    }.then { content.text = it; content.caretPosition = 0 }

    private fun refresh() = load { library ->
        while (library.processNext()) Unit
        library.documents()
    }.then(::showDocuments)

    private fun showDocuments(results: List<Document>) {
        val previous = selected()?.id
        documents = results
        list.setListData(results.map { "${it.title} (${it.status})" }.toTypedArray())
        val index = results.indexOfFirst { it.id == previous }.takeIf { it >= 0 } ?: 0
        if (results.isNotEmpty()) list.selectedIndex = index else content.text = "Import a TXT, Markdown, or PDF file to start."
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
                }
            }.execute()
        }
    }
}
