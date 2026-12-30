package reader.windows

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DemoQueryStateTest {
    @Test fun cancellationIsAvailableOnlyAfterAcceptanceAndOnlyOnceAtATime() {
        val query = DemoQueryState("accepted-id")
        assertTrue(query.canCancel)
        assertTrue(query.requestCancel())
        assertFalse(query.requestCancel())
        query.confirmCancel("cancelled")
        assertEquals("cancelled", query.cancelStatus)
        assertFalse(query.canCancel)
    }

    @Test fun unconfirmedCancellationCanBeRetriedWhileTheQueryIsRunning() {
        val query = DemoQueryState("accepted-id")
        assertTrue(query.requestCancel())
        query.cancelUnconfirmed()
        assertEquals(null, query.cancelStatus)
        assertTrue(query.cancellationUnconfirmed)
        assertTrue(query.requestCancel())
        assertFalse(query.cancellationUnconfirmed)
        query.finish()
        query.cancelUnconfirmed()
        assertTrue(query.cancellationUnconfirmed)
        assertFalse(query.canCancel)
    }

    @Test fun aCompletedOrFailedCancelResponseDoesNotClaimCancellation() {
        for (status in listOf("completed", "failed")) {
            val query = DemoQueryState("accepted-id")
            assertTrue(query.requestCancel())
            query.confirmCancel(status)
            assertEquals(status, query.cancelStatus)
            assertFalse(query.canCancel)
        }
    }

    @Test fun aLateCancelResponseCannotReenableAFinishedQuery() {
        val query = DemoQueryState("accepted-id")
        assertTrue(query.requestCancel())
        query.finish()
        query.confirmCancel("completed")
        assertEquals("completed", query.cancelStatus)
        assertFalse(query.canCancel)
    }
}
