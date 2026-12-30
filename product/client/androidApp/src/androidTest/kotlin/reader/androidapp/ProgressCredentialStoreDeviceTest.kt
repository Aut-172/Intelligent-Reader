package reader.androidapp

import androidx.test.platform.app.InstrumentationRegistry
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressCredentialStoreDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val storageId = "test-${UUID.randomUUID()}"
    private val store = ProgressCredentialStore(context, storageId)
    private val file = File(context.noBackupFilesDir, "progress-credential-$storageId.bin")
    private val scope = ProgressCredentialScope(
        "https://gateway.example.test:8443",
        UUID.randomUUID().toString(),
        UUID.randomUUID().toString(),
    )

    @After fun cleanup() = store.delete()

    @Test fun roundTripOverwriteUsesNewIvAndLeavesNoPlaintext() {
        assertNull(store.read(scope))
        store.put(scope, "synthetic-token-1")
        val first = file.readBytes()
        assertEquals("synthetic-token-1", ProgressCredentialStore(context, storageId).read(scope))
        assertFalse(first.toString(Charsets.UTF_8).contains("synthetic-token-1"))
        assertTrue(file.canonicalPath.startsWith(context.noBackupFilesDir.canonicalPath + File.separator))

        store.put(scope, "synthetic-token-1")
        val second = file.readBytes()
        assertFalse(first.sliceArray(16 until 28).contentEquals(second.sliceArray(16 until 28)))
        assertFalse(first.contentEquals(second))
        assertEquals("synthetic-token-1", store.read(scope))
    }

    @Test fun wrongOriginSessionOrDeviceNeverReturnsCredential() {
        store.put(scope, "synthetic-token-2")
        val scopes = listOf(
            scope.copy(gatewayOrigin = "https://other.example.test:8443"),
            scope.copy(sessionId = UUID.randomUUID().toString()),
            scope.copy(deviceId = UUID.randomUUID().toString()),
        )
        scopes.forEach { wrong ->
            assertThrows(SecurityException::class.java) { store.read(wrong) }
        }
        assertEquals("synthetic-token-2", store.read(scope))
    }

    @Test fun tamperingAndTruncationFailClosed() {
        store.put(scope, "synthetic-token-3")
        val original = file.readBytes()
        val altered = original.clone().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
        file.writeBytes(altered)
        assertThrows(SecurityException::class.java) { store.read(scope) }
        file.writeBytes(original.copyOf(20))
        assertThrows(SecurityException::class.java) { store.read(scope) }
    }

    @Test fun interruptedWritePreservesLastCommittedCredential() {
        store.put(scope, "synthetic-token-committed")
        val atomicFile = AtomicFile(file)
        val pending = atomicFile.startWrite()
        pending.write(byteArrayOf(1, 2, 3))
        atomicFile.failWrite(pending)
        assertEquals("synthetic-token-committed", store.read(scope))
    }

    @Test fun oversizedRecordHeaderFailsBeforeAllocation() {
        store.put(scope, "synthetic-token-bounded")
        val bytes = file.readBytes()
        bytes[12] = 0x7f
        file.writeBytes(bytes)
        assertThrows(SecurityException::class.java) { store.read(scope) }
    }

    @Test fun missingKeyCannotBeSilentlyRegenerated() {
        store.put(scope, "synthetic-token-4")
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        keyStore.deleteEntry("reader.progress.credential.$storageId.v1")
        assertThrows(SecurityException::class.java) { store.read(scope) }
        assertThrows(SecurityException::class.java) { store.put(scope, "replacement") }
        store.delete()
        store.put(scope, "new-session-token")
        assertEquals("new-session-token", store.read(scope))
    }

    @Test fun deleteRemovesFileAndKey() {
        store.put(scope, "synthetic-token-5")
        store.delete()
        assertFalse(file.exists())
        assertNull(store.read(scope))
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        assertFalse(keyStore.containsAlias("reader.progress.credential.$storageId.v1"))
    }

    @Test fun rejectsInvalidScopeAndOversizedOrEmptyTokens() {
        listOf("http://gateway.example.test", "https://gateway.example.test/path",
            "https://user@gateway.example.test", "https://gateway.example.test?x=1").forEach { origin ->
            assertThrows(IllegalArgumentException::class.java) {
                ProgressCredentialScope(origin, scope.sessionId, scope.deviceId)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { store.put(scope, "") }
        assertThrows(IllegalArgumentException::class.java) { store.put(scope, "x".repeat(4097)) }
        assertNull(store.read(scope))
    }
}
