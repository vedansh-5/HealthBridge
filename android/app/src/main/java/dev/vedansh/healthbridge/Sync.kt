package dev.vedansh.healthbridge

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.work.*
import java.io.IOException
import java.time.Instant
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
    private const val work = "healthbridge-periodic-sync"
    private val lock = Mutex()
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(25, TimeUnit.SECONDS).build()

    fun schedule(context: Context) {
        val limits = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(work, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS).setConstraints(limits).build())
    }

    @Synchronized fun disable(context: Context) {
        SyncSettings(context).disable()
        http.dispatcher.cancelAll()
        WorkManager.getInstance(context).cancelUniqueWork(work)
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

    suspend fun run(context: Context, background: Boolean, rebuild: Boolean = false) = withContext(Dispatchers.IO) {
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
            val today = LocalDate.now(prefs.zone)
            val first = prefs.first
            val resume = prefs.next
            var date = if (rebuild || resume == null) first else maxOf(first, minOf(resume, today.minusDays(2)))
            if (date < today.minusDays(29) && HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY !in granted) {
                throw SecurityException("History access required")
            }
            val source = prefs.source
            val zone = prefs.zone
            val permissions = granted.intersect(categories.map { it.permission }.toSet())
            if (permissions.isEmpty()) throw SecurityException("Health read access required")

            suspend fun transfer(send: suspend (String) -> Unit) {
                if (rebuild && prefs.isCurrent(version)) prefs.resumeFrom(first)
                while (date <= today && prefs.isCurrent(version)) {
                    currentCoroutineContext().ensureActive()
                    val end = minOf(date.plusDays(20), today)
                    val days = hc.snapshots(source, zone, date, end, granted)
                    for (day in days) {
                        currentCoroutineContext().ensureActive()
                        if (!prefs.isCurrent(version)) return
                        // A grant can be revoked in system settings during a backfill.
                        if (!hc.permissionController.getGrantedPermissions().containsAll(permissions)) {
                            throw SecurityException("Read permissions changed")
                        }
                        send(day.toString())
                        date = LocalDate.parse(day.getString("day")).plusDays(1)
                        synchronized(this@Sync) { if (prefs.isCurrent(version)) prefs.resumeFrom(date) }
                    }
                }
            }

            val peer = prefs.peer
            if (peer != null) {
                PrivateUpload.connect(peer) { channel ->
                    transfer { json -> channel.upload(json) { prefs.isCurrent(version) } }
                }
            } else {
                val token = prefs.token()
                val url = uploadAddress(prefs.origin)
                transfer { json -> upload(url, token, json) { prefs.isCurrent(version) } }
            }
            if (prefs.isCurrent(version)) prefs.status("Last sync completed at ${Instant.now()}.")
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
            Sync.run(applicationContext, background = true)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (prefs.isCurrent(version)) prefs.status(Sync.message(e))
            if (e is UploadError && e.code in 400..499 && e.code != 429) Result.failure() else Result.retry()
        }
    }
}
