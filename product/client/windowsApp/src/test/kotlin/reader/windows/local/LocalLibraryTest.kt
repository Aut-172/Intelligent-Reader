package reader.windows.local

import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalLibraryTest {
    @get:Rule val folder = TemporaryFolder()
    private val root: Path get() = folder.root.toPath()
    private val database: Path get() = root.resolve("reader.db")

    @Test fun importsPersistentlyIndexesChineseAndKeepsVersionedNotes() {
        val file = root.resolve("reader.md").apply { writeText("# Chapter\n智能阅读器适用于读者\n\nA local-first reader") }
        val first = LocalLibrary(database).import(file)
        val library = LocalLibrary(database)
        assertEquals(first, library.import(file))
        assertEquals(1, library.tasks().size)
        assertTrue(library.processNext())
        assertFalse(library.processNext())
        assertEquals("Chapter", library.search("阅读器", first.id).single().block.heading)
        assertTrue(library.search("阅读器", "missing").isEmpty())
        assertTrue(library.search("\" OR * -()", first.id).isEmpty())
        library.savePosition(first.id, first.version, 0)
        val note = library.saveNote(first.id, first.version, 0, "My reading note")
        file.writeText("A new version")
        val second = library.import(file, first.id)
        assertTrue(second.version != first.version)
        assertTrue(library.search("阅读器").isEmpty())
        assertEquals(note.copy(stale = true), library.notes(first.id).single())
        assertEquals(Position(first.version, 0, true), library.position(first.id))
        assertFailsWith<IllegalArgumentException> { library.saveNote(first.id, first.version, 0, "Stale") }
        assertFailsWith<IllegalArgumentException> { library.savePosition(first.id, first.version, 0) }
        assertTrue(library.processNext())
        assertEquals(second.version, library.search("new version").single().version)
        file.writeText("A stale replacement request")
        assertEquals("DOCUMENT_VERSION_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.import(file, first.id, first.version)
        }.message)
        assertEquals(second.version, library.documents().single().version)
    }

    @Test fun editsWithoutMovingTheNoteAndRejectsStaleCopies() {
        val library = LocalLibrary(database)
        val path = root.resolve("editable.txt").apply { writeText("A paragraph") }
        val document = library.import(path)
        assertTrue(library.processNext())
        val original = library.saveNote(document.id, document.version, 0, "Original note")
        val edited = library.editNote(document.id, original, "Edited note\nSecond line")
        assertEquals(original.copy(text = "Edited note\nSecond line"), edited)
        assertEquals("NOTE_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.editNote(document.id, original, "Conflicting edit")
        }.message)
        path.writeText("A replacement version")
        library.import(path, document.id)
        assertEquals("NOTE_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.editNote(document.id, edited, "Edit on the old version")
        }.message)
        assertEquals(listOf(edited.copy(stale = true)), library.notes(document.id))
    }

    @Test fun noteNavigationRevalidatesTheStoredAnchorWithoutSavingProgress() {
        val library = LocalLibrary(database)
        val path = root.resolve("notes.txt").apply { writeText("A paragraph") }
        val document = library.import(path)
        assertTrue(library.processNext())
        val note = library.saveNote(document.id, document.version, 0, "Saved note")
        library.requireCurrentNote(document.id, document.version, note)
        assertNull(library.position(document.id))

        val other = library.import(root.resolve("other.txt").apply { writeText("Other paragraph") })
        assertEquals("NOTE_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.requireCurrentNote(other.id, other.version, note)
        }.message)
        assertEquals("NOTE_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.requireCurrentNote(document.id, document.version, note.copy(ordinal = 1))
        }.message)
        val edited = library.editNote(document.id, note, "Updated note")
        assertEquals("NOTE_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.requireCurrentNote(document.id, document.version, note)
        }.message)
        library.requireCurrentNote(document.id, document.version, edited)
        Storage(database).write { db -> db.execute("DELETE FROM note WHERE id=?", note.id) }
        assertEquals("NOTE_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.requireCurrentNote(document.id, document.version, edited)
        }.message)
        assertNull(library.position(document.id))
    }

    @Test fun deletesOnlyTheConfirmedLocalNoteWithoutMovingTheReadingPosition() {
        val library = LocalLibrary(database)
        val path = root.resolve("notes-to-delete.txt").apply { writeText("First block\n\nSecond block") }
        val document = library.import(path)
        assertTrue(library.processNext())
        val original = library.saveNote(document.id, document.version, 0, "First note")
        val retained = library.saveNote(document.id, document.version, 1, "Other note")
        library.savePosition(document.id, document.version, 1)
        val edited = library.editNote(document.id, original, "Concurrent change")
        assertEquals("NOTE_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.deleteNote(document.id, original)
        }.message)
        assertEquals(listOf(edited, retained), library.notes(document.id))
        assertEquals("NOTE_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.deleteNote(document.id, edited.copy(ordinal = 1))
        }.message)
        library.deleteNote(document.id, edited)
        assertEquals(listOf(retained), LocalLibrary(database).notes(document.id))
        assertEquals(1, library.position(document.id)?.ordinal)
        assertEquals("NOTE_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.deleteNote(document.id, edited)
        }.message)
    }

    @Test fun noteNavigationRejectsReplacedVersions() {
        val library = LocalLibrary(database)
        val path = root.resolve("versions.txt").apply { writeText("First version") }
        val document = library.import(path)
        assertTrue(library.processNext())
        val note = library.saveNote(document.id, document.version, 0, "Old anchor")
        path.writeText("Replacement version")
        library.import(path, document.id)
        assertEquals("NOTE_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.deleteNote(document.id, note)
        }.message)
        assertEquals("NOTE_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.requireCurrentNote(document.id, document.version, note)
        }.message)
        assertEquals("NOTE_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.requireCurrentNote(document.id, document.version, note.copy(stale = true))
        }.message)
        assertNull(library.position(document.id))
    }

    @Test fun searchesSupplementaryUnicodeLetters() {
        val letter = "\uD801\uDC00"
        val file = root.resolve("supplementary.txt").apply { writeText("Reader $letter text") }
        val library = LocalLibrary(database)
        val document = library.import(file)
        assertTrue(library.processNext())

        assertEquals("Reader $letter text", library.search(letter, document.id).single().block.text)
    }

    @Test fun resumesExpiredClaimAndDoesNotRetryMalformedText() {
        val now = Instant.parse("2026-10-01T00:00:00Z")
        val library = LocalLibrary(database, Clock.fixed(now, ZoneOffset.UTC))
        val invalid = root.resolve("invalid.txt").apply { writeBytes(byteArrayOf(0xc3.toByte(), 0x28)) }
        library.import(invalid)
        Storage(database).write { db ->
            db.execute("UPDATE task SET status='RUNNING', attempts=1, owner='dead', lease_until=?", now.minusSeconds(1).toEpochMilli())
        }
        assertTrue(library.processNext())
        assertFalse(library.processNext())
        assertEquals("INVALID_UTF8", library.tasks().single().failure)
        assertEquals(2, library.tasks().single().attempts)
        assertEquals("FAILED", library.documents().single().status)
    }

    @Test fun blankPdfExplicitlyRequiresOcr() {
        val file = root.resolve("scan.pdf")
        PDDocument().use { pdf -> pdf.addPage(PDPage()); pdf.save(file.toFile()) }
        val library = LocalLibrary(database)
        val document = library.import(file)
        assertTrue(library.processNext())
        assertEquals("OCR_REQUIRED", library.documents().single().degradation)
        assertTrue(library.blocks(document.id).isEmpty())
        assertEquals("DOCUMENT_VERSION_CHANGED_REFRESH", assertFailsWith<IllegalArgumentException> {
            library.retryUnindexed(document.id, "outdated-version")
        }.message)
        assertEquals("SUCCEEDED", library.tasks().single().status)
        library.retryUnindexed(document.id, document.version)
        assertEquals("QUEUED", library.tasks().single().status)
        assertEquals(0, library.tasks().single().attempts)
        assertTrue(library.processNext())
        assertEquals("OCR_REQUIRED", library.documents().single().degradation)
    }

    @Test fun retryDoesNotReplaceExistingIndexOrNoteAnchors() {
        val source = root.resolve("native.txt").apply { writeText("Existing text with notes") }
        val library = LocalLibrary(database)
        val document = library.import(source)
        assertTrue(library.processNext())
        val note = library.saveNote(document.id, document.version, 0, "Do not move this anchor")
        Storage(database).write { db ->
            db.execute("UPDATE version SET degradation='OCR_REQUIRED' WHERE hash=?", document.version)
        }
        assertFailsWith<IllegalArgumentException> { library.retryUnindexed(document.id) }
        assertEquals(note, library.notes(document.id).single())
        assertEquals("Existing text with notes", library.search("Existing").single().block.text)
    }
}
