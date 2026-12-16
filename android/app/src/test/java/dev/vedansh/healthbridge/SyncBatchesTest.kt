package dev.vedansh.healthbridge

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncBatchesTest {
    private val start = LocalDate.of(2024, 2, 20)
    private fun day(offset: Long) = start.plusDays(offset)

    @Test fun completeHistoryIncludesLeapDayAndPartialFinalBatch() {
        assertEquals(listOf(DateSpan(start, day(20)), DateSpan(day(21), day(41)), DateSpan(day(42), day(42))),
            syncBatches(start, day(42), null).toList())
        assertEquals(listOf(DateSpan(start, start)), syncBatches(start, start, null).toList())
    }

    @Test fun sparseDatesOnlyReadAdjacentChangedDaysWithinScope() {
        val changes = setOf(day(28), day(3), day(-1), day(2), day(90), day(7))
        assertEquals(listOf(DateSpan(day(2), day(3)), DateSpan(day(7), day(7)), DateSpan(day(28), day(28))),
            syncBatches(start, day(28), changes).toList())
        assertEquals(emptyList<DateSpan>(), syncBatches(start, day(28), emptySet()).toList())
    }

    @Test fun detailedUploadsUseSmallerContinuousBatches() {
        assertEquals(listOf(DateSpan(start, day(6)), DateSpan(day(7), day(13)), DateSpan(day(14), day(14))),
            syncBatches(start, day(14), null, 7).toList())
    }
}
