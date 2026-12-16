package dev.vedansh.healthbridge

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Read a single granted document. Sharing a file alone never authorizes an upload. */
class HevyImportActivity : ComponentActivity() {
    private val prefs by lazy { SyncSettings(this) }
    private lateinit var version: String
    private lateinit var body: LinearLayout
    private lateinit var status: TextView
    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) review(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        version = prefs.version
        val root = page()
        root.topBar("Hevy history", back = { finish() })
        body = root.panel()
        startPage()
        if (prefs.canImportHevy && intent.action == Intent.ACTION_SEND && savedInstanceState == null) {
            val stream = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                ?: intent.clipData?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.uri
            if (stream != null) review(stream)
        }
    }

    private fun startPage(message: String? = null) {
        body.removeAllViews()
        body.label("Import workouts", 22f)
        if (!prefs.canImportHevy || !prefs.isCurrent(version)) {
            body.hint("Enable Hevy workouts under Settings → Optional server sync, then reopen the export.")
            body.action("Close") { finish() }
            return
        }
        prefs.hevyNotice?.let { body.label(it, 16f) }
        body.hint("In Hevy, open Profile → Settings → Export & Import Data → Export Data → Export Workouts. Share the CSV with HealthBridge or choose a saved file here.")
        status = body.hint(message ?: "You can review the counts before sending anything.")
        packageManager.getLaunchIntentForPackage(HEVY)?.let { launch ->
            body.action("Open Hevy") { startActivity(launch) }
        }
        body.action("Choose workout CSV", primary = true) { pick.launch(arrayOf("*/*")) }
    }

    private fun review(uri: Uri) {
        if (uri.scheme != "content" || uri.authority.isNullOrBlank()) {
            startPage("Choose a file from the document picker.")
            return
        }
        body.removeAllViews()
        status = body.hint("Checking workout history on this phone…")
        lifecycleScope.launch {
            val history = try {
                withContext(Dispatchers.IO) {
                    requireNotNull(contentResolver.openInputStream(uri)).use { readHevyHistory(it, prefs.zone) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ExportError) {
                startPage("Row ${e.line} · ${e.reason}. Nothing sent.")
                return@launch
            } catch (_: Exception) {
                startPage("Could not open this workout CSV. Nothing sent.")
                return@launch
            }
            body.removeAllViews()
            val date = DateTimeFormatter.ofPattern("d MMM yyyy")
            body.label("${history.sessions} workouts · ${history.sets} sets", 22f)
            body.hint("${history.first.format(date)} – ${history.last.format(date)}")
            body.hint("Times without offsets use ${history.zone.id}. Check that the export uses this time zone.")
            body.space(12)
            body.label("Send to your configured server?", 18f)
            body.hint("Includes times, exercise names, reps, load and available set details. Excludes workout titles and notes. Matching sessions are combined. Health Connect stays unchanged.")
            status = body.hint("Only these workout records will be sent. The CSV stays on the phone.")
            body.action("Import workouts", primary = true, icon = R.drawable.ic_sync) {
                upload(history)
            }
            body.action("Cancel") { finish() }
        }
    }

    private fun upload(history: HevyHistory) {
        for (i in 0 until body.childCount) body.getChildAt(i).isEnabled = false
        status.text = "Importing workouts…"
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        lifecycleScope.launch {
            try {
                Sync.importHevy(this@HevyImportActivity, version, history)
                body.removeAllViews()
                body.label("Import complete", 22f)
                body.hint("Server confirmed ${history.sessions} workouts and ${history.sets} sets.")
                body.action("Done", primary = true) { finish() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                startPage(Sync.message(e) + " You can retry the same export safely.")
            }
        }
    }
}
