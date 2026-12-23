package xyz.serenitty.silo.firewall

import android.os.Build
import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.ui.FakeShelterService
import xyz.serenitty.silo.util.LocalStorageManager

/** Without a helper, so every change that needs a rule fails. */
@RunWith(AndroidJUnit4::class)
class FirewallChangeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val storage = LocalStorageManager.getInstance()
    private val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    private class FakeWork(var listed: List<String>, val waiting: List<String>) : FakeShelterService() {
        override fun getFirewallPackages() = listed.toMutableList()
        override fun getFirewallHeld() = waiting.filter { it in listed }.toMutableList()
        override fun getFirewallUids(packages: MutableList<String>?) = packages!!.map { UIDS.getValue(it) }.toIntArray()
        override fun releaseFirewallApps(uids: IntArray?) = true
        override fun changeFirewallPackages(added: MutableList<String>?, removed: MutableList<String>?): Boolean {
            listed = listed + added!! - removed!!.toSet()
            return true
        }
    }

    @After
    fun clear() = storage.remove(LocalStorageManager.PREF_FIREWALL_RULES)

    private fun save(set: Set<Int>, unsure: Set<Int>) =
        storage.setString(LocalStorageManager.PREF_FIREWALL_RULES, Firewall.Rules(set, unsure).save(boot))

    @Test
    fun aFailedBlockLeavesTheListAsItWas() {
        val work = FakeWork(listOf(MAIL), emptyList())
        assertEquals(Firewall.Result.NOT_SET_UP, Firewall.change(context, work, listOf(CHAT), block = true))
        assertEquals(listOf(MAIL), work.listed)
    }

    @Test
    fun aBlockedAppStaysListedUntilItsRuleIsGone() {
        save(setOf(UIDS.getValue(CHAT)), emptySet())
        val work = FakeWork(listOf(CHAT), emptyList())
        assertEquals(Firewall.Result.NOT_SET_UP, Firewall.change(context, work, listOf(CHAT), block = false))
        assertEquals(listOf(CHAT), work.listed)
    }

    @Test
    fun aWaitingAppCanAlwaysBeFreed() {
        val waiting = FakeWork(listOf(CHAT), listOf(CHAT))
        assertEquals(Firewall.Result.DONE, Firewall.change(context, waiting, listOf(CHAT), block = false))
        assertTrue(waiting.listed.isEmpty())

        // A change failed halfway, so the rule can be there.
        save(emptySet(), setOf(UIDS.getValue(CHAT)))
        val unsure = FakeWork(listOf(CHAT), listOf(CHAT))
        assertEquals(Firewall.Result.RULE_LEFT, Firewall.change(context, unsure, listOf(CHAT), block = false))
        assertTrue(unsure.listed.isEmpty())
        assertTrue("The rule still has to go", Firewall.isOff(unsure, context))
        save(emptySet(), emptySet())
        assertFalse(Firewall.isOff(unsure, context))

        // The rule was set, but Silo ended before the app was unfrozen.
        save(setOf(UIDS.getValue(CHAT)), emptySet())
        val blocked = FakeWork(listOf(CHAT), listOf(CHAT))
        assertEquals(Firewall.Result.RULE_LEFT, Firewall.change(context, blocked, listOf(CHAT), block = false))
        assertTrue(Firewall.isOff(blocked, context))
    }

    @Test
    fun aBackupKeepsItsListUntilTheFirewallIsSetUp() {
        val work = FakeWork(listOf(MAIL), emptyList())
        assertFalse(Firewall.restore(context, work, listOf(CHAT)))
        assertEquals(if (Firewall.supported) listOf(CHAT) else listOf(MAIL), work.listed)
        assertEquals(Build.VERSION.SDK_INT >= 33, Firewall.supported)
    }

    private companion object {
        const val CHAT = "org.example.chat"
        const val MAIL = "org.example.mail"
        val UIDS = mapOf(CHAT to 1010201, MAIL to 1010202)
    }
}
