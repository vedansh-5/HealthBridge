package dev.vedansh.healthbridge

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.permission.HealthPermission
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Only the scope is persisted. Each refresh reads the same categories for a new range. */
internal data class RollingScope(
    val source: String,
    val zone: ZoneId,
    val keys: Set<String>,
    val length: Int,
    val throughYesterday: Boolean,
    val compare: Boolean,
) {
    init {
        require(length in 1..31 && keys.isNotEmpty() && metrics.keys.containsAll(keys))
    }

    fun request(today: LocalDate = LocalDate.now(zone)): ReportRequest {
        val end = if (throughYesterday) today.minusDays(1) else today
        return ReportRequest(source, zone, DateSpan(end.minusDays(length - 1L), end), keys, compare)
    }

    fun encode() = JSONObject().put("source", source).put("zone", zone.id)
        .put("keys", JSONArray(keys)).put("length", length)
        .put("yesterday", throughYesterday).put("compare", compare).toString()

    companion object {
        fun from(report: Report, today: LocalDate = LocalDate.now(report.request.zone)): RollingScope {
            val req = report.request
            require(req.span.last == today || req.span.last == today.minusDays(1)) {
                "Choose a report ending today or yesterday for a rolling file."
            }
            return RollingScope(req.source, req.zone, report.observed.toSet(), req.span.length.toInt(),
                req.span.last != today, req.compare)
        }

        fun decode(value: String): RollingScope {
            val input = JSONObject(value)
            val keys = input.getJSONArray("keys")
            return RollingScope(input.getString("source"), ZoneId.of(input.getString("zone")),
                (0 until keys.length()).mapTo(linkedSetOf()) { keys.getString(it) }, input.getInt("length"),
                input.getBoolean("yesterday"), input.getBoolean("compare"))
        }
    }
}

internal fun documentIntent() = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
    type = "text/plain"
    addCategory(Intent.CATEGORY_OPENABLE)
    putExtra(Intent.EXTRA_TITLE, "HealthBridge.txt")
    addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
}

internal fun writeDocument(resolver: ContentResolver, uri: Uri, text: String) {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val output = resolver.openOutputStream(uri, "wt") ?: throw IOException("Document unavailable")
    output.use { it.write(text.toByteArray(Charsets.UTF_8)) }
}

internal class LinkedReport(
    context: Context,
    private val prefs: SharedPreferences = context.getSharedPreferences("linked-report", Context.MODE_PRIVATE),
    private val job: String = "healthbridge-file-refresh",
) {
    private val app = context.applicationContext
    private val resolver = app.contentResolver
    val scope get() = prefs.getString("scope", null)?.let(RollingScope::decode)
    private val document get() = prefs.getString("document", null)?.let(Uri::parse)
    val isLinked get() = document != null
    val automatic get() = prefs.getBoolean("automatic", false)
    val status get() = prefs.getString("status", null) ?: "Ready to refresh."
    private val revision get() = prefs.getString("revision", null)

    suspend fun link(uri: Uri, selection: RollingScope) = withContext(Dispatchers.IO) {
        changes.withLock {
            check(!isLinked)
            require(DocumentsContract.isDocumentUri(app, uri))
            resolver.takePersistableUriPermission(uri, write)
            try {
                require(resolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission })
                check(prefs.edit().putString("scope", selection.encode()).putString("document", uri.toString())
                    .putString("revision", UUID.randomUUID().toString()).putBoolean("automatic", false).commit())
            } catch (e: Exception) {
                runCatching { resolver.releasePersistableUriPermission(uri, write) }
                throw e
            }
        }
    }

    suspend fun setAutomatic(on: Boolean) = withContext(Dispatchers.IO) {
        changes.withLock {
            check(isLinked)
            check(prefs.edit().putBoolean("automatic", on)
                .putString("revision", UUID.randomUUID().toString()).commit())
            val work = WorkManager.getInstance(app)
            if (on) {
                val constraints = Constraints.Builder().setRequiresBatteryNotLow(true)
                    .setRequiredNetworkType(NetworkType.CONNECTED).build()
                val request = PeriodicWorkRequestBuilder<DocumentWorker>(6, TimeUnit.HOURS)
                    .setInitialDelay(6, TimeUnit.HOURS).setConstraints(constraints).build()
                work.enqueueUniquePeriodicWork(job, ExistingPeriodicWorkPolicy.UPDATE, request)
            } else work.cancelUniqueWork(job)
        }
    }

    suspend fun unlink() = withContext(Dispatchers.IO) {
        changes.withLock {
            val previous = document
            check(prefs.edit().clear().commit())
            WorkManager.getInstance(app).cancelUniqueWork(job)
            if (previous != null) runCatching { resolver.releasePersistableUriPermission(previous, write) }
        }
    }

    suspend fun refresh(background: Boolean) = withContext(Dispatchers.IO) {
        refreshes.withLock {
            val version = revision ?: return@withLock
            val uri = document ?: return@withLock
            val selection = scope ?: return@withLock
            fun current() = revision == version && (!background || automatic)
            if (!current()) return@withLock
            val message = try {
                val client = HealthConnectClient.getOrCreate(app)
                val grants = client.permissionController.getGrantedPermissions()
                if (background && HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND !in grants) {
                    throw SecurityException()
                }
                val report = client.report(selection.request())
                val now = client.permissionController.getGrantedPermissions()
                if (!now.containsAll(grants) || report.missing.isNotEmpty()) throw SecurityException()
                if (report.observed.isEmpty()) {
                    "No new observations found. The previous file was left in place."
                } else {
                    val text = "HealthBridge\n\n" + report.text() + "\n"
                    currentCoroutineContext().ensureActive()
                    changes.withLock {
                        if (current()) writeDocument(resolver, uri, text)
                    }
                    val timestamp = ZonedDateTime.now(selection.zone).format(DateTimeFormatter.ofPattern("d MMM yyyy HH:mm z"))
                    "Written to the selected file at $timestamp. Cloud upload time depends on your provider."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                "Check file and Health Connect permissions. Reconnect the file if access expired."
            } catch (_: NeedsHistory) {
                "Grant history access or choose a shorter report."
            } catch (_: Exception) {
                "Couldn’t refresh. Check the selected file and read permissions, then retry."
            }
            changes.withLock { if (current()) prefs.edit().putString("status", message).apply() }
        }
    }

    private companion object {
        const val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val changes = Mutex()
        val refreshes = Mutex()
    }
}

class DocumentWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        LinkedReport(applicationContext).refresh(background = true)
        return Result.success()
    }
}
