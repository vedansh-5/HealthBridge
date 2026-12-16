package dev.vedansh.healthbridge

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.request.ChangesTokenRequest
import java.time.LocalDate
import java.time.ZoneId

internal data class WorkoutChanges(val nextToken: String, val dates: Set<LocalDate>)

internal suspend fun HealthConnectClient.newWorkoutToken(source: String) =
    getChangesToken(ChangesTokenRequest(setOf(ExerciseSessionRecord::class), setOf(DataOrigin(source))))

/** Read the source's exercise change log locally. Most checks finish without a network request. */
internal suspend fun HealthConnectClient.workoutChanges(
    token: String, source: String, zone: ZoneId, first: LocalDate, today: LocalDate,
): WorkoutChanges {
    val dates = sortedSetOf<LocalDate>()
    var cursor = token
    do {
        val page = getChanges(cursor)
        if (page.changesTokenExpired) {
            // A stale token has no usable history. Reconcile the last month, within the selected scope.
            val restart = newWorkoutToken(source)
            var date = maxOf(first, today.minusDays(29))
            while (date <= today) {
                dates.add(date)
                date = date.plusDays(1)
            }
            return WorkoutChanges(restart, dates)
        }
        for (change in page.changes) {
            val workout = (change as? UpsertionChange)?.record as? ExerciseSessionRecord ?: continue
            if (workout.metadata.dataOrigin.packageName != source) continue
            val start = workout.startTime.atZone(zone).toLocalDate()
            val recoveryEnd = workout.endTime.plusSeconds(WorkoutSamples.RECOVERY_WINDOW_SECONDS)
                .atZone(zone).toLocalDate()
            var date = maxOf(first, start)
            while (date <= minOf(today, recoveryEnd)) {
                dates.add(date)
                date = date.plusDays(1)
            }
        }
        cursor = page.nextChangesToken
    } while (page.hasMore)
    return WorkoutChanges(cursor, dates)
}

/** Group adjacent changes so a late workout never triggers a full historical upload. */
internal fun syncBatches(
    first: LocalDate, today: LocalDate, changed: Set<LocalDate>?, maxDays: Int = 21,
): Sequence<DateSpan> = sequence {
    require(maxDays in 1..21)
    var start: LocalDate? = null
    var end: LocalDate? = null
    val days = changed?.sorted()?.asSequence() ?: generateSequence(first) { it.plusDays(1) }.takeWhile { it <= today }
    for (date in days) {
        if (date !in first..today) continue
        if (start != null && end != null && (date != end.plusDays(1) || date >= start.plusDays(maxDays.toLong()))) {
            yield(DateSpan(start, end))
            start = null
        }
        if (start == null) start = date
        end = date
    }
    if (start != null && end != null) yield(DateSpan(start, end))
}
