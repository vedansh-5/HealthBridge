package dev.vedansh.healthbridge

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.work.*
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

internal class UploadError(val code: Int) : IOException("Server returned HTTP $code.")

internal object Sync {
    internal const val work = "healthbridge-periodic-sync"
    internal const val workouts = "healthbridge-workout-check"
    private val lock = Mutex()
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(25, TimeUnit.SECONDS).build()

    @Synchronized fun schedule(context: Context) {
        val prefs = SyncSettings(context)
        if (!prefs.enabled) return
        val limits = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true).build()
        val manager = WorkManager.getInstance(context)
        manager.enqueueUniquePeriodicWork(work, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS).setConstraints(limits).build())
        if (prefs.afterWorkouts) {
            manager.enqueueUniquePeriodicWork(workouts, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                    .setInitialDelay(15, TimeUnit.MINUTES)
                    .setInputData(workDataOf("workouts" to true)).setConstraints(limits).build())
        } else manager.cancelUniqueWork(workouts)
    }

    suspend fun setWorkoutChecks(context: Context, enabled: Boolean) = withContext(Dispatchers.IO) {
        val prefs = SyncSettings(context)
        val version = prefs.version
        val token = if (enabled) {
            check(prefs.enabled)
            val hc = HealthConnectClient.getOrCreate(context)
            val granted = hc.permissionController.getGrantedPermissions()
            require(HealthPermission.getReadPermission(ExerciseSessionRecord::class) in granted &&
                HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND in granted) {
                "Allow workouts and background reads to check for new sessions."
            }
            prefs.workoutToken ?: hc.newWorkoutToken(prefs.source)
        } else null
        synchronized(this@Sync) {
            if (prefs.isCurrent(version)) {
                prefs.setWorkoutToken(token)
                schedule(context)
            }
        }
    }

    @Synchronized fun disable(context: Context) {
        SyncSettings(context).disable()
        http.dispatcher.cancelAll()
        WorkManager.getInstance(context).apply {
            cancelUniqueWork(work)
            cancelUniqueWork(workouts)
        }
    }

    internal suspend fun upload(url: String, token: String, json: String, enabled: () -> Boolean) =
        suspendCancellableCoroutine<Unit> { cont ->
            val call = http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $token")
                .put(json.toRequestBody("application/json".toMediaType())).build())
            cont.invokeOnCancellation { call.cancel() }
            synchronized(this) {
                if (!enabled()) {
                    cont.cancel(CancellationException("Sync disabled"))
                    return@suspendCancellableCoroutine
                }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
                    override fun onResponse(call: Call, response: Response) {
                        response.use {
                            if (it.code == 204) cont.resume(Unit)
                            else cont.resumeWithException(UploadError(it.code))
                        }
                    }
                })
            }
        }

    suspend fun run(
        context: Context, background: Boolean, rebuild: Boolean = false, workoutsOnly: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        lock.withLock {
            val prefs = SyncSettings(context)
            if (!prefs.enabled) return@withLock
            val version = prefs.version
            val hc = HealthConnectClient.getOrCreate(context)
            val granted = hc.permissionController.getGrantedPermissions()
            if (background && HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND !in granted) {
                prefs.status("Use Sync now or grant background read access.")
                return@withLock
            }
            val source = prefs.source
            val zone = prefs.zone
            fun localTime() = ZonedDateTime.now(zone).format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT))
            val today = LocalDate.now(zone)
            val first = prefs.first
            val scope = prefs.detail
            val resume = prefs.next
            val oldToken = prefs.workoutToken
            val permissions = granted.intersect(categories.map { it.permission }.toSet())
            if (permissions.isEmpty()) throw SecurityException("Health read access required")
            fun current() = prefs.isCurrent(version) && (!workoutsOnly || prefs.workoutToken == oldToken)

            val changes = if (workoutsOnly) {
                if (oldToken == null || HealthPermission.getReadPermission(ExerciseSessionRecord::class) !in granted) {
                    return@withLock
                }
                hc.workoutChanges(oldToken, source, zone, first, today)
            } else null
            if (changes != null && changes.dates.isEmpty()) {
                synchronized(this@Sync) {
                    if (current()) prefs.workoutChecked(changes.nextToken, localTime())
                }
                return@withLock
            }
            val start = if (changes != null || rebuild || resume == null) first
                else maxOf(first, minOf(resume, today.minusDays(2)))
            if ((changes?.dates?.minOrNull() ?: start) < today.minusDays(29) &&
                HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY !in granted) {
                throw SecurityException("History access required")
            }

            suspend fun transfer(send: suspend (String) -> Unit) {
                if (rebuild && current()) prefs.resumeFrom(first)
                val batchSize = if (scope == DetailScope.SUMMARY) 21 else 7
                for (batch in syncBatches(start, today, changes?.dates, batchSize)) {
                    currentCoroutineContext().ensureActive()
                    if (!current()) return
                    val days = hc.snapshots(source, zone, batch.first, batch.last, granted, detail = scope)
                    for (day in days) {
                        currentCoroutineContext().ensureActive()
                        if (!current()) return
                        // A grant can be revoked in system settings during a backfill.
                        if (!hc.permissionController.getGrantedPermissions().containsAll(permissions)) {
                            throw SecurityException("Read permissions changed")
                        }
                        send(day.toString())
                        if (!workoutsOnly) {
                            val next = LocalDate.parse(day.getString("day")).plusDays(1)
                            synchronized(this@Sync) { if (current()) prefs.resumeFrom(next) }
                        }
                    }
                }
            }

            if (!current()) return@withLock
            val peer = prefs.peer
            if (peer != null) {
                PrivateUpload.connect(peer) { channel ->
                    transfer { json -> channel.upload(json, ::current) }
                }
            } else {
                val token = prefs.token()
                val url = uploadAddress(prefs.origin)
                transfer { json -> upload(url, token, json, ::current) }
            }
            synchronized(this@Sync) {
                if (current()) {
                    // A failed or interrupted transfer must leave the change token available for retry.
                    val local = localTime()
                    if (changes != null) prefs.workoutChecked(changes.nextToken, local)
                    prefs.status(if (workoutsOnly) "Workout synced · $local" else "Last synced · $local")
                }
            }
        }
    }

    fun message(e: Exception) = when (e) {
        is SecurityException -> "Check Health Connect read access, including history access for older dates."
        is PairingError -> e.message ?: "Private connection unavailable."
        is UploadError -> "Sync paused. The server returned HTTP ${e.code}."
        is IOException -> "Server unavailable. Check the address and connection."
        else -> "Sync interrupted. Check permissions and settings, then retry."
    }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val prefs = SyncSettings(applicationContext)
        val version = prefs.version
        return try {
            Sync.run(applicationContext, background = true, workoutsOnly = inputData.getBoolean("workouts", false))
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (prefs.isCurrent(version)) prefs.status(Sync.message(e))
            if (e is UploadError && e.code in 400..499 && e.code != 429) Result.failure() else Result.retry()
        }
    }
}
