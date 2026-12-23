package xyz.serenitty.silo.receivers

import android.content.ComponentName
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RestartFreezeReceiverTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun theReceiverRunsBeforeTheFirstUnlockInItsOwnProcess() {
        val receiver = ComponentName(context, RestartFreezeReceiver::class.java)
        val info = context.packageManager.getReceiverInfo(receiver, 0)
        assertTrue(info.directBootAware)
        assertFalse(info.exported)
        assertEquals(context.packageName + RestartFreezeReceiver.PROCESS, info.processName)
        val boot = Intent(Intent.ACTION_LOCKED_BOOT_COMPLETED).setPackage(context.packageName)
        assertEquals(listOf(receiver.className),
            context.packageManager.queryBroadcastReceivers(boot, 0).map { it.activityInfo.name })
    }

    @Test
    fun theListIsKeptWhereItCanBeReadBeforeTheFirstUnlock() {
        val saved = RestartFreezeReceiver.packages(context)
        try {
            assertTrue(RestartFreezeReceiver.setPackages(context, listOf("org.example.chat", "org.example.mail")))
            assertEquals(setOf("org.example.chat", "org.example.mail"), RestartFreezeReceiver.packages(context))
            assertTrue(context.createDeviceProtectedStorageContext().dataDir.resolve("shared_prefs/restart_freeze.xml").exists())
        } finally {
            RestartFreezeReceiver.setPackages(context, saved)
        }
    }
}
