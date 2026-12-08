package xyz.serenitty.silo.ui

import android.os.RemoteException
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.R
import xyz.serenitty.silo.backup.AutomaticBackups
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.theme.SiloTheme
import xyz.serenitty.silo.util.LocalStorageManager

@RunWith(AndroidJUnit4::class)
class BackupScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val backups = AutomaticBackups.get(context)

    @After
    fun tearDown() {
        runBlocking { backups.turnOff() }
    }

    private fun text(id: Int) = context.getString(id)

    private fun dialogButton(id: Int) = compose.onNode(hasText(text(id)) and hasAnyAncestor(isDialog()))

    @Test
    fun exportNeedsMatchingPasswordsOrAConfirmedPlainExport() {
        compose.setContent { SiloTheme { BackupScreen(FakeShelterService(), workAvailable = true, onBack = {}) } }
        compose.onNodeWithText(text(R.string.backup_export_summary)).performClick()
        dialogButton(R.string.backup_export_action).assertIsNotEnabled()

        val fields = compose.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
        fields[0].performTextInput("short")
        compose.onNodeWithText(text(R.string.backup_strength_weak)).assertExists()
        fields[1].performTextInput("shorter")
        compose.onNodeWithText(text(R.string.backup_password_mismatch)).assertExists()
        dialogButton(R.string.backup_export_action).assertIsNotEnabled()

        // Plain export needs its own confirmation; cancelling it keeps encryption.
        compose.onNodeWithText(text(R.string.backup_export_plain)).performClick()
        compose.onNodeWithText(text(R.string.backup_plain_warning_title)).assertExists()
        Espresso.pressBack()
        compose.onNodeWithText(text(R.string.backup_plain_selected)).assertDoesNotExist()

        compose.onNodeWithText(text(R.string.backup_export_plain)).performClick()
        dialogButton(R.string.backup_export_plain_action).performClick()
        compose.onNodeWithText(text(R.string.backup_plain_selected)).assertExists()
        dialogButton(R.string.backup_export_plain_action).assertIsEnabled()
    }

    @Test
    fun withoutTheWorkProfileOnlyLocalActionsStayAvailable() {
        runBlocking { backups.setPassword("secret".toCharArray()) }
        compose.setContent { SiloTheme { BackupScreen(FakeShelterService(), workAvailable = false, onBack = {}) } }
        compose.onNodeWithText(text(R.string.backup_work_disconnected)).assertExists()
        compose.onNodeWithText(text(R.string.backup_export)).assertIsNotEnabled()
        compose.onNodeWithText(text(R.string.backup_import)).assertIsNotEnabled()
        // A password alone can still be forgotten.
        compose.onNode(hasScrollAction()).performScrollToNode(hasText(text(R.string.backup_turn_off)))
        compose.onNodeWithText(text(R.string.backup_turn_off)).assertIsEnabled()
    }

    @Test
    fun aFailedAutomaticBackupShowsItsErrorCard() {
        runBlocking {
            backups.setPassword("secret".toCharArray())
            backups.backUp(FakeShelterService())
        }
        compose.setContent { SiloTheme { BackupScreen(FakeShelterService(), workAvailable = true, onBack = {}) } }
        compose.onNodeWithText(text(R.string.backup_error_title)).assertExists()
        compose.onNodeWithText(text(R.string.backup_error_folder)).assertExists()
        compose.onNodeWithText(text(R.string.backup_now)).assertIsNotEnabled()
    }

    // A work service whose refreeze notification for any app reads [setting] and turns on only when [allowed].
    private class RefreezeWork(private val setting: Int, private val allowed: Boolean) : FakeShelterService() {
        val turnedOn = mutableListOf<String?>()

        override fun getRefreezeNotificationSetting(packageName: String?): Int = setting

        override fun setRefreezeNotificationEnabled(packageName: String?, enabled: Boolean): Boolean {
            turnedOn += packageName
            return allowed
        }
    }

    @Test
    fun anUnconfirmedRestoreCloneKeepsItsRefreezeNotificationUntilTheWorkProfileSettlesIt() {
        val storage = LocalStorageManager.getInstance()
        storage.setStringList(BackupState.PREF_UNCONFIRMED_REFREEZE, arrayOf("example.unconfirmed"))
        try {
            BackupState.restoreUnconfirmedRefreeze(object : FakeShelterService() {
                override fun getRefreezeNotificationSetting(packageName: String?): Int = throw RemoteException()
            })
            // Installed, but Silo's notifications are blocked: kept for the next connection.
            val blocked = RefreezeWork(IShelterService.REFREEZE_NOTIFICATION_BLOCKED, allowed = false)
            BackupState.restoreUnconfirmedRefreeze(blocked)
            BackupState.restoreUnconfirmedRefreeze(blocked)
            assertEquals(listOf("example.unconfirmed", "example.unconfirmed"), blocked.turnedOn)

            val installed = RefreezeWork(IShelterService.REFREEZE_NOTIFICATION_DISABLED, allowed = true)
            BackupState.restoreUnconfirmedRefreeze(installed)
            BackupState.restoreUnconfirmedRefreeze(installed)
            assertEquals(listOf("example.unconfirmed"), installed.turnedOn)
        } finally {
            storage.remove(BackupState.PREF_UNCONFIRMED_REFREEZE)
        }
    }

    @Test
    fun anUnconfirmedRestoreCloneThatDidNotInstallIsDropped() {
        val storage = LocalStorageManager.getInstance()
        storage.setStringList(BackupState.PREF_UNCONFIRMED_REFREEZE, arrayOf("example.missing"))
        try {
            val missing = RefreezeWork(IShelterService.REFREEZE_NOTIFICATION_UNAVAILABLE, allowed = false)
            BackupState.restoreUnconfirmedRefreeze(missing)
            assertEquals(emptyList<String?>(), missing.turnedOn)
            val installedLater = RefreezeWork(IShelterService.REFREEZE_NOTIFICATION_DISABLED, allowed = true)
            BackupState.restoreUnconfirmedRefreeze(installedLater)
            assertEquals(emptyList<String?>(), installedLater.turnedOn)
        } finally {
            storage.remove(BackupState.PREF_UNCONFIRMED_REFREEZE)
        }
    }
}
