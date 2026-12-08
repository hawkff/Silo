package xyz.serenitty.silo.ui

import android.content.pm.ApplicationInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceOwnerAppsTest {
    private val self = "xyz.serenitty.silo"

    @Test
    fun onlyUserAppsOutsideTheKeptSetCanBeFrozen() {
        val kept = setOf("org.example.launcher", "org.example.admin")
        assertTrue(DeviceOwnerApps.isFreezable("org.example.app", 0, self, kept))
        assertTrue(DeviceOwnerApps.isFreezable("org.example.app", ApplicationInfo.FLAG_INSTALLED, self, kept))
        assertFalse(DeviceOwnerApps.isFreezable(self, 0, self, kept))
        assertFalse(DeviceOwnerApps.isFreezable("org.example.launcher", 0, self, kept))
        assertFalse(DeviceOwnerApps.isFreezable("org.example.admin", 0, self, kept))
        assertFalse(DeviceOwnerApps.isFreezable("org.example.system", ApplicationInfo.FLAG_SYSTEM, self, kept))
        // An updated system app keeps FLAG_SYSTEM.
        assertFalse(DeviceOwnerApps.isFreezable("org.example.system",
            ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP, self, kept))
    }
}
