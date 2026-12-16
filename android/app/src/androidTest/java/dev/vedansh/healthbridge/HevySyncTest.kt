package dev.vedansh.healthbridge

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.testing.FakeHealthConnectClient
import androidx.health.connect.client.testing.stubs.Stub
import androidx.health.connect.client.units.Energy
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

internal val hevyTestGrants = setOf(HealthPermission.getReadPermission(ExerciseSessionRecord::class),
    HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class),
    HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY)

internal suspend fun hevyFixture(start: Instant, includeEnergy: Boolean = true): FakeHealthConnectClient {
    val hc = FakeHealthConnectClient(HEVY)
    val types = setOf(ExerciseSessionRecord::class, TotalCaloriesBurnedRecord::class)
    val end = start.plusSeconds(600)
    hc.insertRecords(listOf(ExerciseSessionRecord(start, null, end, null,
        Metadata.manualEntry(clientRecordId = "set"), ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING,
        title = "exclude title", notes = "exclude notes", segments = listOf(
            ExerciseSegment(start, start.plusSeconds(45), ExerciseSegment.EXERCISE_SEGMENT_TYPE_BENCH_PRESS, 8))),
        TotalCaloriesBurnedRecord(start.minusSeconds(600), null, end, null, Energy.kilocalories(600.0),
            Metadata.manualEntry())))
    if (includeEnergy) hc.insertRecords(listOf(TotalCaloriesBurnedRecord(start, null, end, null,
        Energy.kilocalories(61.0), Metadata.manualEntry())))
    hc.setPackageName(ZEPP)
    hc.insertRecords(sampleRun(start))
    hc.insertRecords(listOf(TotalCaloriesBurnedRecord(start, null, end, null,
        Energy.kilocalories(400.0), Metadata.manualEntry())))
    hc.setPackageName(HEVY)
    // The fake cannot filter change tokens by origin and advances by the configured page size.
    hc.pageSizeGetChanges = 1
    val cursor = hc.getChangesToken(ChangesTokenRequest(types))
    hc.overrides.getChangesToken = Stub { request ->
        assertEquals(setOf(DataOrigin(HEVY)), request.dataOriginFilters)
        assertTrue(types.containsAll(request.recordTypes))
        cursor
    }
    return hc
}

@RunWith(AndroidJUnit4::class)
class HevySyncTest {
    private val start = Instant.parse("2025-04-08T18:25:00Z")
    private val zone = ZoneId.of("Asia/Kolkata")
    private val now = start.plusSeconds(86400)

    @Test fun emptyInstallationReportsOnlyThatExerciseWasChecked() = runBlocking {
        val hc = FakeHealthConnectClient(HEVY)
        val types = setOf(ExerciseSessionRecord::class, TotalCaloriesBurnedRecord::class)
        val token = hc.getChangesToken(ChangesTokenRequest(types))
        hc.overrides.getChangesToken = Stub { token }
        val update = hc.hevyUpdate(JSONObject(), zone, hevyTestGrants, false, now = now)
        val row = update.days.single()
        assertEquals(HEVY, row.getString("source"))
        assertEquals(0, row.getJSONObject("metrics").length())
        assertEquals("workouts", row.getJSONArray("checked").getString(0))
        assertTrue(update.workoutDates.isEmpty())
        assertTrue(hc.hevyUpdate(update.checkpoint, zone, hevyTestGrants, true, now = now).days.isEmpty())
    }

    @Test fun secondarySourceUsesOnlyItsOwnExerciseAndContainedCalories() = runBlocking {
        val hc = hevyFixture(start)
        val update = hc.hevyUpdate(JSONObject(), zone, hevyTestGrants, false, now = now)
        val row = update.days.single()
        assertEquals(setOf("2025-04-08", "2025-04-09"), update.workoutDates.map { it.toString() }.toSet())
        assertEquals(HEVY, row.getString("source"))
        assertEquals("2025-04-08", row.getString("day"))
        val metrics = row.getJSONObject("metrics")
        assertEquals(1, metrics.length())
        val sessions = metrics.getJSONObject("workouts").getJSONArray("sessions")
        assertEquals(1, sessions.length())
        val set = sessions.getJSONObject(0).getJSONArray("segments").getJSONObject(0)
        assertEquals("bench_press", set.getString("type"))
        assertEquals(8, set.getInt("repetitions"))
        val energy = row.getJSONObject("measurements").getJSONObject("intervals").getJSONArray("total_kcal")
        assertEquals(1, energy.length())
        assertEquals(61.0, energy.getJSONObject(0).getDouble("value"), 0.01)
        assertFalse(row.toString().contains("exclude"))
        assertFalse(row.toString().contains("heart_rate_bpm"))
    }

