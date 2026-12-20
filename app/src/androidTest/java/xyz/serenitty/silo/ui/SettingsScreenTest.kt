package xyz.serenitty.silo.ui

import android.os.DeadObjectException
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.R
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.theme.SiloTheme
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.SettingsManager

@RunWith(AndroidJUnit4::class)
class SettingsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val settings = SettingsManager.getInstance()

    @After
    fun tearDown() {
        settings.setCrossProfileFileChooserLocally(false)
    }

    private fun workReporting(enabled: Boolean, revision: Long) = object : FakeShelterService() {
        override fun isFileShuttleEnabled(): Boolean = enabled
        override fun getFileShuttleRevision(): Long = revision
    }

    @Test
    fun aboutIncludesAManualReleaseLink() {
        val work = workReporting(false, settings.crossProfileFileChooserSentRevision)
        compose.setContent { SiloTheme { SettingsScreen(work, onBack = {}, onDisconnected = {}, onOpenBackups = {}, onOpenSecurity = {}) } }
        val title = context.getString(R.string.settings_latest_release)
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(title))
        compose.onNodeWithText(context.getString(R.string.settings_version)).assertExists()
        compose.onNodeWithText(title).assertExists()
    }

    @Test
    fun fileShuttleWaitsForTheWorkProfileToApplyTheLatestRequestThenReconcilesLocally() {
        settings.setCrossProfileFileChooserLocally(true)
        val sent = LocalStorageManager.getInstance().saveSentPreference(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER, true)
        var work: IShelterService by mutableStateOf(workReporting(false, sent - 1))
        compose.setContent { SiloTheme { SettingsScreen(work, onBack = {}, onDisconnected = {}, onOpenBackups = {}, onOpenSecurity = {}) } }
        compose.waitForIdle()

        // An "off" from before the latest request is not an answer to it.
        assertTrue(settings.crossProfileFileChooserEnabled)
        compose.onNodeWithText(context.getString(R.string.settings_cross_profile_file_chooser_unconfirmed)).assertExists()

        // Once the work profile has applied the request, its "off" turns this profile off without sending again.
        work = workReporting(false, sent)
        compose.waitForIdle()
        assertFalse(settings.crossProfileFileChooserEnabled)
        assertEquals(sent, settings.crossProfileFileChooserSentRevision)
        compose.onNodeWithText(context.getString(R.string.settings_cross_profile_file_chooser_desc)).assertExists()
    }

    @Test
    fun aDeadWorkServiceReportsDisconnectionInsteadOfAskingForAccess() {
        val storage = LocalStorageManager.getInstance()
        val autoFreeze = settings.autoFreezeServiceEnabled
        val skipForeground = storage.getBoolean(LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND)
        // The work process exited, as it does when an access such as all files access changes.
        val dead = object : FakeShelterService() {
            override fun isFileShuttleEnabled(): Boolean = throw DeadObjectException()
            override fun getFileShuttleRevision(): Long = throw DeadObjectException()
            override fun hasUsageStatsPermission(): Boolean = throw DeadObjectException()
        }
        try {
            settings.autoFreezeServiceEnabled = true
            storage.setBoolean(LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND, false)
            var disconnections = 0
            compose.setContent { SiloTheme { SettingsScreen(dead, onBack = {}, onDisconnected = { disconnections++ }, onOpenBackups = {}, onOpenSecurity = {}) } }
            compose.waitForIdle()
            assertEquals(1, disconnections)

            val skip = context.getString(R.string.settings_dont_freeze_foreground)
            compose.onNode(hasScrollAction()).performScrollToNode(hasText(skip))
            compose.onNodeWithText(skip).performClick()
            compose.waitForIdle()
            // Reported once; the host is already leaving.
            assertEquals(1, disconnections)
            assertFalse(storage.getBoolean(LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND))
            compose.onNodeWithText(context.getString(R.string.request_usage_stats).take(20), substring = true)
                .assertDoesNotExist()
        } finally {
            settings.autoFreezeServiceEnabled = autoFreeze
            storage.setBoolean(LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND, skipForeground)
        }
    }
}
