package dev.vedansh.healthbridge

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.service.quicksettings.TileService
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

internal fun Context.dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()

internal var Context.reportSource: String
    get() = getSharedPreferences("reports", Context.MODE_PRIVATE).getString("source", ZEPP) ?: ZEPP
    set(value) { getSharedPreferences("reports", Context.MODE_PRIVATE).edit().putString("source", value).apply() }

internal fun Context.sourceLabel(source: String): String = when {
    source == ZEPP -> "Zepp"
    source.startsWith("com.android.healthconnect.phone.") -> "This phone"
    else -> runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(source, 0)).toString()
    }.getOrDefault(source)
}

internal fun Activity.page(): LinearLayout {
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    window.setHideOverlayWindows(true)
    val padding = dp(20)
    val layout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(padding, padding, padding, padding)
    }
    setContentView(ScrollView(this).apply {
        isFillViewport = true
        addView(layout)
        setOnApplyWindowInsetsListener { v, insets ->
            val mask = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
            val bars = insets.getInsets(mask)
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    })
    return layout
}

internal fun LinearLayout.column() = LinearLayout(context).also {
    it.orientation = LinearLayout.VERTICAL
    addView(it, MATCH_PARENT, WRAP_CONTENT)
}

internal fun LinearLayout.panel() = column().apply {
    (layoutParams as LinearLayout.LayoutParams).apply { topMargin = context.dp(12) }
    val padding = context.dp(16)
    setPadding(padding, padding, padding, padding)
    background = GradientDrawable().also {
        it.setColor(context.getColor(R.color.card))
        it.cornerRadius = context.dp(18).toFloat()
    }
}

internal fun LinearLayout.label(text: String, size: Float = 16f) = TextView(context).also {
    it.text = text
    it.textSize = size
    it.setTextColor(context.getColor(R.color.ink))
    it.setPadding(0, context.dp(4), 0, context.dp(4))
    it.setLineSpacing(context.dp(2).toFloat(), 1f)
    if (size >= 20) it.setTypeface(null, Typeface.BOLD)
    addView(it, MATCH_PARENT, WRAP_CONTENT)
}

internal fun LinearLayout.hint(text: String) = label(text, 14f).apply {
    setTextColor(context.getColor(R.color.muted))
}

internal fun LinearLayout.action(title: String, primary: Boolean = false, run: () -> Unit) = Button(context).also {
    it.text = title
    it.isAllCaps = false
    it.gravity = Gravity.CENTER
    it.textSize = 16f
    it.minHeight = context.dp(50)
    it.setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
    val fill = GradientDrawable().apply {
        setColor(context.getColor(if (primary) R.color.accent else R.color.tint))
        cornerRadius = context.dp(14).toFloat()
    }
    it.background = RippleDrawable(ColorStateList.valueOf(0x22000000), fill, null)
    it.stateListAnimator = null
    it.setTextColor(context.getColor(if (primary) R.color.on_accent else R.color.accent))
    it.filterTouchesWhenObscured = true
    it.setOnClickListener { run() }
    addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(9) })
}

class PrivacyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page().apply {
            label("Privacy", 28f)
            label("On the phone", 20f)
            label("HealthBridge reads only the Health Connect categories you grant. Reports are built in memory for one source. The selected source is saved on this phone. You can revoke read access in Android settings.")
            label("Sharing a report", 20f)
            label("Review the exact text first. Insert returns it to the app where you selected text. Share opens the chosen app. Copy uses the system clipboard and marks the clip as sensitive. A recipient can store the text it receives.")
            label("Optional server sync", 20f)
            label("Turning on sync sends daily totals, sample summaries, and sleep and workout times to your configured server. It can keep those copies after you turn sync off. Each connected client with read access can retrieve them.")
            action("Done") { finish() }
        }
    }
}

class ReportTile : TileService() {
    override fun onClick() {
        super.onClick()
        val intent = Intent(this, ReportActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        if (isLocked) unlockAndRun { startActivityAndCollapse(pending) }
        else startActivityAndCollapse(pending)
    }
}
