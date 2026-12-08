package xyz.serenitty.silo.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplaceAlwaysOnVpnTest {
    // Android's always-on VPN state; [refused] apps are turned off first and then refused, as Android 9 does.
    private class FakeVpn(var app: String?, var lockdown: Boolean, val refused: String) {
        fun apply(packageName: String?, lockdown: Boolean): Boolean {
            if (packageName == refused) {
                app = null
                this.lockdown = false
                return false
            }
            app = packageName
            this.lockdown = lockdown
            return true
        }

        fun replace(packageName: String?, lockdown: Boolean) =
            replaceAlwaysOnVpn(app, this.lockdown, { app }, ::apply, packageName, lockdown)
    }

    @Test
    fun aRefusedAppPutsThePreviousVpnAndLockdownBack() {
        val vpn = FakeVpn("org.example.vpn", lockdown = true, refused = "org.example.legacy")
        assertFalse(vpn.replace("org.example.legacy", lockdown = true))
        assertEquals("org.example.vpn", vpn.app)
        assertTrue(vpn.lockdown)
    }

    @Test
    fun anAcceptedAppReplacesThePreviousVpn() {
        val vpn = FakeVpn("org.example.vpn", lockdown = true, refused = "org.example.legacy")
        assertTrue(vpn.replace("org.example.other", lockdown = false))
        assertEquals("org.example.other", vpn.app)
        assertFalse(vpn.lockdown)
    }
}
