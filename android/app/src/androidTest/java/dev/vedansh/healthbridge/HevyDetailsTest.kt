package dev.vedansh.healthbridge

import android.health.connect.datatypes.DataOrigin
import android.health.connect.datatypes.ExerciseSegment
import android.health.connect.datatypes.ExerciseSegmentType
import android.health.connect.datatypes.ExerciseSessionRecord
import android.health.connect.datatypes.ExerciseSessionType
import android.health.connect.datatypes.Metadata
import android.health.connect.datatypes.units.Mass
import android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE
import androidx.annotation.RequiresExtension
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RequiresExtension(extension = UPSIDE_DOWN_CAKE, version = 19)
internal fun strengthFixture(
    id: String, start: Instant, source: String = HEVY, load: Double? = 27.5,
    exertion: Float? = 7.5f, index: Int? = 0, repetitions: Int = 8,
): ExerciseSessionRecord {
    val metadata = Metadata.Builder().setId(id)
        .setDataOrigin(DataOrigin.Builder().setPackageName(source).build()).build()
    val part = ExerciseSegment.Builder(start, start.plusSeconds(45),
        ExerciseSegmentType.EXERCISE_SEGMENT_TYPE_BENCH_PRESS).setRepetitionsCount(repetitions)
    load?.let { part.setWeight(Mass.fromGrams(it * 1000)) }
    exertion?.let { part.setRateOfPerceivedExertion(it) }
    index?.let { part.setSetIndex(it) }
    return ExerciseSessionRecord.Builder(metadata, start, start.plusSeconds(600),
        ExerciseSessionType.EXERCISE_SESSION_TYPE_STRENGTH_TRAINING)
        .setRateOfPerceivedExertion(6f).setSegments(listOf(part.build()))
        .setTitle("private title").setNotes("private notes").build()
}

@RunWith(AndroidJUnit4::class)
class HevyDetailsTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val start = Instant.parse("2025-01-03T13:10:00Z")
    private val now = start.plusSeconds(4000)

    private suspend fun payload(reader: HevyDetails): JSONObject {
        val update = hevyFixture(start).hevyUpdate(JSONObject(), zone, hevyTestGrants, false,
            now = now, details = reader)
        return update.days.single().getJSONObject("metrics").getJSONObject("workouts")
            .getJSONArray("sessions").getJSONObject(0)
    }

    @Test fun exactTimeAndOriginKeepRealZeroIndexesAndLoads() = runBlocking {
        assumeTrue(HevyDetails.supported())
        val session = payload(HevyDetails { ids -> listOf(strengthFixture(ids.single(), start)) })
        assertEquals(6.0, session.getDouble("rpe"), 0.0)
        val part = session.getJSONArray("segments").getJSONObject(0)
        assertEquals(0, part.getInt("set_index"))
        assertEquals(27.5, part.getDouble("weight_kg"), 0.0)
        assertEquals(7.5, part.getDouble("rpe"), 0.0)
        assertEquals(8, part.getInt("repetitions"))
        assertFalse(session.toString().contains("private"))
        assertFalse(session.toString().contains("metadata"))
        val zero = payload(HevyDetails { listOf(strengthFixture(it.single(), start, load = 0.0, exertion = 0f)) })
            .getJSONArray("segments").getJSONObject(0)
        assertEquals(0.0, zero.getDouble("weight_kg"), 0.0)
        assertEquals(0.0, zero.getDouble("rpe"), 0.0)
    }

    @Test fun missingValuesStayUnavailable() = runBlocking {
        assumeTrue(HevyDetails.supported())
        val session = payload(HevyDetails { listOf(strengthFixture(it.single(), start,
            load = null, exertion = null, index = null)) })
        val part = session.getJSONArray("segments").getJSONObject(0)
        assertFalse(part.has("set_index") || part.has("weight_kg") || part.has("rpe"))
        assertEquals(8, part.getInt("repetitions"))
    }

    @Test fun rejectCrossSourceOrStaleReads() = runBlocking {
        assumeTrue(HevyDetails.supported())
        for (read in listOf<HevyDetails>(
            HevyDetails { listOf(strengthFixture(it.single(), start, source = ZEPP)) },
            HevyDetails { listOf(strengthFixture(it.single(), start.plusSeconds(1))) },
            HevyDetails { listOf(strengthFixture(it.single(), start, repetitions = 5)) },
            HevyDetails { emptyList() },
        )) {
            assertTrue(runCatching { payload(read) }.exceptionOrNull() is IllegalStateException)
        }
    }
}
