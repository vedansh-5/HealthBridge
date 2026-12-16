package dev.vedansh.healthbridge

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.aggregate.AggregationResult
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.time.TimeRangeFilter
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.reflect.KClass
import org.json.JSONArray
import org.json.JSONObject

private class SampleStats(first: Double) {
    var count = 0L
    var mean = first
    var min = first
    var max = first

    fun add(value: Double) {
        count++
        mean += (value - mean) / count
        min = minOf(min, value)
        max = maxOf(max, value)
    }

    fun json() = JSONObject().put("count", count).put("min", min)
        .put("mean", mean.coerceIn(min, max)).put("max", max)
}

private class DailyValues {
    val readings = JSONObject()
    val samples = mutableMapOf<String, SampleStats>()

    fun session(key: String, value: JSONObject) {
        val reading = readings.optJSONObject(key) ?: JSONObject().put("sessions", JSONArray()).also { readings.put(key, it) }
        reading.getJSONArray("sessions").put(value)
    }
}

private class Window(
    val zone: ZoneId, val days: Map<LocalDate, DailyValues>, val byWakeDay: Boolean, val details: WorkoutSamples?,
    val hevy: HevyDetails?,
) {
    fun at(time: Instant) = days[time.atZone(zone).toLocalDate()]

    fun point(time: Instant, key: String, v: Double) {
        at(time)?.samples?.getOrPut(key) { SampleStats(v) }?.add(v)
        details?.point(key, time, v)
    }
}

private class Raw(val type: KClass<out Record>, val keys: List<String>, val add: (Record, Window) -> Unit)
private inline fun <reified T : Record> raw(vararg keys: String, crossinline add: (T, Window) -> Unit) =
    Raw(T::class, keys.toList()) { value, window -> add(value as T, window) }

private inline fun <reified T : Record> point(key: String, crossinline read: (T) -> Pair<Instant, Double>) =
    raw<T>(key) { r, window ->
        val (time, value) = read(r)
        window.point(time, key, value)
    }

private fun stageName(type: Int) = when (type) {
    SleepSessionRecord.STAGE_TYPE_AWAKE -> "awake"
    SleepSessionRecord.STAGE_TYPE_SLEEPING -> "sleeping"
    SleepSessionRecord.STAGE_TYPE_OUT_OF_BED -> "out_of_bed"
    SleepSessionRecord.STAGE_TYPE_LIGHT -> "light"
    SleepSessionRecord.STAGE_TYPE_DEEP -> "deep"
    SleepSessionRecord.STAGE_TYPE_REM -> "rem"
    SleepSessionRecord.STAGE_TYPE_AWAKE_IN_BED -> "awake_in_bed"
    else -> "unknown"
}

// Public SDK constants cover all workout types, including types added in later releases.
private fun names(type: Class<*>, prefix: String) = type.fields
    .filter { it.name.startsWith(prefix) && it.type == Int::class.javaPrimitiveType }
    .associate { it.getInt(null) to it.name.removePrefix(prefix).lowercase() }
private val exerciseNames = names(ExerciseSessionRecord::class.java, "EXERCISE_TYPE_")
private val segmentNames = names(ExerciseSegment::class.java, "EXERCISE_SEGMENT_TYPE_")

private fun session(start: Instant, end: Instant, type: String) = JSONObject()
    .put("start", start.toString()).put("end", end.toString()).put("type", type)

internal fun workoutSession(r: ExerciseSessionRecord, details: WorkoutSamples?): JSONObject {
    val kind = exerciseNames[r.exerciseType] ?: "type_${r.exerciseType}"
    val value = session(r.startTime, r.endTime, kind)
    details?.session(r, value)
    if (r.laps.isNotEmpty()) value.put("lap_count", r.laps.size)
    if (r.segments.isNotEmpty()) {
        val parts = JSONArray()
        val limit = if (details == null) 256 else 4096
        // Do not upload GPS coordinates, free-form titles or notes.
        for (part in r.segments.take(limit)) {
            val type = segmentNames[part.segmentType] ?: "type_${part.segmentType}"
            val row = JSONObject().put("type", type)
                .put("duration_ms", Duration.between(part.startTime, part.endTime).toMillis())
            if (details != null) row.put("start", part.startTime.toString()).put("end", part.endTime.toString())
            if (part.repetitions > 0) row.put("repetitions", part.repetitions)
            parts.put(row)
        }
        value.put("segments", parts)
        if (parts.length() < r.segments.size) value.put("omitted_segments", r.segments.size - parts.length())
    }
    return value
}

