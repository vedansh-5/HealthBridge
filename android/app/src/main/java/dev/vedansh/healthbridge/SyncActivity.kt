package dev.vedansh.healthbridge

import android.app.DatePickerDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*

class SyncActivity : ComponentActivity() {
    private val prefs by lazy { SyncSettings(this) }
    private val client by lazy { HealthConnectClient.getOrCreate(this) }
    private val display = DateTimeFormatter.ofPattern("d MMM yyyy")
    private lateinit var status: TextView
    private lateinit var source: String
    private lateinit var first: LocalDate
    private lateinit var scope: DetailScope
    private var active: Job? = null
    private var origin: EditText? = null
    private var credential: EditText? = null
    private val controls = mutableListOf<View>()
    private val importHevy = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (prefs.enabled) render()
    }

    private val permissions = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        status.text = "Permission choices saved."
    }
    private val pair = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) {
            scope = prefs.detail
            render()
        }
    }
    private val selectSource = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (!prefs.enabled && reportSource != source) {
            source = reportSource
            scope = DetailScope.SUMMARY
            first = LocalDate.now(prefs.zone).minusDays(29)
            render()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        source = prefs.source.ifEmpty { reportSource }
        first = prefs.first
        scope = prefs.detail
        render()
    }

    private fun LinearLayout.toggle(title: String, caption: String, checked: Boolean, change: (Boolean) -> Unit): MaterialSwitch {
        val row = row()
        row.column().apply {
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            setPaddingRelative(0, 0, dp(10), 0)
            label(title, 18f)
            hint(caption)
        }
        return MaterialSwitch(context).apply {
            isChecked = checked
            contentDescription = title
            minHeight = dp(48)
            filterTouchesWhenObscured = true
            row.addView(this, WRAP_CONTENT, WRAP_CONTENT)
            row.setOnClickListener { if (isEnabled) toggle() }
            setOnCheckedChangeListener { _, value -> change(value) }
        }
    }

    private fun render() {
        controls.clear()
        origin = null
        credential = null
        val on = prefs.enabled
        val peer = prefs.peer
        val view = page()
        view.topBar("Server sync", back = { finish() })
        val destination = if (peer != null) "Private server" else "HTTPS server"
        val header = view.panel()
        if (on) {
            header.toggle("Sync every 6 hours", "When connected and battery allows", true) {
                active?.cancel()
                active = null
                Sync.disable(this)
                render()
            }
            header.space(6)
            header.divider()
            header.space(6)
            val names = sourceLabel(source) + if (prefs.hevyEnabled) " + Hevy" else ""
            header.label("$names  ·  $destination")
        } else {
            header.label("Sync is off", 22f)
            header.hint("Choose a source, date range and server before turning it on.")
        }
        status = header.hint(prefs.status).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
        if (on) {
            controls += header.action("Sync now", primary = true, icon = R.drawable.ic_sync) { runSync(false) }
            view.panel().apply {
                val checked = prefs.lastWorkoutCheck?.let { "Last checked · $it" } ?: "Look for new sessions about every 15 minutes"
                controls += toggle("After workouts", checked, prefs.afterWorkouts) { desired ->
                    perform("Updating schedule…") {
                        try {
                            Sync.setWorkoutChecks(this@SyncActivity, desired)
                        } finally {
                            if (currentCoroutineContext().isActive) render()
                        }
                    }
                }
                hint("Android can delay checks. The phone uploads changed workout days once your source saves them.")
            }
            if (source != HEVY) view.panel().apply {
                val caption = prefs.hevyStatus ?: "Include all available sessions and their calorie estimates"
                controls += toggle("Hevy workouts", caption, prefs.hevyEnabled) { desired ->
                    Sync.setHevy(this@SyncActivity, desired)
                    render()
                    if (desired) runSync(full = false, hevyOnly = true)
                }
                hint("Hevy sends saved workouts to Health Connect. This switch syncs them separately to the same server. It skips notes, titles and body measurements.")
            }
            if (prefs.canImportHevy) view.panel().apply {
                label("Hevy history", 18f)
                prefs.hevyNotice?.let { notice ->
                    label(notice, 16f)
                    hint("Health Connect may omit lifting details. If you logged them, share your workout export from Hevy.")
                }
                hint(prefs.lastHevyImport ?: "Add workouts saved before Health Connect was connected.")
                controls += action("Import Hevy history", icon = R.drawable.ic_calendar) {
                    importHevy.launch(Intent(this@SyncActivity, HevyImportActivity::class.java))
                }
            }
        }
        view.space(12)
        view.label("Data to send", 20f)
        val details = view.panel(padded = false)
        if (on) {
            details.setPadding(dp(16), dp(8), dp(16), dp(10))
            details.label(scope.label, 18f)
            details.hint("From ${first.format(display)}  ·  ${prefs.zone.id}")
            details.hint("Turn sync off to change the source, range or level of detail.")
        } else {
            controls += details.option("Health Connect source", R.drawable.ic_source, sourceLabel(source)) {
                selectSource.launch(Intent(this, SourcesActivity::class.java))
            }
            details.divider()
            val start = details.option("First date", R.drawable.ic_calendar, first.format(display)) {}
            start.setOnClickListener { chooseStart(start) }
            controls += start
            details.divider()
            val data = details.option("Level of detail", R.drawable.ic_chart, scope.label) {}
            data.setOnClickListener {
                MaterialAlertDialogBuilder(this).setTitle("Include in sync")
                    .setSingleChoiceItems(DetailScope.entries.map { it.label }.toTypedArray(), scope.ordinal) { dialog, index ->
                        scope = DetailScope.entries[index]
                        data.text = scope.label
                        dialog.dismiss()
                    }.setNegativeButton("Cancel", null).show()
            }
            controls += data
        }
        view.space(8)
        if (!on) {
            view.hint("Summaries include daily values and sessions. Workout data includes precise times, laps and recovery. All heart rate also includes readings outside workouts.")
            controls += view.action("Check summaries on this phone", icon = R.drawable.ic_preview) { preview() }
        }
        view.space(10)
        view.label("Connection", 20f)
        view.panel().apply {
            if (peer != null) {
                label("Paired private server", 18f)
                hint("The phone signs uploads with a device key and checks the server’s fingerprint.")
                controls += action("Verify connection", icon = R.drawable.ic_lock) {
                    perform("Verifying the private connection…") {
                        PrivateUpload.connect(peer) { it.checkConnection() }
                        status.text = "Connection verified."
                    }
                }
                if (!on) controls += action("Unpair this phone") {
                    confirm("Unpair this phone?", "This deletes the signing key on this device. Server copies remain. Pairing again requires authorizing a new public key.", "Unpair") {
                        prefs.forgetPeer()
                        scope = prefs.detail
                        render()
                    }
                }
            } else if (!on) {
                controls += action("Pair a private server", icon = R.drawable.ic_lock) {
                    pair.launch(Intent(this@SyncActivity, PairingActivity::class.java))
                }
                space(10)
                hint("Or use an HTTPS server with an upload credential.")
                origin = connectionField("HTTPS origin", prefs.origin).also { controls += it }
                credential = connectionField(if (prefs.hasToken) "Use saved credential or replace" else "Upload credential",
                    password = true).also { controls += it }
            } else {
                label("HTTPS server")
                hint(prefs.origin)
            }
        }
        controls += view.action("Background and history access", icon = R.drawable.ic_settings) { requestPermissions() }
        if (on) {
            controls += view.action("Refresh from first date", icon = R.drawable.ic_calendar) {
                confirm("Refresh all selected days?", "Re-read the history from ${first.format(display)}. This can take a few minutes. Keep this screen open.", "Refresh") { runSync(true) }
            }
        } else {
            controls += view.action("Enable sync", primary = true, icon = R.drawable.ic_sync) { enable() }
        }
        view.space(8)
        view.hint("Connected readers can access synced data. Turning sync off stops future uploads and leaves existing server copies in place.")
    }

    private fun chooseStart(row: OptionRow) {
        fun select(date: LocalDate) {
            first = date
            row.text = first.format(display)
        }
        MaterialAlertDialogBuilder(this).setTitle("History to include")
            .setItems(arrayOf("All available history", "Last 30 days", "Choose a date")) { _, index ->
                val today = LocalDate.now(prefs.zone)
                when (index) {
                    0 -> perform("Checking history on this phone…") {
                        val earliest = withContext(Dispatchers.IO) {
                            client.firstAvailableDay(source, prefs.zone, client.permissionController.getGrantedPermissions())
                        }
                        if (earliest != null) select(earliest)
                        status.text = if (earliest == null) "No records found for this source." else "All available history selected."
                    }
                    1 -> select(today.minusDays(29))
                    else -> DatePickerDialog(this, { _, y, m, d -> select(LocalDate.of(y, m + 1, d)) },
                        first.year, first.monthValue - 1, first.dayOfMonth).apply {
                        datePicker.maxDate = System.currentTimeMillis()
                    }.show()
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun confirm(title: String, message: String, action: String, task: () -> Unit) {
        MaterialAlertDialogBuilder(this).setTitle(title).setMessage(message)
            .setNegativeButton("Cancel", null).setPositiveButton(action) { _, _ -> task() }.show()
    }

    private fun requestPermissions() {
        val features = client.features
        val requested = mutableSetOf<String>()
        if (features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND) ==
            HealthConnectFeatures.FEATURE_STATUS_AVAILABLE) requested.add(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
        if (features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY) ==
            HealthConnectFeatures.FEATURE_STATUS_AVAILABLE) requested.add(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY)
        if (requested.isEmpty()) status.text = "Only recent foreground sync is available."
        else permissions.launch(requested)
    }

    private fun enable() {
        val url = origin?.text?.toString()?.trim().orEmpty()
        val server = if (prefs.peer != null) "your paired server" else url
        if (server.isEmpty()) {
            origin?.error = "Enter an HTTPS origin or pair a server."
            return
        }
        confirm("Enable six-hour sync?", "${sourceLabel(source)} from ${first.format(display)}\n${scope.label}\n\nSend to $server when connected and battery allows.", "Enable") {
            perform("Checking permissions…") {
                val granted = client.permissionController.getGrantedPermissions()
                require(categories.any { it.permission in granted }) { "Grant Health Connect read access first." }
                require(first >= LocalDate.now(prefs.zone).minusDays(29) ||
                    HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in granted) { "Allow history access to sync older dates." }
                prefs.enable(url, source, first, credential?.text?.toString()?.trim().orEmpty(), scope)
                credential?.text?.clear()
                if (HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND !in granted) {
                    prefs.status("Allow background access for automatic sync. You can sync manually now.")
                }
                Sync.schedule(this@SyncActivity)
                render()
            }
        }
    }

    private fun preview() = perform("Checking recent data on this phone…") {
        val keys = withContext(Dispatchers.IO) {
            val today = LocalDate.now(prefs.zone)
            client.snapshots(source, prefs.zone, today.minusDays(2), today, client.permissionController.getGrantedPermissions())
                .flatMap { it.getJSONObject("metrics").keys().asSequence().toList() }.toSortedSet()
        }
        status.text = if (keys.isEmpty()) "No summary fields found in the last three days."
            else "Available in the last three days · " + keys.joinToString(", ") { it.replace('_', ' ') }
    }

    private fun runSync(full: Boolean, hevyOnly: Boolean = false) = perform(when {
        full -> "Refreshing your history…"
        hevyOnly -> "Checking Hevy workouts…"
        else -> "Syncing recent data…"
    }) {
        Sync.run(this@SyncActivity, background = false, rebuild = full, hevyOnly = hevyOnly)
        render()
        if (hevyOnly) status.text = prefs.hevyStatus
    }

    private fun perform(label: String, task: suspend () -> Unit) {
        if (active?.isActive == true) return
        controls.forEach { it.isEnabled = false }
        status.text = label
        (status.parent?.parent?.parent as? ScrollView)?.smoothScrollTo(0, 0)
        active = lifecycleScope.launch {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                status.text = e.message
            } catch (e: Exception) {
                status.text = Sync.message(e)
            } finally {
                if (isActive) controls.forEach { it.isEnabled = true }
            }
        }
    }
}
