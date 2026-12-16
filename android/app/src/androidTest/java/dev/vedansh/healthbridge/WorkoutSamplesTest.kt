package dev.vedansh.healthbridge

import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.*
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.testing.AggregationResult
import androidx.health.connect.client.testing.FakeHealthConnectClient
import androidx.health.connect.client.testing.stubs.stub
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

internal fun sampleRun(start: Instant): List<Record> {
    val end = start.plusSeconds(120)
    val split = start.plusSeconds(60)
    val type = ExerciseSegment.EXERCISE_SEGMENT_TYPE_RUNNING
    return listOf(
        ExerciseSessionRecord(start, null, end, null, Metadata.manualEntry(),
            ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, title = "exclude title", notes = "exclude notes",
            segments = listOf(ExerciseSegment(start, split, type), ExerciseSegment(split, end, type)),
            laps = listOf(ExerciseLap(start, split, Length.meters(200.0)), ExerciseLap(split, end, Length.meters(150.0)))),
        HeartRateRecord(start.minusSeconds(60), null, end.plusSeconds(400), null,
            listOf(-30L to 75L, 0L to 130L, 60L to 150L, 119L to 140L, 180L to 105L,
                240L to 100L, 420L to 95L, 451L to 90L).map { (offset, bpm) ->
                HeartRateRecord.Sample(start.plusSeconds(offset).plusMillis(125), bpm)
            }, Metadata.manualEntry()),
        StepsCadenceRecord(start.minusSeconds(10), null, end.plusSeconds(10), null,
            listOf(StepsCadenceRecord.Sample(start.minusSeconds(1), 90.0),
                StepsCadenceRecord.Sample(split, 172.0), StepsCadenceRecord.Sample(end, 105.0)), Metadata.manualEntry()),
        DistanceRecord(start, null, end, null, Length.meters(350.0), Metadata.manualEntry()),
        ActiveCaloriesBurnedRecord(start, null, end, null, Energy.kilocalories(19.0), Metadata.manualEntry()),
        ActiveCaloriesBurnedRecord(start.minusSeconds(30), null, end, null, Energy.kilocalories(40.0), Metadata.manualEntry()),
    )
}

@RunWith(AndroidJUnit4::class)
class WorkoutSamplesTest {
    private val source = "example.fixture"
    private val zone = ZoneId.of("America/New_York")
    private val date = LocalDate.of(2025, 3, 9)
    private val midnight = date.atStartOfDay(zone).toInstant()
    private val grants = categories.mapTo(mutableSetOf()) { it.permission }

    private suspend fun client(start: Instant) = FakeHealthConnectClient(source).apply {
        insertRecords(sampleRun(start))
        setPackageName("example.other")
        insertRecords(sampleRun(start.plusSeconds(1)))
        overrides.aggregate = stub(AggregationResult(setOf(DataOrigin(source)), mapOf(StepsRecord.COUNT_TOTAL to 33L)))
    }

    @Test fun defaultSummaryExcludesDetailedReadingsAndLaps() = runBlocking {
        val summary = client(midnight.plusSeconds(120)).snapshots(source, zone, date, date, grants).single()
        assertFalse(summary.has("measurements"))
        val run = summary.getJSONObject("metrics").getJSONObject("workouts").getJSONArray("sessions").getJSONObject(0)
        assertEquals(2, run.getInt("lap_count"))
        assertFalse(run.has("laps"))
        assertFalse(run.getJSONArray("segments").getJSONObject(0).has("start"))
        assertFalse(summary.toString().contains("exclude"))
    }

    @Test fun workoutAndRecoveryAreFilteredByExactTimesAndSource() = runBlocking {
        val start = midnight.plusSeconds(120)
        val client = client(start)
        val row = client.snapshots(source, zone, date, date, grants, detail = DetailScope.WORKOUTS).single()
        assertFalse(row.toString().contains("exclude"))
        val m = row.getJSONObject("measurements")
        assertEquals("workouts", m.getString("scope"))
        val points = m.getJSONObject("points")
        val heart = points.getJSONArray("heart_rate_bpm")
        assertEquals(6, heart.length())
        assertEquals(start.plusMillis(125).toString(), heart.getJSONObject(0).getString("at"))
        assertEquals(1, points.getJSONArray("steps_per_min").length())
        assertEquals(1, m.getJSONObject("intervals").getJSONArray("active_kcal").length())
        val all = client.snapshots(source, zone, date, date, grants, detail = DetailScope.ALL_HR)
            .single().getJSONObject("measurements")
        assertEquals("all_hr", all.getString("scope"))
        assertEquals(8, all.getJSONObject("points").getJSONArray("heart_rate_bpm").length())
        val limited = client.snapshots(source, zone, date, date,
            grants - HealthPermission.getReadPermission(HeartRateRecord::class), detail = DetailScope.ALL_HR).single()
        assertFalse(limited.getJSONObject("measurements").toString().contains("heart_rate_bpm"))
    }

    @Test fun overnightSessionAndSeriesAreFoundAcrossBatchBoundary() = runBlocking {
        val start = midnight.minusSeconds(60)
        val client = client(start)
        val m = client.snapshots(source, zone, date, date, grants, detail = DetailScope.WORKOUTS)
            .single().getJSONObject("measurements")
        val readings = m.getJSONObject("points").getJSONArray("heart_rate_bpm")
        assertEquals(5, readings.length())
        assertEquals(midnight.plusMillis(125).toString(), readings.getJSONObject(0).getString("at"))
        assertFalse(m.getJSONObject("intervals").has("distance_m"))
    }
}
