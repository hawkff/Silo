@file:OptIn(ExperimentalMaterial3Api::class)

package xyz.serenitty.silo.ui

import android.app.Activity
import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.os.RemoteException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SecureTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.coroutines.withContext
import xyz.serenitty.silo.R
import xyz.serenitty.silo.backup.AutomaticBackupWriter
import xyz.serenitty.silo.backup.AutomaticBackups
import xyz.serenitty.silo.backup.BackupCodec
import xyz.serenitty.silo.backup.BackupError
import xyz.serenitty.silo.backup.BackupException
import xyz.serenitty.silo.backup.BackupPreview
import xyz.serenitty.silo.backup.BackupStatus
import xyz.serenitty.silo.backup.ImportPlan
import xyz.serenitty.silo.backup.ImportResult
import xyz.serenitty.silo.backup.ProfileConfig
import xyz.serenitty.silo.backup.Sharing
import xyz.serenitty.silo.backup.passwordStrength
import xyz.serenitty.silo.backup.readAtMost
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.services.ShelterService
import xyz.serenitty.silo.ui.theme.GlassSurface
import xyz.serenitty.silo.ui.theme.glassSource
import xyz.serenitty.silo.util.ApplicationInfoWrapper
import xyz.serenitty.silo.util.LocalStorageManager
import java.io.IOException
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal sealed interface BackupDialog {
    data object Export : BackupDialog

    /** The export is ready; the screen asks where to save it. */
    data object SaveExport : BackupDialog
    data object AutomaticPassword : BackupDialog
    data class ImportPassword(val wrong: Boolean) : BackupDialog
    data class ImportPreview(val preview: BackupPreview, val plan: ImportPlan) : BackupDialog

    /** [clonable] are the backup's missing work apps that are installed in Personal. */
    class Imported(val result: ImportResult, val clonable: List<ApplicationInfoWrapper>) : BackupDialog
    data object TurnOff : BackupDialog
    data class Message(val text: String) : BackupDialog
}

