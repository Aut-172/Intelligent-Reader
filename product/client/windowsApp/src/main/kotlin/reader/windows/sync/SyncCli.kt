package reader.windows.sync

import java.net.URI
import java.nio.file.Path
import java.util.UUID

internal fun configuredSyncRemote(): ProgressHttp {
    require(System.getenv("READER_ALLOW_SYNC") == "true") { "SYNC_DISABLED" }
    val session = UUID.fromString(requireNotNull(System.getenv("READER_SYNC_SESSION_ID")) { "SYNC_SESSION_ID_REQUIRED" })
    val device = UUID.fromString(requireNotNull(System.getenv("READER_SYNC_DEVICE_ID")) { "SYNC_DEVICE_ID_REQUIRED" })
    return ProgressHttp(URI.create(System.getenv("READER_GATEWAY_URL") ?: "http://127.0.0.1:8080"),
        requireNotNull(System.getenv("READER_ACCESS_TOKEN")) { "ACCESS_TOKEN_REQUIRED" }, session, device)
}

internal fun runSync(args: Array<String>, path: Path) {
    val remote = configuredSyncRemote()
    val sync = ProgressSync(path, remote.scope, remote.device, remote)
    fun need(size: Int) = require(args.size == size) { "INVALID_ARGUMENTS (see help)" }
    when (args.getOrNull(1)) {
        "pull" -> { need(2); println("Observed progress updates: ${sync.pull().changes.size}; local reading positions unchanged.") }
        "rebase" -> {
            need(2)
            println("Rebuild the local remote-progress snapshot from a newer sync epoch? Local positions and notes stay unchanged. Type YES to proceed:")
            if (readlnOrNull() == "YES") println(sync.rebase()) else println("SYNC_NOT_REBASED")
        }
        "queue" -> { need(4); println(sync.queue(args[2], args[3].toLong())) }
        "push" -> {
            need(3)
            println("Send the queued version hash and reading percentage to the local gateway once? Type YES to proceed:")
            if (readlnOrNull() == "YES") println(sync.push(args[2])) else println("SYNC_NOT_SENT")
        }
        "status" -> {
            need(2)
            sync.outbox().forEach(::println)
            sync.activeDiagnostics().forEach { println("${it.inspection.operation.id}: ${it.guidance}") }
            sync.observed().forEach(::println)
            println("Local snapshot only. No request sent and no reading progress changed.")
        }
        "inspect" -> {
            need(3)
            val result = sync.inspect(args[2])
            println(result.operation)
            println("Queued: ${result.queuedPercent}%; base revision: ${result.baseRevision}; current local version: ${result.currentLocalVersion}")
            val observed = result.lastObserved
            println(when {
                observed == null -> "No remote progress observed in this local snapshot."
                observed.deleted -> "Last observed: deleted at revision ${observed.revision}."
                else -> "Last observed: ${observed.percent}% at revision ${observed.revision}."
            })
            println("Snapshot only. No request sent and no reading progress changed.")
        }
        "resolve" -> {
            need(3)
            val preview = sync.resolution(args[2])
            println("Discard blocked operation ${preview.operation.id} and queue a NEW local position operation?")
            println("Version: ${preview.version}; local: ${preview.localPercent}%; last observed: ${preview.remotePercent}% at revision ${preview.observedRevision}; epoch: ${preview.epoch}.")
            println("This only changes the local outbox. It will not send a request or change your reading position. Type YES to proceed:")
            if (readlnOrNull() == "YES") println(sync.resolve(args[2], preview)) else println("SYNC_NOT_RESOLVED")
        }
        "discard" -> { need(3); println(sync.discard(args[2])); println("Local discard cannot undo a request the gateway already accepted.") }
        else -> throw IllegalArgumentException("INVALID_SYNC_COMMAND (see help)")
    }
}
