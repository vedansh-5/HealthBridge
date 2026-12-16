package dev.vedansh.healthbridge

import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.testing.FakeHealthConnectClient
import androidx.health.connect.client.testing.stubs.Stub
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkoutChangesTest {
    private val origin = "example.tracker"
    private val zone = ZoneId.of("Asia/Kolkata")
    private val today = LocalDate.of(2025, 2, 17)
    private val start = today.minusDays(6)

    private suspend fun cursor(hc: FakeHealthConnectClient): String {
        // The test provider cannot filter a change log by origin. Keep both sources
        // in its log to exercise the reader's independent source check.
        val types = setOf(ExerciseSessionRecord::class)
        val token = hc.getChangesToken(ChangesTokenRequest(types))
        hc.overrides.getChangesToken = Stub { request ->
            assertEquals(types, request.recordTypes)
            assertEquals(setOf(DataOrigin(origin)), request.dataOriginFilters)
            token
        }
        return hc.newWorkoutToken(origin)
    }

    private fun workout(day: LocalDate, minutes: Long) =
        day.atStartOfDay(zone).plusMinutes(minutes).toInstant().let { time ->
            ExerciseSessionRecord(time, null, time.plusSeconds(3600), null,
                Metadata.manualEntry(), ExerciseSessionRecord.EXERCISE_TYPE_RUNNING)
        }

    @Test fun onlyChangedWorkoutDaysAreSentOnceAcrossPages() = runBlocking {
        val hc = FakeHealthConnectClient(origin)
        hc.pageSizeGetChanges = 1
        val token = cursor(hc)
        assertTrue(hc.workoutChanges(token, origin, zone, start, today).dates.isEmpty())
        hc.insertRecords(listOf(
            workout(start.minusDays(1), 60), workout(start, 60),
            workout(start, 300), workout(today.minusDays(1), 1410),
        ))
        hc.setPackageName("example.other")
        hc.insertRecords(listOf(workout(start.plusDays(3), 5)))
        val delta = hc.workoutChanges(token, origin, zone, start, today)
        assertEquals(setOf(start, today.minusDays(1), today), delta.dates)
        assertTrue(hc.workoutChanges(delta.nextToken, origin, zone, start, today).dates.isEmpty())
    }

    @Test fun lateFinishIncludesRecoveryOnTheFollowingDayOnlyWhenAvailable() = runBlocking {
        val hc = FakeHealthConnectClient(origin)
        val token = cursor(hc)
        // The one-hour sessions end at 23:57 local time.
        hc.insertRecords(listOf(workout(start, 1377), workout(today, 1377)))
        val delta = hc.workoutChanges(token, origin, zone, start, today)
        assertEquals(setOf(start, start.plusDays(1), today), delta.dates)
    }

    @Test fun anExpiredCursorRechecksOnlyTheSelectedRecentRange() = runBlocking {
        val hc = FakeHealthConnectClient(origin)
        val token = cursor(hc)
        hc.expireToken(token)
        hc.overrides.getChangesToken = Stub { "renewed" }
        val changes = hc.workoutChanges(token, origin, zone, start, today)
        assertEquals("renewed", changes.nextToken)
        assertEquals((0L..6L).map { start.plusDays(it) }.toSet(), changes.dates)
    }
}
