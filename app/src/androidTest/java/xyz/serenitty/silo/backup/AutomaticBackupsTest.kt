package xyz.serenitty.silo.backup

import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.ui.FakeShelterService

@RunWith(AndroidJUnit4::class)
class AutomaticBackupsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val backups = AutomaticBackups.get(context)

    @After
    fun tearDown() {
        runBlocking { backups.turnOff() }
    }

    @Test
    fun passwordRoundTripsThroughTheKeystore() {
        val password = "pässwörd 🔐".toCharArray()
        val stored = KeystoreSecret.encrypt(password)
        assertFalse(stored.contains("pässwörd"))
        assertNotEquals(stored, KeystoreSecret.encrypt(password))
        assertArrayEquals(password, KeystoreSecret.decrypt(stored))
    }

    @Test
    fun theLastFailureSurvivesARestartAndTurningOffClearsIt() = runBlocking {
        backups.setPassword("secret".toCharArray())
        assertTrue(backups.hasPassword)
        // No folder is chosen, so the backup fails before it reads anything.
        val status = backups.backUp(FakeShelterService())!!
        assertEquals(BackupError.FOLDER_UNAVAILABLE, status.error)
        assertEquals(status, backups.status.value)
        // A new instance reads what the old process left on disk.
        assertEquals(status, AutomaticBackups(context).status.value)

        backups.turnOff()
        assertFalse(backups.hasPassword)
        assertNull(backups.status.value)
        assertNull(AutomaticBackups(context).status.value)
    }

    @Test
    fun aBackupRequestedBeforeTurningOffDoesNotRun() = runBlocking {
        backups.setPassword("secret".toCharArray())
        // A generation that is no longer current, as after Turn off.
        assertNull(backups.backUp(FakeShelterService(), requested = -1))
        assertNull(backups.status.value)
    }

    @Test
    fun anAutomaticBackupRunsOnlyWhileAChangeIsPending() = runBlocking {
        backups.setPassword("secret".toCharArray())
        backups.onWorkConnected(FakeShelterService())
        // No change is pending, as after Back up now covered it, so nothing runs or records a result.
        assertNull(backups.backUpChange())
        assertNull(backups.status.value)
    }

    @Test
    fun versionsStayInRange() {
        backups.versionsToKeep = 0
        assertEquals(AutomaticBackupWriter.VERSIONS_RANGE.first, backups.versionsToKeep)
        backups.versionsToKeep = 7
        assertEquals(7, backups.versionsToKeep)
    }
}