/** Export, import and automatic backups. [workService] reads and changes the work profile's part. */
internal class BackupState(application: Application, private val workService: IShelterService) :
    AndroidViewModel(application) {
    private val context: Application get() = getApplication()
    val automatic = AutomaticBackups.get(application)
    var dialog by mutableStateOf<BackupDialog?>(null)

    /** The progress message while an operation runs. */
    var busy by mutableStateOf<Int?>(null)
        private set

    /** Whether the running operation waits on the user in another app, who may stop waiting. */
    var canStopWaiting by mutableStateOf(false)
        private set
    var folder by mutableStateOf(automatic.folder)
        private set
    var folderName by mutableStateOf<String?>(null)
        private set
    var hasPassword by mutableStateOf(automatic.hasPassword)
        private set
    var versions by mutableIntStateOf(automatic.versionsToKeep)
        private set

    // Encoded before the destination is chosen, and only in memory, so it is gone if the process restarts.
    private var exportBytes: ByteArray? = null
    private var importBytes: ByteArray? = null
    private var stopWaiting: CompletableDeferred<Unit>? = null

    init {
        readFolderName()
    }

    /** Encodes the export, encrypted unless [password] is null, then asks where to save it. */
    fun prepareExport(password: CharArray?) = inBackground(R.string.backup_exporting) {
        try {
            val payload = ProfileConfig(context, workService).export()
            exportBytes?.fill(0)
            exportBytes = password?.let { BackupCodec.encodeEncrypted(payload, it) } ?: BackupCodec.encodePlain(payload)
            BackupDialog.SaveExport
        } finally {
            password?.fill('\u0000')
        }
    }

    /** Writes the prepared export to [uri]. A document Silo did not write to is never deleted. */
    fun export(uri: Uri?) {
        val bytes = exportBytes
        exportBytes = null
        if (uri == null) {
            bytes?.fill(0)
            return
        }
        if (bytes == null) {
            // The process restarted while the file picker was open, and the export went with it.
            dialog = message(R.string.backup_export_interrupted)
            return
        }
        inBackground(R.string.backup_exporting) {
            try {
                val output = context.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Cannot open $uri")
                output.use { it.write(bytes) }
                message(R.string.backup_export_done)
            } finally {
                bytes.fill(0)
            }
        }
    }

    fun read(uri: Uri?) {
        if (uri == null) return
        inBackground(R.string.backup_reading) {
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open $uri")
            decode(input.use { it.readAtMost(BackupCodec.MAX_FILE_BYTES + 1) }, null)
        }
    }

    fun unlock(password: CharArray) {
        val bytes = importBytes ?: run {
            password.fill('\u0000')
            return
        }
        inBackground(R.string.backup_reading) {
            try {
                decode(bytes, password)
            } finally {
                password.fill('\u0000')
            }
        }
    }

    private suspend fun decode(bytes: ByteArray, password: CharArray?): BackupDialog {
        importBytes = null
        val preview = try {
            BackupCodec.decode(bytes, password)
        } catch (e: BackupException) {
            if (e.error == BackupError.PASSWORD_REQUIRED || e.error == BackupError.WRONG_PASSWORD_OR_TAMPERED) {
                importBytes = bytes
                return BackupDialog.ImportPassword(wrong = password != null)
            }
            throw e
        } finally {
            if (importBytes !== bytes) bytes.fill(0)
        }
        return BackupDialog.ImportPreview(preview, ProfileConfig(context, workService).plan(preview.payload))
    }

    fun cancelImport() {
        importBytes?.fill(0)
        importBytes = null
        dialog = null
    }

    fun applyBackup(plan: ImportPlan, allowed: Set<Sharing>) = inBackground(R.string.backup_importing) {
        val result = ProfileConfig(context, workService).apply(plan, allowed)
        // This import's settings replace any an earlier restore left pending.
        LocalStorageManager.getInstance().remove(PREF_UNCONFIRMED_REFREEZE)
        automatic.onSettingsChanged(workService)
        val packages = context.packageManager
        val clonable = result.missingWorkApps.mapNotNull {
            try {
                ApplicationInfoWrapper(packages.getApplicationInfo(it.packageName, 0), packages)
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
        }
        BackupDialog.Imported(result, clonable)
    }

    /**
     * Clones [apps] one at a time, since the work profile runs one installer at a time. Stops at the first install
     * that is not confirmed, without trying it again.
     */
    fun clone(apps: List<ApplicationInfoWrapper>, refreeze: Set<String>) = inBackground(R.string.backup_cloning) {
        val stop = CompletableDeferred<Unit>()
        stopWaiting = stop
        canStopWaiting = true
        try {
            var cloned = 0
            var unconfirmed: ApplicationInfoWrapper? = null
            val withoutNotification = mutableListOf<String>()
            for (app in apps) {
                when (installInWork(app, stop)) {
                    true -> {
                        cloned++
                        if (app.packageName in refreeze && !restoreRefreeze(app.packageName)) {
                            withoutNotification += app.displayLabel
                        }
                    }
                    false -> Unit
                    null -> {
                        unconfirmed = app
                        // Not sent again; the next work connection finds out whether it was installed.
                        if (app.packageName in refreeze) {
                            LocalStorageManager.getInstance().appendStringList(PREF_UNCONFIRMED_REFREEZE, app.packageName)
                        }
                        break
                    }
                }
            }
            // An unconfirmed clone may have happened too.
            if (cloned > 0 || unconfirmed != null) automatic.onSettingsChanged(workService)
            val resources = context.resources
            val lines = mutableListOf(resources.getQuantityString(R.plurals.backup_cloned, apps.size, cloned, apps.size))
            unconfirmed?.let { lines += context.getString(R.string.backup_clone_unconfirmed, it.displayLabel) }
            if (withoutNotification.isNotEmpty()) {
                lines += context.getString(R.string.backup_clone_without_notification, withoutNotification.joinToString())
            }
            BackupDialog.Message(lines.joinToString("\n\n"))
        } finally {
            canStopWaiting = false
            stopWaiting = null
        }
    }

    fun stopWaiting() {
        stopWaiting?.complete(Unit)
    }

    private fun restoreRefreeze(packageName: String): Boolean = try {
        workService.setRefreezeNotificationEnabled(packageName, true)
    } catch (e: RemoteException) {
        false
    }

    /** True when installed, false when refused, null when unconfirmed: stopped, timed out or the work profile died. */
    private suspend fun installInWork(app: ApplicationInfoWrapper, stop: CompletableDeferred<Unit>): Boolean? {
        val answer = CompletableDeferred<Int>()
        val reply = object : InstallReply() {
            override fun onResult(result: Int) {
                answer.complete(result)
            }
        }
        return try {
            workService.installApp(app, reply)
            reply.watch(workService.asBinder())
            withTimeoutOrNull(CLONE_TIMEOUT_MS) {
                select {
                    answer.onAwait { it }
                    stop.onAwait { null }
                }
            }?.takeUnless { it == ShelterService.RESULT_NOT_CONFIRMED }?.let { it == Activity.RESULT_OK }
        } catch (e: RemoteException) {
            null
        } finally {
            reply.unwatch()
        }
    }

    fun chooseFolder(tree: Uri?) {
        if (tree == null) return
        inBackground(R.string.backup_saving) {
            try {
                automatic.setFolder(tree)
            } catch (e: SecurityException) {
                return@inBackground message(R.string.backup_error_folder)
            }
            folder = automatic.folder
            readFolderName()
            automatic.onSettingsChanged(workService)
            null
        }
    }

    fun savePassword(password: CharArray) = inBackground(R.string.backup_saving) {
        try {
            automatic.setPassword(password)
        } catch (e: Exception) {
            return@inBackground message(R.string.backup_error_store_password)
        } finally {
            password.fill('\u0000')
            hasPassword = automatic.hasPassword
        }
        automatic.onSettingsChanged(workService)
        null
    }

    fun changeVersions(count: Int) {
        automatic.versionsToKeep = count
        versions = automatic.versionsToKeep
    }

    fun backUpNow() = automatic.backUpNow(workService)

    /** Waits for a running backup, then forgets the folder and password. */
    fun turnOff() = inBackground(R.string.backup_saving) {
        automatic.turnOff()
        folder = null
        folderName = null
        hasPassword = false
        null
    }

    private fun readFolderName() {
        val tree = folder ?: return
        viewModelScope.launch {
            folderName = withContext(Dispatchers.IO) {
                runCatching { DocumentFile.fromTreeUri(context, tree)?.name }.getOrNull() ?: tree.lastPathSegment
            }
        }
    }

    private fun message(@StringRes text: Int) = BackupDialog.Message(context.getString(text))

    /** Runs [block] off the main thread with a progress dialog, then shows the dialog it returns or the error. */
    private fun inBackground(@StringRes progress: Int, block: suspend () -> BackupDialog?) {
        dialog = null
        busy = progress
        viewModelScope.launch {
            dialog = try {
                withContext(Dispatchers.IO) { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BackupException) {
                message(errorMessage(e.error))
            } catch (e: Exception) {
                message(R.string.backup_error_file)
            } finally {
                busy = null
            }
        }
    }

    override fun onCleared() {
        exportBytes?.fill(0)
        exportBytes = null
        importBytes?.fill(0)
        importBytes = null
        stopWaiting?.complete(Unit)
    }

    companion object {
        // Long enough for the user to read and answer Android's install confirmation.
        private const val CLONE_TIMEOUT_MS = 5 * 60_000L
        // Apps whose restore clone was not confirmed and whose backup turns their refreeze notification on.
        internal const val PREF_UNCONFIRMED_REFREEZE = "unconfirmed_restore_refreeze"

        /**
         * Turns on the refreeze notification for each unconfirmed restore clone that did install. One that Android
         * refuses now, for example while Silo's notifications are blocked, is tried again on the next connection.
         */
        fun restoreUnconfirmedRefreeze(workService: IShelterService) {
            val storage = LocalStorageManager.getInstance()
            for (packageName in storage.getStringList(PREF_UNCONFIRMED_REFREEZE).filter { it.isNotEmpty() }) {
                val settled = try {
                    workService.getRefreezeNotificationSetting(packageName) ==
                        IShelterService.REFREEZE_NOTIFICATION_UNAVAILABLE ||
                        workService.setRefreezeNotificationEnabled(packageName, true)
                } catch (e: RemoteException) {
                    return
                }
                if (settled) storage.removeFromStringList(PREF_UNCONFIRMED_REFREEZE, packageName)
            }
        }
    }
}

@StringRes
internal fun errorMessage(error: BackupError): Int = when (error) {
    BackupError.MALFORMED, BackupError.UNSUPPORTED_VERSION, BackupError.KDF_PARAMETERS,
    BackupError.INVALID_PACKAGE_NAME, BackupError.INVALID_SETTING -> R.string.backup_error_invalid
    BackupError.TOO_LARGE -> R.string.backup_error_too_large
    BackupError.PASSWORD_REQUIRED -> R.string.backup_error_password
    BackupError.WRONG_PASSWORD_OR_TAMPERED -> R.string.backup_wrong_password
    BackupError.WRITE_FAILED, BackupError.CANCELLED -> R.string.backup_error_write
    BackupError.WORK_PROFILE_UNAVAILABLE -> R.string.backup_error_work_profile
    BackupError.FOLDER_UNAVAILABLE -> R.string.backup_error_folder
}

/**
 * [workAvailable] turns false when the work service dies; actions that need it are disabled, while a file the user is
 * saving still gets written.
 */
@Composable
fun BackupScreen(workService: IShelterService, workAvailable: Boolean, onBack: () -> Unit) {
    val application = LocalContext.current.applicationContext as Application
    val state = viewModel { BackupState(application, workService) }
    val status by state.automatic.status.collectAsState()
    val running by state.automatic.running.collectAsState()
    val exportFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json"), state::export)
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), state::read)
    val chooseFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree(), state::chooseFolder)
    val configured = state.folder != null && state.hasPassword
    val hazeState = rememberHazeState()
    AppearanceScaffold(R.string.backups, hazeState, onBack) { padding ->
        LazyColumn(
            Modifier
                .fillMaxSize()
                .glassSource(hazeState, MaterialTheme.colorScheme.background),
            contentPadding = padding,
        ) {
            if (!workAvailable) item { BackupErrorCard(stringResource(R.string.backup_work_disconnected), null) }
            item { SectionHeader(R.string.backup_manual) }
            item {
                InfoRow(R.string.backup_export, stringResource(R.string.backup_export_summary), enabled = workAvailable) {
                    state.dialog = BackupDialog.Export
                }
            }
            item {
                InfoRow(R.string.backup_import, stringResource(R.string.backup_import_summary), enabled = workAvailable) {
                    importFile.launch(arrayOf("application/json", "application/octet-stream"))
                }
            }
            item { SectionHeader(R.string.backup_automatic) }
            item { Note(stringResource(R.string.backup_automatic_summary)) }
            val failed = status?.takeIf { it.error != null }
            if (failed != null) {
                item { BackupErrorCard(stringResource(errorMessage(failed.error!!)), formatTime(failed.time)) }
            }
            item {
                InfoRow(R.string.backup_folder, state.folderName ?: stringResource(R.string.backup_not_set)) {
                    chooseFolder.launch(null)
                }
            }
            item {
                InfoRow(R.string.backup_password,
                    stringResource(if (state.hasPassword) R.string.backup_password_set else R.string.backup_not_set)) {
                    state.dialog = BackupDialog.AutomaticPassword
                }
            }
            item {
                SliderRow(R.string.backup_versions, R.string.backup_versions_format, state.versions,
                    AutomaticBackupWriter.VERSIONS_RANGE, onChange = state::changeVersions)
            }
            item {
                InfoRow(R.string.backup_now, lastBackupSummary(status, running),
                    enabled = configured && !running && workAvailable, onClick = state::backUpNow)
            }
            if (state.folder != null || state.hasPassword) {
                item {
                    InfoRow(R.string.backup_turn_off, stringResource(R.string.backup_turn_off_summary)) {
                        state.dialog = BackupDialog.TurnOff
                    }
                }
            }
        }
    }
    BackupDialogs(state, hazeState) { exportFile.launch(exportFileName()) }
}

