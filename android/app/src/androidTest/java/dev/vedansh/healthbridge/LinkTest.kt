package dev.vedansh.healthbridge

import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.DataOrigin
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.testing.AggregationResult
import androidx.health.connect.client.testing.FakeHealthConnectClient
import androidx.health.connect.client.testing.stubs.stub
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.net.URI
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The host supplies a temporary loopback port and credential. No real provider or settings are used. */
@RunWith(AndroidJUnit4::class)
class LinkTest {
    @Test fun syntheticRoundTrip() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.DEBUG && args.containsKey("fixturePort"))
        val port = requireNotNull(args.getString("fixturePort")).toInt()
        require(port in 1024..65535)
        val upload = requireNotNull(args.getString("fixtureCredential"))
        val origin = "http://127.0.0.1:$port"
        val source = ZEPP
        val zone = ZoneId.of("Asia/Kolkata")
        val date = LocalDate.of(2025, 1, 31)
        val start = date.atStartOfDay(zone).toInstant()
        val end = start.plusSeconds(3600)
        val client = FakeHealthConnectClient(source)
        client.insertRecords(listOf(SleepSessionRecord(start, null, end, null, Metadata.manualEntry(),
            stages = listOf(SleepSessionRecord.Stage(start, end, SleepSessionRecord.STAGE_TYPE_DEEP)))))
        client.insertRecords(sampleRun(end.plusSeconds(60)))
        client.overrides.aggregate = stub(AggregationResult(setOf(DataOrigin(source)),
            mapOf(StepsRecord.COUNT_TOTAL to 1234L)))
        val grants = categories.mapTo(mutableSetOf()) { it.permission }
        val days = client.snapshots(source, zone, date, date, grants, detail = DetailScope.ALL_HR)
        Sync.upload(uploadAddress(origin), upload, days.single().toString()) { true }

        val gym = hevyFixture(end.plusSeconds(60))
        val details = if (HevyDetails.supported()) HevyDetails { ids ->
            listOf(strengthFixture(ids.single(), end.plusSeconds(60)))
        } else null
        val update = gym.hevyUpdate(JSONObject(), zone, hevyTestGrants, changesOnly = false, details = details)
        Sync.upload(uploadAddress(origin), upload, update.days.single().toString()) { true }

        val csv = """title,start_time,end_time,exercise_title,set_index,set_type,weight_kg,reps,distance_km,duration_seconds,rpe
            |Synthetic,2025-01-31 01:01,2025-01-31 01:11,Bench Press,0,normal,25.5,8,,,7
        """.trimMargin()
        val history = readHevyHistory(csv.byteInputStream(), zone)
        val backfill = history.snapshots(end.plusSeconds(900)).single()
        repeat(2) { Sync.upload(uploadAddress(origin), upload, backfill.toString()) { true } }

        val selection = ReportRequest(source, zone, DateSpan(date, date), setOf("steps", "sleep"))
        val session = PhoneMcp(Report(selection, client.snapshots(source, zone, date, date, grants, selection.keys)))
        try {
            val endpoint = session.start()
            val fixture = JSONObject().put("port", URI(endpoint).port).put("token", session.token)
                .put("advanced", details != null)
            Sync.upload("$origin/test/phone", upload, fixture.toString()) { true }
        } finally {
            session.stop()
        }
    }
}
