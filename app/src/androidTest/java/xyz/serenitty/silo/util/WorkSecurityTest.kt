package xyz.serenitty.silo.util

import android.Manifest
import android.content.pm.PackageManager
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkSecurityTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun runtimePermissionsListsOnlyDangerousPermissionsWithAndroidsGrant() {
        val packages = context.packageManager
        val silo = packages.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        val permissions = WorkSecurity.runtimePermissions(silo, WorkSecurity.dangerousPermissionCheck(packages))

        assertTrue(permissions.keys.toString(), Manifest.permission.READ_EXTERNAL_STORAGE in permissions)
        // Normal permissions are granted at install and are not runtime permissions.
        assertFalse(Manifest.permission.FOREGROUND_SERVICE in permissions)
        assertFalse(Manifest.permission.NFC in permissions)
        for ((name, granted) in permissions) {
            assertEquals(name, context.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED, granted)
        }
    }

    @Test
    fun vpnAppsListsAnInstalledVpnAppWithItsLabel() {
        // The test package declares a VPN service that isn't exported, like most VPN apps.
        val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
        val app = WorkSecurity.vpnApps(context).single { it.packageName == testPackage }
        assertFalse(app.label.isNullOrEmpty())
    }

    @Test
    fun anUnknownPermissionIsNotARuntimePermission() {
        assertFalse(WorkSecurity.dangerousPermissionCheck(context.packageManager)("org.example.permission.UNKNOWN"))
    }
}
