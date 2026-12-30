package reader.windows.sync

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.Assume.assumeTrue
import reader.windows.local.LocalLibrary
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RealAndroidWindowsProgressSyncTest {
    private val mapper = ObjectMapper()

    @Test fun windowsSeedAndConfirmAndroidProgressWithoutChangingLocalResume() {
        val names = listOf("IR_CROSS_SYNC_URL", "IR_CROSS_SYNC_SESSION_ID", "IR_CROSS_SYNC_DEVICE_ID",
            "IR_CROSS_SYNC_ACCESS_TOKEN", "IR_CROSS_SYNC_SAMPLE_ID", "IR_CROSS_SYNC_DIR", "IR_CROSS_SYNC_PHASE")
        val values = names.associateWith(System::getenv)
        assumeTrue("Set the IR_CROSS_SYNC_* variables to opt in", values.values.any { it != null })
        val environment = names.associateWith { name ->
            values[name]?.takeIf(String::isNotBlank) ?: error("Missing cross-sync fixture variable: $name")
        }
        fun setting(name: String) = environment.getValue("IR_CROSS_SYNC_$name")

        val origin = URI(setting("URL"))
        require(origin.scheme == "http" && origin.host == "127.0.0.1" && origin.port in 1..65535 &&
            origin.path in setOf("", "/") && origin.rawQuery == null && origin.rawFragment == null &&
            origin.rawUserInfo == null) { "SYNC_LOOPBACK_GATEWAY_REQUIRED" }
        val session = UUID.fromString(setting("SESSION_ID"))
        val device = UUID.fromString(setting("DEVICE_ID"))
        val sampleId = setting("SAMPLE_ID")
        require(UUID.fromString(sampleId).toString() == sampleId) { "IR_CROSS_SYNC_SAMPLE_ID must be a canonical UUID" }
        val directory = Path.of(setting("DIR"))
        require(Files.isDirectory(directory)) { "IR_CROSS_SYNC_DIR must be an existing isolated directory" }
        val database = directory.resolve("windows.sqlite")
        val source = directory.resolve("reader-sync-example-$sampleId.txt")
        val seedFile = directory.resolve("windows-seed.json")
        val remote = ProgressHttp(origin, setting("ACCESS_TOKEN"), session, device)
        val sync by lazy { ProgressSync(database, remote.scope, device, remote) }

        when (setting("PHASE")) {
            "windows-seed" -> {
                require(Files.notExists(database) && Files.notExists(source) && Files.notExists(seedFile) &&
                    Files.notExists(directory.resolve("windows-confirm.json"))) {
                    "Cross-sync seed requires a fresh directory; do not overwrite persisted state"
                }
                val contents = "Synthetic reading sample $sampleId\n\nSecond paragraph"
                Files.writeString(source, contents, Charsets.UTF_8, StandardOpenOption.CREATE_NEW)
                val library = LocalLibrary(database)
                val document = library.import(source)
                assertTrue(library.processNext())
                assertEquals(2, library.blocks(document.id).size)
                library.savePosition(document.id, document.version, 0)
                assertEquals(0, library.position(document.id)?.ordinal)
                assertEquals(0L, sync.pull().checkpoint.revision)
                val operation = sync.queue(document.id, 0)
                assertEquals("QUEUED", operation.status)
                val pushed = sync.push(operation.id)
                assertEquals("ACKED", pushed.status)
                val revision = assertNotNull(pushed.confirmed)
                assertEquals(RemoteProgress(progressEntity(document.version), revision, document.version, 50, false),
                    sync.observed().single())
                assertEquals(0, library.position(document.id)?.ordinal)
                publish(seedFile, mapOf(
                    "origin" to origin.toString(), "sessionId" to session.toString(), "deviceId" to device.toString(),
                    "sampleId" to sampleId, "windowsDocumentId" to document.id, "versionHash" to document.version,
                    "entityId" to progressEntity(document.version), "operationId" to operation.id,
                    "seedRevision" to revision
                ))
            }
            "windows-confirm" -> {
                require(Files.isRegularFile(database) && Files.isRegularFile(seedFile) && Files.isRegularFile(source)) {
                    "Run windows-seed and the Android update before windows-confirm"
                }
                val seed = mapper.readTree(Files.readString(seedFile))
                assertEquals(origin.toString(), seed.requiredText("origin"))
                assertEquals(session.toString(), seed.requiredText("sessionId"))
                assertEquals(device.toString(), seed.requiredText("deviceId"))
                assertEquals(sampleId, seed.requiredText("sampleId"))
                val library = LocalLibrary(database)
                val document = library.documents().single { it.id == seed.requiredText("windowsDocumentId") }
                assertEquals("reader-sync-example-$sampleId.txt", document.title)
                assertEquals(seed.requiredText("versionHash"), document.version)
                assertEquals(progressEntity(document.version), seed.requiredText("entityId"))
                assertEquals("Synthetic reading sample $sampleId\n\nSecond paragraph", Files.readString(source, Charsets.UTF_8))
                val before = assertNotNull(library.position(document.id))
                assertEquals(document.version, before.version)
                assertEquals(0, before.ordinal)
                assertFalse(before.stale)
                val seedRevision = seed.requiredLong("seedRevision")
                assertEquals("ACKED", sync.outbox().single { it.id == seed.requiredText("operationId") }.status)
                val batch = sync.pull()
                val observed = sync.observed().single { it.entityId == seed.requiredText("entityId") }
                assertTrue(observed.revision > seedRevision, "Android must commit a newer revision")
                assertEquals(RemoteProgress(progressEntity(document.version), observed.revision, document.version, 100, false),
                    observed)
                assertTrue(batch.changes.contains(observed), "Windows must pull the Android update")
                assertEquals(before, library.position(document.id))
                publish(directory.resolve("windows-confirm.json"), mapOf(
                    "sampleId" to sampleId, "entityId" to observed.entityId, "androidRevision" to observed.revision,
                    "windowsLocalOrdinal" to before.ordinal
                ))
            }
            else -> error("IR_CROSS_SYNC_PHASE must be windows-seed or windows-confirm")
        }
    }

    private fun publish(path: Path, value: Map<String, Any>) {
        val temporary = path.resolveSibling("${path.fileName}.tmp")
        Files.writeString(temporary, mapper.writeValueAsString(value), Charsets.UTF_8, StandardOpenOption.CREATE_NEW)
        Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun JsonNode.requiredText(name: String): String = path(name).textValue()?.takeIf(String::isNotBlank)
        ?: error("Missing cross-sync seed field: $name")

    private fun JsonNode.requiredLong(name: String): Long = path(name).let { field ->
        require(field.isIntegralNumber && field.canConvertToLong() && field.longValue() > 0) {
            "Invalid cross-sync seed field: $name"
        }
        field.longValue()
    }
}
