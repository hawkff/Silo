package xyz.serenitty.silo.ui

import android.app.admin.DevicePolicyManager
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceOwnerAppsAccessTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test(expected = SecurityException::class)
    fun listingRequiresTheDeviceOwner() {
        assumeFalse(context.getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(context.packageName))
        DeviceOwnerApps(context).list()
    }

    @Test(expected = SecurityException::class)
    fun freezingRequiresTheDeviceOwner() {
        assumeFalse(context.getSystemService(DevicePolicyManager::class.java).isDeviceOwnerApp(context.packageName))
        DeviceOwnerApps(context).setFrozen("com.android.settings", true)
    }
}
