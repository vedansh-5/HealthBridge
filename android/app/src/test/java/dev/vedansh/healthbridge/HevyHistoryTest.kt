package dev.vedansh.healthbridge

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class HevyHistoryTest {
    private val zone = ZoneId.of("Asia/Kolkata")
    private val now = Instant.parse("2025-05-12T10:00:00Z")
    private val header = "title,start_time,end_time,description,exercise_title,superset_id,exercise_notes,set_index,set_type,weight_kg,reps,distance_km,duration_seconds,rpe"
    private val row = "Hidden,\"8 Apr 2025, 18:35\",\"8 Apr 2025, 19:02\",Secret,\"Press, Incline\",1,\"A \"\"quoted\"\"\nprivate note\",0,normal,20.5,8,,,8.5"
    private fun parse(text: String, location: ZoneId = zone) =
        readHevyHistory(text.byteInputStream(), location, now)
    private fun reject(text: String) {
        assertThrows(ExportError::class.java) { parse(text) }
    }

    @Test fun groupingPreservesSetOrderAndDiscardsFreeText() {
        val other = row.replace("8 Apr", "7 Apr")
        val history = parse("\uFEFF$header\r\n$row\r\n${row.replace("0,normal", "1,warmup")}\r\n$other\n")
        assertEquals(2, history.sessions)
        assertEquals(3, history.sets)
        val days = history.snapshots(now)
        assertEquals("2025-04-07", days.first().getString("day"))
        val day = days.last()
        assertEquals("com.hevy", day.getString("source"))
        assertEquals(0, day.getJSONObject("metrics").length())
        val session = day.getJSONArray("hevy_export").getJSONObject(0)
        assertEquals("2025-04-08T13:05:00Z", session.getString("start"))
        val sets = session.getJSONArray("sets")
        assertEquals(2, sets.length())
        assertEquals("warmup", sets.getJSONObject(1).getString("set_type"))
        val first = sets.getJSONObject(0)
        assertEquals("Press, Incline", first.getString("exercise"))
        assertEquals(1, first.getInt("superset_id"))
        assertEquals(20.5, first.getDouble("weight_kg"), 0.0)
        assertEquals(8, first.getInt("repetitions"))
        assertEquals(8.5, first.getDouble("rpe"), 0.0)
        assertFalse(first.has("distance_m"))
        assertFalse(first.has("duration_seconds"))
        for (excluded in listOf("Hidden", "Secret", "private", "quoted", "description", "notes", "title")) {
            assertFalse(day.toString().contains(excluded))
        }
    }

    @Test fun imperialAndMissingValuesStayDistinct() {
        val imperial = header.replace("weight_kg", "weight_lbs").replace("distance_km", "distance_miles")
        val body = "Test,2025-04-09 23:40:02,2025-04-10 00:10:02,,Walk,,,0,normal,10,,1,100,"
        val set = parse("$imperial\n$body").snapshots(now).single()
            .getJSONArray("hevy_export").getJSONObject(0).getJSONArray("sets").getJSONObject(0)
        assertEquals(4.5359237, set.getDouble("weight_kg"), 1e-7)
        assertEquals(1609.344, set.getDouble("distance_m"), 1e-5)
        assertEquals(100, set.getInt("duration_seconds"))
        assertFalse(set.has("repetitions"))
        assertFalse(set.has("rpe"))
    }

    @Test fun rejectsWrongOrInvalidExportsBeforeAnUpload() {
        reject("date,body_weight\n2025-04-08,50")
        reject(header)
        reject("$header\n$row\nbroken")
        reject("$header\n$row\n$row".replace("0,normal,20.5", "0,normal,NaN"))
        reject("$header\n$row".replace("18:35", "20:10"))
        reject("$header\n$row".replace("8 Apr", "54 Apr"))
        reject("$header\n$row".replace("2025", "2028"))
        reject("$header\n$row".replace("weight_kg", "weight_unknown"))
        reject("$header\n$row".replace("8.5", "100"))
        reject("$header\n$row\n" + row.replace("Hidden", "Other"))
        reject("$header\n$row\n\"truncated")
    }

    @Test fun noGuessForAnAmbiguousClock() {
        val local = row.replace("8 Apr 2025, 18:35", "3 Nov 2024, 01:30")
            .replace("8 Apr 2025, 19:02", "3 Nov 2024, 02:10")
        assertThrows(ExportError::class.java) {
            parse("$header\n$local", ZoneId.of("America/New_York"))
        }
    }
}