    @Test fun unchangedDaysStayLocal() = runBlocking {
        val hc = hevyFixture(start, includeEnergy = false)
        val initial = hc.hevyUpdate(JSONObject(), zone, hevyTestGrants, false, now = now)
        val regular = hc.hevyUpdate(initial.checkpoint, zone, hevyTestGrants, false, now = now.plusSeconds(30))
        assertTrue(regular.days.isEmpty())
        assertTrue(hc.hevyUpdate(regular.checkpoint, zone, hevyTestGrants, true, now = now).days.isEmpty())
    }

    @Test fun lateWatchRecoveryRefreshesOnceWithoutDuplicatingHevy() = runBlocking {
        val hc = hevyFixture(start)
        val first = hc.hevyUpdate(JSONObject(), zone, hevyTestGrants, true, now = start.plusSeconds(601))
        assertEquals(1, first.days.size)
        val early = hc.hevyUpdate(first.checkpoint, zone, hevyTestGrants, true, now = start.plusSeconds(900))
        assertTrue(early.days.isEmpty() && early.workoutDates.isEmpty())
        val late = hc.hevyUpdate(early.checkpoint, zone, hevyTestGrants, true, now = start.plusSeconds(1550))
        assertEquals(first.workoutDates, late.workoutDates)
        assertEquals(2, late.workoutDates.size)
        assertTrue(late.days.isEmpty())
        val done = hc.hevyUpdate(late.checkpoint, zone, hevyTestGrants, true, now = start.plusSeconds(2540))
        assertTrue(done.days.isEmpty() && done.workoutDates.isEmpty())
    }

    @Test fun lateCaloriesSyncAndDeletedSessionsClear() = runBlocking {
        val hc = hevyFixture(start, includeEnergy = false)
        val regular = hc.hevyUpdate(JSONObject(), zone, hevyTestGrants, false, now = now)
        hc.insertRecords(listOf(TotalCaloriesBurnedRecord(start, null, start.plusSeconds(600), null,
            Energy.kilocalories(73.0), Metadata.manualEntry())))
        val late = hc.hevyUpdate(regular.checkpoint, zone, hevyTestGrants, true, now = now)
        assertTrue(late.days.single().getJSONObject("measurements").getJSONObject("intervals").has("total_kcal"))
        // Retrying from the last acknowledged cursor must send the same correction.
        assertEquals(1, hc.hevyUpdate(regular.checkpoint, zone, hevyTestGrants, true, now = now).days.size)
        hc.deleteRecords(ExerciseSessionRecord::class, emptyList(), listOf("set"))
        val removed = hc.hevyUpdate(late.checkpoint, zone, hevyTestGrants, true, now = now)
        assertEquals(0, removed.days.single().getJSONObject("metrics").length())
        assertEquals(0, removed.checkpoint.getJSONObject("days").length())
    }

    @Test fun scopeChangesNeverExposeOlderSessionsOrClearDaysOutsidePermission() = runBlocking {
        val hc = hevyFixture(start)
        val old = hc.hevyUpdate(JSONObject(), zone, hevyTestGrants, false, now = now)
        val reduced = hevyTestGrants - HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY
        val recent = hc.hevyUpdate(old.checkpoint, zone, reduced, true, now = now.plusSeconds(50 * 86400))
        assertTrue(recent.days.isEmpty())
        assertEquals(1, recent.checkpoint.getJSONObject("days").length())
        val noEnergy = hevyTestGrants - HealthPermission.getReadPermission(TotalCaloriesBurnedRecord::class)
        val summary = hc.hevyUpdate(JSONObject(), zone, noEnergy, false, now = now).days.single()
        assertFalse(summary.has("measurements"))
        assertTrue(runCatching { hc.hevyUpdate(JSONObject(), zone, emptySet(), false) }.exceptionOrNull() is SecurityException)
    }
}
