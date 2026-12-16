package dev.vedansh.healthbridge

import com.jcraft.jsch.HostKeyRepository
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerPinTest {
    private val blob = byteArrayOf(4, 7, 3, 9)
    private val digest = MessageDigest.getInstance("SHA-256").digest(blob)
    private val pin = "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)

    @Test fun onlyThePairedKeyAndHostMatch() {
        val paired = ServerPin(SshPeer("example.org", pin))
        assertEquals(HostKeyRepository.OK, paired.check("example.org", blob))
        assertFalse(paired.rejected)
        assertEquals(HostKeyRepository.CHANGED, paired.check("other.example.org", blob))
        assertEquals(HostKeyRepository.CHANGED, paired.check("example.org", blob + 1))
        assertTrue(paired.rejected)
    }

    @Test fun invalidPairingDetailsAreRejectedBeforeOpeningTheNetwork() {
        for (host in listOf("", "user@example.org", "example.org:22", "https://example.org", "a\nb", "..", "-h")) {
            assertTrue(runCatching { SshPeer(host, pin) }.isFailure)
        }
        for (bad in listOf("", pin.dropLast(1), pin + "=", pin.replace("SHA256", "MD5"))) {
            assertTrue(runCatching { SshPeer("example.org", bad) }.isFailure)
        }
        SshPeer("192.0.2.1", pin)
    }
}
