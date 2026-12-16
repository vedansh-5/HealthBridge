package dev.vedansh.healthbridge

import androidx.appcompat.app.AlertDialog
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
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.R as Material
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
    private lateinit var source: OptionRow
    private lateinit var topics: OptionRow
    private lateinit var dates: OptionRow
    private lateinit var customize: Button
    private lateinit var question: EditText
    private lateinit var status: TextView
    private lateinit var preview: Button
    private lateinit var syncNow: Button
    private lateinit var hevyReview: LinearLayout
    private lateinit var hevyReviewText: TextView
    private var manualSync: Job? = null
    private lateinit var compare: MaterialSwitch
    private lateinit var comparison: TextView
    private lateinit var periods: MaterialButtonToggleGroup
    private var periodButtons = emptyMap<Int, MaterialButton>()
    private var dateChosen = false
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
        if (::syncNow.isInitialized) {
            syncNow.visibility = if (SyncSettings(this).enabled) View.VISIBLE else View.GONE
            refreshHevyReview()
        }
    }

    override fun onStop() {
        localSession?.cancel()
        super.onStop()
    }

    private fun showForm() {
        val view = page()
        view.topBar(settings = ::showSettings)
        view.space(10)
        view.label("New report", 30f)
        val options = view.panel(padded = false)
        source = options.option("Data source", R.drawable.ic_source, sourceLabel(reportSource)) {
            startActivity(Intent(this, SourcesActivity::class.java))
        }
        options.divider()
        topics = options.option("Report", R.drawable.ic_chart, topic.title) { chooseTopic() }
        customize = options.action("Choose metrics", icon = R.drawable.ic_tune) { chooseMetrics() }
        options.divider()
        dates = options.option("Dates", R.drawable.ic_calendar, "") { chooseDates() }
        periods = MaterialButtonToggleGroup(this).apply {
            isSingleSelection = true
            isSelectionRequired = false
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, WRAP_CONTENT).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
                topMargin = dp(2)
                bottomMargin = dp(10)
            }
            options.addView(this)
        }
        periodButtons = listOf(1, 7, 30).associateWith { days ->
            MaterialButton(this, null, Material.attr.materialButtonOutlinedStyle).apply {
                id = View.generateViewId()
                text = if (days == 1) "Today" else "$days days"
                minHeight = dp(48)
                setPadding(dp(2), dp(6), dp(2), dp(6))
                isAllCaps = false
                periods.addView(this, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                setOnClickListener {
                    val today = LocalDate.now()
                    span = DateSpan(today.minusDays(days - 1L), today)
                    dateChosen = true
                    updateLabels()
                }
            }
        }
        options.divider()
        val toggle = options.row().apply {
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val captions = toggle.column().apply { layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f) }
        captions.label("Compare periods").setPadding(0, 0, 0, 0)
        comparison = captions.hint("").apply { setPadding(0, 0, 0, 0) }
        compare = MaterialSwitch(this).apply {
            isChecked = comparePeriods
            minHeight = dp(48)
            toggle.addView(this, WRAP_CONTENT, WRAP_CONTENT)
        }
        toggle.setOnClickListener { if (compare.isEnabled) compare.toggle() }
        toggle.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        updateLabels()
        view.space(16)
        val questionBox = TextInputLayout(this, null, Material.attr.textInputOutlinedStyle).apply {
            hint = "Add a question (optional)"
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            setBoxCornerRadii(dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat(), dp(14).toFloat())
            view.addView(this)
        }
        question = TextInputEditText(questionBox.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            isSaveEnabled = false
            maxLines = 4
            filters = arrayOf(android.text.InputFilter.LengthFilter(3000))
            setText(draft)
            questionBox.addView(this)
        }
        view.space(6)
        preview = view.action("Preview report", primary = true, icon = R.drawable.ic_preview) { readReport() }
        view.space(6)
        status = view.hint("Review the text before sharing.").apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        syncNow = view.action("Sync now", icon = R.drawable.ic_sync) { syncRecent() }.apply {
            visibility = if (SyncSettings(context).enabled) View.VISIBLE else View.GONE
            isEnabled = manualSync?.isActive != true
        }
        hevyReview = view.panel().apply {
            label("Hevy workout details", 18f)
            hevyReviewText = hint("")
            action("Review Hevy history", icon = R.drawable.ic_calendar) {
                startActivity(Intent(this@MainActivity, HevyImportActivity::class.java))
            }
        }
        refreshHevyReview()
    }

    private fun refreshHevyReview() {
        val notice = SyncSettings(this).hevyNotice
        hevyReview.visibility = if (notice == null) View.GONE else View.VISIBLE
        hevyReviewText.text = notice.orEmpty()
    }

    private fun syncRecent() {
        val settings = SyncSettings(this)
        if (!settings.enabled || manualSync?.isActive == true) return
        syncNow.isEnabled = false
        val names = sourceLabel(settings.source) + if (settings.hevyEnabled) " + Hevy" else ""
        status.text = "Syncing $names…"
        manualSync = lifecycleScope.launch {
            try {
                Sync.run(this@MainActivity, background = false)
                refreshHevyReview()
                if (!previewBack.isEnabled) status.text = settings.status
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!previewBack.isEnabled) status.text = Sync.message(e)
            } finally {
                syncNow.isEnabled = true
            }
        }
    }

    private fun updateLabels() {
        fun describe(value: DateSpan) = if (value.length == 1L) value.first.format(displayDate)
            else "${value.first.format(displayDate)} – ${value.last.format(displayDate)}"
        dates.text = describe(span)
        comparison.text = describe(span.previous())
        compare.contentDescription = "Compare with ${comparison.text}"
        topics.text = topic.title
        topics.icon(when (topic) {
            Topic.SLEEP -> R.drawable.ic_moon
            Topic.ACTIVITY -> R.drawable.ic_walk
            Topic.GYM -> R.drawable.ic_gym
            Topic.CUSTOM -> R.drawable.ic_tune
            else -> R.drawable.ic_chart
        })
        customize.visibility = if (topic == Topic.CUSTOM) View.VISIBLE else View.GONE
        customize.text = "${selected.size} metrics selected"
        val id = periodButtons[span.length.toInt()]?.id
        if (span.last == LocalDate.now() && id != null) periods.check(id) else periods.clearChecked()
    }

    private fun chooseTopic() {
        val entries = Topic.entries
        MaterialAlertDialogBuilder(this).setTitle("Report")
            .setItems(entries.map { it.title }.toTypedArray()) { _, index ->
                val next = entries[index]
                if (next == Topic.CUSTOM) {
                    chooseMetrics()
                } else {
                    topic = next
                    selected = next.keys
                    if (!dateChosen) span = inferRange(question.text.toString(), topic, LocalDate.now())
                    updateLabels()
                }
            }.show()
    }

    private fun chooseMetrics() {
        val available = metrics.values.toList()
        val checked = BooleanArray(available.size) { available[it].key in selected }
        MaterialAlertDialogBuilder(this).setTitle("Include in report")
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
        MaterialAlertDialogBuilder(this).setTitle("Dates")
            .setItems((choices.keys + "Custom dates").toTypedArray()) { _, index ->
                if (index == choices.size) customDates()
                else {
                    span = choices.values.elementAt(index)
                    dateChosen = true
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
                dateChosen = true
                updateLabels()
            }
        }
    }

    private fun showSettings() {
        val actions = linkedMapOf<String, () -> Unit>(
            "Sources and permissions" to { startActivity(Intent(this, SourcesActivity::class.java)) },
            "Add Quick Settings tile" to { addTile() },
            "Linked report" to { LinkedReportActivity.open(this) },
            "Optional server sync" to {
                startActivity(Intent(this, SyncActivity::class.java)
                    .putStringArrayListExtra("sources", arrayListOf(reportSource)))
            },
            "Privacy" to { startActivity(Intent(this, PrivacyActivity::class.java)) },
        )
        MaterialAlertDialogBuilder(this).setTitle("Settings").setItems(actions.keys.toTypedArray()) { _, i ->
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
        val buttons = listOf(topics, customize, dates, source, question, compare) + periodButtons.values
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
                MaterialAlertDialogBuilder(this@MainActivity).setTitle("Read earlier records?")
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

    internal fun showPreview(report: Report) {
        val text = listOf(draft, report.text()).filter { it.isNotBlank() }.joinToString("\n\n")
        val view = page()
        previewBack.isEnabled = true
        view.topBar("Review report", back = { previewBack.handleOnBackPressed() }, more = { reportOptions(report) })
        view.hint("Check the text below before sharing it.")
        val target = BuildConfig.SHARE_PACKAGE
        val caller = insertTarget()
        if (caller != null) {
            view.action("Insert into $caller", primary = true) { insertText(text) }
        } else {
            view.action("Copy for an existing chat", primary = true, icon = R.drawable.ic_copy) {
                copySensitive(text, "Health report")
                toast("Report copied. Paste it into your chat.")
                if (this is ReportActivity) finish()
            }
            val label = if (target.isEmpty()) "Share report" else "Open in ${sourceLabel(target)}"
            view.action(label, icon = R.drawable.ic_share) {
                val send = shareIntent(text)
                try {
                    startActivity(if (target.isEmpty()) Intent.createChooser(send, "Share report") else send)
                } catch (_: ActivityNotFoundException) {
                    toast("The selected app is unavailable. Copy the report to paste it in an existing chat.")
                }
            }
        }
        view.panel().label(formatPreview(text)).setLineSpacing(dp(4).toFloat(), 1f)
        view.action("Edit selection", icon = R.drawable.ic_edit) { previewBack.handleOnBackPressed() }
    }

    private fun reportOptions(report: Report) {
        val linked = LinkedReport(this).isLinked
        val actions = linkedMapOf<String, () -> Unit>(
            "Edit selection" to { previewBack.handleOnBackPressed() },
            (if (linked) "Manage linked report" else "Link a report file") to {
                try {
                    LinkedReportActivity.open(this, if (linked) null else RollingScope.from(report))
                } catch (_: IllegalArgumentException) {
                    toast("Choose a report ending today or yesterday for a rolling file.")
                }
            },
            "Local MCP access" to { confirmSession(report) },
        )
        MaterialAlertDialogBuilder(this).setTitle("Report options")
            .setItems(actions.keys.toTypedArray()) { _, index -> actions.values.elementAt(index).invoke() }
            .show()
    }

    private fun confirmSession(report: Report) {
        MaterialAlertDialogBuilder(this).setTitle("Start a local session?")
            .setMessage("A client on this phone with the session token can read the report and its precise values and session times. Your question stays private. Access ends when HealthBridge leaves the screen or after ten minutes.")
            .setPositiveButton("Start") { _, _ -> openSession(report) }
            .setNegativeButton("Cancel", null).show()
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
                dialog = MaterialAlertDialogBuilder(this@MainActivity).setTitle("Local MCP is active")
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
