package dev.vedansh.healthbridge

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class LinkedReportActivity : ComponentActivity() {
    private val file by lazy { LinkedReport(this) }
    private lateinit var feedback: TextView
    private var pending: RollingScope? = null
    private var busy = false
    private val backgroundRead = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
    private val choose = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val selection = pending
        val uri = result.data?.data
        if (result.resultCode == RESULT_OK && selection != null && uri != null) {
            operate("Linking the new file…") {
                file.link(uri, selection)
                pending = null
                intent.removeExtra(scopeExtra)
                file.refresh(background = false)
            }
        } else render()
    }
    private val grant = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        if (backgroundRead in it) operate("Enabling automatic updates…") { file.setAutomatic(true) }
        else render("Automatic updates are off. You can still refresh by hand.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!file.isLinked) pending = intent.getStringExtra(scopeExtra)?.let(RollingScope::decode)
        render()
    }

    private fun render(message: String? = null) {
        val layout = page()
        layout.topBar("Linked report", back = { finish() })
        val selection = file.scope ?: pending
        if (selection == null) {
            layout.label("Keep one file up to date", 24f)
            layout.label("Preview a report ending today or yesterday. In Report options, choose Link a report file.")
            layout.label("Choose a private location in the Android file picker. If you choose a cloud provider, apps with access to that file can read the report.")
            layout.action("Done", primary = true) { finish() }
            feedback = layout.hint(message.orEmpty())
            return
        }

        val through = if (selection.throughYesterday) "yesterday" else "today"
        val period = if (selection.length == 1) through.replaceFirstChar { it.uppercase() }
            else "Last ${selection.length} days through $through"
        layout.panel().apply {
            label(sourceLabel(selection.source), 20f)
            label(period)
            if (selection.compare) hint("Includes the previous period")
            hint(selection.keys.joinToString { metrics.getValue(it).label })
            hint(selection.zone.id)
        }
        layout.space(12)
        if (!file.isLinked) {
            layout.label("Choose where to save HealthBridge.txt", 20f)
            layout.label("The file contains these measurements in plain text, without your question. Each refresh replaces its contents. Only this file is linked.")
            layout.label("For cloud access, choose a private folder in Google Drive. Anyone with file access can read it. A provider can retain older versions.")
            layout.action("Choose a new file", primary = true, icon = R.drawable.ic_file) {
                try {
                    choose.launch(documentIntent())
                } catch (_: android.content.ActivityNotFoundException) {
                    feedback.text = "A document provider is required to link a file."
                }
            }
            layout.hint("Automatic updates start off.")
        } else {
            layout.label("Updates replace the file you chose. Check the read time in the document before using it.")
            val toggle = MaterialSwitch(this).apply {
                text = "Update every six hours"
                minHeight = dp(56)
                isChecked = file.automatic
                layout.addView(this)
            }
            toggle.setOnCheckedChangeListener { _, on ->
                if (busy) return@setOnCheckedChangeListener
                if (!on) operate("Stopping automatic updates…") { file.setAutomatic(false) }
                else {
                    val client = HealthConnectClient.getOrCreate(this)
                    val feature = HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND
                    if (client.features.getFeatureStatus(feature) != HealthConnectFeatures.FEATURE_STATUS_AVAILABLE) {
                        render("This version of Health Connect supports manual refresh only.")
                    } else {
                        lifecycleScope.launch {
                            try {
                                if (backgroundRead in client.permissionController.getGrantedPermissions()) {
                                    operate("Enabling automatic updates…") { file.setAutomatic(true) }
                                } else grant.launch(setOf(backgroundRead))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                render("Check Health Connect permissions and retry.")
                            }
                        }
                    }
                }
            }
            layout.hint("Android schedules updates when connected and the battery is sufficient. Background read access is needed.")
            layout.action("Refresh now", primary = true) { operate("Refreshing the file…") { file.refresh(false) } }
            layout.action("Unlink file") {
                MaterialAlertDialogBuilder(this).setTitle("Stop updating this file?")
                    .setMessage("The file stays with the provider. Delete it there if you want to remove it.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Unlink") { _, _ -> operate("Unlinking…") { file.unlink() } }.show()
            }
        }
        feedback = layout.hint(message ?: if (file.isLinked) file.status else "")
    }

    private fun operate(message: String, block: suspend () -> Unit) {
        if (busy) return
        busy = true
        feedback.text = message
        lifecycleScope.launch {
            try {
                block()
                render()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                render("This file couldn’t be linked or updated. Choose a provider that supports persistent write access.")
            } finally {
                busy = false
            }
        }
    }

    companion object {
        private const val scopeExtra = "report-scope"

        internal fun open(activity: ComponentActivity, scope: RollingScope? = null) {
            val intent = Intent(activity, LinkedReportActivity::class.java)
            if (scope != null) intent.putExtra(scopeExtra, scope.encode())
            activity.startActivity(intent)
        }
    }
}
