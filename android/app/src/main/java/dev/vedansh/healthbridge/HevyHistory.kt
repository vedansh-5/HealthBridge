package dev.vedansh.healthbridge

import java.io.InputStream
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** A one-time workout export. The original document, free text and body data stay out of sync. */
internal class HevyHistory(
    val zone: ZoneId,
    private val workouts: Map<LocalDate, List<JSONObject>>,
) {
    val first = workouts.keys.min()
    val last = workouts.keys.max()
    val sessions = workouts.values.sumOf { it.size }
    val sets = workouts.values.sumOf { day -> day.sumOf { it.getJSONArray("sets").length() } }

    fun snapshots(captured: Instant) = workouts.map { (date, rows) ->
        JSONObject().put("version", 1).put("source", HEVY).put("zone", zone.id)
            .put("day", date.toString()).put("captured_at", captured.toString())
            .put("checked", JSONArray().put("workouts")).put("metrics", JSONObject())
            .put("hevy_export", JSONArray(rows))
    }
}

internal class ExportError(val line: Int, val reason: String) : Exception()

private val localFormats = listOf(
    "d MMM uuuu, H:mm[:ss]", "d MMM uuuu, h:mm[:ss] a", "d MMM uuuu H:mm[:ss]",
    "uuuu-MM-dd HH:mm[:ss]", "uuuu-MM-dd'T'HH:mm[:ss]",
).map {
    DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern(it)
        .toFormatter(Locale.ENGLISH).withResolverStyle(ResolverStyle.STRICT)
}

private fun exportTime(value: String, zone: ZoneId): Instant {
    if ('T' in value) runCatching { Instant.parse(value) }.getOrNull()?.let { return it }
    for (format in localFormats) {
        val dt = runCatching { LocalDateTime.parse(value, format) }.getOrNull() ?: continue
        // A wall clock reading during a DST gap or overlap has no single safe interpretation.
        return dt.toInstant(requireNotNull(zone.rules.getValidOffsets(dt).singleOrNull()))
    }
    throw IllegalArgumentException()
}

private const val maxExportBytes = 12 * 1024 * 1024

/** Handles quoted commas, doubled quotes, CRLF and multi-line notes before discarding notes. */
private fun csvRecords(text: String): Sequence<List<String>> = sequence {
    var pos = if (text.startsWith('\uFEFF')) 1 else 0
    var line = 0
    while (pos < text.length) {
        if (text[pos] == '\r' || text[pos] == '\n') { pos++; continue }
        line++
        val cells = mutableListOf<String>()
        do {
            if (cells.size >= 48) throw ExportError(line, "Too many columns")
            val field = StringBuilder()
            if (text.getOrNull(pos) == '"') {
                pos++
                while (true) {
                    if (pos == text.length) throw ExportError(line, "Incomplete quoted field")
                    val ch = text[pos++]
                    if (ch == '"') {
                        if (text.getOrNull(pos) != '"') break
                        pos++
                    }
                    field.append(ch)
                }
                while (text.getOrNull(pos) == ' ') pos++
            } else {
                while (pos < text.length && text[pos] != ',' && text[pos] != '\n' && text[pos] != '\r') {
                    if (text[pos] == '"') throw ExportError(line, "Unexpected quote")
                    field.append(text[pos++])
                }
            }
            cells.add(field.toString().trim())
            if (pos == text.length || text[pos] == '\n' || text[pos] == '\r') break
            if (text[pos++] != ',') throw ExportError(line, "Invalid separator")
        } while (true)
        yield(cells)
    }
}

