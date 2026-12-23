@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.util

import android.net.Uri
import android.os.Parcel
import android.os.ParcelFileDescriptor
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileNotFoundException

@RunWith(AndroidJUnit4::class)
class UriForwardProxyTest {
    private val context = InstrumentationRegistry.getTargetContext()

    @Test(expected = FileNotFoundException::class)
    fun anApkThatCannotBeOpenedFailsBeforeAnythingIsSent() {
        UriForwardProxy(context, Uri.fromFile(File(context.cacheDir, "missing.apk")))
    }

    @Test
    fun sendingHandsTheDescriptorOverAndTheReceiverReadsItOnce() {
        val file = File(context.cacheDir, "kept.apk").apply { writeText("kept") }
        val sender = UriForwardProxy(context, Uri.fromFile(file))
        // This source declares no size; the file has one.
        assertEquals(4L, sender.size)
        val parcel = Parcel.obtain()
        val receiver = try {
            sender.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            UriForwardProxy.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
        assertNull(sender.take())
        assertEquals("kept", ParcelFileDescriptor.AutoCloseInputStream(receiver.take()).use { it.reader().readText() })
        assertNull(receiver.take())
    }
}
