package reader.windows

import reader.windows.ai.DemoRag
import reader.windows.ai.Evidence
import reader.windows.ai.Gateway
import reader.windows.local.LocalLibrary
import reader.windows.sync.runSync
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if (args.isEmpty() || args[0] == "help") {
        println("""Intelligent Reader (Windows)
            |import <file> [document-id]    import, or explicitly register a new version
            |process                      process persisted tasks
            |retry <document-id>          requeue an unindexed failed or OCR-required document
            |tasks | list                  inspect local state
            |read <document-id>            read page/section blocks
            |search <phrase> [document-id] full-text search, optionally scoped to a document
            |note <document-id> <version> <block> <text>
            |notes <document-id>
            |position <document-id> [<version> <block>]
            |export <document-id> <new-file>  export notes as Markdown
            |ask <document-id> <search-phrase> <question>  preview and confirm demo AI evidence
            |ask across <search-phrase> <question>        preview excerpts from up to three local files
            |ask cancel <query-id>          cancel a submitted demo query
            |gui                          open the Windows desktop reader
            |sync pull|status            inspect remote progress without changing local reading positions
            |sync inspect <operation-id> compare queued and last observed progress locally
            |sync resolve <operation-id> confirm local-only requeue of blocked revision conflict
            |sync rebase                 rebuild observed progress from a newer epoch after confirmation
            |sync queue <document-id> <expected-remote-revision> | sync push|discard <operation-id>
            |""".trimMargin())
        return
    }
    if (args.contentEquals(arrayOf("gui"))) {
        openDesktopReader()
        return
    }
    try {
        runCommand(args)
    } catch (failure: IllegalArgumentException) {
        System.err.println(failure.message ?: "INVALID_ARGUMENTS")
        exitProcess(2)
    } catch (_: java.nio.file.FileAlreadyExistsException) {
        System.err.println("DESTINATION_EXISTS")
        exitProcess(1)
    } catch (_: java.io.IOException) {
        System.err.println("LOCAL_IO_FAILED")
        exitProcess(1)
    } catch (_: java.sql.SQLException) {
        System.err.println("LOCAL_DATABASE_ERROR")
        exitProcess(1)
    } catch (failure: IllegalStateException) {
        System.err.println(failure.message ?: "TASK_FAILED")
        exitProcess(1)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        System.err.println("INTERRUPTED")
        exitProcess(1)
    }
}

private fun runCommand(args: Array<String>) {
    if (args.size == 3 && args[0] == "ask" && args[1] == "cancel") {
        println("Demo query status: ${demoGateway().cancel(args[2])}")
        return
    }
    if (args[0] == "sync") {
        runSync(args, databasePath())
        return
    }
    val library = LocalLibrary(databasePath())
    fun arg(index: Int) = requireNotNull(args.getOrNull(index)) { "INVALID_ARGUMENTS (see help)" }
    fun length(vararg values: Int) = require(args.size in values) { "INVALID_ARGUMENTS (see help)" }
    when (args[0]) {
        "import" -> { length(2, 3); println(library.import(Path.of(arg(1)), args.getOrNull(2))) }
        "process" -> { length(1); var count = 0; while (library.processNext()) count++; println("Processed tasks: $count") }
        "retry" -> { length(2); library.retryUnindexed(arg(1)); println("Task queued for retry") }
        "tasks" -> { length(1); library.tasks().forEach(::println) }
        "list" -> { length(1); library.documents().forEach(::println) }
        "read" -> {
            length(2)
            val document = library.documents().find { it.id == arg(1) } ?: throw IllegalArgumentException("DOCUMENT_NOT_FOUND")
            println(document)
            library.blocks(document.id).forEach { println("[${it.ordinal}] ${it.page ?: "-"} ${it.heading.orEmpty()}\n${it.text}\n") }
        }
        "search" -> { length(2, 3); library.search(arg(1), args.getOrNull(2)).forEach(::println) }
        "note" -> { length(5); println(library.saveNote(arg(1), arg(2), arg(3).toInt(), arg(4))) }
        "notes" -> { length(2); library.notes(arg(1)).forEach(::println) }
        "position" -> {
            length(2, 4)
            if (args.size == 4) library.savePosition(arg(1), arg(2), arg(3).toInt())
            println(library.position(arg(1)) ?: "NO_POSITION")
        }
        "export" -> {
            length(3)
            val notes = library.notes(arg(1))
            require(notes.isNotEmpty()) { "NO_NOTES" }
            Files.writeString(Path.of(arg(2)), formatNotesMarkdown(notes), CREATE_NEW, WRITE)
        }
        "ask" -> {
            length(4)
            val rag = DemoRag(library, demoGateway())
            val accepted: (String) -> Unit = { id ->
                println("Demo query ID: $id (use ask cancel $id in another terminal)")
                System.out.flush()
            }
            fun approve(excerpts: List<Evidence>): Boolean {
                val titles = library.documents().associate { it.id to it.title }
                println("Demo gateway will receive the question and ${excerpts.size} excerpt(s); source titles stay local:")
                excerpts.forEach { evidence ->
                    println("${titles[evidence.documentId] ?: "Local source"}:\n${evidence.text}")
                }
                print("Type YES to send once: ")
                System.out.flush()
                return readlnOrNull() == "YES"
            }
            val answer = if (arg(1) == "across") rag.askAcross(arg(2), arg(3), accepted, ::approve)
                else rag.ask(arg(1), arg(2), arg(3), accepted) { approve(listOf(it)) }
            if (answer == null) println("LOCAL_ONLY: no eligible evidence or consent not granted") else {
                println(answer.text)
                answer.citations.forEach { citation ->
                    val evidence = citation.evidence
                    println(if (evidence == null) "Citation: ${citation.status}"
                        else "Citation: ${citation.status}; version ${evidence.version.take(12)}")
                }
            }
        }
        else -> throw IllegalArgumentException("UNKNOWN_COMMAND (see help)")
    }
}

internal fun demoGateway(loopbackOnly: Boolean = false): Gateway {
    require(System.getenv("READER_ALLOW_DEMO_AI") == "true") { "DEMO_AI_DISABLED" }
    return Gateway(URI.create(System.getenv("READER_GATEWAY_URL") ?: "http://127.0.0.1:8080"),
        requireNotNull(System.getenv("READER_ACCESS_TOKEN")) { "ACCESS_TOKEN_REQUIRED" }, loopbackOnly)
}

internal fun documentGateway(): Gateway = Gateway(
    URI.create(System.getenv("READER_GATEWAY_URL") ?: "http://127.0.0.1:8080"),
    requireNotNull(System.getenv("READER_ACCESS_TOKEN")) { "ACCESS_TOKEN_REQUIRED" }, loopbackOnly = true, live = true
)

internal fun databasePath(): Path = System.getenv("READER_LOCAL_DB")?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
    ?: Path.of(System.getenv("LOCALAPPDATA") ?: System.getProperty("user.home"), "IntelligentReader", "reader.db")
