package dev.vedansh.healthbridge

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.DataOrigin
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.reflect.KClass
import org.json.JSONArray
import org.json.JSONObject

internal enum class DetailScope(val label: String) {
    SUMMARY("Daily summaries"),
    WORKOUTS("Workout samples and recovery"),
    ALL_HR("All heart rate and workout samples"),
}

/** Keep the exact time reported by the source, including subsecond precision. */
internal class WorkoutSamples(
    private val scope: DetailScope,
    private val zone: ZoneId,
    private val first: LocalDate,
    private val last: LocalDate,
) {
    private class Day {
        val points = JSONObject()
        val intervals = JSONObject()
    }

    private val days = mutableMapOf<LocalDate, Day>()
    private val checked = linkedSetOf<String>()
    private val workouts = mutableListOf<Pair<Instant, Instant>>()
    private val from = first.atStartOfDay(zone).toInstant()
    private val until = last.plusDays(1).atStartOfDay(zone).toInstant()
    private val lookback = first.minusDays(1).atStartOfDay(zone).toInstant()

    fun exercise(start: Instant, end: Instant) {
        if (end.plusSeconds(RECOVERY_WINDOW_SECONDS) >= from && start < until) workouts.add(start to end)
    }

    fun session(record: ExerciseSessionRecord, json: JSONObject) {
        exercise(record.startTime, record.endTime)
        if (record.laps.isEmpty()) return
        val laps = JSONArray()
        for (lap in record.laps) {
            val part = JSONObject().put("start", lap.startTime.toString()).put("end", lap.endTime.toString())
            lap.length?.let { part.put("length_m", it.inMeters) }
            laps.put(part)
        }
        json.put("laps", laps)
    }

    private fun day(time: Instant) = days.getOrPut(time.atZone(zone).toLocalDate()) { Day() }

    private fun JSONObject.add(key: String, record: JSONObject) {
        (optJSONArray(key) ?: JSONArray().also { put(key, it) }).put(record)
    }

    fun point(key: String, at: Instant, value: Double) {
        if (at < from || at >= until) return
        val heart = key == "heart_rate_bpm"
        if (key !in sampleKeys) return
        if (!(heart && scope == DetailScope.ALL_HR) && workouts.none { (start, end) ->
                at >= start && (at < end || heart && at <= end.plusSeconds(RECOVERY_WINDOW_SECONDS))
            }) return
        day(at).points.add(key, JSONObject().put("at", at.toString()).put("value", value))
    }

    private fun interval(key: String, start: Instant, end: Instant, value: Double) {
        if (start < from || start >= until || start >= end) return
        if (workouts.none { (a, b) -> start >= a && end <= b }) return
        day(start).intervals.add(key, JSONObject().put("start", start.toString())
            .put("end", end.toString()).put("value", value))
    }

    fun totalCalories(record: TotalCaloriesBurnedRecord) {
        checked.add("total_kcal")
        interval("total_kcal", record.startTime, record.endTime, record.energy.inKilocalories)
    }

    fun measurementDates(): Set<LocalDate> = days.keys.toSet()

    suspend fun read(
        client: HealthConnectClient, source: String, granted: Set<String>, summaryKeys: Collection<String>,
    ) {
        // Speed, power and individual readings have already passed through point().
        checked.addAll(sampleKeys.intersect(summaryKeys.toSet()))
        val origins = setOf(DataOrigin(source))
        suspend fun records(type: KClass<out Record>, key: String, series: Boolean, add: (Record) -> Unit) {
            if (HealthPermission.getReadPermission(type) !in granted) return
            if (workouts.isEmpty() && !(key == "heart_rate_bpm" && scope == DetailScope.ALL_HR)) return
            checked.add(key)
            client.forEachRecord(type, if (series) lookback else from, until, origins) { record ->
                if (record.metadata.dataOrigin.packageName == source) add(record)
            }
        }
        records(HeartRateRecord::class, "heart_rate_bpm", true) { r ->
            for (sample in (r as HeartRateRecord).samples) {
                point("heart_rate_bpm", sample.time, sample.beatsPerMinute.toDouble())
            }
        }
        records(StepsCadenceRecord::class, "steps_per_min", true) { r ->
            for (sample in (r as StepsCadenceRecord).samples) point("steps_per_min", sample.time, sample.rate)
        }
        records(CyclingPedalingCadenceRecord::class, "cycling_rpm", true) { r ->
            for (sample in (r as CyclingPedalingCadenceRecord).samples) {
                point("cycling_rpm", sample.time, sample.revolutionsPerMinute)
            }
        }
        records(DistanceRecord::class, "distance_m", false) { r ->
            r as DistanceRecord
            interval("distance_m", r.startTime, r.endTime, r.distance.inMeters)
        }
        records(StepsRecord::class, "steps", false) { r ->
            r as StepsRecord
            interval("steps", r.startTime, r.endTime, r.count.toDouble())
        }
        records(ActiveCaloriesBurnedRecord::class, "active_kcal", false) { r ->
            r as ActiveCaloriesBurnedRecord
            interval("active_kcal", r.startTime, r.endTime, r.energy.inKilocalories)
        }
        records(TotalCaloriesBurnedRecord::class, "total_kcal", false) { r ->
            totalCalories(r as TotalCaloriesBurnedRecord)
        }
        records(ElevationGainedRecord::class, "elevation_m", false) { r ->
            r as ElevationGainedRecord
            interval("elevation_m", r.startTime, r.endTime, r.elevation.inMeters)
        }
        records(FloorsClimbedRecord::class, "floors", false) { r ->
            r as FloorsClimbedRecord
            interval("floors", r.startTime, r.endTime, r.floors)
        }
    }

    fun attach(date: LocalDate, snapshot: JSONObject) {
        if (checked.isEmpty()) return
        val day = days.remove(date) ?: Day()
        snapshot.put("measurements", JSONObject().put("scope", scope.name.lowercase())
            .put("checked", JSONArray(checked)).put("points", day.points).put("intervals", day.intervals))
    }

    companion object {
        // Five-minute recovery with a thirty-second tolerance on either side.
        const val RECOVERY_WINDOW_SECONDS = 330L
        private val sampleKeys = setOf("heart_rate_bpm", "speed_m_s", "power_w", "steps_per_min",
            "cycling_rpm", "hrv_rmssd_ms", "oxygen_saturation_percent", "respiratory_rate_per_min", "vo2_max_ml_kg_min")
    }
}
