package dev.vedansh.healthbridge

import android.annotation.SuppressLint
import android.content.Context
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.ReadRecordsRequestUsingIds
import android.health.connect.ReadRecordsResponse
import android.health.connect.datatypes.ExerciseSessionRecord as PlatformSession
import android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE
import android.os.OutcomeReceiver
import android.os.ext.SdkExtensions
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.annotation.RequiresExtension
import androidx.health.connect.client.records.ExerciseSessionRecord
import java.time.Instant
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * The stable Jetpack reader exposes segment times and repetitions. Ask the platform for
 * optional lifting fields only for the exact Hevy IDs already selected for this upload.
 * Record IDs, titles and notes never enter the payload.
 */
internal class HevyDetails(private val read: suspend (List<String>) -> List<PlatformSession>) {
    private val selected = linkedMapOf<String, JSONObject>()

    fun include(session: ExerciseSessionRecord, payload: JSONObject) {
        if (session.metadata.dataOrigin.packageName == HEVY && session.metadata.id.isNotBlank()) {
            selected[session.metadata.id] = payload
        }
    }

    suspend fun finish() {
        if (selected.isEmpty() || !supported()) return
        for (batch in selected.keys.chunked(50)) {
            val records = read(batch).associateBy { it.metadata.id }
            // A concurrent edit or deletion is reconciled on retry. Do not commit a
            // partially enriched snapshot or advance its cursor.
            for (id in batch) {
                attach(selected.getValue(id), checkNotNull(records[id]))
            }
        }
        selected.clear()
    }

    companion object {
        @ChecksSdkIntAtLeast(extension = UPSIDE_DOWN_CAKE, api = 19)
        fun supported() = SdkExtensions.getExtensionVersion(UPSIDE_DOWN_CAKE) >= 19

        fun create(context: Context): HevyDetails? {
            if (!supported()) return null
            val manager = context.getSystemService(HealthConnectManager::class.java) ?: return null
            return HevyDetails { ids ->
                val request = ReadRecordsRequestUsingIds.Builder(PlatformSession::class.java)
                ids.forEach { request.addId(it) }
                withTimeoutOrNull(25_000) {
                    suspendCancellableCoroutine<List<PlatformSession>> { cont ->
                        manager.readRecords(request.build(), Runnable::run,
                            object : OutcomeReceiver<ReadRecordsResponse<PlatformSession>, HealthConnectException> {
                                override fun onResult(result: ReadRecordsResponse<PlatformSession>) {
                                    cont.resume(result.records)
                                }

                                override fun onError(error: HealthConnectException) {
                                    cont.resumeWithException(error)
                                }
                            })
                    }
                } ?: error("Health Connect read timed out")
            }
        }

        // The ext19 SDK lists these methods as API 36 in api-versions.xml.
        // Health Connect delivers them through U extension 19, checked in finish().
        @SuppressLint("NewApi")
        @RequiresExtension(extension = UPSIDE_DOWN_CAKE, version = 19)
        private fun attach(payload: JSONObject, session: PlatformSession) {
            check(session.metadata.dataOrigin.packageName == HEVY)
            check(Instant.parse(payload.getString("start")) == session.startTime &&
                Instant.parse(payload.getString("end")) == session.endTime)
            if (session.hasRateOfPerceivedExertion()) payload.put("rpe", session.rateOfPerceivedExertion.toDouble())
            val parts = payload.optJSONArray("segments")
            val segments = session.segments.sortedBy { it.startTime }
            check((parts?.length() ?: 0) + payload.optInt("omitted_segments") == segments.size)
            if (parts == null) return
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                val native = segments[i]
                check(Instant.parse(part.getString("start")) == native.startTime &&
                    Instant.parse(part.getString("end")) == native.endTime &&
                    part.optInt("repetitions") == native.repetitionsCount)
                native.weight?.let { part.put("weight_kg", it.inGrams / 1000.0) }
                if (native.hasSetIndex()) part.put("set_index", native.setIndex)
                if (native.hasRateOfPerceivedExertion()) part.put("rpe", native.rateOfPerceivedExertion.toDouble())
            }
        }
    }
}
