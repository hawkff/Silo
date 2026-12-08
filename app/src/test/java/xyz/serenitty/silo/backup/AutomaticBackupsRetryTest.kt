package xyz.serenitty.silo.backup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomaticBackupsRetryTest {
    private fun failure(error: BackupError) = AutomaticBackupResult.Failure(0, BackupException(error, "test"))

    @Test
    fun onlyAGoneWorkProcessWaitsForTheNextConnection() {
        assertTrue(waitsForWorkProfile(failure(BackupError.WORK_PROFILE_UNAVAILABLE), workAlive = false))
        // A live work service that did not answer is a real failure.
        assertFalse(waitsForWorkProfile(failure(BackupError.WORK_PROFILE_UNAVAILABLE), workAlive = true))
        assertFalse(waitsForWorkProfile(failure(BackupError.FOLDER_UNAVAILABLE), workAlive = false))
        assertFalse(waitsForWorkProfile(AutomaticBackupResult.Success(0, "silo-backup-20261202-101112.json"), workAlive = false))
    }
}
