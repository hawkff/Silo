@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.util

import android.graphics.Point
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.UserHandle
import android.provider.DocumentsContract
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.BuildConfig
import xyz.serenitty.silo.services.IFileShuttleService
import java.io.FileNotFoundException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class CrossProfileDocumentsProviderTest {
    private val context = InstrumentationRegistry.getTargetContext()

    @Test
    fun aCompetingCallerCannotHandOverAFileShuttleService() {
        val delivered = mutableListOf<IFileShuttleService?>()
        // Silo's UID in a profile this process is not running in.
        val pairedProfile = UserHandle.getUserHandleForUid(Process.myUid() + 10 * PER_USER_RANGE)
        val callback = FileShuttleCallback({ Utility.isSiloUid(it, pairedProfile) }) { delivered += it }
        try {
            callback.callback(null)
            fail("A caller outside the paired profile handed over a service")
        } catch (expected: SecurityException) {
        }
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun turningFileShuttleOffHereCutsOffConnectedClients() {
        val settings = SettingsManager.getInstance()
        val previous = settings.crossProfileFileChooserEnabled
        settings.setCrossProfileFileChooserLocally(true)
        val client = context.contentResolver.acquireUnstableContentProviderClient(AUTHORITY)
        assertNotNull(client)
        try {
            // Off in this profile while the client stays connected to the enabled provider.
            LocalStorageManager.getInstance().setBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER, false)
            client!!.query(DocumentsContract.buildRootsUri(AUTHORITY), null, null, null, null)!!.use {
                assertEquals(0, it.count)
            }
            val document = DocumentsContract.buildDocumentUri(AUTHORITY, CrossProfileDocumentsProvider.DUMMY_ROOT)
            assertNull(client.query(document, null, null, null, null))
            try {
                client.openFile(document, "r")
                fail("File Shuttle opened a file while off")
            } catch (expected: FileNotFoundException) {
            }
        } finally {
            client?.close()
            settings.setCrossProfileFileChooserLocally(previous)
        }
    }

    @Test
    fun turningFileShuttleOffWhileACallWaitsStopsTheCall() {
        val settings = SettingsManager.getInstance()
        val previous = settings.crossProfileFileChooserEnabled
        settings.setCrossProfileFileChooserLocally(true)
        val client = context.contentResolver.acquireUnstableContentProviderClient(AUTHORITY)
        assertNotNull(client)
        val pinged = CountDownLatch(1)
        val release = CountDownLatch(1)
        val opened = AtomicBoolean()
        try {
            val provider = client!!.localContentProvider as CrossProfileDocumentsProvider
            // A bound service whose ping is still waiting.
            provider.shuttle.service = object : IFileShuttleService.Stub() {
                override fun ping() {
                    pinged.countDown()
                    release.await(10, TimeUnit.SECONDS)
                }

                override fun openFile(path: String?, mode: String?): ParcelFileDescriptor? {
                    opened.set(true)
                    return null
                }

                override fun loadFiles(path: String?, after: String?): MutableList<Any?>? = null
                override fun loadFileMeta(path: String?): MutableMap<Any?, Any?>? = null
                override fun openThumbnail(path: String?, sizeHint: Point?): ParcelFileDescriptor? = null
                override fun createFile(path: String?, mimeType: String?, displayName: String?): String? = null
                override fun deleteFile(path: String?): String? = null
                override fun renameFile(path: String?, displayName: String?): Array<String>? = null
                override fun isChildOf(parentPath: String?, childPath: String?): Boolean = false
            }
            val document = DocumentsContract.buildDocumentUri(AUTHORITY, CrossProfileDocumentsProvider.DUMMY_ROOT)
            val failure = AtomicReference<Throwable?>()
            val call = thread {
                try {
                    client.openFile(document, "r")
                } catch (e: Throwable) {
                    failure.set(e)
                }
            }
            assertTrue(pinged.await(5, TimeUnit.SECONDS))
            LocalStorageManager.getInstance().setBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER, false)
            release.countDown()
            call.join(10_000)
            assertTrue(failure.get() is FileNotFoundException)
            assertTrue(!opened.get())
            assertNull(provider.shuttle.service)
        } finally {
            release.countDown()
            client?.close()
            settings.setCrossProfileFileChooserLocally(previous)
        }
    }

    private companion object {
        const val AUTHORITY = BuildConfig.APPLICATION_ID + ".documents"
        const val PER_USER_RANGE = 100_000
    }
}
