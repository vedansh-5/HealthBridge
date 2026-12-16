package dev.vedansh.healthbridge

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.service.quicksettings.TileService
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.R as Material

internal fun Context.dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()

internal fun formatPreview(text: String): SpannableString {
    val result = SpannableString(text)
    val titles = Regex("""(?m)^(?:\d{4}-\d\d-\d\d(?: to \d{4}-\d\d-\d\d)?|Previous period|.+ via Health Connect)(?= ·|$)""")
    for (match in titles.findAll(text)) {
        result.setSpan(StyleSpan(Typeface.BOLD), match.range.first, match.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    return result
}

internal var Context.reportSource: String
    get() = getSharedPreferences("reports", Context.MODE_PRIVATE).getString("source", ZEPP) ?: ZEPP
    set(value) { getSharedPreferences("reports", Context.MODE_PRIVATE).edit().putString("source", value).apply() }

internal fun Context.sourceLabel(source: String): String =
    reportSourceName(source).takeUnless { it == source } ?: runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(source, 0)).toString()
    }.getOrDefault(source)

internal fun Activity.page(): LinearLayout {
    window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    window.setHideOverlayWindows(true)
    val padding = dp(20)
    val layout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(padding, dp(8), padding, dp(28))
    }
    val scroller = object : ScrollView(this) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
            val gap = maxOf(padding, (width - dp(560)) / 2)
            if (layout.paddingLeft != gap) layout.setPadding(gap, layout.paddingTop, gap, layout.paddingBottom)
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }.apply {
        isFillViewport = true
        addView(layout)
        setOnApplyWindowInsetsListener { v, insets ->
            val mask = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
            val bars = insets.getInsets(mask)
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }
    setContentView(scroller)
    return layout
}

internal fun LinearLayout.column() = LinearLayout(context).also {
    it.orientation = LinearLayout.VERTICAL
    addView(it, MATCH_PARENT, WRAP_CONTENT)
}

internal fun LinearLayout.row() = column().apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
}

internal fun LinearLayout.space(height: Int) = addView(View(context), MATCH_PARENT, context.dp(height))

internal fun LinearLayout.panel(padded: Boolean = true) = column().apply {
    (layoutParams as LinearLayout.LayoutParams).apply { topMargin = context.dp(12) }
    val pad = if (padded) context.dp(16) else 0
    setPadding(pad, pad, pad, pad)
    background = GradientDrawable().also {
        it.setColor(context.getColor(R.color.card))
        it.cornerRadius = context.dp(16).toFloat()
    }
    clipToOutline = true
}

internal fun LinearLayout.label(text: CharSequence, size: Float = 16f) = TextView(context).also {
    it.text = text
    it.textSize = size
    it.setTextColor(context.getColor(R.color.ink))
    it.setPadding(0, context.dp(4), 0, context.dp(4))
    it.setLineSpacing(context.dp(2).toFloat(), 1f)
    if (size >= 20) {
        it.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        it.isAccessibilityHeading = true
    }
    addView(it, MATCH_PARENT, WRAP_CONTENT)
}

internal fun LinearLayout.hint(text: CharSequence) = label(text, 14f).apply {
    setTextColor(context.getColor(R.color.muted))
}

internal fun LinearLayout.action(title: String, primary: Boolean = false, icon: Int = 0, run: () -> Unit) =
    MaterialButton(context, null, if (primary) Material.attr.materialButtonStyle else Material.attr.materialButtonTonalStyle).also {
        it.text = title
        it.isAllCaps = false
        it.textSize = 16f
        it.minHeight = context.dp(if (primary) 60 else 56)
        it.insetTop = 0
        it.insetBottom = 0
        it.filterTouchesWhenObscured = true
        if (icon != 0) {
            it.setIconResource(icon)
            it.iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        }
        it.setOnClickListener { run() }
        addView(it, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = context.dp(10) })
    }

private fun LinearLayout.iconButton(name: String, icon: Int, click: () -> Unit) {
    val button = MaterialButton(context, null, Material.attr.materialIconButtonStyle).apply {
        contentDescription = name
        setIconResource(icon)
        iconSize = context.dp(24)
        iconTint = ColorStateList.valueOf(context.getColor(R.color.ink))
        filterTouchesWhenObscured = true
        iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        iconPadding = 0
        setOnClickListener { click() }
    }
    addView(button, context.dp(48), context.dp(48))
}

