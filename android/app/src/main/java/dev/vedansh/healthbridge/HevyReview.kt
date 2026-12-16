package dev.vedansh.healthbridge

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import org.json.JSONArray
import org.json.JSONObject

/** Keep the minimum local index for the review card in the encrypted sync preferences. */
internal class HevyReview(val state: JSONObject = JSONObject()) {
    private fun section(key: String) = state.optJSONObject(key) ?: JSONObject().also { state.put(key, it) }
    private val days = section("observed")
    private val exports = section("exports")

    // A Health Connect day replaces its earlier observations, including a deletion.
    fun record(snapshot: JSONObject) {
        if (snapshot.optString("source") != HEVY) return
        val archive = snapshot.optJSONArray("hevy_export")
        if (archive != null) {
            for (i in 0 until archive.length()) {
                val entry = archive.getJSONObject(i)
                exports.put(entry.getString("start"), entry.getString("end"))
            }
            return
        }
        val checked = snapshot.getJSONArray("checked")
        if ((0 until checked.length()).none { checked.getString(it) == "workouts" }) return
        val records = snapshot.getJSONObject("metrics").optJSONObject("workouts")?.optJSONArray("sessions")
        val rows = JSONArray()
        for (i in 0 until (records?.length() ?: 0)) {
            val session = requireNotNull(records).getJSONObject(i)
            rows.put(JSONObject().put("start", session.getString("start")).put("end", session.getString("end"))
                .put("coverage", hevyCoverage(session)))
        }
        val day = snapshot.getString("day")
        if (rows.length() == 0) days.remove(day) else days.put(day, rows)
    }

    // CSV timestamps can be rounded down to a minute. Both endpoints must match a
    // single session. The export never fills in timestamps for individual sets.
    fun notice(zone: ZoneId): String? {
        val pending = mutableListOf<Pair<Instant, String>>()
        for (day in days.keys()) {
            val sessions = days.getJSONArray(day)
            val ranges = (0 until sessions.length()).map {
                val s = sessions.getJSONObject(it)
                Instant.parse(s.getString("start")) to Instant.parse(s.getString("end"))
            }
            val covered = mutableSetOf<Int>()
            for (unit in listOf(ChronoUnit.NANOS, ChronoUnit.SECONDS, ChronoUnit.MINUTES)) {
                val groups = ranges.indices.groupBy { i ->
                    ranges[i].first.truncatedTo(unit) to ranges[i].second.truncatedTo(unit)
                }
                for ((range, indices) in groups) {
                    if (indices.size == 1 && exports.optString(range.first.toString()) == range.second.toString()) {
                        covered.add(indices.single())
                    }
                }
            }
            for ((i, range) in ranges.withIndex()) {
                if (i in covered) continue
                val flag = sessions.getJSONObject(i).getString("coverage")
                if (flag != "reps_and_load") pending.add(range.first to flag)
            }
        }
        val latest = pending.maxByOrNull { it.first } ?: return null
        val date = latest.first.atZone(zone).format(DateTimeFormatter.ofPattern("d MMM yyyy"))
        val text = when (latest.second) {
            "session_only" -> "No exercise segments"
            "no_reps_recorded" -> "No reps recorded"
            "no_load_recorded" -> "No weight recorded"
            else -> "Some segments lack reps or weight"
        }
        return "$date · $text" + if (pending.size > 1) " · ${pending.size - 1} more to review" else ""
    }
}

internal fun hevyCoverage(session: JSONObject): String {
    val segments = session.optJSONArray("segments") ?: return "session_only"
    var rows = 0
    var reps = 0
    var loads = 0
    for (i in 0 until segments.length()) {
        val row = segments.getJSONObject(i)
        if (row.optString("type") in listOf("rest", "pause")) continue
        rows++
        if (row.optInt("repetitions") > 0) reps++
        if (!row.isNull("weight_kg")) loads++
    }
    return when {
        rows == 0 -> "session_only"
        reps == 0 -> "no_reps_recorded"
        loads == 0 -> "no_load_recorded"
        reps < rows || loads < rows || session.optInt("omitted_segments") > 0 -> "partial_reps_or_load"
        else -> "reps_and_load"
    }
}
