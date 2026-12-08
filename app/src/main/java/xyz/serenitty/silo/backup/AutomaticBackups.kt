@file:OptIn(FlowPreview::class)

package xyz.serenitty.silo.backup

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.content.edit
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bouncycastle.util.Strings
import xyz.serenitty.silo.services.IShelterService
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.io.encoding.Base64

/**
 * Automatic backups to a folder the user picked, in their own preferences file. They are on once a folder and a
 * password are set, run [DEBOUNCE_MS] after the last relevant setting change and on demand, one at a time, and keep
 * the last result on disk. A change not yet backed up is kept on disk too, and backed up once the work profile
 * connects again; an automatic backup that finds the work process gone waits for that instead of reporting a
 * failure. Configuration changes wait for a running backup.
 */
class AutomaticBackups internal constructor(private val context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    // Conflated: keeps the latest change signal, with its generation, even before the collector subscribes.
    private val changes = Channel<Int>(Channel.CONFLATED)

    // The newest confirmed work service; a caller's older Binder only stands in while this one is gone.
    @Volatile
    private var workService: IShelterService? = null
    private val mutableStatus = MutableStateFlow(BackupStatus.decode(prefs.getString(KEY_STATUS, null)))
    private val mutableRunning = MutableStateFlow(false)

    /** The last finished backup, read back from disk after process death. */
    val status: StateFlow<BackupStatus?> = mutableStatus.asStateFlow()
    val running: StateFlow<Boolean> = mutableRunning.asStateFlow()

    // Turning off starts a new generation; a backup requested before then does not run.
    @Volatile
    private var generation = 0

    init {
        scope.launch {
            changes.receiveAsFlow().debounce(DEBOUNCE_MS).collect { backUpChange(it) }
        }
    }

    val folder: Uri? get() = prefs.getString(KEY_FOLDER, null)?.toUri()
    val hasPassword: Boolean get() = prefs.contains(KEY_PASSWORD)
    val enabled: Boolean get() = folder != null && hasPassword

    var versionsToKeep: Int
        get() = prefs.getInt(KEY_VERSIONS, AutomaticBackupWriter.DEFAULT_VERSIONS).coerceIn(AutomaticBackupWriter.VERSIONS_RANGE)
        set(value) = prefs.edit { putInt(KEY_VERSIONS, value.coerceIn(AutomaticBackupWriter.VERSIONS_RANGE)) }

    /** Keeps a persistable read and write grant on [tree] and releases the previous folder's. */
    suspend fun setFolder(tree: Uri): Unit = mutex.withLock {
        context.contentResolver.takePersistableUriPermission(tree, GRANT_FLAGS)
        val previous = folder
        prefs.edit(commit = true) { putString(KEY_FOLDER, tree.toString()) }
        if (previous != null && previous != tree) releaseGrant(previous)
    }

    /** Stores [password] wrapped by the Keystore key; the caller keeps and wipes its array. */
    suspend fun setPassword(password: CharArray): Unit = mutex.withLock {
        prefs.edit(commit = true) { putString(KEY_PASSWORD, KeystoreSecret.encrypt(password)) }
    }

    /**
     * Forgets the folder, its grant, the password and its key, the last result and any change not yet backed up.
     * Backups already written stay.
     */
    suspend fun turnOff(): Unit = mutex.withLock {
        folder?.let(::releaseGrant)
        prefs.edit(commit = true) { clear() }
        runCatching { KeystoreSecret.deleteKey() }
        mutableStatus.value = null
        generation++
    }

    /** Backs up [DEBOUNCE_MS] after the last call, so a burst of changes writes one backup. */
    fun onSettingsChanged(workService: IShelterService?) {
        if (!enabled) return
        synchronized(prefs) { prefs.edit(commit = true) { putLong(KEY_CHANGED, System.currentTimeMillis()) } }
        if (workService == null) return
        synchronized(prefs) { if (this.workService?.asBinder()?.isBinderAlive != true) this.workService = workService }
        changes.trySend(generation)
    }

    /** Backs up a change that a dead work profile or process death left behind, through a confirmed [workService]. */
    fun onWorkConnected(workService: IShelterService) {
        synchronized(prefs) { this.workService = workService }
        if (enabled && prefs.contains(KEY_CHANGED)) changes.trySend(generation)
    }

    /** Starts a backup that outlives the screen that asked for it. */
    fun backUpNow(workService: IShelterService) {
        val requested = generation
        scope.launch { backUp(workService, requested) }
    }

    /** Null when automatic backups were turned off after [requested] was current. */
    internal suspend fun backUp(workService: IShelterService, requested: Int = generation): BackupStatus? =
        mutex.withLock { if (requested == generation) runBackup(workService, waitForWork = false) else null }

    /**
     * The automatic backup of a pending change, through the newest work service. Null when nothing is pending any
     * more (Back up now covered it), when turned off after [requested], or when the work process is gone; the change
     * then stays pending for [onWorkConnected].
     */
    internal suspend fun backUpChange(requested: Int = generation): BackupStatus? = mutex.withLock {
        val service = workService
        if (requested != generation || service == null || !prefs.contains(KEY_CHANGED)) return@withLock null
        runBackup(service, waitForWork = true)
    }

    // Holds [mutex].
    private suspend fun runBackup(workService: IShelterService, waitForWork: Boolean): BackupStatus? {
        mutableRunning.value = true
        return try {
            val start = System.currentTimeMillis()
            val result = write(workService)
            if (waitForWork && waitsForWorkProfile(result, workService.asBinder().isBinderAlive)) return null
            BackupStatus.from(result).also {
                // Synchronized with onSettingsChanged, so a change made while this backup ran waits for the next one.
                synchronized(prefs) {
                    prefs.edit(commit = true) {
                        putString(KEY_STATUS, it.encode())
                        if (it.error == null && prefs.getLong(KEY_CHANGED, 0) < start) remove(KEY_CHANGED)
                    }
                }
                mutableStatus.value = it
            }
        } finally {
            mutableRunning.value = false
        }
    }

    private suspend fun write(workService: IShelterService): AutomaticBackupResult {
        val time = System.currentTimeMillis()
        val tree = folder?.takeIf(::hasGrant)
            ?: return failure(time, BackupError.FOLDER_UNAVAILABLE, "No access to the backup folder")
        val password = prefs.getString(KEY_PASSWORD, null)?.let { runCatching { KeystoreSecret.decrypt(it) }.getOrNull() }
            ?: return failure(time, BackupError.PASSWORD_REQUIRED, "The backup password cannot be read")
        return try {
            AutomaticBackupWriter(ProfileConfig(context, workService))
                .backUp(DocumentBackupFolder(context, tree), password, versionsToKeep)
        } catch (e: IllegalArgumentException) {
            failure(time, BackupError.FOLDER_UNAVAILABLE, "Not a document tree")
        } finally {
            password.fill('\u0000')
        }
    }

    private fun failure(time: Long, error: BackupError, message: String) =
        AutomaticBackupResult.Failure(time, BackupException(error, message))

    private fun hasGrant(tree: Uri) = context.contentResolver.persistedUriPermissions
        .any { it.uri == tree && it.isReadPermission && it.isWritePermission }

    private fun releaseGrant(tree: Uri) {
        runCatching { context.contentResolver.releasePersistableUriPermission(tree, GRANT_FLAGS) }
    }

    companion object {
        const val DEBOUNCE_MS = 5_000L
        private const val PREFS = "automatic_backup"
        private const val KEY_FOLDER = "folder"
        private const val KEY_VERSIONS = "versions"
        private const val KEY_PASSWORD = "password"
        private const val KEY_STATUS = "status"
        private const val KEY_CHANGED = "changed"
        private const val GRANT_FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

        // Holds the application context only.
        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var instance: AutomaticBackups? = null

        fun get(context: Context): AutomaticBackups = instance ?: synchronized(this) {
            instance ?: AutomaticBackups(context.applicationContext).also { instance = it }
        }
    }
}

