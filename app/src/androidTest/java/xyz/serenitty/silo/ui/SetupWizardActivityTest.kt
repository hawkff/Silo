package xyz.serenitty.silo.ui

import android.app.admin.DevicePolicyManager
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.util.AuthenticationUtility
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.Utility

@RunWith(AndroidJUnit4::class)
class SetupWizardActivityTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun provisioningSuccessWithoutRouteKeepsKeyOnReopenAndRecheck() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        assumeFalse(Utility.isProfileOwner(context))
        val hasRoute = try {
            Utility.transferIntentToProfileUnsigned(context, Intent(DummyActivity.TRY_START_SERVICE))
            true
        } catch (e: IllegalStateException) {
            false
        }
        assumeFalse(hasRoute)

        LocalStorageManager.initialize(object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences("pending_setup_test_$name", mode)
        })
        val storage = LocalStorageManager.getInstance()
        var wizard: SetupWizardActivity? = null
        try {
            storage.setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false)
            val key = AuthenticationUtility.createProvisioningKey()
            assertNotNull(key)

            val firstLaunch = openWizard()
            wizard = firstLaunch
            instrumentation.runOnMainSync { firstLaunch.setupProfileCb(true) }
            assertTrue(storage.getBoolean(LocalStorageManager.PREF_IS_SETTING_UP))
            closeWizard(firstLaunch)

            val reopened = openWizard()
            wizard = reopened
            instrumentation.runOnMainSync {
                assertEquals(SetupStep.PENDING, reopened.step)
                reopened.checkAgain()
                assertFalse(reopened.isFinishing)
            }
            assertTrue(storage.getBoolean(LocalStorageManager.PREF_IS_SETTING_UP))
            assertEquals(key, storage.getString(LocalStorageManager.PREF_AUTH_KEY))
        } finally {
            wizard?.let(::closeWizard)
            AuthenticationUtility.clearProvisioningKey()
            storage.setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false)
            LocalStorageManager.initialize(context)
        }
    }

    @Test
    fun aProvisioningResultLostWithTheTaskLeavesSetupPending() {
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
        assumeFalse(Utility.isProfileOwner(context))
        assumeFalse(Utility.hasWorkProfileRoute(context))
        assumeTrue(context.getSystemService(DevicePolicyManager::class.java)
            .isProvisioningAllowed(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE))

        LocalStorageManager.initialize(object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences("lost_setup_test_$name", mode)
        })
        val storage = LocalStorageManager.getInstance()
        // Android takes the request, and its result never comes back. The filter also matches intents
        // without an action, so this test opens the wizard as MainActivity resumes setup.
        val provisioning = instrumentation.addMonitor(
            IntentFilter(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE), null, true)
        var wizard: SetupWizardActivity? = null
        try {
            storage.setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false)
            val first = openWizard(SetupWizardActivity.ACTION_RESUME_SETUP)
            wizard = first
            instrumentation.runOnMainSync { repeat(4) { first.next() } }
            assertEquals(1, provisioning.hits)
            assertTrue(storage.getBoolean(LocalStorageManager.PREF_IS_SETTING_UP))
            assertTrue(AuthenticationUtility.hasProvisioningKey())
            closeWizard(first)

            val reopened = openWizard(SetupWizardActivity.ACTION_RESUME_SETUP)
            wizard = reopened
            instrumentation.runOnMainSync { assertEquals(SetupStep.PENDING, reopened.step) }
        } finally {
            instrumentation.removeMonitor(provisioning)
            wizard?.let(::closeWizard)
            AuthenticationUtility.clearProvisioningKey()
            storage.setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false)
            LocalStorageManager.initialize(context)
        }
    }

    @Test
    fun systemBackGoesToThePreviousStepAndLeavesFromTheFirst() {
        LocalStorageManager.initialize(object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences("setup_back_test_$name", mode)
        })
        val storage = LocalStorageManager.getInstance()
        var wizard: SetupWizardActivity? = null
        try {
            storage.setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false)
            val opened = openWizard()
            wizard = opened
            instrumentation.runOnMainSync { repeat(2) { opened.next() } }
            pressBackOnStep(opened, SetupStep.COMPATIBILITY)
            pressBackOnStep(opened, SetupStep.PERMISSIONS)
            waitUntil("Back reached the first step") { opened.step == SetupStep.WELCOME && !opened.isFinishing }
            // The first step has no previous one, so Back leaves setup as before.
            waitUntil("Back on the first step is left to the activity") {
                !opened.onBackPressedDispatcher.hasEnabledCallbacks()
            }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            waitUntil("Back on the first step closes setup") { opened.isFinishing }
        } finally {
            wizard?.let(::closeWizard)
            storage.setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false)
            LocalStorageManager.initialize(context)
        }
    }

    private fun pressBackOnStep(wizard: SetupWizardActivity, step: SetupStep) {
        waitUntil("$step takes Back") { wizard.step == step && wizard.onBackPressedDispatcher.hasEnabledCallbacks() }
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitUntil("Back left $step") { wizard.step != step }
        instrumentation.runOnMainSync { assertFalse(wizard.isFinishing) }
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (true) {
            var met = false
            instrumentation.runOnMainSync { met = condition() }
            if (met) return
            assertTrue(what, SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(50)
        }
    }

    private fun openWizard(action: String? = null): SetupWizardActivity {
        val activity = instrumentation.startActivitySync(Intent(context, SetupWizardActivity::class.java)
            .setAction(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SetupWizardActivity
        instrumentation.waitForIdleSync()
        return activity
    }

    private fun closeWizard(wizard: SetupWizardActivity) {
        instrumentation.runOnMainSync { wizard.finish() }
        instrumentation.waitForIdleSync()
    }
}
