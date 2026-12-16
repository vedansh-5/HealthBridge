package dev.vedansh.healthbridge

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal const val ZEPP = "com.huami.watch.hmwatchmanager"
internal const val HEVY = "com.hevy"
internal fun reportSourceName(source: String) = when {
    source == ZEPP -> "Zepp"
    source == HEVY -> "Hevy"
    source.startsWith("com.android.healthconnect.phone.") -> "This phone"
    else -> source
}

internal data class Metric(val key: String, val label: String, val unit: String = "")

internal val metrics = listOf(
    Metric("sleep", "Sleep"),
    Metric("workouts", "Workouts"),
    Metric("steps", "Steps"),
    Metric("distance_m", "Distance", "m"),
    Metric("active_kcal", "Active calories", "kcal"),
    Metric("total_kcal", "Total calories", "kcal"),
    Metric("elevation_m", "Elevation gain", "m"),
    Metric("floors", "Floors climbed"),
    Metric("speed_m_s", "Speed", "m/s"),
    Metric("power_w", "Power", "W"),
    Metric("heart_rate_bpm", "Heart rate", "bpm"),
    Metric("resting_heart_rate_bpm", "Resting heart rate", "bpm"),
    Metric("hrv_rmssd_ms", "HRV (RMSSD)", "ms"),
    Metric("oxygen_saturation_percent", "Blood oxygen", "%"),
    Metric("respiratory_rate_per_min", "Respiratory rate", "breaths/min"),
    Metric("vo2_max_ml_kg_min", "VO₂ max", "mL/kg/min"),
    Metric("weight_kg", "Weight", "kg"),
    Metric("height_m", "Height", "m"),
    Metric("body_fat_percent", "Body fat", "%"),
    Metric("lean_mass_kg", "Lean mass", "kg"),
    Metric("bone_mass_kg", "Bone mass", "kg"),
    Metric("body_water_kg", "Body water mass", "kg"),
    Metric("body_temperature_c", "Body temperature", "°C"),
    Metric("systolic_mmhg", "Systolic pressure", "mmHg"),
    Metric("diastolic_mmhg", "Diastolic pressure", "mmHg"),
    Metric("basal_kcal_per_day", "Basal metabolic rate", "kcal/day"),
    Metric("blood_glucose_mmol_l", "Blood glucose", "mmol/L"),
    Metric("nutrition_kcal", "Dietary energy", "kcal"),
    Metric("protein_g", "Protein", "g"),
    Metric("carbohydrate_g", "Carbohydrates", "g"),
    Metric("fat_g", "Fat", "g"),
).associateBy { it.key }

internal enum class Topic(val title: String, val keys: Set<String>, val days: Int) {
    TODAY("Daily overview", setOf("sleep", "resting_heart_rate_bpm", "hrv_rmssd_ms", "heart_rate_bpm",
        "steps", "distance_m", "active_kcal", "total_kcal", "workouts"), 1),
    SLEEP("Sleep", setOf("sleep"), 7),
    RECOVERY("Recovery trends", setOf("sleep", "resting_heart_rate_bpm", "hrv_rmssd_ms",
        "respiratory_rate_per_min", "oxygen_saturation_percent"), 7),
    ACTIVITY("Activity", setOf("steps", "distance_m", "active_kcal", "total_kcal", "elevation_m", "floors"), 7),
    GYM("Workouts", setOf("workouts", "speed_m_s", "power_w"), 7),
    HEART("Heart & breathing", setOf("heart_rate_bpm", "resting_heart_rate_bpm", "hrv_rmssd_ms",
        "respiratory_rate_per_min", "oxygen_saturation_percent", "vo2_max_ml_kg_min"), 7),
    BODY("Body measurements", setOf("weight_kg", "height_m", "body_fat_percent", "lean_mass_kg",
        "body_water_kg", "bone_mass_kg"), 30),
    CUSTOM("Choose metrics", emptySet(), 7),
}

internal data class DateSpan(val first: LocalDate, val last: LocalDate) {
    val length = ChronoUnit.DAYS.between(first, last) + 1

    init {
        require(length in 1..31) { "Choose an inclusive range of 1 to 31 days." }
    }

