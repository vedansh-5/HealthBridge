package dev.vedansh.healthbridge

import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.lifecycle.lifecycleScope
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeParseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SyncActivity : ComponentActivity() {
    private lateinit var prefs: SyncSettings
    private lateinit var client: HealthConnectClient
    private lateinit var enabled: com.google.android.material.materialswitch.MaterialSwitch
    private lateinit var source: AutoCompleteTextView
    private lateinit var endpoint: EditText
    private lateinit var secret: EditText
    private lateinit var start: EditText
    private lateinit var status: TextView
    private lateinit var sync: Button
    private lateinit var rebuild: Button
    private var settingSwitch = false
    private var active: Job? = null
    private val permissionRequest = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        status.text = "Permission choices saved."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        prefs = SyncSettings(this)
        client = HealthConnectClient.getOrCreate(this)
        val view = page()
        view.topBar("Server sync", back = { finish() })
        view.label("Only the selected source is uploaded. The server receives daily totals, sample summaries, and sleep and workout sessions. The reporting time zone is ${prefs.zone.id}.")
        view.label("Health Connect source")
        val sources = intent.getStringArrayListExtra("sources").orEmpty()
        source = AutoCompleteTextView(this).apply {
            hint = "Package from source scan"
            setSingleLine()
            setAdapter(ArrayAdapter(this@SyncActivity, android.R.layout.simple_dropdown_item_1line, sources))
            setOnClickListener { showDropDown() }
            setText(prefs.source.ifEmpty { sources.singleOrNull { it == "com.huami.watch.hmwatchmanager" } ?: sources.singleOrNull().orEmpty() }, false)
            view.addView(this)
        }
        view.action("Check summaries on this phone") { preview() }
        endpoint = field(view, "Server origin", "https://health.example.org", prefs.origin)
        secret = field(view, "Upload credential", if (prefs.hasToken) "Saved on this phone" else "Server upload token", "")
        secret.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        secret.isSaveEnabled = false
        secret.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        start = field(view, "First date to sync", "YYYY-MM-DD", prefs.first.toString())
        view.action("Choose background and history access") { requestSyncPermissions() }
        view.label("With background access, sync runs about every six hours when connected and the battery is sufficient. Older corrections can be refreshed from the first date.")
        enabled = com.google.android.material.materialswitch.MaterialSwitch(this).also {
            it.text = "Enable synchronization"
            it.minHeight = dp(56)
            view.addView(it)
        }
        sync = view.action("Sync now") { runSync(false) }
        rebuild = view.action("Refresh from first date") { runSync(true) }
        status = view.label(prefs.status)
        enabled.setOnCheckedChangeListener { _, on -> if (!settingSwitch) toggle(on) }
        refresh()
    }

    private fun field(view: LinearLayout, label: String, hint: String, value: String): EditText {
        view.label(label)
        return EditText(this).apply {
            setSingleLine()
            this.hint = hint
            setText(value)
            view.addView(this)
        }
    }

    private fun requestSyncPermissions() {
        val features = client.features
        val requested = mutableSetOf<String>()
        if (features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND) ==
            HealthConnectFeatures.FEATURE_STATUS_AVAILABLE) requested.add(HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND)
        if (features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY) ==
            HealthConnectFeatures.FEATURE_STATUS_AVAILABLE) requested.add(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY)
        if (requested.isEmpty()) status.text = "This Health Connect version supports foreground sync for recent data."
        else permissionRequest.launch(requested)
    }

    private fun toggle(on: Boolean) {
        if (!on) {
            active?.cancel()
            Sync.disable(this)
            status.text = prefs.status
            refresh()
            return
        }
        enabled.isEnabled = false
        lifecycleScope.launch {
            try {
                val first = LocalDate.parse(start.text.toString().trim())
                val grants = client.permissionController.getGrantedPermissions()
                require(categories.any { it.permission in grants }) { "Grant health read access on the source screen first." }
                if (first < LocalDate.now(prefs.zone).minusDays(29) && (first != prefs.first || prefs.next == null)) {
                    require(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY in grants) { "Grant history access for this first date." }
                }
                prefs.enable(endpoint.text.toString().trim(), source.text.toString().trim(), first, secret.text.toString().trim())
                secret.text.clear()
                secret.hint = "Saved on this phone"
                Sync.schedule(this@SyncActivity)
                status.text = prefs.status
            } catch (e: DateTimeParseException) {
                status.text = "Enter the first date as YYYY-MM-DD."
            } catch (e: IllegalArgumentException) {
                status.text = e.message
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                status.text = "Could not save settings. Check read access and try again."
            } finally {
                enabled.isEnabled = true
                refresh()
            }
        }
    }

    private fun refresh() {
        settingSwitch = true
        enabled.isChecked = prefs.enabled
        settingSwitch = false
        listOf(endpoint, secret, source, start).forEach { it.isEnabled = !prefs.enabled }
        sync.isEnabled = prefs.enabled && active?.isActive != true
        rebuild.isEnabled = sync.isEnabled
    }

    private fun preview() {
        val selected = source.text.toString().trim()
        if (selected.isEmpty()) { status.text = "Select a package from the source scan."; return }
        status.text = "Checking recent summary fields on this phone…"
        lifecycleScope.launch {
            try {
                val keys = withContext(Dispatchers.IO) {
                    val today = LocalDate.now(prefs.zone)
                    client.snapshots(selected, prefs.zone, today.minusDays(2), today,
                        client.permissionController.getGrantedPermissions())
                        .flatMap { it.getJSONObject("metrics").keys().asSequence().toList() }.toSortedSet()
                }
                status.text = if (keys.isEmpty()) "No summary fields observed in the last three calendar days."
                    else "Local summary fields from the last three calendar days: " + keys.joinToString(", ")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = Sync.message(e)
            }
        }
    }

    private fun runSync(full: Boolean) {
        if (active?.isActive == true) return
        status.text = "Synchronizing…"
        sync.isEnabled = false
        rebuild.isEnabled = false
        active = lifecycleScope.launch {
            try {
                Sync.run(this@SyncActivity, background = false, rebuild = full)
                status.text = prefs.status
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = Sync.message(e)
            } finally {
                active = null
                refresh()
            }
        }
    }
}
