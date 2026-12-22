@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.services

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.provider.DocumentsContract.Document
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.ShelterApplication
import xyz.serenitty.silo.util.LocalStorageManager
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class FileShuttleServiceTest {
    private val context = InstrumentationRegistry.getTargetContext()
    private val storage = LocalStorageManager.getInstance()
    private var binder: IBinder? = null
    private var bound = false
    private var fileShuttleWasEnabled = false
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
        fileShuttleWasEnabled = storage.getBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER)
        storage.setBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER, true)
        // Released in tearDown even when binding or the wait fails, as bindService requires.
        bound = true
        assertTrue(context.bindService(Intent(context, FileShuttleService::class.java), connection, Context.BIND_AUTO_CREATE))
        assertTrue(connected.await(10, TimeUnit.SECONDS))
    }

    @After
    fun tearDown() {
        if (bound) context.unbindService(connection)
        storage.setBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER, fileShuttleWasEnabled)
    }

    // Binds through the application, as DummyActivity does, and returns the new Binder.
    private fun bindThroughApplication(): IBinder {
        val bound = CountDownLatch(1)
        var service: IBinder? = null
        val app = context.applicationContext as ShelterApplication
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            app.bindFileShuttleService(object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    service = binder
                    bound.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName) {}
            })
        }
        assertTrue(bound.await(10, TimeUnit.SECONDS))
        return service!!
    }

    // Goes through onTransact as a call from the other profile would; a local interface call would not.
    private fun ping() {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(IFileShuttleService::class.java.name)
            assertTrue(binder!!.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0))
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    @Test
    fun connectedBinderRefusesCallsOnceFileShuttleIsOff() {
        ping()
        storage.setBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER, false)
        try {
            ping()
            fail("File Shuttle served a call while off")
        } catch (expected: SecurityException) {
        }
    }

    @Test
    fun createdFilesGetOnlyKnownExtensionsAndMetadataFollowsTheDisk() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        // Any app may add files to Download, so this needs no all-files access. Granting it here could not
        // be undone: revoking it kills this process.
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).absolutePath
        var dir: String? = null
        try {
            val shuttle = IFileShuttleService.Stub.asInterface(binder)
            dir = shuttle.createFile(downloads, Document.MIME_TYPE_DIR, "silo-test-${UUID.randomUUID()}")
            assertNotNull(dir)
            assertEquals("$dir/plain", shuttle.createFile(dir, "application/x-silo-unknown", "plain"))
            val note = shuttle.createFile(dir, "text/plain", "note")
            assertEquals("$dir/note.txt", note)

            val flags = shuttle.loadFileMeta(note)!![Document.COLUMN_FLAGS] as Int
            assertTrue(flags and Document.FLAG_SUPPORTS_WRITE != 0)
            // A taken name gets a number, and a rename never replaces another file.
            assertEquals("$dir/note (1).txt", shuttle.createFile(dir, "text/plain", "note.txt"))
            assertEquals("$dir/scan.jpeg", shuttle.createFile(dir, "image/jpeg", "scan.jpeg"))
            assertNull(shuttle.renameFile("$dir/note (1).txt", "note.txt"))
            assertEquals(listOf("$dir/renamed.txt", dir), shuttle.renameFile("$dir/note (1).txt", "renamed.txt")!!.toList())
            assertNull(shuttle.loadFileMeta("$dir/note (1).txt"))
            assertNotNull(shuttle.deleteFile(note))
            assertNull(shuttle.loadFileMeta(note))
        } finally {
            dir?.let { File(it).deleteRecursively() }
        }
    }

    @Test
    fun aLargeFolderIsListedInPages() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val dir = File(downloads, "silo-test-${UUID.randomUUID()}")
        assertTrue(dir.mkdir())
        try {
            val names = (0..FileShuttleService.PAGE_FILES).map { "file$it" }.onEach { assertTrue(File(dir, it).createNewFile()) }
            val shuttle = IFileShuttleService.Stub.asInterface(binder)
            fun page(after: String?) = shuttle.loadFiles(dir.path, after)
                ?.map { (it as Map<*, *>)[Document.COLUMN_DISPLAY_NAME] as String }
            val first = page(null)!!
            assertEquals(FileShuttleService.PAGE_FILES, first.size)
            // A file that appears or goes between pages neither repeats nor hides the others.
            assertTrue(File(dir, "a-new").createNewFile())
            assertTrue(File(dir, first[1]).delete())
            val second = page(first.last())!!
            assertEquals(names.sorted(), first + second)
            assertNull(page(second.last()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aBinderKeptFromADestroyedInstanceCannotStopANewerOne() {
        val old = IFileShuttleService.Stub.asInterface(binder)
        context.unbindService(connection)
        bound = false
        val app = context.applicationContext as ShelterApplication
        try {
            var current = bindThroughApplication()
            val deadline = SystemClock.elapsedRealtime() + 10_000
            while (current === old.asBinder() && SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(200)
                current = bindThroughApplication()
            }
            assertNotSame(old.asBinder(), current)
            val newer = IFileShuttleService.Stub.asInterface(current)

            old.ping()
            // Outlast the idle timeout while keeping the newer instance busy. The timeout runs on a Handler,
            // so count on its clock, which wall-clock changes do not move.
            val end = SystemClock.uptimeMillis() + FileShuttleService.TIMEOUT + 3_000
            while (SystemClock.uptimeMillis() < end) {
                newer.ping()
                Thread.sleep(2_000)
            }
            // A new bind reaches the same instance only if nothing unbound it.
            val check = CountDownLatch(1)
            var reached: IBinder? = null
            val probe = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    reached = service
                    check.countDown()
                }

                override fun onServiceDisconnected(name: ComponentName) {}
            }
            assertTrue(context.bindService(Intent(context, FileShuttleService::class.java), probe, Context.BIND_AUTO_CREATE))
            try {
                assertTrue(check.await(10, TimeUnit.SECONDS))
            } finally {
                context.unbindService(probe)
            }
            assertTrue("A destroyed instance unbound the newer connection", reached === current)
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { app.unbindFileShuttleService() }
        }
    }
}
