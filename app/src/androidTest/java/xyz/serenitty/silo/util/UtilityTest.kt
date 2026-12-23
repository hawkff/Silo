@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.util

import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.UserHandle
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UtilityTest {
    private val context = InstrumentationRegistry.getTargetContext()

    @Test
    fun onlySiloInThisProfileGroupIsASiloCaller() {
        assertTrue(Utility.isSiloCaller(context, Process.myUid()))
        assertFalse(Utility.isSiloCaller(context, Process.SYSTEM_UID))
        assertFalse(Utility.isSiloCaller(context, SHELL_UID))
        // Silo's app ID in a user outside this profile group.
        assertFalse(Utility.isSiloCaller(context, Process.myUid() + 99 * PER_USER_RANGE))
    }

    @Test
    fun isSiloUidRequiresSiloInTheGivenProfile() {
        val me = Process.myUserHandle()
        assertTrue(Utility.isSiloUid(Process.myUid(), me))
        assertFalse(Utility.isSiloUid(Process.myUid(), null))
        // The next user ID is never the one this test runs in.
        val otherUser = UserHandle.getUserHandleForUid((Process.myUid() / PER_USER_RANGE + 1) * PER_USER_RANGE)
        assertFalse(Utility.isSiloUid(Process.myUid(), otherUser))
        assertFalse(Utility.isSiloUid(SHELL_UID, me))
    }

    @Test
    fun webLinkAcceptsOnlyHttpAndHttpsAddressesWithAHost() {
        assertEquals("https://example.com/a?b=c#d", Utility.webLink("https://example.com/a?b=c#d").toString())
        assertEquals("http", Utility.webLink("HTTP://example.com")?.scheme)
        for (rejected in listOf(null, "", "example.com", "https://", "https:///path", "file:///sdcard/a.html",
                "intent://example.com#Intent;scheme=https;end", "javascript:alert(1)", "content://example/a",
                "https://name@example.com", "https://example.com/\npath", "https://example.com\\path")) {
            assertNull(rejected, Utility.webLink(rejected))
        }
    }

    @Test
    fun withoutAWorkProfileNoLinkRouteReachesWork() {
        // The test devices have no work profile, so Android forwards neither Silo's link request nor web links.
        assertFalse(Utility.hasProfileRoute(context, android.content.Intent(xyz.serenitty.silo.ui.DummyActivity.OPEN_LINK_IN_WORK)))
        assertFalse(Utility.hasProfileRoute(context,
            android.content.Intent(xyz.serenitty.silo.ui.DummyActivity.OPEN_LINK_IN_PERSONAL)))
    }

    @Test
    fun savingThePackageStateChangesTheMarkerEachTimeAndNeverEnablesIt() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        val marker = ComponentName(context, "xyz.serenitty.silo.StateMarker")
        val packages = context.packageManager
        // Android saves only when the setting changes.
        val settings = List(3) {
            Utility.savePackageState(context)
            packages.getComponentEnabledSetting(marker)
        }
        assertEquals(settings[0], settings[2])
        assertNotEquals(settings[0], settings[1])
        assertFalse(PackageManager.COMPONENT_ENABLED_STATE_ENABLED in settings)
    }

    private companion object {
        const val SHELL_UID = 2000
        const val PER_USER_RANGE = 100_000
    }

    @Test
    fun onlySiloInTheExactPairedProfileIsThePairedSilo() {
        val me = Process.myUserHandle()
        val myUser = Process.myUid() / PER_USER_RANGE
        val appId = Process.myUid() % PER_USER_RANGE
        val paired = UserHandle.getUserHandleForUid((myUser + 1) * PER_USER_RANGE)
        val sibling = UserHandle.getUserHandleForUid((myUser + 2) * PER_USER_RANGE)
        val pairedSilo = (myUser + 1) * PER_USER_RANGE + appId
        val siblingSilo = (myUser + 2) * PER_USER_RANGE + appId
        assertTrue(Utility.isPairedSilo(pairedSilo, paired, me))
        assertFalse(Utility.isPairedSilo(siblingSilo, paired, me))
        assertFalse(Utility.isPairedSilo(pairedSilo, sibling, me))
        assertFalse(Utility.isPairedSilo(Process.myUid(), me, me))
        assertFalse(Utility.isPairedSilo(pairedSilo, null, me))
    }

    @Test
    fun aMissingStaleOrOwnPairingSerialAcceptsNoCaller() {
        val storage = LocalStorageManager.getInstance()
        val key = LocalStorageManager.PREF_WORK_PROFILE_SERIAL
        val saved = storage.getLong(key, -1)
        val users = context.getSystemService(android.os.UserManager::class.java)
        try {
            storage.remove(key)
            assertNull(Utility.pairedProfile(context))
            assertFalse(Utility.isPairedSilo(context, Process.myUid()))
            storage.setLong(key, 987_654_321)
            assertNull(Utility.pairedProfile(context))
            assertFalse(Utility.isPairedSilo(context, Process.myUid()))
            storage.setLong(key, users.getSerialNumberForUser(Process.myUserHandle()))
            assertFalse(Utility.isPairedSilo(context, Process.myUid()))
        } finally {
            if (saved < 0) storage.remove(key) else storage.setLong(key, saved)
        }
    }
}
