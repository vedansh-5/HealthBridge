package dev.vedansh.healthbridge

import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun LinearLayout.connectionField(title: String, initial: String = "", password: Boolean = false): EditText {
    space(10)
    val box = TextInputLayout(context).also {
        it.hint = title
        it.boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        val r = context.dp(12).toFloat()
        it.setBoxCornerRadii(r, r, r, r)
        addView(it)
    }
    return TextInputEditText(box.context).apply {
        setSingleLine()
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        inputType = InputType.TYPE_CLASS_TEXT or (if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD
            else InputType.TYPE_TEXT_VARIATION_URI)
        setText(initial)
        box.addView(this)
    }
}

class PairingActivity : ComponentActivity() {
    private lateinit var status: TextView
    private lateinit var host: EditText
    private lateinit var pin: EditText
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = SyncSettings(this)
        if (prefs.enabled || prefs.peer != null) {
            finish()
            return
        }
        val page = page()
        page.topBar("Pair a server", back = { finish() })
        page.panel().apply {
            label("1. Authorize this phone", 20f)
            hint("Install the public key for the upload-only account on your server. The signing key stays on this device.")
            action("Copy phone public key", icon = R.drawable.ic_copy) {
                perform("Preparing key…") {
                    val key = withContext(Dispatchers.IO) { PhoneKey.load(create = true).publicLine }
                    copySensitive(key, "Phone public key")
                    status.text = "Public key copied."
                }
            }
        }
        page.panel().apply {
            label("2. Verify your server", 20f)
            hint("Get the ECDSA fingerprint from a trusted server console. HealthBridge connects on SSH port 22.")
            host = connectionField("Hostname or IPv4 address")
            pin = connectionField("SHA256 fingerprint")
            action("Verify and pair", primary = true, icon = R.drawable.ic_lock) {
                perform("Checking the server…") {
                    val server = SshPeer(host.text.toString().trim(), pin.text.toString().trim())
                    withContext(Dispatchers.IO) { PhoneKey.load(create = true) }
                    PrivateUpload.connect(server) { it.checkConnection() }
                    prefs.pair(server)
                    setResult(RESULT_OK)
                    finish()
                }
            }
        }
        status = page.label("Verification uses a fictional day and keeps sync off.").apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        if (prefs.hasToken) page.hint("Pairing replaces the saved HTTPS credential on this device.")
    }

    private fun perform(message: String, task: suspend () -> Unit) {
        if (busy) return
        busy = true
        status.text = message
        host.isEnabled = false
        pin.isEnabled = false
        lifecycleScope.launch {
            try {
                task()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                status.text = e.message
            } catch (e: Exception) {
                status.text = Sync.message(e)
            } finally {
                host.isEnabled = true
                pin.isEnabled = true
                busy = false
            }
        }
    }
}