    fun previous() = DateSpan(first.minusDays(length), first.minusDays(1))
    override fun toString() = if (first == last) first.toString() else "$first to $last"
}

internal data class ReportRequest(
    val source: String,
    val zone: ZoneId,
    val span: DateSpan,
    val keys: Set<String>,
    val compare: Boolean = false,
) {
    val first = if (compare) span.previous().first else span.first

    init {
        require(source.isNotBlank() && keys.isNotEmpty() && metrics.keys.containsAll(keys)) {
            "Choose a source and at least one metric."
        }
    }
}

internal class NeedsHistory : Exception()

internal suspend fun HealthConnectClient.report(request: ReportRequest): Report {
    val grants = permissionController.getGrantedPermissions()
    val today = LocalDate.now(request.zone)
    require(request.span.last <= today) { "Choose a date through today." }
    if (request.first < today.minusDays(29) && HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY !in grants) {
        throw NeedsHistory()
    }
    val days = snapshots(request.source, request.zone, request.first, request.span.last, grants,
        requested = request.keys, sleepByWakeDay = true)
    return Report(request, days)
}

private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
private fun JSONArray.strings() = (0 until length()).map { getString(it) }

private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val fullClock = DateTimeFormatter.ofPattern("MMM d HH:mm", Locale.ENGLISH)
private fun number(v: Double) = String.format(Locale.ROOT, "%.2f", v).trimEnd('0').trimEnd('.')
private fun elapsed(ms: Long): String {
    val minutes = ms / 60_000
    return when {
        ms == 0L -> "0 min"
        minutes == 0L -> "<1 min"
        minutes < 60 -> "$minutes min"
        else -> "${minutes / 60}h ${minutes % 60}m"
    }
}

private val stageLabels = linkedMapOf(
    "light" to "light", "deep" to "deep", "rem" to "REM", "sleeping" to "unspecified sleep",
    "awake" to "awake", "awake_in_bed" to "awake in bed", "out_of_bed" to "out of bed", "unknown" to "unclassified",
)

private fun sessionDuration(session: JSONObject) =
    Duration.between(Instant.parse(session.getString("start")), Instant.parse(session.getString("end"))).toMillis()

private fun sessionLine(session: JSONObject, zone: ZoneId): String {
    val start = Instant.parse(session.getString("start")).atZone(zone)
    val end = Instant.parse(session.getString("end")).atZone(zone)
    val crossesMidnight = start.toLocalDate() != end.toLocalDate()
    val timeFormat = if (crossesMidnight) fullClock else clock
    val hours = "${timeFormat.format(start)}–${timeFormat.format(end)}"
    val duration = sessionDuration(session)
    val kind = session.getString("type")
    if (kind != "sleep") return buildString {
        append("${kind.replace('_', ' ')} · $hours · ${elapsed(duration)}")
        val laps = session.optInt("lap_count")
        if (laps > 0) append(" · $laps ${if (laps == 1) "lap" else "laps"}")
        val parts = session.optJSONArray("segments")?.objects().orEmpty()
        for (part in parts.take(30)) {
            append("\n  ${part.getString("type").replace('_', ' ')}")
            val reps = part.optInt("repetitions")
            if (reps > 0) append(" · $reps ${if (reps == 1) "rep" else "reps"}")
            val ms = part.getLong("duration_ms")
            if (ms > 0) append(" · ${if (ms < 60_000) "${number(ms / 1000.0)} s" else elapsed(ms)}")
        }
        val omitted = session.optInt("omitted_segments") + (parts.size - 30).coerceAtLeast(0)
        if (omitted > 0) append("\n  $omitted additional segments omitted")
    }
    val stages = session.optJSONObject("stages_ms")
        ?: return "Sleep session · $hours · ${elapsed(duration)} elapsed · stages unavailable"
    val parts = stageLabels.mapNotNull { (key, name) ->
        if (stages.has(key)) "$name ${elapsed(stages.getLong(key))}" else null
    }
    val asleep = listOf("light", "deep", "rem", "sleeping").sumOf { stages.optLong(it) }
    val detail = if (asleep > 0) " · ${elapsed(asleep)} recorded asleep" else ""
    return "Sleep · $hours · ${elapsed(duration)} elapsed$detail · ${parts.joinToString(", ")}"
}

