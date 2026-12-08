package xyz.serenitty.silo.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BackupStatusTest {
    @Test
    fun successKeepsTheFileAndEveryDocumentToCheck() {
        val status = BackupStatus.from(AutomaticBackupResult.Success(
            time = 1, fileName = "silo-backup-20261204-101112.json", failedDeletions = listOf("old.json"),
            leftovers = listOf("temp.tmp"), pruneNote = "kept",
        ))
        assertEquals(BackupStatus(1, "silo-backup-20261204-101112.json", null, listOf("temp.tmp", "old.json"), true), status)
    }

    @Test
    fun failureKeepsTheErrorAcrossEncoding() {
        val status = BackupStatus.from(AutomaticBackupResult.Failure(
            2, BackupException(BackupError.FOLDER_UNAVAILABLE, "gone"), listOf("temp.tmp"),
        ))
        assertEquals(BackupStatus(2, null, BackupError.FOLDER_UNAVAILABLE, listOf("temp.tmp")), status)
        assertEquals(status, BackupStatus.decode(status.encode()))
    }

    @Test
    fun unreadableValuesDecodeToNothing() {
        assertNull(BackupStatus.decode(null))
        assertNull(BackupStatus.decode("{"))
        assertNull(BackupStatus.decode("""{"time":1,"error":"FROM_A_LATER_VERSION"}"""))
    }
}
