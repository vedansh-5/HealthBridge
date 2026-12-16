package dev.vedansh.healthbridge

import androidx.health.connect.client.records.ExerciseSegment
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.testing.AggregationResult
import androidx.health.connect.client.testing.FakeHealthConnectClient
import androidx.health.connect.client.testing.stubs.Stub
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val date = LocalDate.of(2025, 1, 31)
    private val midnight = date.atStartOfDay(zone).toInstant()
    private val source = "example.fixture"
    private val granted = categories.mapTo(mutableSetOf()) { it.permission }

    @Test fun earliestDayRespectsSourcePermissionAndTimeZone() = runBlocking {
        val client = FakeHealthConnectClient(source)
        val history = granted + HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY
        assertEquals(null, client.firstAvailableDay(source, zone, history))
        client.insertRecords(listOf(
            StepsRecord(midnight, null, midnight.plusSeconds(120), null, 10, Metadata.manualEntry()),
            HeartRateVariabilityRmssdRecord(midnight.minusSeconds(1), null, 18.0, Metadata.manualEntry()),
        ))
        client.setPackageName("example.other")
        client.insertRecords(listOf(
            HeartRateVariabilityRmssdRecord(midnight.minusSeconds(360000), null, 20.0, Metadata.manualEntry()),
        ))
        assertEquals(date.minusDays(1), client.firstAvailableDay(source, zone, history))
        assertEquals(date, client.firstAvailableDay(source, zone, history -
            HealthPermission.getReadPermission(HeartRateVariabilityRmssdRecord::class)))
        assertTrue(runCatching { client.firstAvailableDay(source, zone, granted) }.isFailure)
    }

    private suspend fun FakeHealthConnectClient.read(vararg keys: String): JSONObject =
        snapshots(source, zone, date, date, granted, keys.toSet(), sleepByWakeDay = true).single()

    @Test fun recordsStayWithTheirSourceAndLocalDate() = runBlocking {
        val client = FakeHealthConnectClient(source)
        val start = midnight.minusSeconds(3600)
        val finish = midnight.plusSeconds(7 * 3600)
        client.insertRecords(listOf(
            SleepSessionRecord(start, null, finish, null, Metadata.manualEntry(), notes = "private note",
                stages = listOf(
                    SleepSessionRecord.Stage(start, midnight, SleepSessionRecord.STAGE_TYPE_DEEP),
                    SleepSessionRecord.Stage(midnight, finish, SleepSessionRecord.STAGE_TYPE_LIGHT),
                )),
            ExerciseSessionRecord(finish, null, finish.plusSeconds(3600), null, Metadata.manualEntry(),
                ExerciseSessionRecord.EXERCISE_TYPE_STRENGTH_TRAINING, title = "private title",
                notes = "private note", segments = listOf(ExerciseSegment(finish, finish.plusSeconds(30),
                    ExerciseSegment.EXERCISE_SEGMENT_TYPE_BENCH_PRESS, 8))),
        ))
        client.setPackageName("example.other")
        client.insertRecords(listOf(ExerciseSessionRecord(finish, null, finish.plusSeconds(3600), null,
            Metadata.manualEntry(), ExerciseSessionRecord.EXERCISE_TYPE_RUNNING)))
        val row = client.read("sleep", "workouts")
        assertFalse(row.toString().contains("private"))
        val values = row.getJSONObject("metrics")
        val sleep = values.getJSONObject("sleep").getJSONArray("sessions").getJSONObject(0)
        assertEquals(3_600_000L, sleep.getJSONObject("stages_ms").getLong("deep"))
        assertEquals(7 * 3_600_000L, sleep.getJSONObject("stages_ms").getLong("light"))
        val workouts = values.getJSONObject("workouts").getJSONArray("sessions")
        assertEquals(1, workouts.length())
        assertEquals("strength_training", workouts.getJSONObject(0).getString("type"))
        val part = workouts.getJSONObject(0).getJSONArray("segments").getJSONObject(0)
        assertEquals("bench_press", part.getString("type"))
        assertEquals(8, part.getInt("repetitions"))
        assertEquals(30_000L, part.getLong("duration_ms"))
        val inventory = client.inventory(start, finish.plusSeconds(3700))
        assertEquals(setOf(source), inventory.stagedSleepSources)
        assertTrue("Workouts" in inventory.sources.getValue("example.other"))
        assertFalse(client.read("sleep").getJSONObject("metrics").has("workouts"))
    }

    @Test fun paginationAndExclusiveEndTime() = runBlocking {
        val client = FakeHealthConnectClient(source)
        val key = "hrv_rmssd_ms"
        val points = (0L..500L).map { i ->
            HeartRateVariabilityRmssdRecord(midnight.plusSeconds(i), null, if (i < 500) 20.0 else 40.0,
                Metadata.manualEntry())
        }
        client.insertRecords(points + HeartRateVariabilityRmssdRecord(midnight.plusSeconds(86400),
            null, 80.0, Metadata.manualEntry()))
        val stats = client.read(key).getJSONObject("metrics").getJSONObject(key).getJSONObject("stats")
        assertEquals(501, stats.getInt("count"))
        assertEquals(20.0, stats.getDouble("min"), 0.0)
        assertEquals(40.0, stats.getDouble("max"), 0.0)
        assertEquals(20.0 + 20.0 / 501, stats.getDouble("mean"), 0.0001)
    }

    @Test fun aggregateUsesTheSelectedOriginAndLocalCalendarDay() = runBlocking {
        val client = FakeHealthConnectClient(source)
        val local = ZoneId.of("America/New_York")
        val day = LocalDate.of(2025, 3, 9)
        client.overrides.aggregate = Stub { request ->
            val start = day.atStartOfDay(local).toInstant()
            val origins = setOf(DataOrigin(source))
            val expected = setOf(StepsRecord.COUNT_TOTAL, HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_MAX,
                HeartRateRecord.BPM_AVG, HeartRateRecord.MEASUREMENTS_COUNT)
            val bounds = TimeRangeFilter.between(start, start.plus(Duration.ofHours(23)))
            assertEquals(AggregateRequest(expected, bounds, origins), request)
            AggregationResult(origins, mapOf(
                StepsRecord.COUNT_TOTAL to 0L,
                HeartRateRecord.BPM_MIN to 55L, HeartRateRecord.BPM_MAX to 95L,
                HeartRateRecord.BPM_AVG to 75L, HeartRateRecord.MEASUREMENTS_COUNT to 2L,
            ))
        }
        val row = client.snapshots(source, local, day, day, granted, setOf("steps", "heart_rate_bpm")).single()
        val values = row.getJSONObject("metrics")
        assertEquals(0, values.getJSONObject("steps").getInt("total"))
        assertEquals(75, values.getJSONObject("heart_rate_bpm").getJSONObject("stats").getInt("mean"))
    }
}