private fun Metric.format(value: Double) = when {
    unit == "%" -> number(value) + unit
    unit.isNotEmpty() -> "${number(value)} $unit"
    else -> number(value)
}

private fun renderReading(metric: Metric, reading: JSONObject, zone: ZoneId): String {
    reading.optJSONArray("sessions")?.let { values ->
        return values.objects().joinToString("\n") { sessionLine(it, zone) }
    }
    val stats = reading.optJSONObject("stats")
    if (stats == null) return "${metric.label} ${metric.format(reading.getDouble("total"))}"
    val average = metric.format(stats.getDouble("mean"))
    if (stats.getLong("count") == 1L) return "${metric.label} $average"
    val range = "${number(stats.getDouble("min"))}–${metric.format(stats.getDouble("max"))}"
    return "${metric.label} $average mean ($range, n=${stats.getLong("count")})"
}

internal class Report(val request: ReportRequest, val days: List<JSONObject>) {
    private val checked = days.first().getJSONArray("checked").strings().toSet()
    val observed = request.keys.filter { key -> days.any { it.getJSONObject("metrics").has(key) } }
    val missing = request.keys - checked
    val empty = request.keys.intersect(checked) - observed
    private val captured = Instant.parse(days.first().getString("captured_at")).atZone(request.zone)

    private fun section(span: DateSpan, rows: List<JSONObject>) = buildString {
        appendLine(span.toString())
        if (rows.size > 1) {
            for (key in observed) {
                val values = rows.mapNotNull { it.getJSONObject("metrics").optJSONObject(key) }
                if (values.isEmpty()) continue
                val metric = metrics.getValue(key)
                val aggregate = when {
                    values.first().has("total") -> {
                        val sum = values.sumOf { it.getDouble("total") }
                        "${metric.format(sum)} total, ${metric.format(sum / values.size)} per recorded day"
                    }
                    values.first().has("stats") -> {
                        val samples = values.map { it.getJSONObject("stats") }
                        val count = samples.sumOf { it.getLong("count") }
                        val sum = samples.sumOf { it.getDouble("mean") * it.getLong("count") }
                        "${metric.format(sum / count)} sample mean"
                    }
                    else -> {
                        val sessions = values.flatMap { it.getJSONArray("sessions").objects() }
                        "${sessions.size} sessions, ${elapsed(sessions.sumOf(::sessionDuration))} elapsed"
                    }
                }
                appendLine("${metric.label} · $aggregate · ${values.size}/${rows.size} days")
            }
        }
        for (row in rows) {
            val values = row.getJSONObject("metrics")
            val lines = observed.mapNotNull { key ->
                values.optJSONObject(key)?.let { renderReading(metrics.getValue(key), it, request.zone) }
            }
            if (lines.isEmpty()) continue
            if (rows.size > 1) appendLine("\n" + row.getString("day"))
            appendLine(lines.joinToString("\n"))
        }
        if (rows.none { row -> observed.any { row.getJSONObject("metrics").has(it) } }) {
            appendLine("No observations for these dates.")
        }
    }.trimEnd()

    fun text(): String = buildString {
        val source = reportSourceName(request.source)
        appendLine("$source via Health Connect · ${request.zone.id}")
        appendLine("Read ${captured.toLocalDate()} at ${clock.format(captured)}")
        if (request.span.last == captured.toLocalDate()) appendLine("Today is still in progress.")
        if ("sleep" in observed) appendLine("Sleep is grouped by wake date. Elapsed time can include wakefulness.")
        appendLine()
        val length = request.span.length.toInt()
        appendLine(section(request.span, days.takeLast(length)))
        if (request.compare) {
            appendLine("\nPrevious period")
            appendLine(section(request.span.previous(), days.take(length)))
        }
        if (empty.isNotEmpty()) appendLine("\nNo records for " + empty.joinToString { metrics.getValue(it).label })
        if (missing.isNotEmpty()) appendLine("Read access needed for " + missing.joinToString { metrics.getValue(it).label })
    }.trim()
}
