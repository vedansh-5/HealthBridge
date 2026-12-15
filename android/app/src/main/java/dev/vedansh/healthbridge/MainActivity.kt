package dev.vedansh.healthbridge

import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.StatusBarManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.lifecycle.lifecycleScope
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val displayDate = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH)

open class MainActivity : ComponentActivity() {
    private lateinit var client: HealthConnectClient
    private lateinit var source: Button
    private lateinit var topics: Button
    private lateinit var dates: Button
    private lateinit var customize: Button
    private lateinit var question: EditText
    private lateinit var status: TextView
    private lateinit var preview: Button
    private lateinit var compare: CheckBox
    private lateinit var topic: Topic
    private lateinit var span: DateSpan
    private var selected = emptySet<String>()
    private var draft = ""
    private var comparePeriods = false
    private var localSession: Job? = null
    private val previewBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            isEnabled = false
            showForm()
        }
    }
    private val permissions = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        if (it.isEmpty()) status.text = "Choose read access to use these dates and metrics."
        else readReport()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
            page().label("Health Connect is unavailable. Check for an Android system update.")
            return
        }
        client = HealthConnectClient.getOrCreate(this)
        onBackPressedDispatcher.addCallback(this, previewBack)
        draft = selectedQuestion(intent)
        topic = inferTopic(draft)
        selected = topic.keys
        span = inferRange(draft, topic, LocalDate.now())
        showForm()
    }

    override fun onResume() {
        super.onResume()
        if (::source.isInitialized && !previewBack.isEnabled) source.text = sourceLabel(reportSource)
    }

    override fun onStop() {
        localSession?.cancel()
        super.onStop()
    }

    private fun showForm() {
        val view = page()
        view.label("HealthBridge", 30f)
        view.hint("Read a report from Health Connect on this phone.")
        val options = view.panel()
        options.label("Source")
        source = options.action(sourceLabel(reportSource)) {
            startActivity(Intent(this, SourcesActivity::class.java))
        }
        options.label("Report")
        topics = options.action(topic.title) { chooseTopic() }
        customize = options.action("Choose metrics") { chooseMetrics() }
        options.label("Dates")
        dates = options.action("") { chooseDates() }
        compare = CheckBox(this).apply {
            text = "Compare with the previous period"
            isChecked = comparePeriods
            minHeight = dp(48)
            options.addView(this)
        }
        updateLabels()
        question = EditText(this).apply {
            hint = "Add a question (optional)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
            maxLines = 4
            setText(draft)
            view.addView(this)
        }
        preview = view.action("Preview report", primary = true) { readReport() }
        status = view.hint("Only the selected data will appear in the preview.")
        view.action("Settings") { showSettings() }
    }

    private fun updateLabels() {
        dates.text = if (span.length == 1L) span.first.format(displayDate)
            else "${span.first.format(displayDate)} – ${span.last.format(displayDate)}"
        topics.text = topic.title
        customize.visibility = if (topic == Topic.CUSTOM) View.VISIBLE else View.GONE
        customize.text = "${selected.size} metrics selected"
    }

    private fun chooseTopic() {
        val entries = Topic.entries
        AlertDialog.Builder(this).setTitle("Report")
            .setItems(entries.map { it.title }.toTypedArray()) { _, index ->
                val next = entries[index]
                if (next == Topic.CUSTOM) {
                    chooseMetrics()
                } else {
                    topic = next
                    selected = next.keys
                    span = inferRange(question.text.toString(), topic, LocalDate.now())
                    updateLabels()
                }
            }.show()
    }

    private fun chooseMetrics() {
        val available = metrics.values.toList()
        val checked = BooleanArray(available.size) { available[it].key in selected }
        AlertDialog.Builder(this).setTitle("Include in report")
            .setMultiChoiceItems(available.map { it.label }.toTypedArray(), checked) { _, index, on ->
                checked[index] = on
            }.setPositiveButton("Apply") { _, _ ->
                val chosen = available.filterIndexed { i, _ -> checked[i] }.mapTo(linkedSetOf()) { it.key }
                if (chosen.isNotEmpty()) {
                    topic = Topic.CUSTOM
                    selected = chosen
                    updateLabels()
                } else {
                    status.text = "Choose at least one metric."
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun chooseDates() {
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        val choices = linkedMapOf(
            "Today" to DateSpan(today, today),
            "Yesterday" to DateSpan(yesterday, yesterday),
            "Last 7 days" to DateSpan(today.minusDays(6), today),
            "Last 7 full days" to DateSpan(today.minusDays(7), yesterday),
            "Last 30 days" to DateSpan(today.minusDays(29), today),
        )
        AlertDialog.Builder(this).setTitle("Dates")
            .setItems((choices.keys + "Custom dates").toTypedArray()) { _, index ->
                if (index == choices.size) customDates()
                else {
                    span = choices.values.elementAt(index)
                    updateLabels()
                }
            }.show()
    }

    private fun customDates() {
        val today = LocalDate.now()
        fun pick(title: String, initial: LocalDate, min: LocalDate?, max: LocalDate, done: (LocalDate) -> Unit) {
            val zone = ZoneId.systemDefault()
            val dialog = DatePickerDialog(this, { _, y, m, d -> done(LocalDate.of(y, m + 1, d)) },
                initial.year, initial.monthValue - 1, initial.dayOfMonth)
            dialog.setTitle(title)
            dialog.datePicker.maxDate = max.atStartOfDay(zone).toInstant().toEpochMilli()
            if (min != null) dialog.datePicker.minDate = min.atStartOfDay(zone).toInstant().toEpochMilli()
            dialog.show()
        }
        pick("First day", span.first, null, today) { start ->
            val limit = minOf(today, start.plusDays(30))
            pick("Last day", span.last.coerceIn(start, limit), start, limit) { end ->
                span = DateSpan(start, end)
                updateLabels()
            }
        }
    }

    private fun showSettings() {
        val actions = linkedMapOf<String, () -> Unit>(
            "Sources and permissions" to { startActivity(Intent(this, SourcesActivity::class.java)) },
            "Add Quick Settings tile" to { addTile() },
            "Optional server sync" to {
                startActivity(Intent(this, SyncActivity::class.java)
                    .putStringArrayListExtra("sources", arrayListOf(reportSource)))
            },
            "Privacy" to { startActivity(Intent(this, PrivacyActivity::class.java)) },
        )
        AlertDialog.Builder(this).setTitle("Settings").setItems(actions.keys.toTypedArray()) { _, i ->
            actions.values.elementAt(i).invoke()
        }.show()
    }

    private fun addTile() {
        getSystemService(StatusBarManager::class.java).requestAddTileService(
            ComponentName(this, ReportTile::class.java), getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.bridge), mainExecutor,
        ) { result ->
            status.text = when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "HealthBridge added to Quick Settings."
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "The tile is already in Quick Settings."
                else -> "You can also add the tile by editing Quick Settings."
            }
        }
    }

    private fun readReport() {
        if (!preview.isEnabled) return
        preview.isEnabled = false
        status.text = "Reading Health Connect…"
        draft = question.text.toString()
        comparePeriods = compare.isChecked
        val req = ReportRequest(reportSource, ZoneId.systemDefault(), span, selected, comparePeriods)
        val buttons = listOf(topics, customize, dates, source, question, compare)
        buttons.forEach { it.isEnabled = false }
        lifecycleScope.launch {
            try {
                val grants = client.permissionController.getGrantedPermissions()
                if (categories.none { it.permission in grants }) {
                    permissions.launch(categories.mapTo(mutableSetOf()) { it.permission })
                    return@launch
                }
                val report = withContext(Dispatchers.IO) { client.report(req) }
                if (report.observed.isEmpty()) {
                    status.text = "No matching observations. Check the dates, source and read permissions."
                } else {
                    showPreview(report)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: NeedsHistory) {
                AlertDialog.Builder(this@MainActivity).setTitle("Read earlier records?")
                    .setMessage("This report includes older dates. Android can grant access to your Health Connect history.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Choose access") { _, _ ->
                        permissions.launch(setOf(HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY))
                    }.show()
            } catch (_: IllegalArgumentException) {
                status.text = "Check the selected metrics and read permissions in Sources."
            } catch (_: Exception) {
                status.text = "The read was interrupted. Check Health Connect access and retry."
            } finally {
                preview.isEnabled = true
                buttons.forEach { it.isEnabled = true }
            }
        }
    }

    private fun showPreview(report: Report) {
        val text = listOf(draft, report.text()).filter { it.isNotBlank() }.joinToString("\n\n")
        val view = page()
        previewBack.isEnabled = true
        view.label("Review report", 28f)
        view.hint("This is the exact text that will be shared.")
        val target = BuildConfig.SHARE_PACKAGE
        val caller = insertTarget()
        if (caller != null) {
            view.action("Insert into $caller", primary = true) { insertText(text) }
        } else {
            val label = if (target.isEmpty()) "Share report" else "Open in ${sourceLabel(target)}"
            view.action(label, primary = true) {
                val send = shareIntent(text)
                try {
                    startActivity(if (target.isEmpty()) Intent.createChooser(send, "Share report") else send)
                } catch (_: ActivityNotFoundException) {
                    toast("The selected app is unavailable. Copy the report to paste it in an existing chat.")
                }
            }
        }
        view.action("Copy for an existing chat") {
            copySensitive(text, "Health report")
            toast("Report copied. Paste it into your chat.")
            if (this is ReportActivity) finish()
        }
        view.action("Edit selection") { previewBack.handleOnBackPressed() }
        view.panel().label(text)
        view.action("Local MCP access") {
            AlertDialog.Builder(this).setTitle("Start a local session?")
                .setMessage("A client on this phone with the session token can read the report and its precise values and session times. Your question stays private. Access ends when HealthBridge leaves the screen or after ten minutes.")
                .setPositiveButton("Start") { _, _ -> openSession(report) }
                .setNegativeButton("Cancel", null).show()
        }
    }

    private fun openSession(report: Report) {
        if (localSession?.isActive == true) return
        localSession = lifecycleScope.launch {
            var session: PhoneMcp? = null
            var dialog: AlertDialog? = null
            try {
                val local = withContext(Dispatchers.IO) { PhoneMcp(report) }
                session = local
                val url = local.start()
                val details = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(22), dp(12), dp(22), dp(14))
                    hint("Streamable HTTP · 10 minutes")
                    label(url)
                    action("Copy server URL") { copySensitive(url, "Server URL") }
                    action("Copy bearer token") { copySensitive(local.token, "Session token") }
                    hint("Keep this screen visible. Use split screen to connect another app.")
                }
                dialog = AlertDialog.Builder(this@MainActivity).setTitle("Local MCP is active")
                    .setView(details).setPositiveButton("Stop", null)
                    .setOnDismissListener { localSession?.cancel() }.create()
                dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                dialog.show()
                delay(10 * 60 * 1000L)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast("Local session unavailable. Try again.")
            } finally {
                dialog?.setOnDismissListener(null)
                dialog?.dismiss()
                session?.stop()
            }
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}

class ReportActivity : MainActivity()
