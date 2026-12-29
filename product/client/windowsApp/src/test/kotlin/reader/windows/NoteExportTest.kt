package reader.windows

import org.junit.Rule
import org.junit.rules.TemporaryFolder
import reader.windows.local.LocalLibrary
import reader.windows.local.Note
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NoteExportTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun exportsOnlyTheSelectedDocumentNotesAsUtf8Markdown() {
        val root = folder.root.toPath()
        val library = LocalLibrary(root.resolve("reader.db"))
        val selectedFile = root.resolve("selected.txt").apply { Files.writeString(this, "Selected document") }
        val otherFile = root.resolve("other.txt").apply { Files.writeString(this, "Other document") }
        val selected = library.import(selectedFile)
        val other = library.import(otherFile)
        while (library.processNext()) Unit
        library.saveNote(selected.id, selected.version, 0, "中文\nSecond line")
        library.saveNote(other.id, other.version, 0, "Private note from another document")

        val destination = root.resolve("reading-notes.md")
        exportNotes(library.notes(selected.id), destination)

        val expected = buildString {
            appendLine("# Reading notes")
            appendLine()
            appendLine("## Block 0 — ${selected.version}")
            appendLine("> 中文")
            appendLine("> Second line")
        }
        assertEquals(expected, Files.readString(destination, StandardCharsets.UTF_8))
        assertFalse(Files.readString(destination, StandardCharsets.UTF_8).contains("Private note"))
    }

    @Test fun rejectsEmptyNotesWithoutCreatingAFile() {
        val destination = folder.root.toPath().resolve("empty.md")
        val error = assertFailsWith<IllegalArgumentException> { exportNotes(emptyList(), destination) }
        assertEquals("No notes for selected document.", error.message)
        assertFalse(Files.exists(destination))
    }

    @Test fun existingTargetIsNeverOverwritten() {
        val destination = folder.root.toPath().resolve("existing.md")
        Files.writeString(destination, "Keep existing content")
        val note = Note("note-id", "version", 0, "New note", false)

        val error = assertFailsWith<IllegalArgumentException> { exportNotes(listOf(note), destination) }

        assertTrue(error.message.orEmpty().contains("File already exists"))
        assertEquals("Keep existing content", Files.readString(destination))
    }
}