private fun exportFileName() =
    "silo-export-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".json"

private fun formatTime(time: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(time))

@Composable
private fun lastBackupSummary(status: BackupStatus?, running: Boolean): String {
    if (running) return stringResource(R.string.backup_running)
    if (status == null) return stringResource(R.string.backup_never)
    val lines = mutableListOf(
        if (status.error == null) stringResource(R.string.backup_last_success, formatTime(status.time), status.fileName.orEmpty())
        else stringResource(R.string.backup_last_failure, formatTime(status.time))
    )
    if (status.attention.isNotEmpty()) lines += stringResource(R.string.backup_attention, status.attention.joinToString())
    if (status.oldKept) lines += stringResource(R.string.backup_old_kept)
    return lines.joinToString("\n")
}

/** An error that stays on screen until its cause is gone, with the [time] it happened when known. */
@Composable
private fun BackupErrorCard(message: String, time: String?) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(Modifier.padding(16.dp)) {
            if (time != null) {
                Text(stringResource(R.string.backup_error_title), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
            }
            Text(message, style = MaterialTheme.typography.bodyMedium)
            if (time != null) Text(time, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun BackupDialogs(state: BackupState, hazeState: HazeState, onSaveExport: () -> Unit) {
    state.busy?.let { progress ->
        BasicAlertDialog(onDismissRequest = {}) {
            GlassSurface(hazeState, RoundedCornerShape(28.dp), ownWindow = true) {
                Column(Modifier.padding(24.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator()
                        Spacer(Modifier.width(24.dp))
                        Text(stringResource(progress), style = MaterialTheme.typography.bodyLarge)
                    }
                    if (state.canStopWaiting) {
                        FlowRow(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = state::stopWaiting) { Text(stringResource(R.string.backup_stop_waiting)) }
                        }
                    }
                }
            }
        }
        return
    }
    val close = { state.dialog = null }
    when (val dialog = state.dialog) {
        null -> Unit
        BackupDialog.Export -> PasswordDialog(hazeState, R.string.backup_export_title, R.string.backup_export_action,
            allowPlain = true, onDismiss = close, onConfirm = state::prepareExport)
        BackupDialog.SaveExport -> LaunchedEffect(dialog) {
            state.dialog = null
            onSaveExport()
        }
        BackupDialog.AutomaticPassword -> PasswordDialog(hazeState, R.string.backup_automatic_password_title,
            R.string.backup_save, allowPlain = false, onDismiss = close) { state.savePassword(it!!) }
        is BackupDialog.ImportPassword -> UnlockDialog(hazeState, dialog.wrong, onDismiss = state::cancelImport, onConfirm = state::unlock)
        is BackupDialog.ImportPreview -> ImportPreviewDialog(hazeState, dialog.preview, dialog.plan, onDismiss = close) {
            state.applyBackup(dialog.plan, it)
        }
        is BackupDialog.Imported -> {
            val clonable = dialog.clonable
            SiloDialog(
                hazeState,
                title = stringResource(R.string.backup_imported),
                text = AnnotatedString(importedText(dialog)),
                dismissLabel = stringResource(if (clonable.isEmpty()) android.R.string.ok else R.string.backup_not_now),
                onDismiss = close,
                confirmLabel = if (clonable.isEmpty()) null else stringResource(R.string.backup_clone_action),
                onConfirm = {
                    val refreeze = dialog.result.missingWorkApps.filter { it.refreezeNotification }.map { it.packageName }
                    state.clone(clonable, refreeze.toSet())
                },
            )
        }
        BackupDialog.TurnOff -> SiloDialog(
            hazeState,
            title = null,
            text = AnnotatedString(stringResource(R.string.backup_turn_off_confirm)),
            dismissLabel = stringResource(android.R.string.cancel),
            onDismiss = close,
            confirmLabel = stringResource(R.string.backup_turn_off_action),
            onConfirm = state::turnOff,
        )
        is BackupDialog.Message -> SiloDialog(
            hazeState, title = null, text = AnnotatedString(dialog.text),
            dismissLabel = stringResource(android.R.string.ok), onDismiss = close,
        )
    }
}

/** Shows what the import changes; each sharing it would widen applies only if the user checks it. */
@Composable
private fun ImportPreviewDialog(
    hazeState: HazeState,
    preview: BackupPreview,
    plan: ImportPlan,
    onDismiss: () -> Unit,
    onConfirm: (Set<Sharing>) -> Unit,
) {
    var allowed by remember { mutableStateOf(emptySet<Sharing>()) }
    FormDialog(
        hazeState,
        R.string.backup_preview_title,
        confirmLabel = stringResource(R.string.backup_import_action),
        confirmEnabled = true,
        onDismiss = onDismiss,
        onConfirm = { onConfirm(allowed) },
    ) {
        Text(previewText(preview, plan), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (plan.widenings.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.backup_preview_sharing), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface)
            for (sharing in Sharing.entries.filter { it in plan.widenings }) {
                CheckRow(stringResource(SHARING_LABELS.getValue(sharing)), sharing in allowed) {
                    allowed = if (it) allowed + sharing else allowed - sharing
                }
            }
        }
    }
}

private val SHARING_LABELS = mapOf(
    Sharing.FILE_SHUTTLE to R.string.backup_share_file_shuttle,
    Sharing.PICKER to R.string.backup_share_picker,
    Sharing.CONTACT_SEARCH to R.string.backup_share_contacts,
    Sharing.INTERACTION to R.string.backup_share_interaction,
    Sharing.WIDGETS to R.string.backup_share_widgets,
)

private val SETTING_LABELS = mapOf(
    LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER to R.string.settings_cross_profile_file_chooser,
    LocalStorageManager.PREF_CROSS_PROFILE_PICKING to R.string.settings_cross_profile_picking,
    LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING to R.string.settings_block_contacts_searching,
    LocalStorageManager.PREF_AUTO_FREEZE_SERVICE to R.string.settings_auto_freeze_service,
    LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND to R.string.settings_dont_freeze_foreground,
    LocalStorageManager.PREF_AUTO_FREEZE_DELAY to R.string.settings_auto_freeze_delay,
)

@Composable
private fun settingValue(key: String, value: JsonPrimitive?): String = when {
    value == null -> stringResource(R.string.backup_value_unknown)
    key == LocalStorageManager.PREF_AUTO_FREEZE_DELAY -> stringResource(R.string.format_minutes, value.int / 60)
    else -> stringResource(if (value.boolean) R.string.on else R.string.off)
}

@Composable
private fun previewText(preview: BackupPreview, plan: ImportPlan): String {
    val lines = mutableListOf(stringResource(R.string.backup_preview_created, formatTime(preview.payload.createdAt),
        preview.payload.appVersion))
    if (!preview.encrypted) lines += stringResource(R.string.backup_preview_plain)
    lines += ""
    for ((plural, count) in listOf(
        R.plurals.backup_preview_settings to preview.settingCount,
        R.plurals.backup_preview_work_apps to preview.workAppCount,
        R.plurals.backup_preview_auto_freeze to preview.autoFreezeCount,
        R.plurals.backup_preview_refreeze to preview.refreezeNotificationCount,
        R.plurals.backup_preview_cross_profile to preview.crossProfilePackageCount,
        R.plurals.backup_preview_widgets to preview.widgetProviderCount,
    )) {
        lines += "• " + pluralStringResource(plural, count, count)
    }
    val changes = mutableListOf<String>()
    for (change in plan.settingChanges) {
        val label = SETTING_LABELS[change.key] ?: continue
        changes += "• " + stringResource(R.string.backup_preview_change, stringResource(label),
            settingValue(change.key, change.from), settingValue(change.key, change.to))
    }
    for ((label, added, removed) in listOf(
        Triple(R.string.auto_freeze, plan.autoFreezeAdded, plan.autoFreezeRemoved),
        Triple(R.string.refreeze_notification_setting, plan.refreezeAdded, plan.refreezeRemoved),
        Triple(R.string.allow_cross_profile_interaction, plan.interactionAdded, plan.interactionRemoved),
        Triple(R.string.allow_cross_profile_widgets, plan.widgetsAdded, plan.widgetsRemoved),
    )) {
        if (added.isNotEmpty()) changes += "• " + stringResource(R.string.backup_preview_add, stringResource(label), added.joinToString())
        if (removed.isNotEmpty()) {
            changes += "• " + stringResource(R.string.backup_preview_remove, stringResource(label), removed.joinToString())
        }
    }
    if (plan.notInstalledGrants.isNotEmpty()) {
        changes += "• " + stringResource(R.string.backup_preview_not_installed, plan.notInstalledGrants.joinToString())
    }
    if (changes.isNotEmpty()) {
        lines += ""
        lines += stringResource(R.string.backup_preview_changes)
        lines += changes
    }
    lines += ""
    lines += stringResource(R.string.backup_preview_replace)
    return lines.joinToString("\n")
}

@Composable
private fun importedText(dialog: BackupDialog.Imported): String {
    val resources = LocalResources.current
    val lines = mutableListOf<String>()
    val notApplied = dialog.result.notApplied
    if (notApplied.isNotEmpty()) {
        lines += stringResource(R.string.backup_not_applied, notApplied.joinToString { resources.getString(it) })
    }
    val clonable = dialog.clonable
    if (clonable.isNotEmpty()) {
        lines += pluralStringResource(R.plurals.backup_clone_offer, clonable.size, clonable.size,
            clonable.joinToString { it.displayLabel })
    }
    val elsewhere = dialog.result.missingWorkApps.size - clonable.size
    if (elsewhere > 0) lines += pluralStringResource(R.plurals.backup_missing_elsewhere, elsewhere, elsewhere)
    if (lines.isEmpty()) lines += stringResource(R.string.backup_imported_all)
    return lines.joinToString("\n\n")
}

/** A dialog with form content on a glass surface; the content scrolls when space runs out. */
@Composable
private fun FormDialog(
    hazeState: HazeState,
    @StringRes title: Int,
    confirmLabel: String,
    confirmEnabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    secure: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val policy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit
    BasicAlertDialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = policy)) {
        GlassSurface(hazeState, RoundedCornerShape(28.dp), ownWindow = true) {
            Column(Modifier.padding(24.dp)) {
                Text(stringResource(title), style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.height(16.dp))
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), content = content)
                FlowRow(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
                    TextButton(onClick = onConfirm, enabled = confirmEnabled) { Text(confirmLabel) }
                }
            }
        }
    }
}

