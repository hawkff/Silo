package xyz.serenitty.silo.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.io.IOException
import java.util.UUID

/** An immutable handle to a document in a [BackupFolder]; only that folder can act on it. */
interface BackupDocument {
    /** Identifies the document for as long as it keeps this handle; the document URI for SAF. */
    val id: String

    /** The display name when the handle was made. */
    val name: String
}

/** The user's backup folder; [DocumentBackupFolder] is the SAF implementation. */
interface BackupFolder {
    /** Regular files only. */
    fun listFiles(): List<BackupDocument>

    /**
     * Creates a document with [bytes] as content; the provider may give it a different name.
     * Throws [LeftoverDocumentException] when a partly written document could not be removed.
     */
    fun create(name: String, mimeType: String, bytes: ByteArray): BackupDocument

    /** Returns the renamed document, or null when the folder cannot rename. */
    fun rename(document: BackupDocument, name: String): BackupDocument?

    /** The current display name, queried again by id; null when the document is gone. */
    fun nameOf(document: BackupDocument): String?

    fun read(document: BackupDocument, maxBytes: Int): ByteArray

    fun delete(document: BackupDocument): Boolean
}

/** [documentName] stays in the folder after a failed write; [cause] is the write failure. */
class LeftoverDocumentException(val documentName: String, cause: Throwable) :
    IOException("$documentName was left behind", cause)

sealed interface AutomaticBackupResult {
    val time: Long

    /** Names of this backup's own temporary or unverified documents that the folder refused to delete. */
    val leftovers: List<String>

    /**
     * [failedDeletions] names old backups that pruning could not delete; [pruneNote] says why old
     * backups were kept when pruning was skipped or failed.
     */
    data class Success(
        override val time: Long,
        val fileName: String,
        val failedDeletions: List<String> = emptyList(),
        override val leftovers: List<String> = emptyList(),
        val pruneNote: String? = null,
    ) : AutomaticBackupResult

    data class Failure(
        override val time: Long,
        val error: BackupException,
        override val leftovers: List<String> = emptyList(),
    ) : AutomaticBackupResult
}

