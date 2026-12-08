package xyz.serenitty.silo.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The last automatic backup, kept on disk so its error card survives process death. [error] is null after a
 * success. [attention] names documents in the folder Silo could not delete; [oldKept] means pruning was skipped.
 */
@Serializable
data class BackupStatus(
    val time: Long,
    val fileName: String? = null,
    val error: BackupError? = null,
    val attention: List<String> = emptyList(),
    val oldKept: Boolean = false,
) {
    fun encode(): String = Json.encodeToString(serializer(), this)

    companion object {
        fun from(result: AutomaticBackupResult): BackupStatus = when (result) {
            is AutomaticBackupResult.Success -> BackupStatus(
                result.time, result.fileName, null, result.leftovers + result.failedDeletions, result.pruneNote != null,
            )
            is AutomaticBackupResult.Failure -> BackupStatus(result.time, null, result.error.error, result.leftovers)
        }

        /** Null for a missing or unreadable value, such as one written by a later version. */
        fun decode(value: String?): BackupStatus? =
            value?.let { runCatching { Json.decodeFromString(serializer(), it) }.getOrNull() }
    }
}
