package reader.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ReadingProgressContractTest {
    @Test fun matchesWindowsNameUuidGoldens() {
        assertEquals("738c58b1-ada4-3609-8bdd-f0a7f74b023a",
            ReadingProgressContract.entityId("0".repeat(64)))
        assertEquals("c861a449-f8f7-33b3-8934-f9572c3d3725",
            ReadingProgressContract.entityId("a".repeat(64)))
        assertEquals("33076ecb-3302-3579-a481-76a1ab57cba5",
            ReadingProgressContract.entityId("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"))
    }

    @Test fun rejectsInvalidVersionHashesInsteadOfNormalizingThem() {
        listOf("", "0".repeat(63), "0".repeat(65), "A".repeat(64), "g".repeat(64),
            " ${"0".repeat(64)}", "${"0".repeat(64)}\n").forEach { versionHash ->
            assertEquals("INVALID_VERSION_HASH",
                assertFailsWith<IllegalArgumentException> { ReadingProgressContract.entityId(versionHash) }.message)
        }
    }

    @Test fun matchesWindowsOneBasedTruncatedPercentGoldens() {
        listOf(
            Triple(0, 2, 50), Triple(0, 3, 33), Triple(1, 3, 66), Triple(2, 3, 100),
            Triple(0, 101, 0), Triple(98, 100, 99), Triple(99, 100, 100),
            Triple(Int.MAX_VALUE - 1, Int.MAX_VALUE, 100)
        ).forEach { (ordinal, total, expected) ->
            assertEquals(expected, ReadingProgressContract.percent(ordinal, total))
        }
    }

    @Test fun rejectsInvalidReadingBounds() {
        listOf(
            -1 to 1, 0 to 0, 0 to -1, 1 to 1, 2 to 1,
            Int.MAX_VALUE to Int.MAX_VALUE
        ).forEach { (ordinal, total) ->
            assertEquals("INVALID_READING_POSITION",
                assertFailsWith<IllegalArgumentException> { ReadingProgressContract.percent(ordinal, total) }.message)
        }
    }
}
