package dev.vedansh.healthbridge

import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun reportHandoffIsExplicitAndTextOnly() {
        val text = "Example report"
        val request = shareIntent(text)
        assertEquals("text/plain", request.type)
        assertEquals(Intent.ACTION_SEND, request.action)
        assertEquals(text, request.getStringExtra(Intent.EXTRA_TEXT))
        assertFalse(request.hasExtra(Intent.EXTRA_STREAM))
        assertNotNull(request.resolveActivity(context.packageManager))
        if (BuildConfig.SHARE_PACKAGE.isNotEmpty()) {
            assertEquals(BuildConfig.SHARE_PACKAGE, request.resolveActivity(context.packageManager)?.packageName)
        }
        val process = Intent(Intent.ACTION_PROCESS_TEXT).apply {
            type = "text/plain"
            setPackage(context.packageName)
            putExtra(Intent.EXTRA_PROCESS_TEXT, "How was my week?")
        }
        assertEquals("How was my week?", selectedQuestion(process))
        assertEquals(ReportActivity::class.java.name, process.resolveActivity(context.packageManager)?.className)
        assertEquals("", selectedQuestion(Intent(Intent.ACTION_VIEW)))
    }

    @Test fun manifestHasNoHealthWritePermissions() {
        val requested = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions.orEmpty().toSet()
        assertTrue(categories.all { it.permission in requested })
        assertFalse(requested.any { it.startsWith("android.permission.health.WRITE_") })
        assertFalse(requested.any { it.contains("BLUETOOTH") })
    }

    @Test fun disabledSyncCancelsBeforeOpeningAConnection() = runBlocking {
        val token = UUID.randomUUID().toString()
        try {
            Sync.upload("http://127.0.0.1:1/v1/days", token, "{}") { false }
            fail("Disabled sync reached the network")
        } catch (_: CancellationException) {
            // Cancellation is the expected result of toggling sync off.
        }
        assertEquals("https://example.org/v1/days", uploadAddress("https://example.org/"))
        for (url in listOf("http://example.org", "https://user@example.org", "https://example.org/?key=value")) {
            assertTrue(runCatching { uploadAddress(url) }.isFailure)
        }
    }
}
