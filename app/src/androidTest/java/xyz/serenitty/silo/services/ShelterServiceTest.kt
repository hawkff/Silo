@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.services

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.IBinder
import android.os.Process
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.ui.DummyActivity
import xyz.serenitty.silo.ui.WorkConnectionState
import xyz.serenitty.silo.util.ApplicationInfoWrapper
import xyz.serenitty.silo.util.FileProviderProxy
import xyz.serenitty.silo.util.UriForwardProxy
import xyz.serenitty.silo.util.Utility
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ShelterServiceTest {
    private val context = InstrumentationRegistry.getTargetContext()
    private var binder: IBinder? = null
    private val connected = CountDownLatch(1)
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            binder = service
            connected.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) {}
    }

    @Before
    fun setUp() {
        assertTrue(context.bindService(Intent(context, ShelterService::class.java), connection, Context.BIND_AUTO_CREATE))
        assertTrue(connected.await(10, TimeUnit.SECONDS))
    }

    @After
    fun tearDown() {
        context.unbindService(connection)
    }

    @Test
    fun aForwardedApkIsReleasedWhenTheInstallerCannotBeStarted() {
        val service = IShelterService.Stub.asInterface(binder)
        var launched: Intent? = null
        val proxy = WorkConnectionState.StartActivityProxy({ Utility.isSiloUid(it, Process.myUserHandle()) }) {
            launched = it
            throw IllegalStateException("No activity can start this request")
        }
        service.setStartActivityProxy(proxy)
        assertTrue(proxy.confirmed)

        val apk = File(context.cacheDir, "launch-failure.apk").apply { writeText("apk") }
        try {
            service.installApk(UriForwardProxy(context, Uri.fromFile(apk)), object : IAppInstallCallback.Stub() {
                override fun callback(result: Int) {}
            })
            fail("The failed launch was not reported")
        } catch (expected: IllegalStateException) {
        }
        val request = DummyActivity.takeSameProcessRequest(launched!!)
        assertNotNull(request)
        val forward = request!!.getParcelableExtra<Uri>("direct_install_apk")
        assertNotNull(forward)
        assertNull(FileProviderProxy.forwardProxy(forward!!))
    }

    @Test
    fun cloneAndUninstallAreAnsweredAsCancelledWhenTheirLaunchFails() {
        val service = IShelterService.Stub.asInterface(binder)
        val proxy = WorkConnectionState.StartActivityProxy({ Utility.isSiloUid(it, Process.myUserHandle()) }) {
            throw IllegalStateException("No activity can start this request")
        }
        service.setStartActivityProxy(proxy)
        assertTrue(proxy.confirmed)

        val app = ApplicationInfoWrapper(context.applicationInfo)
        val results = mutableListOf<Int>()
        val callback = object : IAppInstallCallback.Stub() {
            override fun callback(result: Int) {
                results += result
            }
        }
        service.installApp(app, callback)
        service.uninstallApp(app, callback)
        assertEquals(listOf(Activity.RESULT_CANCELED, Activity.RESULT_CANCELED), results)
    }
}