/** Writes encrypted, versioned backups; plain automatic backups are not supported. */
class AutomaticBackupWriter(
    private val source: ConfigSource,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val DEFAULT_VERSIONS = 10
        val VERSIONS_RANGE = 1..50
        private const val PREFIX = "silo-backup-"
        private val BACKUP_NAME = Regex("${PREFIX}(\\d{8}-\\d{6})\\.json")
        private val UTC = TimeZone.getTimeZone("UTC")

        private fun dateFormat(zone: TimeZone = TimeZone.getDefault()) =
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply { timeZone = zone; isLenient = false }

        /** Local time, like manual exports. Clock and time zone changes can make it repeat; see [nextName]. */
        fun fileName(time: Long): String = "$PREFIX${dateFormat().format(Date(time))}.json"

        /**
         * A backup name's date and time read as UTC, or null for any other name, including impossible dates. Only a
         * label: UTC has no gaps, so a name made in any time zone stays a backup name after a zone change.
         */
        internal fun backupTime(name: String): Long? {
            val stamp = BACKUP_NAME.matchEntire(name)?.groupValues?.get(1) ?: return null
            val time = runCatching { dateFormat(UTC).parse(stamp)?.time }.getOrNull() ?: return null
            return time.takeIf { labelName(it) == name }
        }

        private fun labelName(time: Long) = "$PREFIX${dateFormat(UTC).format(Date(time))}.json"

        private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

        /** False when [block] fails; cancellation still propagates. */
        private inline fun attempt(block: () -> Boolean): Boolean = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    private val mutex = Mutex()
    private val mutableLastResult = MutableStateFlow<AutomaticBackupResult?>(null)

    /**
     * The last finished backup. A cancelled backup is recorded only when it left documents behind,
     * as a [BackupError.CANCELLED] failure with its leftovers.
     */
    val lastResult: StateFlow<AutomaticBackupResult?> = mutableLastResult.asStateFlow()

    /**
     * Writes one backup; concurrent calls wait for the earlier ones. Works on a copy of [password]
     * and wipes that copy; the caller keeps ownership of its array and should wipe it.
     */
    suspend fun backUp(folder: BackupFolder, password: CharArray, versionsToKeep: Int = DEFAULT_VERSIONS): AutomaticBackupResult {
        require(versionsToKeep in VERSIONS_RANGE) { "versionsToKeep must be in $VERSIONS_RANGE" }
        val passwordCopy = password.copyOf()
        try {
            return mutex.withLock { withContext(dispatcher) { writeBackup(folder, passwordCopy, versionsToKeep) } }
        } finally {
            passwordCopy.fill('\u0000')
        }
    }

    private suspend fun writeBackup(folder: BackupFolder, password: CharArray, versionsToKeep: Int): AutomaticBackupResult {
        val time = clock()
        var name = fileName(time)
        val leftovers = mutableListOf<String>()
        val result = try {
            val bytes = BackupCodec.encodeEncrypted(source.export(), password)
            name = nextName(folder, name)
            val published = publish(folder, name, bytes, leftovers)
            val failedDeletions = mutableListOf<String>()
            // The backup is published and verified; a pruning problem must not turn it into a failure.
            val pruneNote = try {
                prune(folder, published, name, versionsToKeep, failedDeletions)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "Old backups were not pruned: $e"
            }
            val success = AutomaticBackupResult.Success(time, name, failedDeletions, leftovers, pruneNote)
            currentCoroutineContext().ensureActive()
            success
        } catch (e: Exception) {
            if (e is LeftoverDocumentException) leftovers += e.documentName
            // Cancellation wins over any failure that happens after it.
            if (e is CancellationException || !currentCoroutineContext().isActive) {
                if (leftovers.isNotEmpty()) {
                    val error = BackupException(BackupError.CANCELLED, "Cancelled while writing $name", e)
                    mutableLastResult.value = AutomaticBackupResult.Failure(time, error, leftovers)
                }
                currentCoroutineContext().ensureActive()
                throw e
            }
            AutomaticBackupResult.Failure(
                time, e as? BackupException ?: BackupException(BackupError.WRITE_FAILED, "Cannot write $name", e), leftovers,
            )
        }
        mutableLastResult.value = result
        return result
    }

    /**
     * The proposed [name], or the name one second after the newest backup name in the folder when the
     * clock fell back or the time zone changed. Names only move forward, so retention keeps the newest backups and
     * no listed file is ever overwritten; there is no retry limit because no candidate can collide.
     */
    private fun nextName(folder: BackupFolder, name: String): String {
        val newest = folder.listFiles().asSequence().map { it.name }.filter { backupTime(it) != null }.maxOrNull()
        if (newest == null || name > newest) return name
        val next = labelName(backupTime(newest)!! + 1000)
        // The year after 9999 has five digits and is not a backup name.
        if (backupTime(next) == null || next <= newest) {
            throw BackupException(BackupError.WRITE_FAILED, "No backup name follows $newest")
        }
        return next
    }

    /** Writes a temp document, publishes it under [name] and verifies its name and content. */
    private suspend fun publish(folder: BackupFolder, name: String, bytes: ByteArray, leftovers: MutableList<String>): BackupDocument {
        currentCoroutineContext().ensureActive()
        val temp = folder.create("$name.${UUID.randomUUID()}.tmp", "application/octet-stream", bytes)
        val renamed = try {
            currentCoroutineContext().ensureActive()
            folder.rename(temp, name)
        } catch (e: Throwable) {
            cleanUp(folder, temp, leftovers)
            throw e
        }
        val published = renamed ?: try {
            currentCoroutineContext().ensureActive()
            folder.create(name, "application/json", bytes)
        } finally {
            cleanUp(folder, temp, leftovers)
        }
        val verified = try {
            published.name == name &&
                MessageDigest.isEqual(sha256(folder.read(published, bytes.size + 1)), sha256(bytes))
        } catch (e: Throwable) {
            cleanUp(folder, published, leftovers)
            throw e
        }
        if (!verified) {
            cleanUp(folder, published, leftovers)
            throw BackupException(BackupError.WRITE_FAILED, "Cannot verify $name")
        }
        return published
    }

    /**
     * Keeps [published] plus the newest other backups and adds names it could not delete to [failed].
     * Deletes nothing and returns the reason unless the folder still shows [published] as [name].
     */
    private suspend fun prune(
        folder: BackupFolder, published: BackupDocument, name: String, versionsToKeep: Int, failed: MutableList<String>,
    ): String? {
        val liveName = folder.nameOf(published)
        if (liveName != name) return "Backup $name is now named $liveName; old backups were kept"
        val listing = folder.listFiles()
        val listedNames = listing.filter { it.id == published.id }.map { it.name }
        if (listedNames != listOf(name)) {
            return "Backup $name is listed as $listedNames; old backups were kept"
        }
        val ids = HashSet<String>()
        val candidates = listing.filter { document ->
            // Counting one document twice could put it in both the keep and delete sets.
            if (!ids.add(document.id)) return "Duplicate document in the folder; old backups were kept"
            document.id != published.id && backupTime(document.name) != null
        }
        if (candidates.size < versionsToKeep) return null
        if (candidates.any { it.name >= name }) return "Another backup appeared; old backups were kept"
        val backups = candidates.filter { document ->
            currentCoroutineContext().ensureActive()
            isSiloBackup(folder, document)
        }
        val oldestFirst = backups.sortedByDescending { it.name }.drop(versionsToKeep - 1).asReversed()
        for (document in oldestFirst) {
            currentCoroutineContext().ensureActive()
            val unchanged = attempt { folder.nameOf(document) == document.name }
            currentCoroutineContext().ensureActive()
            if (!unchanged || !attempt { folder.delete(document) }) failed += document.name
        }
        return null
    }

    private fun isSiloBackup(folder: BackupFolder, document: BackupDocument): Boolean =
        attempt { folder.read(document, BackupCodec.ENVELOPE_PREFIX.size).contentEquals(BackupCodec.ENVELOPE_PREFIX) }

    private fun cleanUp(folder: BackupFolder, document: BackupDocument, leftovers: MutableList<String>) {
        if (!attempt { folder.delete(document) }) leftovers += document.name
    }
}
