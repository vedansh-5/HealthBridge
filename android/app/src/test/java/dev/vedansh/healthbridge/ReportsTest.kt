package dev.vedansh.healthbridge

import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportsTest {
    private val today = LocalDate.of(2025, 1, 31)
    private val zone = ZoneId.of("Asia/Kolkata")

    private fun day(date: LocalDate, checked: List<String>, readings: JSONObject) =
        JSONObject().put("source", ZEPP).put("zone", zone.id).put("day", date.toString())
            .put("captured_at", "2025-01-31T06:30:00Z")
            .put("checked", JSONArray(checked)).put("metrics", readings)

    @Test fun sleepByWakeDateSeparatesStageDurationFromElapsedTime() {
        val request = ReportRequest(ZEPP, zone, DateSpan(today, today), setOf("sleep"))
        val session = JSONObject().put("start", "2025-01-30T17:30:00Z")
            .put("end", "2025-01-31T01:30:00Z").put("type", "sleep")
        val reading = JSONObject().put("sleep", JSONObject().put("sessions", JSONArray().put(session)))
        val report = Report(request, listOf(day(today, listOf("sleep"), reading)))
        assertTrue(report.text().contains("stages unavailable"))
        assertFalse(report.text().contains("recorded asleep"))
        session.put("stages_ms", JSONObject().put("deep", 3_600_000).put("light", 18_000_000)
            .put("awake", 1_800_000).put("rem", 3_600_000).put("unknown", 1_800_000))
        val result = report.text()
        assertTrue(result.contains("Jan 30 23:00–Jan 31 07:00"))
        assertTrue(result.contains("8h 0m elapsed"))
        assertTrue(result.contains("7h 0m recorded asleep"))
        assertTrue(result.contains("awake 30 min"))
        assertTrue(result.contains("REM 1h 0m"))
    }

    @Test fun previousPeriodKeepsZerosMissingDaysAndDeclinedMetricsDistinct() {
        val request = ReportRequest(ZEPP, zone, DateSpan(today.minusDays(1), today),
            setOf("steps", "workouts", "weight_kg", "heart_rate_bpm"), compare = true)
        val checked = listOf("steps", "workouts", "heart_rate_bpm")
        val rows = (0L..3L).map { offset ->
            val readings = JSONObject()
            if (offset > 0) readings.put("steps", JSONObject().put("total", (offset - 1) * 10))
            if (offset > 1) {
                val mean = if (offset == 2L) 60 else 80
                val count = if (offset == 2L) 3 else 1
                readings.put("heart_rate_bpm", JSONObject().put("stats",
                    JSONObject().put("mean", mean).put("count", count).put("min", 50).put("max", 90)))
            }
            day(request.first.plusDays(offset), checked, readings)
        }
        val report = Report(request, rows)
        val result = report.text()
        assertEquals(listOf("steps", "heart_rate_bpm"), report.observed)
        assertEquals(setOf("weight_kg"), report.missing)
        assertEquals(setOf("workouts"), report.empty)
        assertTrue(result.contains("65 bpm sample mean"))
        assertTrue(result.contains("30 total, 15 per recorded day"))
        assertTrue(result.contains("0 total, 0 per recorded day · 1/2 days"))
        assertTrue(result.contains("Today is still in progress"))
    }

    @Test fun workoutOnlyReportsAvailableDetails() {
        val request = ReportRequest(ZEPP, zone, DateSpan(today, today), setOf("workouts"))
        val session = JSONObject().put("type", "strength_training").put("start", "2025-01-31T02:00:00Z")
            .put("end", "2025-01-31T03:00:00Z")
        val workouts = JSONObject().put("sessions", JSONArray().put(session))
        val report = Report(request, listOf(day(today, listOf("workouts"), JSONObject().put("workouts", workouts))))
        assertTrue(report.text().contains("strength training"))
        assertFalse(report.text().contains("reps"))
        session.put("lap_count", 2).put("segments", JSONArray()
            .put(JSONObject().put("type", "bench_press").put("duration_ms", 30_000).put("repetitions", 8))
            .put(JSONObject().put("type", "rest").put("duration_ms", 45_000)))
        val text = report.text()
        assertTrue(text.contains("2 laps"))
        assertTrue(text.contains("bench press · 8 reps · 30 s"))
        assertTrue(text.contains("rest · 45 s"))
        assertFalse(text.contains("0 reps"))
    }

    @Test fun selectionAndDateLimits() {
        assertEquals(Topic.GYM, inferTopic("What did I do at the gym?"))
        assertEquals(Topic.SLEEP, inferTopic("How did I sleep last night?"))
        assertEquals(DateSpan(today, today), inferRange("last night", Topic.SLEEP, today))
        assertEquals(14L, inferRange("Steps in the past 14 days", Topic.ACTIVITY, today).length)
        assertEquals(today.minusDays(1), inferRange("yesterday", Topic.HEART, today).last)
        assertEquals(today.minusDays(31), DateSpan(today.minusDays(30), today).previous().last)
        assertThrows(IllegalArgumentException::class.java) { DateSpan(today.minusDays(31), today) }
        assertThrows(IllegalArgumentException::class.java) { DateSpan(today.plusDays(1), today) }
        assertThrows(IllegalArgumentException::class.java) {
            ReportRequest(ZEPP, zone, DateSpan(today, today), setOf("unsupported"))
        }
    }
}
