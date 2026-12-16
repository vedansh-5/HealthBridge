package dev.vedansh.healthbridge

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.Identity
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class SshPeer(val host: String, val fingerprint: String) {
    init {
        require(host.length in 1..253 && host.split('.').all {
            it.matches(Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"))
        }) { "Use the server hostname or IPv4 address without a port." }
        require(fingerprint.matches(Regex("SHA256:[A-Za-z0-9+/]{43}"))) {
            "Enter the SHA256 fingerprint of the server’s ECDSA key."
        }
    }
}

internal class ServerPin(private val peer: SshPeer) : HostKeyRepository {
    var rejected = false
        private set

    override fun check(host: String, key: ByteArray): Int {
        val digest = MessageDigest.getInstance("SHA-256").digest(key)
        val actual = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        if (host == peer.host && actual == peer.fingerprint) return HostKeyRepository.OK
        rejected = true
        return HostKeyRepository.CHANGED
    }
    override fun getKnownHostsRepositoryID() = "Paired server"
    override fun getHostKey() = emptyArray<HostKey>()
    override fun getHostKey(host: String?, type: String?) = emptyArray<HostKey>()
    override fun add(key: HostKey?, ui: UserInfo?) = Unit
    override fun remove(host: String?, type: String?) = Unit
    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit
}

// SSH strings and positive RSA mpints both use a big-endian length prefix.
private fun sshBlob(vararg fields: ByteArray): ByteArray {
    val buffer = ByteArrayOutputStream()
    DataOutputStream(buffer).use { stream ->
        for (field in fields) {
            stream.writeInt(field.size)
            stream.write(field)
        }
    }
    return buffer.toByteArray()
}

internal class PhoneKey private constructor(private val signingKey: PrivateKey, publicKey: RSAPublicKey) : Identity {
    private val publicBlob = sshBlob("ssh-rsa".toByteArray(), publicKey.publicExponent.toByteArray(),
        publicKey.modulus.toByteArray())
    val publicLine get() = "ssh-rsa " + Base64.getEncoder().encodeToString(publicBlob)

    override fun getName() = alias
    override fun getAlgName() = "ssh-rsa"
    override fun getPublicKeyBlob() = publicBlob.copyOf()
    override fun isEncrypted() = false
    override fun setPassphrase(passphrase: ByteArray?) = false
    override fun clear() = Unit

    // The key type is RSA. Only signatures negotiated with SHA-2 are allowed.
    override fun getSignature(data: ByteArray): ByteArray? = null
    override fun getSignature(data: ByteArray, alg: String): ByteArray? {
        val algorithm = when (alg) {
            "rsa-sha2-256" -> "SHA256withRSA"
            "rsa-sha2-512" -> "SHA512withRSA"
            else -> return null
        }
        val signature = Signature.getInstance(algorithm).run {
            initSign(signingKey)
            update(data)
            sign()
        }
        return sshBlob(alg.toByteArray(), signature)
    }

    companion object {
        const val alias = "healthbridge-phone-upload-v1"

        private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

        @Synchronized fun load(create: Boolean = false): PhoneKey {
            val store = store()
            if (!store.containsAlias(alias)) {
                check(create) { "Pair this phone first." }
                val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setKeySize(3072)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                    .build()
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
                    initialize(spec)
                    generateKeyPair()
                }
            }
            return PhoneKey(store.getKey(alias, null) as PrivateKey, store.getCertificate(alias).publicKey as RSAPublicKey)
        }

        @Synchronized fun forget() = store().deleteEntry(alias)
    }
}

internal class PairingError(message: String) : IOException(message)

internal fun phoneSession(peer: SshPeer, pin: ServerPin): Session {
    val ssh = JSch().apply {
        addIdentity(PhoneKey.load(), null)
        setHostKeyRepository(pin)
    }
    return ssh.getSession("healthbridge-push", peer.host, 22).apply {
        setConfig("StrictHostKeyChecking", "yes")
        setConfig("PreferredAuthentications", "publickey")
        setConfig("PubkeyAcceptedAlgorithms", "rsa-sha2-256,rsa-sha2-512")
        setConfig("server_host_key", "ecdsa-sha2-nistp256")
        setConfig("kex", "ecdh-sha2-nistp256")
        setConfig("require_strict_kex", "yes")
        setConfig("cipher.c2s", "aes128-gcm@openssh.com")
        setConfig("cipher.s2c", "aes128-gcm@openssh.com")
        timeout = 15_000
    }
}

internal class PrivateUpload private constructor(private val input: InputStream, private val output: OutputStream) {
    private suspend fun send(line: String, enabled: () -> Boolean) {
        require('\n' !in line && '\r' !in line)
        val data = (line + "\n").toByteArray()
        if (data.size > (512 shl 10) + 1) throw UploadError(413)
        val status = withTimeoutOrNull(25_000) {
            runInterruptible(Dispatchers.IO) {
                if (!enabled()) throw CancellationException("Sync disabled")
                output.write(data)
                output.flush()
                // Expect exactly three digits and LF. Never display arbitrary server output.
                val bytes = ByteArray(4)
                for (i in bytes.indices) {
                    val next = input.read()
                    if (next == -1) throw PairingError("The upload login closed before confirming the request.")
                    bytes[i] = next.toByte()
                }
                if (bytes[3] != 10.toByte() || (0..2).any { bytes[it].toInt() !in 48..57 }) {
                    throw PairingError("Unexpected response from the upload login.")
                }
                String(bytes, 0, 3, Charsets.US_ASCII).toInt()
            }
        } ?: throw IOException("Timed out waiting for the server")
        if (status != 204) throw UploadError(status)
    }

    suspend fun upload(json: String, enabled: () -> Boolean) {
        require(json.startsWith('{'))
        send(json, enabled)
    }

    suspend fun checkConnection() = send(
        """CHECK {"version":1,"source":"example.fixture","zone":"UTC","day":"2025-01-01","captured_at":"2025-01-02T00:00:00Z","checked":["steps"],"metrics":{"steps":{"total":123}}}"""
    ) { true }

    companion object {
        suspend fun <T> connect(peer: SshPeer, block: suspend (PrivateUpload) -> T): T = withContext(Dispatchers.IO) {
            val pin = ServerPin(peer)
            val session = phoneSession(peer, pin)
            try {
                runInterruptible { session.connect(12_000) }
                val channel = session.openChannel("exec") as ChannelExec
                try {
                    channel.setCommand("healthbridge-upload")
                    val upload = PrivateUpload(channel.inputStream, channel.outputStream)
                    runInterruptible { channel.connect(12_000) }
                    block(upload)
                } finally {
                    channel.disconnect()
                }
            } catch (e: JSchException) {
                throw PairingError(when {
                    pin.rejected -> "Server key mismatch. Check the fingerprint with the server owner."
                    e.message?.startsWith("Auth fail") == true -> "This phone’s public key hasn’t been accepted by the server."
                    else -> "Could not open the private upload connection."
                })
            } finally {
                session.disconnect()
            }
        }
    }
}