@Composable
private fun PasswordField(state: TextFieldState, @StringRes label: Int, isError: Boolean = false) {
    SecureTextField(state, label = { Text(stringResource(label)) }, isError = isError, modifier = Modifier.fillMaxWidth())
}

/** A copy the caller can wipe; the field's text never becomes a String. */
private fun TextFieldState.toCharArray() = CharArray(text.length) { text[it] }

@Composable
private fun DialogNote(text: String, error: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp, bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/**
 * Asks for a new password twice, with a strength hint. With [allowPlain], the user can export without
 * encryption after a warning; [onConfirm] then gets null.
 */
@Composable
private fun PasswordDialog(
    hazeState: HazeState,
    @StringRes title: Int,
    @StringRes confirmLabel: Int,
    allowPlain: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (CharArray?) -> Unit,
) {
    // Not saveable: a password must never reach the saved instance state.
    val password = remember { TextFieldState() }
    val confirmation = remember { TextFieldState() }
    var plain by remember { mutableStateOf(false) }
    var plainWarning by remember { mutableStateOf(false) }
    val mismatch = confirmation.text.isNotEmpty() && !confirmation.text.contentEquals(password.text)
    FormDialog(
        hazeState,
        title,
        confirmLabel = stringResource(if (plain) R.string.backup_export_plain_action else confirmLabel),
        confirmEnabled = plain || password.text.isNotEmpty() && password.text.contentEquals(confirmation.text),
        onDismiss = onDismiss,
        onConfirm = { onConfirm(if (plain) null else password.toCharArray()) },
        secure = true,
    ) {
        if (plain) {
            DialogNote(stringResource(R.string.backup_plain_selected), error = true)
        } else {
            PasswordField(password, R.string.backup_password)
            if (password.text.isNotEmpty()) {
                val strength = passwordStrength(password.text)
                DialogNote(stringResource(STRENGTH[strength]), error = strength == 0)
            } else {
                Spacer(Modifier.height(12.dp))
            }
            PasswordField(confirmation, R.string.backup_password_confirm, isError = mismatch)
            DialogNote(stringResource(if (mismatch) R.string.backup_password_mismatch else R.string.backup_password_lost),
                error = mismatch)
        }
        if (allowPlain) {
            CheckRow(stringResource(R.string.backup_export_plain), plain) { if (it) plainWarning = true else plain = false }
        }
    }
    if (plainWarning) {
        SiloDialog(
            hazeState,
            title = stringResource(R.string.backup_plain_warning_title),
            text = textResource(R.string.backup_plain_warning),
            dismissLabel = stringResource(android.R.string.cancel),
            onDismiss = { plainWarning = false },
            confirmLabel = stringResource(R.string.backup_export_plain_action),
            onConfirm = {
                plainWarning = false
                plain = true
            },
        )
    }
}

@Composable
internal fun CheckRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(checked, role = Role.Checkbox, onValueChange = onChange)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Spacer(Modifier.width(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

private val STRENGTH = intArrayOf(R.string.backup_strength_weak, R.string.backup_strength_fair, R.string.backup_strength_strong)

@Composable
private fun UnlockDialog(hazeState: HazeState, wrong: Boolean, onDismiss: () -> Unit, onConfirm: (CharArray) -> Unit) {
    val password = remember { TextFieldState() }
    FormDialog(
        hazeState,
        R.string.backup_import_password_title,
        confirmLabel = stringResource(R.string.backup_unlock),
        confirmEnabled = password.text.isNotEmpty(),
        onDismiss = onDismiss,
        onConfirm = { onConfirm(password.toCharArray()) },
        secure = true,
    ) {
        DialogNote(stringResource(R.string.backup_import_password_summary))
        PasswordField(password, R.string.backup_password, isError = wrong)
        if (wrong) DialogNote(stringResource(R.string.backup_wrong_password), error = true)
    }
}
