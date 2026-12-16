package dev.vedansh.healthbridge

import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class HevyReviewTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val day = "2025-01-03"
    private val start = "2025-01-03T09:00:12Z"
    private val end = "2025-01-03T09:30:45Z"
    private fun session(begin: String = start, finish: String = end) =
        JSONObject().put("start", begin).put("end", finish)
    private fun part() = JSONObject().put("type", "bench_press").put("repetitions", 8)
    private fun live(vararg sessions: JSONObject) = JSONObject().put("source", HEVY).put("day", day)
        .put("checked", JSONArray().put("workouts")).put("metrics", JSONObject().apply {
            if (sessions.isNotEmpty()) put("workouts", JSONObject().put("sessions", JSONArray(sessions.toList())))
        })
    private fun exported(finish: String = "2025-01-03T09:30:00Z") = JSONObject().put("source", HEVY)
        .put("hevy_export", JSONArray().put(session("2025-01-03T09:00:00Z", finish)))

    @Test fun reportsMissingFieldsWithoutCountingRestOrGuessingLoads() {
        val segments = JSONArray().put(JSONObject().put("type", "rest")).put(JSONObject().put("type", "pause"))
        val row = session().put("segments", segments)
        assertEquals("session_only", hevyCoverage(row))
        val bench = part()
        segments.put(bench)
        assertEquals("no_load_recorded", hevyCoverage(row))
        bench.put("weight_kg", 0.0)
        assertEquals("reps_and_load", hevyCoverage(row))
        segments.put(part())
        assertEquals("partial_reps_or_load", hevyCoverage(row))
        assertEquals("no_reps_recorded", hevyCoverage(session().put("segments", JSONArray().put(JSONObject()))))
    }

    @Test fun sameDayReplacementClearsOnlyAfterCorrectionOrDeletion() {
        val index = HevyReview()
        index.record(live(session()).put("source", ZEPP))
        assertNull(index.notice(zone))
        index.record(live(session()))
        assertTrue(index.notice(zone)!!.contains("No exercise"))
        index.record(live(session().put("segments", JSONArray().put(part()))))
        assertTrue(index.notice(zone)!!.contains("No weight"))
        assertFalse(index.state.toString().contains("bench_press"))
        index.record(live(session().put("segments", JSONArray().put(part().put("weight_kg", 15)))))
        assertNull(index.notice(zone))
        index.record(live(session()))
        index.record(live())
        assertNull(index.notice(zone))
    }

    @Test fun exportAndLiveSyncCanArriveInEitherOrder() {
        for (first in listOf(true, false)) {
            val index = HevyReview()
            if (first) index.record(exported())
            index.record(live(session()))
            if (!first) {
                index.record(exported("2025-01-03T09:40:00Z"))
                assertNotNull(index.notice(zone))
                index.record(exported())
            }
            val reopened = HevyReview(JSONObject(index.state.toString()))
            assertNull(reopened.notice(zone))
            reopened.record(live(session(), session("2025-01-03T09:00:45Z", end)))
            assertNotNull(reopened.notice(zone))
        }
    }
}
