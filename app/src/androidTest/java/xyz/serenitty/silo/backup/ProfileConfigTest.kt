package xyz.serenitty.silo.backup

import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.ResultReceiver
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.R
import xyz.serenitty.silo.services.IGetAppsCallback
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.FakeShelterService
import xyz.serenitty.silo.util.ApplicationInfoWrapper
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.SettingsManager

@RunWith(AndroidJUnit4::class)
class ProfileConfigTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val storage = LocalStorageManager.getInstance()
    private val settings = SettingsManager.getInstance()
    private val autoFreezeList = LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE
    private lateinit var savedList: Array<String>
    private var savedAutoFreeze = false

    /** A work profile with [installed] apps, one more listed only because another profile has it. */
    private class FakeWork(vararg installed: String) : FakeShelterService() {
        val apps = installed.map { app(it, ApplicationInfo.FLAG_INSTALLED) } + app("org.example.personalonly", 0)
        val widgets = mutableListOf("org.example.mail")
        var packages = listOf("org.example.maps")
        val refreeze = mutableMapOf<String, Int>()
        var reachable = true
        var shuttleEnabled = false
        var shuttleRevision = 0L
        var restrictions = 0
        var policy = DevicePolicyManager.PERMISSION_POLICY_PROMPT
        var watcher = false
        var links = 0
        var vpn: String? = null
        var lockdown = false
        // Null lets every personal app read it.
        var calendar: List<String>? = emptyList()

        var restartFreeze = listOf<String>()
        var firewall = listOf<String>()

        // None of them installed, so there is no rule to set.
        override fun getFirewallUids(packages: MutableList<String>?) = IntArray(0)
        override fun releaseFirewallApps(uids: IntArray?) = true
        override fun getFirewallPackages(): MutableList<String> = firewall.toMutableList()
        override fun changeFirewallPackages(added: MutableList<String>?, removed: MutableList<String>?): Boolean {
            firewall = firewall + added!! - removed!!.toSet()
            return true
        }

        override fun getRestartFreezePackages(): MutableList<String> = restartFreeze.toMutableList()
        override fun setRestartFreezePackages(packages: MutableList<String>?): Boolean {
            restartFreeze = packages!!.toList()
            return true
        }
        override fun getWorkSecurityRestrictions(): Int = restrictions
        override fun setWorkSecurityRestriction(restriction: Int, blocked: Boolean): Boolean {
            restrictions = if (blocked) restrictions or restriction else restrictions and restriction.inv()
            return true
        }
        override fun getPermissionPolicy(): Int = policy
        override fun setPermissionPolicy(policy: Int): Boolean {
            this.policy = policy
            return true
        }
        override fun getPermissionWatcherState(): Int = if (watcher) IShelterService.PERMISSION_WATCHER_ON else IShelterService.PERMISSION_WATCHER_OFF
        override fun setPermissionWatcherEnabled(enabled: Boolean): Boolean {
            watcher = enabled
            return true
        }
        override fun getCrossProfileLinks(): Int = links
        override fun setCrossProfileLinks(link: Int, enabled: Boolean): Boolean {
            links = if (enabled) links or link else links and link.inv()
            return true
        }
        override fun getAlwaysOnVpnPackage(): String? = vpn
        override fun getAlwaysOnVpnLockdown(): Int = if (lockdown) IShelterService.VPN_LOCKDOWN_ON else IShelterService.VPN_LOCKDOWN_OFF
        override fun setAlwaysOnVpn(packageName: String?, lockdown: Boolean): Boolean {
            vpn = packageName
            this.lockdown = lockdown && packageName != null
            return true
        }
        override fun getCrossProfileCalendarPackages(): MutableList<String>? = calendar?.toMutableList()
        override fun setCrossProfileCalendarPackages(packages: MutableList<String>?): Boolean {
            calendar = packages!!.toList()
            return true
        }

        override fun getApps(callback: IGetAppsCallback?, showAll: Boolean, includeWorkPolicy: Boolean, deadline: Long) {
            if (reachable) callback!!.callback(apps, widgets, packages)
        }

        override fun getRefreezeNotificationSetting(packageName: String?): Int =
            refreeze[packageName] ?: IShelterService.REFREEZE_NOTIFICATION_DISABLED

        override fun setRefreezeNotificationEnabled(packageName: String?, enabled: Boolean): Boolean {
            refreeze[packageName!!] = if (enabled) IShelterService.REFREEZE_NOTIFICATION_ENABLED
                else IShelterService.REFREEZE_NOTIFICATION_DISABLED
            return true
        }

        override fun setCrossProfileWidgetProviderEnabled(pkgName: String?, enabled: Boolean): Boolean =
            if (enabled) widgets.add(pkgName!!) else widgets.remove(pkgName)

        override fun setCrossProfilePackages(packages: MutableList<String>?) {
            this.packages = packages!!.toList()
        }

        override fun isFileShuttleEnabled(): Boolean = shuttleEnabled
        override fun getFileShuttleRevision(): Long = shuttleRevision

        override fun requestCrossProfilePicking(request: Intent?, reply: ResultReceiver?) {
            reply!!.send(IShelterService.CROSS_PROFILE_PICKING_ENABLED, null)
        }

        companion object {
            fun app(packageName: String, flags: Int) = ApplicationInfoWrapper(ApplicationInfo().also {
                it.packageName = packageName
                it.flags = flags
            })
        }
    }

    @Before
    fun setUp() {
        savedList = storage.getStringList(autoFreezeList)
        savedAutoFreeze = settings.autoFreezeServiceEnabled
    }

    @After
    fun tearDown() {
        storage.setStringList(autoFreezeList, savedList)
        settings.autoFreezeServiceEnabled = savedAutoFreeze
    }

    @Test
    fun exportReadsBothProfiles() = runBlocking {
        val work = FakeWork("org.example.mail", "org.example.maps")
        work.refreeze["org.example.maps"] = IShelterService.REFREEZE_NOTIFICATION_PAUSED
        // Show All once let the framework package onto the list; a backup cannot hold it.
        storage.setStringList(autoFreezeList, arrayOf("org.example.mail", "android", "org.example.gone"))
        settings.autoFreezeServiceEnabled = true
        // The work profile reports a File Shuttle revision older than this profile's last update.
        work.shuttleRevision = settings.crossProfileFileChooserSentRevision - 1

        val payload = ProfileConfig(context, work).export()

        assertEquals(listOf(
            WorkApp("org.example.mail", autoFreeze = true, refreezeNotification = false),
            WorkApp("org.example.maps", autoFreeze = false, refreezeNotification = true),
            WorkApp("org.example.gone", autoFreeze = true, refreezeNotification = false),
        ), payload.workApps)
        assertEquals(CrossProfileAllowlists(listOf("org.example.maps"), listOf("org.example.mail")), payload.crossProfile)
        assertEquals(JsonPrimitive(true), payload.settings[LocalStorageManager.PREF_AUTO_FREEZE_SERVICE])
        assertEquals(JsonPrimitive(true), payload.settings[LocalStorageManager.PREF_CROSS_PROFILE_PICKING])
        // An unconfirmed File Shuttle value is left out.
        assertEquals(BackupPayload.SETTING_VALIDATORS.keys - LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER,
            payload.settings.keys)
        // The payload passes the codec's own validation.
        assertEquals(payload, BackupCodec.decode(BackupCodec.encodePlain(payload), null).payload)
    }

    @Test
    fun applyReplacesTheConfigurationAndListsMissingApps() = runBlocking {
        val work = FakeWork("org.example.mail", "org.example.maps")
        work.refreeze["org.example.mail"] = IShelterService.REFREEZE_NOTIFICATION_ENABLED
        storage.setStringList(autoFreezeList, arrayOf("org.example.mail"))
        settings.autoFreezeServiceEnabled = false
        val payload = BackupPayload(
            createdAt = 0,
            appVersion = "test",
            settings = mapOf(LocalStorageManager.PREF_AUTO_FREEZE_SERVICE to JsonPrimitive(true)),
            workApps = listOf(
                WorkApp("org.example.maps", autoFreeze = true, refreezeNotification = true),
                WorkApp("org.example.personalonly", autoFreeze = true),
            ),
            crossProfile = CrossProfileAllowlists(packages = listOf("org.example.mail"), widgetProviders = listOf("org.example.maps")),
        )

        val config = ProfileConfig(context, work)
        val plan = config.plan(payload)
        assertEquals(listOf("org.example.mail"), plan.interactionAdded)
        assertEquals(listOf("org.example.maps"), plan.interactionRemoved)
        assertEquals(listOf("org.example.maps"), plan.widgetsAdded)
        assertEquals(listOf("org.example.mail"), plan.widgetsRemoved)
        assertEquals(setOf(Sharing.INTERACTION, Sharing.WIDGETS), plan.widenings)
        assertEquals(listOf("org.example.maps", "org.example.personalonly"), plan.autoFreezeAdded)
        assertEquals(listOf("org.example.mail"), plan.autoFreezeRemoved)
        assertEquals(listOf("org.example.maps"), plan.refreezeAdded)
        assertEquals(listOf("org.example.mail"), plan.refreezeRemoved)
        val result = config.apply(plan, plan.widenings)

        assertTrue(settings.autoFreezeServiceEnabled)
        assertEquals(listOf("org.example.maps", "org.example.personalonly"), storage.getStringList(autoFreezeList).toList())
        assertEquals(IShelterService.REFREEZE_NOTIFICATION_DISABLED, work.refreeze["org.example.mail"])
        assertEquals(IShelterService.REFREEZE_NOTIFICATION_ENABLED, work.refreeze["org.example.maps"])
        assertEquals(listOf("org.example.maps"), work.widgets)
        // An app listed only because another profile has it is missing from Work.
        assertEquals(listOf(WorkApp("org.example.personalonly", autoFreeze = true)), result.missingWorkApps)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            assertEquals(listOf("org.example.mail"), work.packages)
            assertEquals(emptyList<Int>(), result.notApplied)
        } else {
            assertEquals(listOf(R.string.allow_cross_profile_interaction), result.notApplied)
        }
    }

    @Test
    fun sharingWidensOnlyWithOptInAndOnlyForInstalledApps() = runBlocking {
        val work = FakeWork("org.example.mail", "org.example.maps")
        val blocked = settings.blockContactsSearchingEnabled
        // A value equal to the current one stays out of the plan; a different one needs the opt-in.
        storage.setBoolean(LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING, true)
        try {
            val payload = BackupPayload(
                createdAt = 0, appVersion = "test",
                settings = mapOf(LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING to JsonPrimitive(false)),
                crossProfile = CrossProfileAllowlists(
                    packages = listOf("org.example.maps", "org.example.mail", "org.example.absent"),
                    widgetProviders = listOf("org.example.mail", "org.example.absent"),
                ),
            )
            val config = ProfileConfig(context, work)
            val plan = config.plan(payload)
            assertEquals(setOf(Sharing.CONTACT_SEARCH, Sharing.INTERACTION), plan.widenings)
            assertEquals(listOf("org.example.absent"), plan.notInstalledGrants)

            config.apply(plan, emptySet())
            assertTrue(settings.blockContactsSearchingEnabled)
            assertEquals(listOf("org.example.maps"), work.packages)

            config.apply(plan, setOf(Sharing.INTERACTION))
            assertTrue(settings.blockContactsSearchingEnabled)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                assertEquals(setOf("org.example.maps", "org.example.mail"), work.packages.toSet())
            }
            assertEquals(listOf("org.example.mail"), work.widgets)
        } finally {
            storage.setBoolean(LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING, blocked)
        }
    }

    @Test
    fun workSecurityTightensOnItsOwnAndLoosensOnlyWithOptIn() = runBlocking {
        val copy = IShelterService.WORK_SECURITY_CROSS_PROFILE_COPY
        val debugging = IShelterService.WORK_SECURITY_DEBUGGING
        val source = FakeWork("org.example.mail").apply {
            restrictions = copy or IShelterService.WORK_SECURITY_UNKNOWN_SOURCES
            policy = DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY
            links = IShelterService.LINKS_WORK_TO_PERSONAL
            vpn = "org.example.newvpn"
            lockdown = true
            calendar = listOf("org.example.calendar")
            restartFreeze = listOf("org.example.chat")
        }
        val payload = ProfileConfig(context, source).export()
        assertEquals(payload, BackupCodec.decode(BackupCodec.encodePlain(payload), null).payload)

        val work = FakeWork("org.example.mail").apply {
            restrictions = debugging
            vpn = "org.example.oldvpn"
        }
        val config = ProfileConfig(context, work)
        val plan = config.plan(payload)
        assertEquals(setOf(Sharing.PROTECTION, Sharing.VPN, Sharing.LINKS, Sharing.CALENDAR), plan.widenings)

        config.apply(plan, emptySet())
        assertEquals(copy or debugging or IShelterService.WORK_SECURITY_UNKNOWN_SOURCES, work.restrictions)
        assertEquals(DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY, work.policy)
        assertEquals(0, work.links)
        assertEquals(emptyList<String>(), work.calendar)
        assertEquals(source.restartFreeze, work.restartFreeze)
        // Lockdown tightens the VPN that stays.
        assertEquals("org.example.oldvpn" to true, work.vpn to work.lockdown)

        // The VPN is its own choice.
        config.apply(plan, setOf(Sharing.VPN))
        assertEquals("org.example.newvpn", work.vpn)
        assertTrue(work.restrictions and debugging != 0)

        config.apply(plan, plan.widenings)
        assertEquals(source.restrictions, work.restrictions)
        assertEquals(source.links, work.links)
        assertEquals(source.calendar, work.calendar)
        assertEquals("org.example.newvpn" to true, work.vpn to work.lockdown)

        // An empty calendar list only tightens, also when Android allows every app.
        val open = FakeWork("org.example.mail").apply { calendar = null }
        val none = payload.copy(settings = mapOf(WorkSetting.CALENDAR to JsonPrimitive("")))
        ProfileConfig(context, open).let { it.apply(it.plan(none), emptySet()) }
        assertEquals(emptyList<String>(), open.calendar)

        // Blocking unknown sources would stop Silo from cloning the app Work lacks.
        val fresh = FakeWork("org.example.maps")
        val result = ProfileConfig(context, fresh).let { it.apply(it.plan(payload), emptySet()) }
        assertEquals(listOf("org.example.mail"), result.missingWorkApps.map { it.packageName })
        assertEquals(copy, fresh.restrictions)
        assertTrue(R.string.work_security_unknown_sources in result.notApplied)
    }

    @Test
    fun anUnreachableWorkProfileChangesNothing() = runBlocking {
        val work = FakeWork("org.example.mail").apply { reachable = false }
        storage.setStringList(autoFreezeList, arrayOf("org.example.mail"))
        settings.autoFreezeServiceEnabled = false
        val payload = BackupPayload(
            createdAt = 0, appVersion = "test",
            settings = mapOf(LocalStorageManager.PREF_AUTO_FREEZE_SERVICE to JsonPrimitive(true)),
        )
        val reachable = FakeWork("org.example.mail")
        val plan = ProfileConfig(context, reachable).plan(payload)
        try {
            ProfileConfig(context, work).apply(plan, plan.widenings)
            fail("Applied without the work profile")
        } catch (e: BackupException) {
            assertEquals(BackupError.WORK_PROFILE_UNAVAILABLE, e.error)
        }
        assertFalse(settings.autoFreezeServiceEnabled)
        assertEquals(listOf("org.example.mail"), storage.getStringList(autoFreezeList).toList())
    }
}
