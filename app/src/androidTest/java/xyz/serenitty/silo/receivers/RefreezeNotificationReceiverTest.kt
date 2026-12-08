@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.receivers

import android.content.ComponentName
import android.content.Context
import android.os.Build
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.util.Utility

@RunWith(AndroidJUnit4::class)
class RefreezeNotificationReceiverTest {
    private val context: Context = InstrumentationRegistry.getTargetContext()

    @Test
    fun actionTargetsAnExplicitNonExportedReceiver() {
        val intent = RefreezeNotificationReceiver.actionIntent(context, "com.example.workapp")
        val receiver = ComponentName(context, RefreezeNotificationReceiver::class.java)
        assertEquals(receiver, intent.component)
        assertFalse(context.packageManager.getReceiverInfo(receiver, 0).exported)
    }

    @Test
    fun packageHashCollisionsDoNotAliasNotificationsOrActions() {
        val firstPackage = "com.example.Aa"
        val secondPackage = "com.example.BB"
        assertEquals(firstPackage.hashCode(), secondPackage.hashCode())
        assertNotEquals(RefreezeNotificationReceiver.notificationTag(firstPackage),
            RefreezeNotificationReceiver.notificationTag(secondPackage))

        val first = RefreezeNotificationReceiver.createAction(context, firstPackage, 1)
        val second = RefreezeNotificationReceiver.createAction(context, secondPackage, 1)
        val replacement = RefreezeNotificationReceiver.createAction(context, firstPackage, 1)
        try {
            assertNotEquals(first, second)
            assertNotEquals(first, replacement)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) assertTrue(replacement.isImmutable)
        } finally {
            first.cancel()
            second.cancel()
            replacement.cancel()
        }
    }

    @Test
    fun personalProfileCannotSetOptIn() {
        assumeFalse(Utility.isWorkProfileOwner(context))
        assertFalse(RefreezeNotificationReceiver.setEnabled(context, "com.example.workapp", true))
        assertEquals(IShelterService.REFREEZE_NOTIFICATION_UNAVAILABLE,
            RefreezeNotificationReceiver.getSetting(context, "com.example.workapp"))
    }

    @Test
    fun controllerSystemAndMissingPackagesCannotBeOptedIn() {
        for (packageName in arrayOf(context.packageName, "android", "com.example.missingapp")) {
            assertFalse(RefreezeNotificationReceiver.setEnabled(context, packageName, true))
        }
    }
}
