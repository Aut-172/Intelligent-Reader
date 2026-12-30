package reader.androidapp

import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import reader.core.ReadingProgressContract

class ProgressOutboxDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val storageId = "test-${UUID.randomUUID()}"
    private val scope = ProgressCredentialScope(
        "https://gateway.example.test:8443", UUID.randomUUID().toString(), UUID.randomUUID().toString(),
    )
    private val bindingId = UUID.randomUUID().toString()
    private val documentId = UUID.randomUUID().toString()
    private val createdAt = "2026-01-02T03:04:05Z"

    @After fun cleanup() {
        context.deleteDatabase("progress-outbox-$storageId.db")
    }

    private fun preview(number: Int = 1, percent: Int = 50): ReadingProgressPreview {
        val hash = number.toString(16).padStart(64, '0')
        return ReadingProgressPreview(ReadingProgressContract.entityId(hash), hash, percent)
    }

    private fun queue(outbox: ProgressOutbox, scope: ProgressCredentialScope = this.scope,
                      preview: ReadingProgressPreview = preview(), operationId: String = UUID.randomUUID().toString(),
                      clientCreatedAt: String? = createdAt): ProgressOutboxItem = outbox.enqueue(
        scope, bindingId, documentId, preview, 3, 7, 2, operationId, clientCreatedAt,
    )

    @Test fun reopenPreservesExactOperationFingerprintAndLocalGuards() {
        val operationId = UUID.randomUUID().toString()
        val queued = ProgressOutbox(context, storageId).use { outbox -> queue(outbox, operationId = operationId) }
        assertEquals(ProgressOutboxStatus.QUEUED, queued.status)
        assertEquals(createdAt, queued.clientCreatedAt)
        assertEquals(bindingId, queued.bindingId)
        assertEquals(documentId, queued.documentId)
        ProgressOutbox(context, storageId).use { reopened ->
            assertEquals(queued, reopened.get(scope, operationId))
            assertEquals(listOf(queued), reopened.pending(scope))
            assertEquals(queued, queue(reopened, operationId = operationId))
            assertEquals(queued, reopened.enqueue(scope, bindingId, documentId, preview(), 3, 7, 2))
            assertThrows(IllegalArgumentException::class.java) {
                reopened.enqueue(scope, bindingId, documentId, preview(percent = 51), 3, 7, 2)
            }
            assertThrows(IllegalArgumentException::class.java) {
                reopened.enqueue(scope, bindingId, documentId, preview(), 3, 7, 2,
                    clientCreatedAt = "2026-01-02T03:04:06Z")
            }
            assertThrows(IllegalArgumentException::class.java) {
                reopened.enqueue(scope, UUID.randomUUID().toString(), documentId, preview(), 3, 7, 2)
            }
            assertThrows(IllegalArgumentException::class.java) {
                reopened.enqueue(scope, bindingId, documentId, preview(), 4, 7, 2)
            }
            assertThrows(IllegalArgumentException::class.java) {
                reopened.enqueue(scope, bindingId, documentId, preview(), 3, 8, 2)
            }
            assertThrows(IllegalArgumentException::class.java) {
                reopened.enqueue(scope, bindingId, documentId, preview(), 3, 7, 3)
            }
            assertEquals(listOf(queued), reopened.pending(scope))
        }
    }

    @Test fun scopeAndOperationCasPreventCrossSessionOrStaleTransitions() {
        val other = ProgressCredentialScope(scope.gatewayOrigin, UUID.randomUUID().toString(), scope.deviceId)
        ProgressOutbox(context, storageId).use { outbox ->
            val queued = queue(outbox)
            assertNull(outbox.get(other, queued.operationId))
            assertFalse(outbox.ack(other, queued.operationId, 8))
            assertThrows(IllegalArgumentException::class.java) {
                queue(outbox, scope = other, preview = preview(2), operationId = queued.operationId)
            }
            assertFalse(outbox.block(other, queued.operationId, "REVISION_CONFLICT"))
            assertFalse(outbox.retry(other, queued.operationId))
            assertFalse(outbox.ack(scope, UUID.randomUUID().toString(), 8))
            assertFalse(outbox.ack(scope, queued.operationId, 2))
            assertTrue(outbox.block(scope, queued.operationId, "REVISION_CONFLICT"))
            assertFalse(outbox.block(scope, queued.operationId, "OTHER"))
            assertFalse(outbox.ack(scope, queued.operationId, 8))
            val blocked = requireNotNull(outbox.get(scope, queued.operationId))
            assertEquals(ProgressOutboxStatus.BLOCKED, blocked.status)
            assertEquals("REVISION_CONFLICT", blocked.errorCode)
            assertTrue(outbox.retry(scope, queued.operationId))
            assertFalse(outbox.retry(scope, queued.operationId))
            val retry = requireNotNull(outbox.get(scope, queued.operationId))
            assertEquals(queued.copy(status = ProgressOutboxStatus.QUEUED), retry)
            assertTrue(outbox.ack(scope, queued.operationId, 8))
            assertFalse(outbox.ack(scope, queued.operationId, 9))
            assertFalse(outbox.retry(scope, queued.operationId))
            assertEquals(queued.copy(status = ProgressOutboxStatus.ACKED, confirmedRevision = 8),
                outbox.get(scope, queued.operationId))
            assertTrue(outbox.pending(scope).isEmpty())
            assertNotNull(queue(outbox, preview = preview()))
        }
    }

    @Test fun loopbackScopeSurvivesReopenAndInputIsBounded() {
        val lab = ProgressCredentialScope.loopbackLab(
            "http://127.0.0.1:8080", scope.sessionId, scope.deviceId,
        )
        ProgressOutbox(context, storageId).use { outbox -> queue(outbox, scope = lab) }
        ProgressOutbox(context, storageId).use { outbox ->
            assertEquals(lab, outbox.pending(lab).single().scope)
            assertTrue(outbox.pending(scope).isEmpty())
            assertThrows(IllegalArgumentException::class.java) {
                outbox.enqueue(scope, bindingId, documentId, preview(), 0, 7, 2)
            }
            assertThrows(IllegalArgumentException::class.java) {
                outbox.enqueue(scope, bindingId, documentId, preview(), 3, 7, 8)
            }
            assertThrows(IllegalArgumentException::class.java) {
                outbox.enqueue(scope, bindingId, documentId, preview(percent = 101), 3, 7, 2)
            }
            assertThrows(IllegalArgumentException::class.java) {
                outbox.enqueue(scope, bindingId, documentId, preview(), 3, 7, 2,
                    clientCreatedAt = "not-an-instant")
            }
            assertThrows(IllegalArgumentException::class.java) {
                outbox.block(lab, outbox.pending(lab).single().operationId, "secret:token")
            }
        }
    }

    @Test fun discardIsExplicitScopedAndCannotDeleteAcknowledgedOperation() {
        val other = ProgressCredentialScope(scope.gatewayOrigin, UUID.randomUUID().toString(), scope.deviceId)
        ProgressOutbox(context, storageId).use { outbox ->
            val queued = queue(outbox)
            assertFalse(outbox.discard(other, queued.operationId))
            assertEquals(queued, outbox.get(scope, queued.operationId))
            assertTrue(outbox.discard(scope, queued.operationId))
            assertFalse(outbox.discard(scope, queued.operationId))
            assertNull(outbox.get(scope, queued.operationId))

            val blocked = queue(outbox)
            assertTrue(outbox.block(scope, blocked.operationId, "REVISION_CONFLICT"))
            assertTrue(outbox.discard(scope, blocked.operationId))
            assertNull(outbox.get(scope, blocked.operationId))

            val acknowledged = queue(outbox)
            assertTrue(outbox.ack(scope, acknowledged.operationId, 8))
            assertFalse(outbox.discard(other, acknowledged.operationId))
            assertFalse(outbox.discard(scope, acknowledged.operationId))
            assertEquals(ProgressOutboxStatus.ACKED, outbox.get(scope, acknowledged.operationId)?.status)
        }
    }

    @Test fun fullOutboxRejectsNewActiveItemAndPrunesOnlyAcknowledgedHistory() {
        ProgressOutbox(context, storageId).use { outbox ->
            val first = queue(outbox, preview = preview(1))
            for (number in 2..256) queue(outbox, preview = preview(number))
            assertEquals(256, outbox.pending(scope).size)
            assertThrows(IllegalStateException::class.java) { queue(outbox, preview = preview(257)) }
            assertEquals(first, outbox.get(scope, first.operationId))
            assertTrue(outbox.ack(scope, first.operationId, 8))
            queue(outbox, preview = preview(257))
            assertNull(outbox.get(scope, first.operationId))
            assertEquals(256, outbox.pending(scope).size)
        }
    }
}
