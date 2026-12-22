@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.os.ParcelFileDescriptor
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.services.IAppInstallCallback
import xyz.serenitty.silo.services.IFileShuttleService
import xyz.serenitty.silo.services.IFileShuttleServiceCallback
import xyz.serenitty.silo.util.AuthenticationUtility
import xyz.serenitty.silo.util.FileProviderProxy
import xyz.serenitty.silo.util.SettingsManager
import xyz.serenitty.silo.util.UriForwardProxy
import xyz.serenitty.silo.util.isApkArchive
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class DummyActivityTest {
    @Test
    fun sameProcessRequestUsesStoredArgumentsAndIsTakenOnce() {
        val launch = Intent(DummyActivity.UNFREEZE_AND_LAUNCH)
            .putExtra(DummyActivity.EXTRA_PACKAGE_NAME, "example.primary")
        DummyActivity.registerSameProcessRequest(launch)
        assertNull(launch.getStringExtra(DummyActivity.EXTRA_PACKAGE_NAME))
        assertNotNull(launch.getStringExtra(DummyActivity.EXTRA_SAME_PROCESS_REQUEST))
        assertNull(DummyActivity.takeSameProcessRequest(Intent(launch).setAction(DummyActivity.INSTALL_PACKAGE)))
        assertNull(DummyActivity.takeSameProcessRequest(Intent(DummyActivity.UNFREEZE_AND_LAUNCH)))

        val request = DummyActivity.takeSameProcessRequest(Intent(launch)
            .putExtra(DummyActivity.EXTRA_PACKAGE_NAME, "example.other"))
        assertNotNull(request)
        assertEquals("example.primary", request!!.getStringExtra(DummyActivity.EXTRA_PACKAGE_NAME))
        assertNull(DummyActivity.takeSameProcessRequest(launch))
    }

    @Test
    fun sameProcessRequestsCanBeOutstandingIndependently() {
        val first = Intent(DummyActivity.PUBLIC_FREEZE_ALL)
        val second = Intent(DummyActivity.PUBLIC_FREEZE_ALL)
        DummyActivity.registerSameProcessRequest(first)
        DummyActivity.registerSameProcessRequest(second)
        assertNotEquals(first.getStringExtra(DummyActivity.EXTRA_SAME_PROCESS_REQUEST),
            second.getStringExtra(DummyActivity.EXTRA_SAME_PROCESS_REQUEST))
        assertNotNull(DummyActivity.takeSameProcessRequest(first))
        assertNotNull(DummyActivity.takeSameProcessRequest(second))
    }

    @Test
    fun installerRequestRetainsIssuedCallbackAndDoesNotRestartOrConfirmTwice() {
        val launch = Intent(DummyActivity.INSTALL_PACKAGE).putExtra("package", "example.app")
        DummyActivity.registerSameProcessRequest(launch)
        val authorized = DummyActivity.takeSameProcessRequest(launch)
        assertNotNull(authorized)
        val context = InstrumentationRegistry.getTargetContext()
        val request = DummyActivity.InstallerRequest(context, authorized!!)
        assertTrue(request.startOnce())
        val issued = request.createCallback(context)
        try {
            val confirmation = Intent("test.confirmation")
            val result = Intent(DummyActivity.PACKAGEINSTALLER_CALLBACK)
                .setData(request.callbackId).putExtra(Intent.EXTRA_INTENT, confirmation)
            request.offerConfirmation(result)
            assertSame(confirmation, request.takeConfirmation())

            assertNull(DummyActivity.takeSameProcessRequest(launch))
            assertEquals("example.app", request.intent.getStringExtra("package"))
            assertFalse(request.startOnce())
            assertSame(issued, request.callback)
            assertTrue(DummyActivity.isInstallerCallback(result, request.callbackId))
            request.offerConfirmation(result)
            assertNull(request.takeConfirmation())

            request.clearCallback()
            assertFalse(DummyActivity.isInstallerCallback(result, request.callbackId))
        } finally {
            request.complete(Activity.RESULT_CANCELED)
        }
    }

    @Test
    fun aServiceStopWaitsUntilTheInstallerRequestHasAnswered() {
        val context = InstrumentationRegistry.getTargetContext()
        val answer = InstallResult()
        val request = DummyActivity.InstallerRequest(context, Intent(DummyActivity.UNINSTALL_PACKAGE)
            .putExtra("callback", Bundle().apply { putBinder("callback", answer) }))
        val stopped = CountDownLatch(1)
        DummyActivity.runAfterInstallers { stopped.countDown() }
        assertFalse(stopped.await(200, TimeUnit.MILLISECONDS))
        request.complete(Activity.RESULT_OK)
        assertEquals(Activity.RESULT_OK, answer.await())
        assertTrue(stopped.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun writeApksFailsWhenAnyRequestedApkCannotBeCopied() {
        val context = InstrumentationRegistry.getTargetContext()
        val apk = File(context.cacheDir, "base.apk").apply { writeText("apk") }
        val missing = File(context.cacheDir, "missing-split.apk").apply { delete() }
        val empty = File(context.cacheDir, "empty.apk").apply { writeText("") }
        val installer = context.packageManager.packageInstaller
        for ((uris, expected) in listOf(
            listOf(Uri.fromFile(apk), Uri.fromFile(missing)) to false,
            listOf(Uri.fromFile(apk), Uri.fromFile(empty)) to false,
            listOf(Uri.fromFile(apk)) to true,
        )) {
            val id = installer.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
            installer.openSession(id).use { session ->
                try {
                    assertEquals(expected, DummyActivity.writeApks(context.contentResolver, uris, session))
                } finally {
                    session.abandon()
                }
            }
        }
    }

    @Test
    fun installerCallbackRequiresTheOutstandingIdentity() {
        val request = Uri.fromParts("silo-installer", "test-request", null)
        val other = Uri.fromParts("silo-installer", "different-request", null)
        val callback = Intent(DummyActivity.PACKAGEINSTALLER_CALLBACK).setData(request)
        assertTrue(DummyActivity.isInstallerCallback(callback, request))
        assertFalse(DummyActivity.isInstallerCallback(callback, other))
        assertFalse(DummyActivity.isInstallerCallback(callback, null))
        assertFalse(DummyActivity.isInstallerCallback(Intent(callback).setAction(DummyActivity.INSTALL_PACKAGE),
            request))
        assertFalse(DummyActivity.isInstallerCallback(Intent(DummyActivity.PACKAGEINSTALLER_CALLBACK), request))
    }

    private class InstallResult : IAppInstallCallback.Stub() {
        private val done = CountDownLatch(1)
        @Volatile
        private var result = Int.MIN_VALUE

        override fun callback(result: Int) {
            this.result = result
            done.countDown()
        }

        fun await(): Int {
            assertTrue("No install result", done.await(20, TimeUnit.SECONDS))
            return result
        }
    }

    // A forwarded APK as the work service receives it from the other profile, which sent [apk] whole.
    private fun forward(context: Context, apk: ParcelFileDescriptor, declaredSize: Long = -1): Uri {
        val parcel = Parcel.obtain()
        try {
            UriForwardProxy(apk, declaredSize).writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            return FileProviderProxy.registerForward(context, UriForwardProxy.CREATOR.createFromParcel(parcel), "apk")
        } finally {
            parcel.recycle()
        }
    }

    // An APK source that the copy has started reading once [started] opens, since it holds more than a pipe does.
    private class HeldApk {
        private val pipe = ParcelFileDescriptor.createReliablePipe()
        val source: ParcelFileDescriptor = pipe[0]
        val started = CountDownLatch(1)

        init {
            thread {
                try {
                    FileOutputStream(pipe[1].fileDescriptor).write(ByteArray(1 shl 20))
                    started.countDown()
                } catch (ignored: IOException) {
                }
            }
        }

        // The source reports an error, which the copy sees at its end.
        fun fail() = pipe[1].closeWithError("The source failed")
    }

    // Built as ShelterService.installApk builds it.
    private fun installRequest(context: Context, apk: Uri, callback: InstallResult): Intent {
        val intent = Intent(DummyActivity.INSTALL_PACKAGE).setClass(context, DummyActivity::class.java)
            .putExtra("direct_install_apk", apk)
            .putExtra("callback", Bundle().apply { putBinder("callback", callback) })
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        DummyActivity.registerSameProcessRequest(intent)
        return intent
    }

    @Test
    fun overlappingInstallIsCanceledAndAFailedCopyReachesTheRecreatedActivity() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val createdKey = !AuthenticationUtility.hasProvisioningKey()
        if (createdKey) assertNotNull(AuthenticationUtility.createProvisioningKey())
        val held = HeldApk()
        val first = forward(context, held.source)
        val other = File(context.cacheDir, "second.apk").apply { writeText("apk") }
        val second = forward(context, ParcelFileDescriptor.open(other, ParcelFileDescriptor.MODE_READ_ONLY))
        val firstResult = InstallResult()
        val secondResult = InstallResult()
        val monitor = instrumentation.addMonitor(DummyActivity::class.java.name, null, false)
        try {
            context.startActivity(installRequest(context, first, firstResult))
            val activity = monitor.waitForActivityWithTimeout(10_000)
            assertNotNull(activity)
            assertTrue("The APK copy did not start", held.started.await(10, TimeUnit.SECONDS))
            // A rotation while the APK is copied.
            instrumentation.runOnMainSync { activity.recreate() }
            instrumentation.waitForIdleSync()

            context.startActivity(installRequest(context, second, secondResult))
            assertEquals(Activity.RESULT_CANCELED, secondResult.await())
            assertNull(FileProviderProxy.forwardProxy(second))
            assertNotNull(FileProviderProxy.forwardProxy(first))

            // The copy fails: the session is abandoned and the request canceled without an activity start.
            held.fail()
            assertEquals(Activity.RESULT_CANCELED, firstResult.await())
            assertNull(FileProviderProxy.forwardProxy(first))
        } finally {
            held.fail()
            instrumentation.removeMonitor(monitor)
            FileProviderProxy.releaseForward(context, first)
            FileProviderProxy.releaseForward(context, second)
            if (createdKey) AuthenticationUtility.clearProvisioningKey()
        }
    }

    @Test
    fun aFileShuttleRequestForABusyInstanceWaitsAcrossRotationAndRunsWhenTheInstallEnds() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val createdKey = !AuthenticationUtility.hasProvisioningKey()
        if (createdKey) assertNotNull(AuthenticationUtility.createProvisioningKey())
        val settings = SettingsManager.getInstance()
        val fileShuttle = settings.crossProfileFileChooserEnabled
        // Off, so File Shuttle answers its request at once with no service.
        settings.setCrossProfileFileChooserLocally(false)
        val held = HeldApk()
        val apk = forward(context, held.source)
        val installed = InstallResult()
        val answered = CountDownLatch(1)
        val monitor = instrumentation.addMonitor(DummyActivity::class.java.name, null, false)
        try {
            context.startActivity(installRequest(context, apk, installed))
            val busy = monitor.waitForActivityWithTimeout(10_000)
            assertNotNull(busy)
            assertTrue("The APK copy did not start", held.started.await(10, TimeUnit.SECONDS))

            val request = Intent(DummyActivity.START_FILE_SHUTTLE).setClass(context, DummyActivity::class.java)
                .putExtra("extra", Bundle().apply {
                    putBinder("callback", object : IFileShuttleServiceCallback.Stub() {
                        override fun callback(service: IFileShuttleService?) = answered.countDown()
                    })
                })
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            AuthenticationUtility.signIntent(request)
            context.startActivity(request)
            instrumentation.waitForIdleSync()
            // Waiting behind the install, not dropped, also after a rotation.
            assertEquals(1L, answered.count)
            instrumentation.runOnMainSync { busy.recreate() }
            instrumentation.waitForIdleSync()
            assertEquals(1L, answered.count)

            held.fail()
            assertEquals(Activity.RESULT_CANCELED, installed.await())
            assertTrue("The queued request was dropped", answered.await(10, TimeUnit.SECONDS))
        } finally {
            held.fail()
            instrumentation.removeMonitor(monitor)
            FileProviderProxy.releaseForward(context, apk)
            settings.setCrossProfileFileChooserLocally(fileShuttle)
            if (createdKey) AuthenticationUtility.clearProvisioningKey()
        }
    }

    @Test
    fun startServiceHasItsOwnActivityThatABusyDummyActivityCannotHold() {
        val context = InstrumentationRegistry.getTargetContext()
        val handlers = context.packageManager.queryIntentActivities(
            Intent(DummyActivity.START_SERVICE).setPackage(context.packageName), 0)
        assertEquals(listOf(DummyActivity.StartServiceActivity::class.java.name), handlers.map { it.activityInfo.name })
        // A new instance, with its own result, for every request.
        assertEquals(ActivityInfo.LAUNCH_MULTIPLE, handlers.single().activityInfo.launchMode)
        assertTrue(handlers.single().activityInfo.exported)
    }

    // Copies a forwarded APK into a session that is then dropped.
    private fun writes(context: Context, apk: Uri, archive: Boolean = false): Boolean {
        val installer = context.packageManager.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        try {
            installer.openSession(id).use { session ->
                try {
                    return DummyActivity.writeApks(context.contentResolver, listOf(apk), session, archive)
                } finally {
                    session.abandon()
                }
            }
        } finally {
            FileProviderProxy.releaseForward(context, apk)
        }
    }

    @Test
    fun aForwardedCopyThatDiffersFromItsDeclaredSizeIsRejected() {
        val context = InstrumentationRegistry.getTargetContext()
        val file = File(context.cacheDir, "ten-bytes.apk").apply { writeBytes(ByteArray(10) { 1 }) }
        // A stream has no file size; a regular file has one, which must not hide the declared size.
        val sources = listOf<() -> ParcelFileDescriptor>(
            {
                val pipe = ParcelFileDescriptor.createPipe()
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(ByteArray(10) { 1 }) }
                pipe[0]
            },
            { ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY) },
        )
        for (open in sources) for ((declaredSize, expected) in listOf(100L to false, 10L to true, -1L to true)) {
            assertEquals(expected, writes(context, forward(context, open(), declaredSize)))
        }
    }

    @Test
    fun anArchiveIsCopiedOnlyWholeAndWithAnApkInIt() {
        val context = InstrumentationRegistry.getTargetContext()
        val file = File(context.cacheDir, "app.apks")
        fun zip(vararg names: String, size: Int = 100_000) = ZipOutputStream(file.outputStream()).use { zip ->
            for (name in names) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(ByteArray(size) { it.toByte() })
            }
        }
        fun copied(declaredSize: Long = -1) = writes(context,
            forward(context, ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), declaredSize), archive = true)
        zip("icon.png", "base.apk", "split_config.en.apk")
        assertEquals(true, file.inputStream().use(::isApkArchive))
        assertTrue(copied())
        val whole = file.readBytes()
        file.writeBytes(whole.copyOf(whole.size / 2))
        assertFalse(copied())
        // Cut right before the second APK, where the ZIP reader sees an ordinary end.
        val header = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4)
        val entries = whole.indices.filter { i -> i + 4 <= whole.size && header.indices.all { whole[i + it] == header[it] } }
        file.writeBytes(whole.copyOf(entries[2]))
        assertFalse(copied(declaredSize = whole.size.toLong()))
        zip("base.apk", size = 0)
        assertFalse(copied())
        zip("icon.png", "splits/base-master.apk")
        assertFalse(copied())
    }

    @Test
    fun aForwardedCopyWhoseSourceReportsAnErrorIsRejected() {
        val context = InstrumentationRegistry.getTargetContext()
        // A stream with no declared size, whose writer fails after some bytes.
        val pipe = ParcelFileDescriptor.createReliablePipe()
        FileOutputStream(pipe[1].fileDescriptor).write(ByteArray(10) { 1 })
        pipe[1].closeWithError("The source failed")
        assertFalse(writes(context, forward(context, pipe[0])))
    }
}
