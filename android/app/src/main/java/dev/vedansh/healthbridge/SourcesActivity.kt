package dev.vedansh.healthbridge

import android.os.Bundle
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SourcesActivity : ComponentActivity() {
    private lateinit var client: HealthConnectClient
    private lateinit var layout: LinearLayout
    private lateinit var scan: Button
    private lateinit var result: TextView
    private lateinit var choices: LinearLayout
    private val permissions = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { scanSources() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        layout = page()
        layout.topBar("Health Connect", back = { finish() })
        if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
            layout.label("Health Connect is unavailable. Check for updates in Android settings.")
            return
        }
        client = HealthConnectClient.getOrCreate(this)
        layout.label("Choose a source for local reports. Each scan covers the last 30 calendar days.")
        layout.action("Choose read permissions") {
            permissions.launch(categories.map { it.permission }.toSet())
        }
        scan = layout.action("Scan sources") { scanSources() }
        choices = layout.column()
        result = layout.label("Ready to scan.")
        layout.action("Done") { finish() }
        scanSources()
    }

    private fun scanSources() {
        scan.isEnabled = false
        choices.removeAllViews()
        result.text = "Scanning Health Connect…"
        lifecycleScope.launch {
            try {
                val start = LocalDate.now().minusDays(29).atStartOfDay(ZoneId.systemDefault()).toInstant()
                val inventory = withContext(Dispatchers.IO) { client.inventory(start, Instant.now()) }
                inventory.sources.forEach { (source, metrics) ->
                    val name = sourceLabel(source)
                    choices.panel().apply {
                        label(name, 20f)
                        if (name != source) hint(source)
                        label(metrics.joinToString(", "))
                        if (source in inventory.stagedSleepSources) label("Sleep stages present")
                        action(if (source == reportSource) "Selected" else "Use for reports") {
                            reportSource = source
                            finish()
                        }.isEnabled = source != reportSource
                    }
                }
                result.text = buildString {
                    if (inventory.sources.isEmpty()) appendLine("No sources observed in this scan.")
                    if (inventory.empty.isNotEmpty()) appendLine("No records this period\n" + inventory.empty.joinToString(", "))
                    if (inventory.denied.isNotEmpty()) appendLine("Read access needed\n" + inventory.denied.joinToString(", "))
                    if (inventory.failed.isNotEmpty()) appendLine("Read failed\n" + inventory.failed.joinToString(", "))
                }.trim()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                result.text = "Scan interrupted. Check Health Connect access and try again."
            } finally {
                scan.isEnabled = true
            }
        }
    }
}