internal fun readHevyHistory(input: InputStream, zone: ZoneId, now: Instant = Instant.now()): HevyHistory {
    val bytes = input.readNBytes(maxExportBytes + 1)
    if (bytes.size > maxExportBytes) throw ExportError(1, "Export exceeds 12 MB")
    val text = bytes.decodeToString(throwOnInvalidSequence = true)
    val rows = csvRecords(text).iterator()
    if (!rows.hasNext()) throw ExportError(1, "Empty export")
    val names = rows.next().map { it.lowercase(Locale.ROOT) }
    val fields = names.withIndex().associate { it.value to it.index }
    val weight = listOf("weight_kg", "weight_lbs", "weight_lb").singleOrNull { it in fields }
    val distance = listOf("distance_km", "distance_miles", "distance_m", "distance_mi").singleOrNull { it in fields }
    if (names.size != fields.size || weight == null || distance == null ||
        !fields.keys.containsAll(listOf("start_time", "end_time", "exercise_title", "set_index", "set_type", "reps"))) {
        throw ExportError(1, "Choose the original Hevy workout CSV")
    }
    val groups = linkedMapOf<Instant, JSONObject>()
    val titles = mutableMapOf<Instant, String>()
    var row = 1
    while (rows.hasNext()) {
        val cells = rows.next()
        row++
        if (cells.size != names.size) throw ExportError(row, "Column count changed")
        if (row > 50_001) throw ExportError(row, "Over 50,000 sets")
        fun cell(name: String) = fields[name]?.let { cells[it] }.orEmpty()
        fun number(name: String, low: Double, high: Double): Double? {
            val raw = cell(name).ifBlank { return null }
            return raw.toDoubleOrNull()?.takeIf { it in low..high } ?: throw ExportError(row, "Invalid number in " + name)
        }
        fun whole(name: String): Int? = number(name, 0.0, 100000.0)?.let {
            if (it != it.toInt().toDouble()) throw ExportError(row, "Expected a whole number in " + name)
            it.toInt()
        }
        val start: Instant
        val end: Instant
        try {
            start = exportTime(cell("start_time"), zone)
            end = exportTime(cell("end_time"), zone)
        } catch (_: IllegalArgumentException) {
            throw ExportError(row, "Unrecognized or ambiguous date")
        }
        if (start >= end || end > now.plusSeconds(600) || end > start.plusSeconds(7 * 86400L)) {
            throw ExportError(row, "Check the workout times and time zone")
        }
        val session = groups.getOrPut(start) {
            titles[start] = cell("title")
            JSONObject().put("start", start.toString()).put("end", end.toString()).put("sets", JSONArray())
        }
        if (session.getString("end") != end.toString() || titles[start] != cell("title")) {
            throw ExportError(row, "Different workouts share a start time")
        }
        val exercise = cell("exercise_title")
        val kind = cell("set_type").lowercase(Locale.ROOT)
        if (exercise.length !in 1..160 || exercise.any { it.isISOControl() } ||
            !kind.matches(Regex("[a-z0-9_]{1,32}"))) throw ExportError(row, "Invalid exercise or set type")
        val sets = session.getJSONArray("sets")
        if (sets.length() >= 4096) throw ExportError(row, "Over 4,096 sets in a workout")
        val set = JSONObject().put("exercise", exercise).put("set_type", kind)
            .put("set_index", whole("set_index") ?: throw ExportError(row, "Missing set index"))
        whole("superset_id")?.let { set.put("superset_id", it) }
        whole("reps")?.let { set.put("repetitions", it) }
        number(weight, -100_000.0, 100_000.0)?.let {
            set.put("weight_kg", if (weight == "weight_kg") it else it * 0.45359237)
        }
        number(distance, 0.0, 1e7)?.let {
            set.put("distance_m", it * when (distance) {
                "distance_m" -> 1.0
                "distance_km" -> 1000.0
                else -> 1609.344
            })
        }
        number("duration_seconds", 0.0, 604800.0)?.let { set.put("duration_seconds", it) }
        number("rpe", 0.0, 10.0)?.let { set.put("rpe", it) }
        sets.put(set)
    }
    if (groups.isEmpty()) throw ExportError(1, "No workout sets in this file")
    val days = groups.toSortedMap().entries.groupBy({ it.key.atZone(zone).toLocalDate() }, { it.value })
    return HevyHistory(zone, days)
}