private val rawReaders = listOf(
    raw<SleepSessionRecord>("sleep") { r, w ->
        val value = session(r.startTime, r.endTime, "sleep")
        if (r.stages.isNotEmpty()) {
            val ms = JSONObject()
            for (stage in r.stages) {
                val name = stageName(stage.stage)
                ms.put(name, ms.optLong(name) + Duration.between(stage.startTime, stage.endTime).toMillis())
            }
            value.put("stages_ms", ms)
        }
        val attribution = if (w.byWakeDay) r.endTime else r.startTime
        w.at(attribution)?.session("sleep", value)
    },
    raw<ExerciseSessionRecord>("workouts") { r, w ->
        val value = workoutSession(r, w.details)
        w.at(r.startTime)?.let {
            it.session("workouts", value)
            if (w.details != null) w.hevy?.include(r, value)
        }
    },
    point<RestingHeartRateRecord>("resting_heart_rate_bpm") { it.time to it.beatsPerMinute.toDouble() },
    point<HeartRateVariabilityRmssdRecord>("hrv_rmssd_ms") { it.time to it.heartRateVariabilityMillis },
    point<WeightRecord>("weight_kg") { it.time to it.weight.inKilograms },
    point<HeightRecord>("height_m") { it.time to it.height.inMeters },
    point<BodyFatRecord>("body_fat_percent") { it.time to it.percentage.value },
    point<LeanBodyMassRecord>("lean_mass_kg") { it.time to it.mass.inKilograms },
    point<BoneMassRecord>("bone_mass_kg") { it.time to it.mass.inKilograms },
    point<BodyWaterMassRecord>("body_water_kg") { it.time to it.mass.inKilograms },
    point<OxygenSaturationRecord>("oxygen_saturation_percent") { it.time to it.percentage.value },
    point<RespiratoryRateRecord>("respiratory_rate_per_min") { it.time to it.rate },
    point<Vo2MaxRecord>("vo2_max_ml_kg_min") { it.time to it.vo2MillilitersPerMinuteKilogram },
    point<BodyTemperatureRecord>("body_temperature_c") { it.time to it.temperature.inCelsius },
    point<BasalMetabolicRateRecord>("basal_kcal_per_day") { it.time to it.basalMetabolicRate.inKilocaloriesPerDay },
    point<BloodGlucoseRecord>("blood_glucose_mmol_l") { it.time to it.level.inMillimolesPerLiter },
    raw<BloodPressureRecord>("systolic_mmhg", "diastolic_mmhg") { r, w ->
        w.point(r.time, "systolic_mmhg", r.systolic.inMillimetersOfMercury)
        w.point(r.time, "diastolic_mmhg", r.diastolic.inMillimetersOfMercury)
    },
    raw<PowerRecord>("power_w") { r, w -> r.samples.forEach { w.point(it.time, "power_w", it.power.inWatts) } },
    raw<SpeedRecord>("speed_m_s") { r, w -> r.samples.forEach { w.point(it.time, "speed_m_s", it.speed.inMetersPerSecond) } },
)

private class Total(
    val type: KClass<out Record>, val key: String, val metric: AggregateMetric<*>,
    val value: (AggregationResult) -> Double?,
)
private fun <T : Any> total(type: KClass<out Record>, key: String, metric: AggregateMetric<T>, convert: (T) -> Double) =
    Total(type, key, metric) { it[metric]?.let(convert) }

private val totals = listOf(
    total(StepsRecord::class, "steps", StepsRecord.COUNT_TOTAL) { it.toDouble() },
    total(DistanceRecord::class, "distance_m", DistanceRecord.DISTANCE_TOTAL) { it.inMeters },
    total(FloorsClimbedRecord::class, "floors", FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL) { it },
    total(ElevationGainedRecord::class, "elevation_m", ElevationGainedRecord.ELEVATION_GAINED_TOTAL) { it.inMeters },
    total(ActiveCaloriesBurnedRecord::class, "active_kcal", ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL) { it.inKilocalories },
    total(TotalCaloriesBurnedRecord::class, "total_kcal", TotalCaloriesBurnedRecord.ENERGY_TOTAL) { it.inKilocalories },
    total(NutritionRecord::class, "nutrition_kcal", NutritionRecord.ENERGY_TOTAL) { it.inKilocalories },
    total(NutritionRecord::class, "protein_g", NutritionRecord.PROTEIN_TOTAL) { it.inGrams },
    total(NutritionRecord::class, "carbohydrate_g", NutritionRecord.TOTAL_CARBOHYDRATE_TOTAL) { it.inGrams },
    total(NutritionRecord::class, "fat_g", NutritionRecord.TOTAL_FAT_TOTAL) { it.inGrams },
)
private val heartMetrics = setOf(HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_MAX, HeartRateRecord.MEASUREMENTS_COUNT)

