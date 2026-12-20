package xyz.serenitty.silo.ui

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.content.pm.ApplicationInfo
import android.os.DeadObjectException
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isNotEnabled
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isOn
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.filters.SdkSuppress
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.R
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.theme.SiloTheme
import xyz.serenitty.silo.util.ApplicationInfoWrapper
import xyz.serenitty.silo.util.LocalStorageManager

@RunWith(AndroidJUnit4::class)
class SecurityScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    // A work profile that applies changes, except those listed in [refused].
    private class FakeWork(var restrictions: Int, private val refused: Int = 0) : FakeShelterService() {
        var policy = DevicePolicyManager.PERMISSION_POLICY_PROMPT
        var watcherAllowed = true
        var watcher = IShelterService.PERMISSION_WATCHER_OFF
        val workVpnApps = mutableListOf<ApplicationInfoWrapper>()
        var vpn: String? = null
        var lockdown = false
        var lockdownUnknown = false
        var vpnChanges = 0
        // A VPN app that doesn't support always-on.
        var refusedVpn: String? = null
        override fun getWorkSecurityRestrictions(): Int = restrictions
        override fun setWorkSecurityRestriction(restriction: Int, blocked: Boolean): Boolean {
            if (restriction and refused != 0) return false
            restrictions = if (blocked) restrictions or restriction else restrictions and restriction.inv()
            return true
        }
        override fun getWorkLockState(): Int = IShelterService.WORK_LOCK_SEPARATE
        override fun getPermissionPolicy(): Int = policy
        override fun setPermissionPolicy(policy: Int): Boolean {
            this.policy = policy
            return true
        }
        override fun getPermissionWatcherState(): Int = watcher
        override fun getVpnApps(): MutableList<ApplicationInfoWrapper> = workVpnApps
        override fun getAlwaysOnVpnPackage(): String? = vpn
        override fun getAlwaysOnVpnLockdown(): Int = when {
            lockdownUnknown -> IShelterService.VPN_LOCKDOWN_UNKNOWN
            lockdown -> IShelterService.VPN_LOCKDOWN_ON
            else -> IShelterService.VPN_LOCKDOWN_OFF
        }
        override fun setAlwaysOnVpn(packageName: String?, lockdown: Boolean): Boolean {
            vpnChanges++
            if (packageName != null && packageName == refusedVpn) return false
            vpn = packageName
            this.lockdown = lockdown && packageName != null
            lockdownUnknown = false
            return true
        }
        override fun setPermissionWatcherEnabled(enabled: Boolean): Boolean {
            if (!watcherAllowed) return false
            watcher = if (enabled) IShelterService.PERMISSION_WATCHER_ON else IShelterService.PERMISSION_WATCHER_OFF
            return true
        }
        var isolation = IShelterService.ISOLATION_OFF
        override fun getIsolationState() = isolation
        override fun setIsolationEnabled(enabled: Boolean): Boolean {
            isolation = if (enabled) IShelterService.ISOLATION_ON else IShelterService.ISOLATION_OFF
            restrictions = if (enabled) IShelterService.WORK_SECURITY_SCREEN_CAPTURE or
                IShelterService.WORK_SECURITY_CROSS_PROFILE_COPY else 0
            return true
        }

        var links = 0
        var calendar: List<String>? = emptyList()
        override fun getCrossProfileLinks(): Int = links
        override fun setCrossProfileLinks(link: Int, enabled: Boolean): Boolean {
            links = if (enabled) links or link else links and link.inv()
            return true
        }
        override fun getCrossProfileCalendarPackages(): MutableList<String>? = calendar?.toMutableList()
        override fun setCrossProfileCalendarPackages(packages: MutableList<String>?): Boolean {
            calendar = packages.orEmpty().toList()
            return true
        }
    }

    private fun text(id: Int) = context.getString(id)

    private fun scrollTo(id: Int) = compose.onNode(hasScrollAction()).performScrollToNode(hasText(text(id)))

    // Calls to the work profile run off the main thread; wait for the screen to show their result.
    private fun waitFor(matcher: SemanticsMatcher) = compose.waitUntil(5_000) {
        compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
    }

    private fun on(id: Int) = hasText(text(id)) and isOn() and isEnabled()

    private fun off(id: Int) = hasText(text(id)) and isOff() and isEnabled()

    @Test
    fun isolationNeedsConfirmationAndLocksOnlyConflictingControlsUntilRestore() {
        val storage = LocalStorageManager.getInstance()
        val previous = storage.getLong(LocalStorageManager.PREF_WORK_PROFILE_SERIAL, -1)
        storage.setLong(LocalStorageManager.PREF_WORK_PROFILE_SERIAL, 27)
        val work = FakeWork(0)
        try {
            compose.setContent { SiloTheme { SecurityScreen(work, onBack = {}, onDisconnected = {}) } }
            waitFor(off(R.string.strict_isolation))
            compose.onNode(off(R.string.strict_isolation)).performClick()
            compose.onNodeWithText(text(R.string.cancel)).performClick()
            assertFalse(storage.isolated)
            compose.onNode(off(R.string.strict_isolation)).performClick()
            compose.onNodeWithText(text(R.string.strict_isolation_on)).performClick()
            waitFor(on(R.string.strict_isolation))
            assertTrue(storage.isolated)
            compose.onNodeWithText(text(R.string.work_security_copy)).assertIsNotEnabled()
            compose.onNode(off(R.string.work_security_debugging)).assertExists()
            compose.onNode(on(R.string.strict_isolation)).performClick()
            compose.onNodeWithText(text(R.string.strict_isolation_restore)).performClick()
            waitFor(off(R.string.strict_isolation))
            assertFalse(storage.isolated)
            compose.onNode(off(R.string.work_security_copy)).assertExists()
        } finally {
            storage.setPersonalIsolation(false)
            storage.setLong(LocalStorageManager.PREF_WORK_PROFILE_SERIAL, previous)
        }
    }

    @Test
    fun switchesShowWhatTheWorkProfileReportsAfterEachChange() {
        val work = FakeWork(IShelterService.WORK_SECURITY_SCREEN_CAPTURE,
            refused = IShelterService.WORK_SECURITY_DEBUGGING)
        compose.setContent { SiloTheme { SecurityScreen(work, onBack = {}, onDisconnected = {}) } }

        waitFor(on(R.string.work_security_screen_capture))
        compose.onNodeWithText(text(R.string.work_security_copy)).assertIsOff().performClick()
        waitFor(on(R.string.work_security_copy))
        assertEquals(IShelterService.WORK_SECURITY_SCREEN_CAPTURE or IShelterService.WORK_SECURITY_CROSS_PROFILE_COPY,
            work.restrictions)

        // Android refused: the switch stays as the work profile reports it.
        compose.onNodeWithText(text(R.string.work_security_debugging)).performClick()
        waitFor(off(R.string.work_security_debugging))

        scrollTo(R.string.work_lock)
        compose.onNodeWithText(text(R.string.work_lock_separate)).assertExists()

        scrollTo(R.string.permission_policy_auto_deny)
        compose.onNodeWithText(text(R.string.permission_policy_prompt)).assertIsSelected()
        compose.onNodeWithText(text(R.string.permission_policy_auto_deny)).performClick()
        waitFor(hasText(text(R.string.permission_policy_auto_deny)) and isSelected() and isEnabled())
        compose.onNodeWithText(text(R.string.permission_policy_prompt)).assertIsNotSelected()
        assertEquals(DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY, work.policy)
    }

    private fun vpnApp(packageName: String, label: String) =
        ApplicationInfoWrapper(ApplicationInfo().apply {
            this.packageName = packageName
            nonLocalizedLabel = label
        }, context.packageManager)

    private fun vpnSummary(label: String, packageName: String) =
        context.getString(R.string.always_on_vpn_app_summary, label, packageName)

    private fun chooseVpn(label: String, packageName: String, lockdown: Boolean) {
        compose.onNodeWithText(text(R.string.always_on_vpn_app)).performClick()
        compose.onNodeWithText(vpnSummary(label, packageName)).performClick()
        // The confirmation names the app by its package, and sets lockdown in the same change.
        compose.onNodeWithText(context.getString(R.string.always_on_vpn_confirm_text, packageName)).assertExists()
        if (lockdown) {
            compose.onNode(hasText(text(R.string.always_on_vpn_lockdown)) and hasAnyAncestor(isDialog())).performClick()
        }
        compose.onNodeWithText(text(R.string.always_on_vpn_confirm)).performClick()
    }

    @Test
    fun alwaysOnVpnShowsTheWorkProfilesReadback() {
        val work = FakeWork(0).apply {
            workVpnApps += vpnApp("org.example.vpn", "Example VPN")
            workVpnApps += vpnApp("org.example.legacy", "Legacy VPN")
            refusedVpn = "org.example.legacy"
        }
        compose.setContent { SiloTheme { SecurityScreen(work, onBack = {}, onDisconnected = {}) } }
        scrollTo(R.string.always_on_vpn_note)
        waitFor(hasText(text(R.string.always_on_vpn_off)) and isEnabled())
        // Lockdown needs an app.
        compose.onNode(hasText(text(R.string.always_on_vpn_lockdown)) and isOff()).assertIsNotEnabled()

        chooseVpn("Example VPN", "org.example.vpn", lockdown = true)
        waitFor(on(R.string.always_on_vpn_lockdown))
        compose.onNodeWithText(vpnSummary("Example VPN", "org.example.vpn")).assertExists()
        assertEquals("org.example.vpn", work.vpn)
        assertTrue(work.lockdown)
        assertEquals(1, work.vpnChanges)

        // Android refused: the row keeps the app the work profile reports.
        chooseVpn("Legacy VPN", "org.example.legacy", lockdown = false)
        waitFor(hasText(text(R.string.always_on_vpn_app)) and isEnabled())
        waitFor(on(R.string.always_on_vpn_lockdown))
        compose.onNodeWithText(vpnSummary("Example VPN", "org.example.vpn")).assertExists()
        assertEquals("org.example.vpn", work.vpn)

        compose.onNodeWithText(text(R.string.always_on_vpn_lockdown)).performClick()
        waitFor(off(R.string.always_on_vpn_lockdown))
        assertFalse(work.lockdown)

        compose.onNodeWithText(text(R.string.always_on_vpn_app)).performClick()
        compose.onNodeWithText(text(R.string.always_on_vpn_off)).performClick()
        waitFor(hasText(text(R.string.always_on_vpn_lockdown)) and isOff() and isNotEnabled())
        compose.onNodeWithText(text(R.string.always_on_vpn_off)).assertExists()
        assertNull(work.vpn)
        assertFalse(work.lockdown)
    }

    @Test
    fun lockdownThatAndroidDoesNotReportIsShownAsUnknownUntilChosen() {
        val work = FakeWork(0).apply {
            workVpnApps += vpnApp("org.example.vpn", "Example VPN")
            vpn = "org.example.vpn"
            lockdownUnknown = true
        }
        compose.setContent { SiloTheme { SecurityScreen(work, onBack = {}, onDisconnected = {}) } }
        scrollTo(R.string.always_on_vpn_note)
        waitFor(hasText(text(R.string.always_on_vpn_lockdown_unknown)) and isOff() and isEnabled())
        compose.onNodeWithText(text(R.string.always_on_vpn_lockdown)).performClick()
        waitFor(on(R.string.always_on_vpn_lockdown))
        assertTrue(work.lockdown)
        assertEquals("org.example.vpn", work.vpn)
    }

    @Test
    fun theWatcherStaysOffWhenTheWorkProfileCannotNotify() {
        val work = FakeWork(0).apply { watcherAllowed = false }
        compose.setContent { SiloTheme { SecurityScreen(work, onBack = {}, onDisconnected = {}) } }
        scrollTo(R.string.permission_watcher)
        waitFor(off(R.string.permission_watcher))
        compose.onNodeWithText(text(R.string.permission_watcher)).performClick()
        waitFor(hasText(text(R.string.permission_watcher_needs_notifications).take(20), substring = true))
        compose.onNodeWithText(text(android.R.string.ok)).performClick()
        waitFor(off(R.string.permission_watcher))

        work.watcherAllowed = true
        compose.onNodeWithText(text(R.string.permission_watcher)).performClick()
        waitFor(on(R.string.permission_watcher))
        assertEquals(IShelterService.PERMISSION_WATCHER_ON, work.watcher)
    }

    @Test
    fun linkSwitchesShowTheSavedChoiceAndWhetherAndroidRoutesIt() {
        val work = FakeWork(0)
        val linkActivity = ComponentName(context, CrossProfileLinkActivity::class.java)
        compose.setContent { SiloTheme { SecurityScreen(work, onBack = {}, onDisconnected = {}) } }
        scrollTo(R.string.links_personal_to_work)
        waitFor(off(R.string.links_work_to_personal))
        compose.onNodeWithText(text(R.string.links_work_to_personal)).performSemanticsAction(SemanticsActions.OnClick)
        waitFor(on(R.string.links_work_to_personal))
        assertEquals(IShelterService.LINKS_WORK_TO_PERSONAL, work.links)

        // Work saved it, but without a work profile Android has no route for Silo's request: the choice shows as on
        // and suspended, so it can still be withdrawn.
        compose.onNodeWithText(text(R.string.links_personal_to_work)).performSemanticsAction(SemanticsActions.OnClick)
        waitFor(hasText(text(R.string.links_personal_to_work)) and hasText(text(R.string.links_suspended))
            and isOn() and isEnabled())
        assertTrue(work.links and IShelterService.LINKS_PERSONAL_TO_WORK != 0)

        compose.onNodeWithText(text(R.string.links_personal_to_work)).performSemanticsAction(SemanticsActions.OnClick)
        waitFor(off(R.string.links_personal_to_work))
        assertEquals(IShelterService.LINKS_WORK_TO_PERSONAL, work.links)
        assertNotEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            context.packageManager.getComponentEnabledSetting(linkActivity))

        // Each route changes on its own.
        compose.onNodeWithText(text(R.string.links_work_to_personal)).performSemanticsAction(SemanticsActions.OnClick)
        waitFor(off(R.string.links_work_to_personal))
        assertEquals(0, work.links)
    }

    @Test
    fun aSuspendedWorkToPersonalChoiceStaysOnAndCanBeWithdrawn() {
        val work = FakeWork(0).apply {
            links = IShelterService.LINKS_WORK_TO_PERSONAL or IShelterService.LINKS_WORK_TO_PERSONAL_SUSPENDED
        }
        compose.setContent { SiloTheme { SecurityScreen(work, onBack = {}, onDisconnected = {}) } }
        scrollTo(R.string.links_personal_to_work)
        waitFor(hasText(text(R.string.links_work_to_personal)) and hasText(text(R.string.links_suspended))
            and isOn() and isEnabled())
        compose.onNodeWithText(text(R.string.links_work_to_personal)).performSemanticsAction(SemanticsActions.OnClick)
        waitFor(off(R.string.links_work_to_personal))
        assertEquals(0, work.links and IShelterService.LINKS_WORK_TO_PERSONAL)
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q)
    fun calendarAccessIsGrantedAfterConfirmationAndRevokedPerApp() {
        // The test APK asks for calendar access, so it is a choice.
        val testPackage = InstrumentationRegistry.getInstrumentation().context.packageName
        val work = FakeWork(0)
        compose.setContent { SiloTheme { SecurityScreen(work, onBack = {}, onDisconnected = {}) } }
        scrollTo(R.string.work_calendar_note)
        waitFor(hasText(text(R.string.work_calendar_none)))
        waitFor(hasText(text(R.string.work_calendar_add)) and isEnabled())
        compose.onNodeWithText(text(R.string.work_calendar_add)).performClick()
        waitFor(hasText(testPackage, substring = true) and isEnabled())
        compose.onNode(hasText(testPackage, substring = true)).performClick()
        compose.onNodeWithText(text(R.string.work_calendar_allow)).performClick()
        // The button names the app for screen readers.
        val packages = context.packageManager
        val revoke = context.getString(R.string.work_calendar_revoke_app,
            packages.getApplicationLabel(packages.getApplicationInfo(testPackage, 0)).toString())
        waitFor(hasContentDescription(revoke) and isEnabled())
        assertEquals(listOf(testPackage), work.calendar)
        compose.onNodeWithText(text(R.string.work_calendar_none)).assertDoesNotExist()

        compose.onNode(hasContentDescription(revoke)).performClick()
        waitFor(hasText(text(R.string.work_calendar_none)))
        assertEquals(emptyList<String>(), work.calendar)
    }

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q)
    fun calendarAccessForEveryAppCanOnlyBeRevoked() {
        val work = FakeWork(0).apply { calendar = null }
        compose.setContent { SiloTheme { SecurityScreen(work, onBack = {}, onDisconnected = {}) } }
        waitFor(hasText(text(R.string.strict_isolation_calendar)) and isNotEnabled())
        scrollTo(R.string.work_calendar_note)
        waitFor(hasText(text(R.string.work_calendar_every_app)))
        compose.onNodeWithText(text(R.string.work_calendar_add)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.work_calendar_revoke)).performClick()
        waitFor(hasText(text(R.string.work_calendar_none)))
        assertEquals(emptyList<String>(), work.calendar)
        scrollTo(R.string.strict_isolation)
        waitFor(off(R.string.strict_isolation))
    }

    @Test
    fun aDeadWorkServiceReportsDisconnectionOnce() {
        val dead = object : FakeShelterService() {
            override fun getWorkSecurityRestrictions(): Int = throw DeadObjectException()
        }
        var disconnections = 0
        compose.setContent { SiloTheme { SecurityScreen(dead, onBack = {}, onDisconnected = { disconnections++ }) } }
        waitFor(hasText(text(R.string.work_security_unavailable)))
        assertEquals(1, disconnections)
        // Without an answer from Work, the calendar list isn't presented as empty.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            scrollTo(R.string.work_calendar_unverified)
            compose.onNodeWithText(text(R.string.work_calendar_none)).assertDoesNotExist()
        }
    }
}
