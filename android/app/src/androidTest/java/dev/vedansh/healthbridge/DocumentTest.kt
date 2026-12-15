package dev.vedansh.healthbridge

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DocumentTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun onlyTheNewDocumentIsRequested() {
        val intent = documentIntent()
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, intent.action)
        assertEquals("text/plain", intent.type)
        assertTrue(intent.hasCategory(Intent.CATEGORY_OPENABLE))
        assertEquals("HealthBridge.txt", intent.getStringExtra(Intent.EXTRA_TITLE))
        assertTrue(intent.flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION != 0)
        assertEquals(0, intent.flags and Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
    }

    @Test fun unlinkClearsScopeAndMakesLaterRefreshesNoOps() = runBlocking {
        val name = "document-test-" + UUID.randomUUID()
        val prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE)
        val scope = RollingScope("example.fixture", ZoneId.of("UTC"), setOf("steps"), 3, true, false)
        try {
            prefs.edit().putString("document", "content://test.provider/document/sample")
                .putString("scope", scope.encode()).putBoolean("automatic", true)
                .putString("revision", "sample").commit()
            val link = LinkedReport(app, prefs, name)
            assertEquals(scope, link.scope)
            assertTrue(link.automatic)
            link.setAutomatic(false)
            assertFalse(link.automatic)
            link.unlink()
            assertFalse(link.isLinked)
            assertNull(link.scope)
            link.refresh(background = true)
            link.refresh(background = false)
            assertTrue(prefs.all.isEmpty())
        } finally {
            app.deleteSharedPreferences(name)
        }
    }

    @Test fun shorterReportReplacesPreviousContents() {
        val document = File.createTempFile("sample", ".txt", app.cacheDir)
        val target = Uri.parse("content://test.provider/document/sample")
        val resolver = ContentResolver.wrap(object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri) = "text/plain"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               args: Array<out String>?, order: String?): Cursor? = null
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
                assertEquals(target, uri)
                return ParcelFileDescriptor.open(document, ParcelFileDescriptor.parseMode(mode))
            }
        })
        try {
            writeDocument(resolver, target, "An older synthetic report with a long ending")
            writeDocument(resolver, target, "New · 1")
            assertEquals("New · 1", document.readText())
            assertTrue(runCatching { writeDocument(resolver, Uri.fromFile(document), "blocked") }.isFailure)
            assertEquals("New · 1", document.readText())
        } finally {
            document.delete()
        }
    }
}
