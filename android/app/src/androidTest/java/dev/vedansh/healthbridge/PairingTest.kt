package dev.vedansh.healthbridge

import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jcraft.jsch.ChannelExec
import java.io.File
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt-in setup for a device connected over USB. Only the public key leaves the Keystore. */
@RunWith(AndroidJUnit4::class)
class PairingTest {
    private val args = InstrumentationRegistry.getArguments()
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun pair() {
        val action = args.getString("pairing")
        assumeTrue(BuildConfig.DEBUG && action in listOf("public", "check", "save"))
        val prefs = SyncSettings(ctx)
        check(!prefs.enabled)
        if (action == "public") {
            val key = PhoneKey.load(create = true)
            val signing = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                .getKey(PhoneKey.alias, null) as PrivateKey
            check(signing.encoded == null)
            val info = KeyFactory.getInstance("RSA", "AndroidKeyStore").getKeySpec(signing, KeyInfo::class.java)
            check(info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX)
            check(info.purposes == KeyProperties.PURPOSE_SIGN && info.keySize == 3072)
            check(key.getSignature(byteArrayOf(1), "ssh-rsa") == null)
            check(PhoneKey.load().publicLine == key.publicLine)
            File(ctx.cacheDir, "healthbridge-phone.pub").writeText(key.publicLine + "\n")
            return
        }
        val peer = SshPeer(requireNotNull(args.getString("host")), requireNotNull(args.getString("pin")))
        runBlocking {
            val wrong = peer.copy(fingerprint = "SHA256:" + "A".repeat(43))
            val mismatch = runCatching { PrivateUpload.connect(wrong) { error("wrong pin accepted") } }.exceptionOrNull()
            check(mismatch is PairingError && mismatch.message?.contains("mismatch") == true)
            PrivateUpload.connect(peer) {
                it.checkConnection()
                it.checkConnection()
                val cancel = runCatching { it.upload("{}") { false } }.exceptionOrNull()
                check(cancel is kotlinx.coroutines.CancellationException)
            }
        }
        val session = phoneSession(peer, ServerPin(peer))
        try {
            session.connect(12_000)
            val other = session.openChannel("exec") as ChannelExec
            other.setCommand("healthbridge-unsupported")
            val reply = other.inputStream
            other.connect(12_000)
            val deadline = System.nanoTime() + 8_000_000_000L
            while (!other.isClosed && System.nanoTime() < deadline) Thread.sleep(25)
            check(other.isClosed && reply.available() == 0 && other.exitStatus == 64)
            other.disconnect()
        } finally {
            session.disconnect()
        }
        if (action == "save") {
            check(prefs.peer == null || prefs.peer == peer)
            check(!prefs.hasToken)
            prefs.pair(peer)
            check(prefs.peer == peer)
        }
        check(!prefs.enabled)
    }
}
