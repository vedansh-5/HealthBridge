package dev.vedansh.healthbridge

import android.os.Bundle
import androidx.health.connect.client.HealthConnectClient
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Explicit on-device check. Only metric and stage names may leave the device. */
@RunWith(AndroidJUnit4::class)
class AvailabilityTest {
    @Test fun reportCategories() = runBlocking {
        assumeTrue(InstrumentationRegistry.getArguments().getString("inspectHealth") == "true")
        val runner = InstrumentationRegistry.getInstrumentation()
        val client = HealthConnectClient.getOrCreate(runner.targetContext)
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val request = ReportRequest(ZEPP, zone, DateSpan(today.minusDays(29), today), metrics.keys)
        val result = try {
            val report = client.report(request)
            val stages = sortedSetOf<String>()
            report.days.forEach { day ->
                val sessions = day.getJSONObject("metrics").optJSONObject("sleep")?.getJSONArray("sessions")
                if (sessions != null) for (i in 0 until sessions.length()) {
                    sessions.getJSONObject(i).optJSONObject("stages_ms")?.keys()?.forEach { stages.add(it) }
                }
            }
            check(report.text().isNotEmpty())
            "Observed metrics ${report.observed.joinToString()}. Sleep stages ${stages.joinToString()}."
        } catch (_: SecurityException) {
            "Read requires foreground access or permission."
        } catch (error: Exception) {
            "Reader failed (${error.javaClass.simpleName})."
        }
        runner.sendStatus(0, Bundle().apply { putString("stream", "\n$result\n") })
    }
}
