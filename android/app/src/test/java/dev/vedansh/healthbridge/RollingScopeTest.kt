package dev.vedansh.healthbridge

import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

class RollingScopeTest {
    private val today = LocalDate.of(2025, 1, 31)
    private val zone = ZoneId.of("Asia/Kolkata")

    private fun sample(end: LocalDate): Report {
        val request = ReportRequest(ZEPP, zone, DateSpan(end.minusDays(6), end),
            setOf("steps", "weight_kg", "sleep"), compare = true)
        return Report(request, (0L..13L).map { offset ->
            JSONObject().put("day", request.first.plusDays(offset).toString())
                .put("captured_at", "2025-01-31T05:00:00Z")
                .put("checked", JSONArray().put("steps").put("sleep"))
                .put("metrics", JSONObject().put("steps", JSONObject().put("total", 4321)))
        })
    }

    @Test fun theFileNeverExpandsBeyondReviewedFields() {
        val report = sample(today)
        val saved = RollingScope.from(report, today)
        val json = saved.encode()
        assertEquals(setOf("steps"), saved.keys)
        assertFalse(json.contains("4321"))
        assertFalse(json.contains("weight_kg"))
        assertFalse(json.contains("sleep"))
        val restored = RollingScope.decode(json)
        assertEquals(saved, restored)
        val next = restored.request(today.plusDays(1))
        assertEquals(ZEPP, next.source)
        assertEquals(zone, next.zone)
        assertEquals(7L, next.span.length)
        assertEquals(today.plusDays(1), next.span.last)
        assertEquals(today.minusDays(12), next.first)
    }

    @Test fun completeDaysStayCompleteAndArchivedRangesAreRejected() {
        val scope = RollingScope.from(sample(today.minusDays(1)), today)
        assertEquals(today, scope.request(today.plusDays(1)).span.last)
        assertThrows(IllegalArgumentException::class.java) { RollingScope.from(sample(today.minusDays(2)), today) }
        assertThrows(IllegalArgumentException::class.java) { scope.copy(length = 32) }
        assertThrows(IllegalArgumentException::class.java) { scope.copy(keys = setOf("unknown")) }
    }
}
