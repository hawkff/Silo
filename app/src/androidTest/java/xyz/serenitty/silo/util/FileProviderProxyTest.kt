@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.util

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException

@RunWith(AndroidJUnit4::class)
class FileProviderProxyTest {
    private val context = InstrumentationRegistry.getTargetContext()

    private fun forward(name: String, content: String): Uri {
        val file = File(context.cacheDir, name)
        file.writeText(content)
        return FileProviderProxy.registerForward(context, UriForwardProxy(context, Uri.fromFile(file)), "apk")
    }

    private fun read(uri: Uri): String = context.contentResolver.openInputStream(uri)!!.use { it.reader().readText() }

    @Test
    fun overlappingForwardsReadTheirOwnFileOnceUntilReleased() {
        val first = forward("first.apk", "first")
        val second = forward("second.apk", "second")
        try {
            assertNotEquals(first, second)
            assertEquals("first", read(first))
            FileProviderProxy.releaseForward(context, first)
            try {
                read(first)
                fail("A released forward was still readable")
            } catch (expected: FileNotFoundException) {
            }

            assertEquals("second", read(second))
            // The descriptor was handed to the first reader.
            try {
                read(second)
                fail("A forward was readable twice")
            } catch (expected: FileNotFoundException) {
            }
        } finally {
            FileProviderProxy.releaseForward(context, first)
            FileProviderProxy.releaseForward(context, second)
        }
    }

    @Test
    fun onlyTheExactReadOnlyForwardCanConsumeTheDescriptor() {
        val uri = forward("readonly.apk", "apk")
        try {
            assertNull(FileProviderProxy.forwardProxy(uri.buildUpon().appendQueryParameter("extra", "1").build()))
            assertNull(FileProviderProxy.forwardProxy(Uri.parse(uri.toString().removeSuffix(".apk"))))
            try {
                context.contentResolver.openFileDescriptor(uri, "rw")?.close()
                fail("A write request consumed the forward")
            } catch (_: FileNotFoundException) {
            }
            assertEquals("apk", read(uri))
        } finally {
            FileProviderProxy.releaseForward(context, uri)
        }
    }

    @Test
    fun forwardsExpireAndUnknownTokensAreRefused() {
        val uri = forward("expiring.apk", "content")
        try {
            assertNotNull(FileProviderProxy.forwardProxy(uri))
            assertNull(FileProviderProxy.forwardProxy(
                Uri.parse(uri.toString().replace(uri.lastPathSegment!!, "guessed.apk"))))
            assertNull(FileProviderProxy.forwardProxy(uri, Long.MAX_VALUE))
            assertNull(FileProviderProxy.forwardProxy(uri))
        } finally {
            FileProviderProxy.releaseForward(context, uri)
        }
    }

    @Test
    fun aTimerRemovesExpiredForwardsAndRevokesTheirGrants() {
        val file = File(context.cacheDir, "timed.apk").apply { writeText("content") }
        val shell = "com.android.shell"
        val shellUid = context.packageManager.getPackageUid(shell, 0)
        lateinit var uri: Uri
        var granted = PackageManager.PERMISSION_DENIED
        // The expiry timer runs on the main thread, so it cannot fire before the grant is made and checked.
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            uri = FileProviderProxy.registerForward(context, UriForwardProxy(context, Uri.fromFile(file)), "apk", 300)
            context.grantUriPermission(shell, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            granted = context.checkUriPermission(uri, 0, shellUid, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            assertEquals(PackageManager.PERMISSION_GRANTED, granted)
            // Nothing opens the Uri again; only the timer can revoke the grant.
            val deadline = SystemClock.elapsedRealtime() + 5_000
            while (context.checkUriPermission(uri, 0, shellUid, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                == PackageManager.PERMISSION_GRANTED) {
                assertTrue("The expired grant stayed", SystemClock.elapsedRealtime() < deadline)
                Thread.sleep(50)
            }
            assertNull(FileProviderProxy.forwardProxy(uri))
        } finally {
            FileProviderProxy.releaseForward(context, uri)
        }
    }
}
