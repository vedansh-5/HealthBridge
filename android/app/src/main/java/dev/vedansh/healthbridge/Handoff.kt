package dev.vedansh.healthbridge

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.PersistableBundle

internal fun Context.copySensitive(text: String, label: String) {
    val clip = ClipData.newPlainText(label, text)
    clip.description.extras = PersistableBundle().apply {
        putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
    }
    getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

internal fun shareIntent(text: String, target: String = BuildConfig.SHARE_PACKAGE) = Intent(Intent.ACTION_SEND).apply {
    type = "text/plain"
    if (target.isNotBlank()) setPackage(target)
    putExtra(Intent.EXTRA_TEXT, text)
}

internal fun Activity.insertTarget(): String? {
    if (intent.action != Intent.ACTION_PROCESS_TEXT || intent.type != "text/plain") return null
    if (intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)) return null
    val caller = callingPackage ?: return null
    if (BuildConfig.SHARE_PACKAGE.isNotEmpty() && caller != BuildConfig.SHARE_PACKAGE) return null
    return sourceLabel(caller)
}

internal fun Activity.insertText(text: String) {
    check(insertTarget() != null)
    setResult(Activity.RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, text))
    finish()
}

internal fun selectedQuestion(intent: Intent): String {
    if (intent.action != Intent.ACTION_PROCESS_TEXT || intent.type != "text/plain") return ""
    return intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString().orEmpty()
}

internal fun inferTopic(question: String): Topic {
    val text = question.lowercase()
    fun mentions(vararg words: String) = words.any { text.contains(it) }
    return when {
        mentions("recovery", "recovered", "readiness") -> Topic.RECOVERY
        mentions("sleep", "slept", "nap", "deep sleep", "rem stage") -> Topic.SLEEP
        mentions("workout", "gym", "training", "lifting") -> Topic.GYM
        mentions("heart", "hrv", "pulse", "breathing", "oxygen", "vo2", "vo₂") -> Topic.HEART
        mentions("step", "walk", "distance", "calories", "activity") -> Topic.ACTIVITY
        mentions("weight", "body fat", "lean mass", "height") -> Topic.BODY
        else -> Topic.TODAY
    }
}

internal fun inferRange(question: String, topic: Topic, today: java.time.LocalDate): DateSpan {
    val text = question.lowercase()
    val rangeDays = Regex("""\b(?:last|past) (\d{1,2}) days?\b""").find(text)
        ?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..31 }
    val end = if ("yesterday" in text) today.minusDays(1) else today
    val days = when {
        rangeDays != null -> rangeDays
        "today" in text || "last night" in text || "yesterday" in text -> 1
        "week" in text -> 7
        else -> topic.days
    }
    return DateSpan(end.minusDays(days - 1L), end)
}
