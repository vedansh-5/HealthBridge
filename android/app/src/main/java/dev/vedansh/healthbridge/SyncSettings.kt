package dev.vedansh.healthbridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal fun uploadAddress(origin: String): String {
    val url = requireNotNull(origin.toHttpUrlOrNull()) { "Enter a valid HTTPS server origin." }
    require(url.isHttps || (BuildConfig.DEBUG && url.scheme == "http" && url.host == "127.0.0.1")) {
        "Use HTTPS for the server connection."
    }
    require(url.encodedPath == "/" && url.query == null && url.fragment == null && url.username.isEmpty() && url.password.isEmpty()) {
        "Enter just the server origin, such as https://health.example.org."
    }
    return url.newBuilder().addPathSegments("v1/days").build().toString()
}

private object TokenVault {
    private const val alias = "healthbridge-upload"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    fun seal(token: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(token.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    fun open(value: String): String {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        return cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8)
    }
}

internal class SyncSettings(context: Context) {
    private val prefs = context.getSharedPreferences("sync", Context.MODE_PRIVATE)
    val enabled get() = prefs.getBoolean("enabled", false)
    val version get() = prefs.getString("version", "")!!
    val origin get() = prefs.getString("origin", "")!!
    val source get() = prefs.getString("source", "")!!
    val zone: ZoneId get() = ZoneId.of(prefs.getString("zone", ZoneId.systemDefault().id))
    val first: LocalDate get() = LocalDate.parse(prefs.getString("first", LocalDate.now(zone).minusDays(29).toString()))
    val next: LocalDate? get() = prefs.getString("next", null)?.let(LocalDate::parse)
    val status get() = prefs.getString("status", "Ready.")!!
    val hasToken get() = prefs.contains("token")
    val workoutToken get() = prefs.getString("workout_token", null)
    val afterWorkouts get() = workoutToken != null
    val hevyEnabled get() = enabled && source != HEVY && prefs.getBoolean("hevy", false)
    val hevyStatus get() = prefs.getString("hevy_status", null)
    val canImportHevy get() = enabled && (source == HEVY || hevyEnabled)
    val lastHevyImport get() = prefs.getString("hevy_imported", null)
    val hevyNotice get() = if (canImportHevy) prefs.getString("hevy_notice", null)?.let(TokenVault::open) else null

    fun reviewHevy() = HevyReview(prefs.getString("hevy_review", null)?.let { JSONObject(TokenVault.open(it)) }
        ?: JSONObject())

    fun reviewedHevy(review: HevyReview, imported: Boolean = false) {
        check(canImportHevy)
        val edit = prefs.edit().putString("hevy_review", TokenVault.seal(review.state.toString()))
            .putString("hevy_notice", review.notice(zone)?.let(TokenVault::seal))
        if (imported) edit.putString("hevy_imported", "Workout export synced · " + LocalDate.now(zone))
        check(edit.commit())
    }
    val lastWorkoutCheck get() = prefs.getString("last_check", null)
    val detail get() = DetailScope.valueOf(prefs.getString("detail", DetailScope.SUMMARY.name)!!)

    fun setHevy(on: Boolean) {
        check(enabled && source != HEVY)
        if (hevyEnabled == on) return
        check(prefs.edit().putBoolean("hevy", on).remove("hevy_status").remove("hevy_state").remove("hevy_imported")
            .remove("hevy_review").remove("hevy_notice")
            .putString("version", UUID.randomUUID().toString()).commit())
    }

    fun hevyState(): JSONObject = prefs.getString("hevy_state", null)?.let { JSONObject(TokenVault.open(it)) }
        ?: JSONObject()

    fun hevyChecked(checkpoint: JSONObject, message: String) {
        check(hevyEnabled)
        check(prefs.edit().putString("hevy_state", TokenVault.seal(checkpoint.toString()))
            .putString("hevy_status", message).commit())
    }

    fun setDetail(scope: DetailScope) {
        if (detail == scope) return
        val edit = prefs.edit().putString("detail", scope.name).putString("version", UUID.randomUUID().toString())
        if (scope != DetailScope.SUMMARY) edit.remove("next")
        check(edit.commit())
    }

    fun setWorkoutToken(token: String?) {
        check(token == null || enabled)
        val edit = prefs.edit().putString("workout_token", token)
        if (token == null) edit.remove("last_check")
        check(edit.commit())
    }

    fun workoutChecked(token: String, time: String) {
        check(enabled && afterWorkouts)
        check(prefs.edit().putString("workout_token", token).putString("last_check", time).commit())
    }
    fun token() = TokenVault.open(requireNotNull(prefs.getString("token", null)))
    val peer get() = prefs.getString("ssh_host", null)?.let { host ->
        SshPeer(host, requireNotNull(prefs.getString("ssh_pin", null)))
    }

    fun pair(server: SshPeer) {
        check(!enabled)
        val edit = prefs.edit().remove("token").remove("origin")
        if (peer != server) edit.remove("next").remove("detail")
        check(edit.putString("ssh_host", server.host).putString("ssh_pin", server.fingerprint)
            .putString("status", "Private server verified. Sync is off.").commit())
    }

    fun forgetPeer() {
        check(!enabled)
        check(prefs.edit().remove("ssh_host").remove("ssh_pin").remove("next").remove("detail")
            .putString("status", "Phone unpaired. Sync is off.").commit())
        PhoneKey.forget()
    }

    fun enable(url: String, selected: String, start: LocalDate, newToken: String, scope: DetailScope = DetailScope.SUMMARY) {
        check(!enabled)
        val server = peer
        if (server == null) uploadAddress(url)
        else require(url.isEmpty() && newToken.isEmpty()) { "Unpair before changing transports." }
        require(selected.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) { "Choose a source package from the scan." }
        require(start <= LocalDate.now(zone)) { "The first date must be today or earlier." }
        val changed = url != origin || selected != source || first != start || detail != scope
        val edit = prefs.edit()
        if (server != null) {
            edit.remove("token")
        } else if (newToken.isNotEmpty()) {
            require(newToken.length >= 32 && newToken.none { it.isWhitespace() }) { "Enter the server's upload credential." }
            edit.putString("token", TokenVault.seal(newToken))
        } else {
            require(hasToken && url == origin) { "Enter an upload credential for this server." }
        }
        if (changed) edit.remove("next")
        check(edit.remove("workout_token").remove("last_check").putString("origin", url).putString("source", selected).putString("zone", zone.id)
            .putString("first", start.toString()).putBoolean("enabled", true).putString("detail", scope.name)
            .putString("version", UUID.randomUUID().toString()).putString("status", "Sync enabled.").commit())
    }

    fun disable() {
        check(prefs.edit().remove("hevy").remove("hevy_state").remove("hevy_status").remove("hevy_imported")
            .remove("hevy_review").remove("hevy_notice")
            .remove("workout_token").remove("last_check").putBoolean("enabled", false).putString("version", UUID.randomUUID().toString())
            .putString("status", "Sync is off.").commit())
    }

    fun isCurrent(expected: String) = enabled && version == expected
    fun resumeFrom(date: LocalDate) { check(prefs.edit().putString("next", date.toString()).commit()) }
    fun status(value: String) { prefs.edit().putString("status", value).apply() }
}
