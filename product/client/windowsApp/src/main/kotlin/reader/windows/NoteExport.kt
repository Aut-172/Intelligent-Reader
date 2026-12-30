package reader.windows

import reader.windows.local.Note
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE

internal fun formatNotesMarkdown(notes: List<Note>): String = buildString {
    appendLine("# Reading notes")
    notes.forEachIndexed { index, note ->
        appendLine()
        appendLine("## Note ${index + 1}${if (note.stale) " (previous version)" else ""}")
        note.text.lineSequence().forEach { appendLine("> $it") }
    }
}

internal fun exportNotes(notes: List<Note>, destination: Path) {
    require(notes.isNotEmpty()) { "No notes for selected document." }
    try {
        Files.writeString(destination, formatNotesMarkdown(notes), StandardCharsets.UTF_8, CREATE_NEW, WRITE)
    } catch (error: FileAlreadyExistsException) {
        throw IllegalArgumentException("File already exists. Choose a new filename.", error)
    }
}
