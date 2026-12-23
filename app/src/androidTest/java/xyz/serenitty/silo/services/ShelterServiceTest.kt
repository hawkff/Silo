@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.services

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.ui.AppListState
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

    private fun snapshot(showAll: Boolean): List<ApplicationInfoWrapper> {
        val service = IShelterService.Stub.asInterface(binder)
        val ready = CountDownLatch(1)
        var result: AppListState.RefreshResult? = null
        AppListState.RefreshRequest(service, showAll, false, SystemClock.elapsedRealtime() + 10_000).start {
            result = it
            ready.countDown()
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS))
        return requireNotNull(result).apps
    }

    @Test
    fun showAllIncludesInstalledSystemServices() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            assertEquals(PackageManager.PERMISSION_GRANTED, context.checkSelfPermission(Manifest.permission.QUERY_ALL_PACKAGES))
        }
        val pm = context.packageManager
        val flags = PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES
        val installed = pm.getInstalledApplications(flags)
            .filter { it.packageName != context.packageName && it.flags and ApplicationInfo.FLAG_INSTALLED != 0 }
        val all = snapshot(showAll = true)
        assertEquals(installed.map { it.packageName }.toSet(), all.map { it.packageName }.toSet())

        val regular = all.filter { !it.isSystem || it.isHidden || pm.getLaunchIntentForPackage(it.packageName) != null }
        assertTrue(all.size > regular.size)
        assertEquals(regular.map { it.packageName }, snapshot(showAll = false).map { it.packageName })
    }

    @Test
    fun workListParcelKeepsFreezeStateAndOnlyTheApkPathsNeededForCloning() {
        val info = ApplicationInfo().apply {
            packageName = "org.example.weather.service"
            nonLocalizedLabel = "Weather Services"
            flags = ApplicationInfo.FLAG_INSTALLED
            sourceDir = "/example/base.apk"
            splitSourceDirs = arrayOf("/example/split.apk")
        }
        val app = ApplicationInfoWrapper(info, context.packageManager, isHidden = true)
        info.flags = info.flags or ApplicationInfo.FLAG_SYSTEM
        val system = ApplicationInfoWrapper(info, context.packageManager)
        val parcel = Parcel.obtain()
        try {
            parcel.writeTypedList(listOf(app, system))
            parcel.setDataPosition(0)
            val (copy, service) = parcel.createTypedArrayList(ApplicationInfoWrapper.CREATOR)!!
            assertTrue(copy.isHidden && copy.isInstalled && !copy.isSystem)
            assertEquals(info.sourceDir, copy.sourceDir)
            assertArrayEquals(info.splitSourceDirs, copy.splitApks)
            assertTrue(service.isSystem && service.isInstalled && !service.isHidden)
            assertEquals(info.packageName, service.packageName)
            assertEquals("Weather Services", service.label)
            assertNull(service.sourceDir)
            assertNull(service.splitApks)
        } finally {
            parcel.recycle()
        }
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
            }, false)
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
        service.installApp(app, callback, false)
        service.uninstallApp(app, callback)
        assertEquals(listOf(Activity.RESULT_CANCELED, Activity.RESULT_CANCELED), results)
    }
}