/**
 * Whether [result] failed only because the work process was gone ([workAlive] false). Silo reconnects to it on its
 * own, so this is not a failure to report.
 */
internal fun waitsForWorkProfile(result: AutomaticBackupResult, workAlive: Boolean): Boolean =
    !workAlive && (result as? AutomaticBackupResult.Failure)?.error?.error == BackupError.WORK_PROFILE_UNAVAILABLE

/** Wraps a secret with an AES-GCM key that never leaves Android Keystore; the key needs no user authentication. */
internal object KeystoreSecret {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "automatic_backup_password"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    fun encrypt(secret: CharArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        val plaintext = Strings.toUTF8ByteArray(secret)
        try {
            return Base64.encode(cipher.iv) + ":" + Base64.encode(cipher.doFinal(plaintext))
        } finally {
            plaintext.fill(0)
        }
    }

    fun decrypt(stored: String): CharArray {
        val (iv, ciphertext) = stored.split(':').also { require(it.size == 2) }.map { Base64.decode(it) }
        val key = keyStore().getKey(ALIAS, null) as SecretKey
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv)) }
        val plaintext = cipher.doFinal(ciphertext)
        val chars = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(plaintext))
        try {
            return CharArray(chars.remaining()).also { chars.get(it) }
        } finally {
            plaintext.fill(0)
            chars.array().fill('\u0000')
        }
    }

    fun deleteKey() {
        keyStore().deleteEntry(ALIAS)
    }

    private fun keyStore() = KeyStore.getInstance(KEYSTORE).apply { load(null) }

    private fun key(): SecretKey = keyStore().getKey(ALIAS, null) as SecretKey?
        ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build())
        }.generateKey()
}