internal suspend fun HealthConnectClient.snapshots(
    source: String, zone: ZoneId, first: LocalDate, last: LocalDate, granted: Set<String>,
    requested: Set<String>? = null,
    sleepByWakeDay: Boolean = false,
    detail: DetailScope = DetailScope.SUMMARY,
    hevy: HevyDetails? = null,
): List<JSONObject> {
    require(ChronoUnit.DAYS.between(first, last) in 0..61)
    val captured = Instant.now()
    val days = generateSequence(first) { it.plusDays(1) }.takeWhile { it <= last }.associateWith { DailyValues() }
    require(detail == DetailScope.SUMMARY || (requested == null && !sleepByWakeDay))
    val capture = if (detail == DetailScope.SUMMARY) null else WorkoutSamples(detail, zone, first, last)
    val window = Window(zone, days, sleepByWakeDay, capture, hevy)
    val allowed = categories.filter { it.permission in granted }.map { it.type }.toSet()
    val checked = mutableListOf<String>()
    val origins = setOf(DataOrigin(source))
    val start = first.atStartOfDay(zone).toInstant()
    val end = last.plusDays(1).atStartOfDay(zone).toInstant()
    fun wanted(key: String) = requested == null || key in requested
    for (reader in rawReaders.filter { it.type in allowed && it.keys.any(::wanted) }) {
        checked.addAll(reader.keys.filter(::wanted))
        // Interval reads are indexed by start time. Include the night before the first wake date.
        val series = reader.type == PowerRecord::class || reader.type == SpeedRecord::class
        val overnight = (sleepByWakeDay && reader.type == SleepSessionRecord::class) ||
            (capture != null && reader.type == ExerciseSessionRecord::class)
        val readStart = if (series || overnight) first.minusDays(1).atStartOfDay(zone).toInstant() else start
        forEachRecord(reader.type, readStart, end, origins) {
            if (it.metadata.dataOrigin.packageName == source) reader.add(it, window)
        }
    }
    hevy?.finish()
    capture?.read(this, source, granted, checked)
    val activeTotals = totals.filter { it.type in allowed && wanted(it.key) }
    checked.addAll(activeTotals.map { it.key })
    val aggregateMetrics = activeTotals.map { it.metric }.toMutableSet()
    val heart = HeartRateRecord::class in allowed && wanted("heart_rate_bpm")
    if (heart) {
        aggregateMetrics.addAll(heartMetrics)
        checked.add("heart_rate_bpm")
    }
    require(checked.isNotEmpty()) { "Choose at least one health read permission." }
    return days.map { (date, values) ->
        if (aggregateMetrics.isNotEmpty()) {
            val bounds = TimeRangeFilter.between(date.atStartOfDay(zone).toInstant(), date.plusDays(1).atStartOfDay(zone).toInstant())
            val result = aggregate(AggregateRequest(aggregateMetrics, bounds, origins))
            for (total in activeTotals) {
                total.value(result)?.let { values.readings.put(total.key, JSONObject().put("total", it)) }
            }
            if (heart) {
                val count = result[HeartRateRecord.MEASUREMENTS_COUNT]
                val min = result[HeartRateRecord.BPM_MIN]
                val max = result[HeartRateRecord.BPM_MAX]
                val mean = result[HeartRateRecord.BPM_AVG]
                if (count != null && count > 0 && min != null && max != null && mean != null) {
                    val stats = JSONObject().put("count", count).put("min", min).put("mean", mean).put("max", max)
                    values.readings.put("heart_rate_bpm", JSONObject().put("stats", stats))
                }
            }
        }
        values.samples.filterKeys(::wanted).forEach { (key, v) ->
            values.readings.put(key, JSONObject().put("stats", v.json()))
        }
        JSONObject().put("version", 1).put("source", source).put("zone", zone.id)
            .put("day", date.toString()).put("captured_at", captured.toString())
            .put("checked", JSONArray(checked)).put("metrics", values.readings)
            .also { capture?.attach(date, it) }
    }
}
