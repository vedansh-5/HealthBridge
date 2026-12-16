package dev.vedansh.healthbridge

import android.util.Base64
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ChangesTokenRequest
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.reflect.KClass
import org.json.JSONArray
import org.json.JSONObject

private val hevyOrigin = setOf(DataOrigin(HEVY))
private val exerciseAccess = HealthPermission.getReadPermission(ExerciseSessionRecord::class)
private val energyAccess = HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class)

internal data class HevyUpdate(
    val days: List<JSONObject>,
    val checkpoint: JSONObject,
    val workoutDates: Set<LocalDate> = emptySet(),
)

/**
 * Hevy is a second, opt-in workout source. Keep its change token and sparse day index
 * separate from the primary source. The caller commits them only after all writes succeed.
 */
internal suspend fun HealthConnectClient.hevyUpdate(
    previous: JSONObject, zone: ZoneId, granted: Set<String>, changesOnly: Boolean,
    rebuild: Boolean = false, now: Instant = Instant.now(),
    details: HevyDetails? = null,
): HevyUpdate {
    if (exerciseAccess !in granted) throw SecurityException("Exercise read permission required")
    val energy = energyAccess in granted
    val history = HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in granted
    val today = now.atZone(zone).toLocalDate()
    val from = if (history) Instant.EPOCH else today.minusDays(29).atStartOfDay(zone).toInstant()
    val first = from.atZone(zone).toLocalDate()
    val types = mutableSetOf<KClass<out Record>>(ExerciseSessionRecord::class)
    if (energy) types.add(TotalCaloriesBurnedRecord::class)
    val old = previous.optJSONObject("days") ?: JSONObject()
    val sameGrants = previous.has("energy") && previous.optBoolean("energy") == energy &&
        previous.optBoolean("history") == history
    var cursor = previous.optString("cursor").takeIf { sameGrants && it.isNotBlank() }
    val due = previous.optLong("recheck_after")
    val revisit = due in 1..now.epochSecond
    var changed = !changesOnly || rebuild || cursor == null || revisit || previous.optInt("format") != 2
    if (cursor != null) {
        do {
            val page = getChanges(requireNotNull(cursor))
            if (page.changesTokenExpired) {
                cursor = null
                changed = true
                break
            }
            // Deletions only carry an opaque record ID. Comparing day digests also catches
            // sessions moved to a different date and calorie records arriving late.
            changed = changed || page.changes.any { change ->
                change is DeletionChange || change is UpsertionChange &&
                    change.record.metadata.dataOrigin.packageName == HEVY && change.record::class in types
            }
            cursor = page.nextChangesToken
        } while (page.hasMore)
    }
    // Take the token before reading so concurrent edits are picked up on the next run.
    val next = JSONObject().put("cursor", cursor ?: getChangesToken(ChangesTokenRequest(types, hevyOrigin)))
        .put("energy", energy).put("history", history).put("format", 2)
    if (!changed) {
        if (due > 0) next.put("recheck_after", due)
        next.put("checked_day", previous.optString("checked_day"))
        return HevyUpdate(emptyList(), next.put("days", old))
    }

    val workouts = sortedMapOf<LocalDate, JSONArray>()
    val spans = mutableMapOf<LocalDate, LocalDate>()
    val retryDates = mutableSetOf<LocalDate>()
    var recheck: Long? = null
    val samples = WorkoutSamples(DetailScope.WORKOUTS, zone, first, today)
    forEachRecord(ExerciseSessionRecord::class, from, now, hevyOrigin) { record ->
        val session = record as ExerciseSessionRecord
        if (session.metadata.dataOrigin.packageName == HEVY && session.startTime >= from &&
            session.startTime < now) {
            val day = session.startTime.atZone(zone).toLocalDate()
            // Revisit recent sessions once on the existing schedule. Watch readings
            // may arrive after the workout, without a change to the Hevy record.
            val ready = session.endTime.epochSecond + 15 * 60
            if (ready > now.epochSecond && session.endTime <= now.plusSeconds(86400)) {
                recheck = minOf(recheck ?: ready, ready)
            } else if (revisit && ready in due..now.epochSecond) {
                retryDates.add(day)
            }
            if (session.endTime > now) return@forEachRecord
            val through = session.endTime.plusSeconds(WorkoutSamples.RECOVERY_WINDOW_SECONDS).atZone(zone).toLocalDate()
            spans[day] = maxOf(spans[day] ?: day, minOf(today, through))
            val payload = workoutSession(session, samples)
            details?.include(session, payload)
            workouts.getOrPut(day) { JSONArray() }.put(payload)
        }
    }
    recheck?.let { next.put("recheck_after", it) }
    details?.finish()
    if (energy && workouts.isNotEmpty()) {
        forEachRecord(TotalCaloriesBurnedRecord::class, from, now, hevyOrigin) { record ->
            if (record.metadata.dataOrigin.packageName == HEVY) samples.totalCalories(record as TotalCaloriesBurnedRecord)
        }
    }

    val updated = JSONObject()
    val days = mutableListOf<JSONObject>()
    val present = workouts.keys + samples.measurementDates()
    val known = old.keys().asSequence().map { LocalDate.parse(it) }.toSet()
    val dates = (present + known).toSortedSet()
    // Register a checked day even before the first export. An empty metrics object
    // distinguishes "no records" from a workout with zero duration or calories.
    if (dates.isEmpty() && (rebuild || previous.optString("checked_day") != today.toString())) dates.add(today)
    val workoutDates = sortedSetOf<LocalDate>()
    val digest = MessageDigest.getInstance("SHA-256")
    for (date in dates) {
        val key = date.toString()
        if (date !in first..today) {
            // A loss of history permission is not evidence of a deletion.
            updated.put(key, old.getString(key))
            continue
        }
        val metrics = JSONObject()
        workouts[date]?.let { metrics.put("workouts", JSONObject().put("sessions", it)) }
        val row = JSONObject().put("version", 1).put("source", HEVY).put("zone", zone.id)
            .put("day", key).put("checked", JSONArray().put("workouts")).put("metrics", metrics)
        samples.attach(date, row)
        var send = true
        if (date in present) {
            val hash = Base64.encodeToString(digest.digest(row.toString().toByteArray()), Base64.NO_WRAP)
            updated.put(key, hash)
            send = rebuild || hash != old.optString(key)
        }
        if (send) days.add(row.put("captured_at", now.toString()))
        else if (date !in retryDates) continue
        val end = spans[date] ?: continue
        var day = date
        while (day <= end) {
            workoutDates.add(day)
            day = day.plusDays(1)
        }
    }
    return HevyUpdate(days, next.put("days", updated).put("checked_day", today.toString()), workoutDates)
}
