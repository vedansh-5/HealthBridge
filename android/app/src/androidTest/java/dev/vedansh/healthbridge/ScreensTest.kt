package dev.vedansh.healthbridge

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Binder
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Render the blank form and a fictional report in a detached activity. */
@RunWith(AndroidJUnit4::class)
class ScreensTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val ctx = runner.targetContext

    private fun textViews(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { textViews(view.getChildAt(it)) }
        else -> emptyList()
    }

    @Test fun formSizes() {
        val export = InstrumentationRegistry.getArguments().getString("renderSample") == "true"
        runner.runOnMainSync {
            check(ctx.reportSource == ZEPP || !export)
            render(411, 860, 1f, true, "dark", export)
            render(411, 860, 1f, false, "light", export)
            render(320, 640, 1.3f, true, "large", export)
            render(780, 380, 1f, false, "landscape", export)
            render(680, 900, 1f, false, "wide", export)
        }
    }

    @Test fun syncScreenShowsOnlyTheCurrentConnectionAndAvailableActions() {
        val prefs = SyncSettings(ctx)
        runner.runOnMainSync {
            val component = ComponentName(ctx, SyncActivity::class.java)
            val info = ctx.packageManager.getActivityInfo(component, 0)
            val activity = runner.newActivity(SyncActivity::class.java, ctx, Binder(),
                ctx.applicationContext as Application, Intent().setComponent(component), info,
                "HealthBridge", null, null, null)
            activity.setTheme(info.themeResource)
            try {
                runner.callActivityOnCreate(activity, null)
                runner.callActivityOnStart(activity)
                check(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                val view = activity.findViewById<ViewGroup>(android.R.id.content)
                val labels = textViews(view)
                fun has(label: String) = labels.any { it.text.toString() == label }
                check(has("Sync now") == prefs.enabled)
                check(has("After workouts") == prefs.enabled)
                check(has("Hevy workouts") == (prefs.enabled && prefs.source != HEVY))
                check(has("Enable sync") != prefs.enabled)
                check(has("Verify connection") == (prefs.peer != null))
                check(has("Pair a private server") == (!prefs.enabled && prefs.peer == null))
                if (prefs.peer != null) check(labels.none { it is android.widget.EditText })
                for (width in listOf(320, 411, 680)) {
                    val w = ctx.dp(width)
                    val h = ctx.dp(640)
                    view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, w, h)
                    check(labels.filter { it is android.widget.Button && it.visibility == View.VISIBLE }
                        .all { it.measuredWidth <= w && it.measuredHeight >= ctx.dp(48) })
                }
            } finally {
                runner.callActivityOnStop(activity)
                runner.callActivityOnDestroy(activity)
            }
        }
    }

    private fun render(width: Int, height: Int, scale: Float, dark: Boolean, name: String, export: Boolean) {
        val config = Configuration(ctx.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
            fontScale = scale
            screenWidthDp = width
            screenHeightDp = height
        }
        val context = ctx.createConfigurationContext(config)
        val component = ComponentName(ctx, MainActivity::class.java)
        val info = ctx.packageManager.getActivityInfo(component, 0)
        val activity = runner.newActivity(MainActivity::class.java, context, Binder(),
            ctx.applicationContext as Application, Intent().setComponent(component), info,
            "HealthBridge", null, null, null)
        activity.setTheme(info.themeResource)
        try {
            runner.callActivityOnCreate(activity, null)
            runner.callActivityOnStart(activity)
            assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            val w = context.dp(width)
            val h = context.dp(height)
            fun draw(page: String, expected: String) {
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                repeat(2) {
                    root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    root.layout(0, 0, w, h)
                }
                val labels = textViews(root)
                check(labels.any { it.text == expected })
                check(labels.filter { it.visibility == View.VISIBLE }.none { view ->
                    view.layout?.let { value -> (0 until value.lineCount).any { value.getEllipsisCount(it) > 0 } } ?: false
                })
                if (export) {
                    val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(image)
                    canvas.drawColor(activity.getColor(R.color.page))
                    root.draw(canvas)
                    File(ctx.cacheDir, "$page-$name.png").outputStream().use {
                        image.compress(Bitmap.CompressFormat.PNG, 100, it)
                    }
                    image.recycle()
                }
            }
            draw("form", "Preview report")
            val date = LocalDate.of(2025, 1, 31)
            val request = ReportRequest("example.fixture", ZoneId.of("Asia/Kolkata"),
                DateSpan(date, date), setOf("steps", "distance_m", "active_kcal"))
            val values = JSONObject().put("steps", JSONObject().put("total", 8500))
                .put("distance_m", JSONObject().put("total", 6350))
                .put("active_kcal", JSONObject().put("total", 320))
            val row = JSONObject().put("day", date.toString()).put("captured_at", "2025-02-01T04:30:00Z")
                .put("checked", JSONArray(request.keys)).put("metrics", values)
            (activity as MainActivity).showPreview(Report(request, listOf(row)))
            draw("preview", "Copy for an existing chat")
            check(textViews(activity.findViewById(android.R.id.content))
                .single { it.contentDescription == "Back" }.performClick())
            check(textViews(activity.findViewById(android.R.id.content)).any { it.text == "Preview report" })
        } finally {
            runner.callActivityOnStop(activity)
            runner.callActivityOnDestroy(activity)
        }
    }
}