internal fun LinearLayout.topBar(
    title: String = "HealthBridge",
    back: (() -> Unit)? = null,
    settings: (() -> Unit)? = null,
    more: (() -> Unit)? = null,
) {
    row().apply {
        minimumHeight = context.dp(56)
        if (back != null) {
            iconButton("Back", R.drawable.ic_back, back)
        } else {
            val logo = ImageView(context).apply {
                setImageResource(R.drawable.bridge)
                imageTintList = ColorStateList.valueOf(context.getColor(R.color.accent))
            }
            addView(logo, context.dp(36), context.dp(36))
        }
        label(title, 20f).apply {
            layoutParams = LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)
            setPaddingRelative(context.dp(10), 0, context.dp(4), 0)
        }
        if (settings != null) iconButton("Settings", R.drawable.ic_settings, settings)
        if (more != null) iconButton("Report options", R.drawable.ic_more, more)
    }
}

internal fun LinearLayout.divider() {
    addView(View(context).apply { setBackgroundColor(context.getColor(R.color.line)) },
        LinearLayout.LayoutParams(MATCH_PARENT, 1).apply {
            marginStart = context.dp(58)
            marginEnd = context.dp(16)
        })
}

internal class OptionRow(context: Context) : LinearLayout(context) {
    private lateinit var title: String
    private lateinit var symbol: ImageView
    private lateinit var value: TextView
    var text: CharSequence
        get() = value.text
        set(newValue) {
            value.text = newValue
            contentDescription = "$title, $newValue"
        }

    fun icon(id: Int) = symbol.setImageResource(id)

    fun bind(label: String, icon: Int, click: () -> Unit) {
        title = label
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(74)
        setPaddingRelative(context.dp(16), context.dp(10), context.dp(16), context.dp(10))
        filterTouchesWhenObscured = true
        isFocusable = true
        setOnClickListener { click() }
        val attr = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, attr, true)
        setBackgroundResource(attr.resourceId)
        fun symbol(id: Int, color: Int) = ImageView(context).apply {
            setImageResource(id)
            imageTintList = ColorStateList.valueOf(context.getColor(color))
        }
        this.symbol = symbol(icon, R.color.accent)
        addView(this.symbol, context.dp(24), context.dp(24))
        val labels = column().apply {
            layoutParams = LayoutParams(0, WRAP_CONTENT, 1f)
            setPaddingRelative(context.dp(18), 0, context.dp(8), 0)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            hint(title).setPadding(0, 0, 0, 0)
        }
        value = labels.label("", 18f).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(0, context.dp(1), 0, 0)
        }
        addView(symbol(R.drawable.ic_right, R.color.muted), context.dp(20), context.dp(20))
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.55f
    }
}

internal fun LinearLayout.option(label: String, icon: Int, value: String, onClick: () -> Unit) =
    OptionRow(context).also {
        it.bind(label, icon, onClick)
        it.text = value
        addView(it, MATCH_PARENT, WRAP_CONTENT)
    }

class PrivacyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page().apply {
            topBar("Privacy", back = { finish() })
            label("On the phone", 20f)
            label("HealthBridge reads only the Health Connect categories you grant. Reports are built in memory for one source. The selected source is saved on this phone. You can revoke read access in Android settings.")
            label("Sharing a report", 20f)
            label("Review the exact text first. Insert returns it to the app where you selected text. Share opens the chosen app. Copy uses the system clipboard and marks the clip as sensitive. A recipient can store the text it receives.")
            label("Local MCP", 20f)
            label("Access requires a temporary token. It ends when you stop the session, leave the screen or reach ten minutes. Only the chosen report is available.")
            label("Linked report", 20f)
            label("Linking a file writes selected measurements to that location as plain text. A cloud provider can retain and sync it. You can turn off updates and unlink the file separately from server sync.")
            label("Optional server sync", 20f)
            label("The separate Hevy switch includes workout times, exercises, reps, loads, set indexes, effort, laps and matching calorie intervals where available. The phone keeps an encrypted index of workout times and available fields for in-app notices. Turn off Hevy sync to clear this index.")
            label("Your server receives daily totals, sample summaries and session times. Workout detail adds timed readings, lap distances, segments and recovery. All heart rate includes readings outside workouts. Sync never sends routes, titles or notes. Turning sync off stops future uploads. Existing copies can still be read by connected clients.")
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
