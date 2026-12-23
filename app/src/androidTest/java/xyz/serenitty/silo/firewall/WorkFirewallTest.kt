package xyz.serenitty.silo.firewall

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkFirewallTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    // Not installed, so Android refuses to freeze it here.
    private val app = "org.example.chat"

    @Before
    @After
    fun clear() {
        WorkFirewall.setPackages(context, emptyList())
    }

    @Test
    fun partsOfAndroidAreLeftOut() {
        assertTrue(WorkFirewall.setPackages(context, listOf(app, "android", "com.android.settings")))
        assertEquals(setOf(app), WorkFirewall.packages(context))
        assertEquals(0, WorkFirewall.uids(context, listOf(app)).size)
        WorkFirewall.hold(context, "com.android.settings")
        assertEquals(setOf(app), WorkFirewall.packages(context))
    }

    @Test
    fun aHeldAppIsFreeOnceItMayUseTheNetworkOrIsBlocked() {
        WorkFirewall.hold(context, app)
        assertEquals(setOf(app), WorkFirewall.packages(context))
        assertEquals(setOf(app), WorkFirewall.held(context))
        assertTrue(WorkFirewall.setPackages(context, emptyList()))
        assertEquals(emptySet<String>(), WorkFirewall.held(context))

        WorkFirewall.hold(context, context.packageName)
        assertTrue(WorkFirewall.release(context, IntArray(0)))
        assertEquals("Not blocked yet", setOf(context.packageName), WorkFirewall.held(context))
        assertTrue(WorkFirewall.release(context, WorkFirewall.uids(context, listOf(context.packageName))))
        assertEquals(emptySet<String>(), WorkFirewall.held(context))
        assertEquals("Still blocked", setOf(context.packageName), WorkFirewall.packages(context))
    }

    @Test
    fun theListIsKeptWhereItCanBeReadBeforeTheFirstUnlock() {
        assertTrue(WorkFirewall.setPackages(context, listOf(app)))
        assertTrue(context.createDeviceProtectedStorageContext().dataDir.resolve("shared_prefs/firewall.xml").exists())
    }
}
