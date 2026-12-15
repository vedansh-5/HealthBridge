package dev.vedansh.healthbridge

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.WindowInsets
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

internal fun Activity.page(): LinearLayout {
    val padding = (20 * resources.displayMetrics.density).toInt()
    val layout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(padding, padding, padding, padding)
    }
    setContentView(ScrollView(this).apply {
        addView(layout)
        setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    })
    return layout
}

internal fun LinearLayout.label(text: String, size: Float = 16f) = TextView(context).also {
    it.text = text
    it.textSize = size
    it.setPadding(0, 10, 0, 10)
    if (size >= 20) it.setTypeface(null, Typeface.BOLD)
    addView(it)
}

internal fun LinearLayout.action(title: String, run: () -> Unit) = Button(context).also {
    it.text = title
    it.isAllCaps = false
    it.setOnClickListener { run() }
    addView(it)
}

class PrivacyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page().apply {
            label("HealthBridge privacy", 24f)
            label("HealthBridge reads the Health Connect categories you select. The source scan runs on your phone. It displays the apps and record types found in the selected period.")
            label("When you enable sync, HealthBridge sends daily summaries and session times from your chosen source to your configured server. Its read credential lets a connected client retrieve those summaries. Turn off sync to stop future uploads. Existing copies on the server and in conversations have their own retention.")
            action("Close") { finish() }
        }
    }
}

class MainActivity : ComponentActivity() {
    private lateinit var client: HealthConnectClient
    private lateinit var layout: LinearLayout
    private lateinit var scan: Button
    private lateinit var result: TextView
    private var sources = arrayListOf<String>()
    private val permissions = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { scanSources() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        layout = page()
        layout.label("HealthBridge", 30f)
        if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
            layout.label("Health Connect is unavailable. Check for updates in Android settings.")
            return
        }
        client = HealthConnectClient.getOrCreate(this)
        layout.label("Sources on this phone", 20f)
        layout.label("Check which apps wrote records in the last 30 calendar days. Only source names and data types appear here.")
        layout.action("Choose read permissions") {
            permissions.launch(categories.map { it.permission }.toSet())
        }
        scan = layout.action("Scan sources") { scanSources() }
        layout.action("Synchronization settings") {
            startActivity(Intent(this, SyncActivity::class.java).putStringArrayListExtra("sources", sources))
        }
        result = layout.label("Ready to scan.")
        layout.action("Privacy") { startActivity(Intent(this, PrivacyActivity::class.java)) }
    }

    private fun scanSources() {
        scan.isEnabled = false
        result.text = "Scanning Health Connect…"
        lifecycleScope.launch {
            try {
                val start = LocalDate.now().minusDays(29).atStartOfDay(ZoneId.systemDefault()).toInstant()
                val inventory = withContext(Dispatchers.IO) { client.inventory(start, Instant.now()) }
                sources = ArrayList(inventory.sources.keys)
                result.text = buildString {
                    inventory.sources.forEach { (source, metrics) ->
                        val name = runCatching {
                            packageManager.getApplicationLabel(packageManager.getApplicationInfo(source, 0)).toString()
                        }.getOrDefault(source)
                        appendLine(if (name == source) source else "$name ($source)")
                        appendLine(metrics.joinToString(", "))
                        if (source in inventory.stagedSleepSources) appendLine("Sleep stages present")
                        appendLine()
                    }
                    if (inventory.sources.isEmpty()) appendLine("No sources observed in this scan.")
                    if (inventory.empty.isNotEmpty()) appendLine("No records in this period: " + inventory.empty.joinToString(", "))
                    if (inventory.denied.isNotEmpty()) appendLine("Permission needed: " + inventory.denied.joinToString(", "))
                    if (inventory.failed.isNotEmpty()) appendLine("Could not read: " + inventory.failed.joinToString(", "))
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
