@file:OptIn(ExperimentalMaterial3Api::class)

package xyz.serenitty.silo.ui

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.RemoteException
import android.provider.Settings
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.chrisbanes.haze.rememberHazeState
import xyz.serenitty.silo.R
import xyz.serenitty.silo.backup.AutomaticBackups
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.theme.GlassSurface
import xyz.serenitty.silo.ui.theme.glassSource
import xyz.serenitty.silo.ui.theme.glassBarColors
import xyz.serenitty.silo.util.SettingsManager
import xyz.serenitty.silo.util.Utility

private const val PICKER_ACK_TIMEOUT_MS = 5_000L

/** A special access that Android grants in its own settings screen. */
private class AccessRequest(@StringRes val message: Int, val settingsAction: String)

/**
 * Settings of both profiles. [workService] answers for the work profile; without it work settings are unavailable.
 * [onDisconnected] runs once, when a call first finds the work service gone, which is not an answer to that call.
 */
private class SettingsState(
    private val context: Context,
    private val workService: IShelterService?,
    private val onDisconnected: () -> Unit,
) {
    private val manager = SettingsManager.getInstance()
    val backups = AutomaticBackups.get(context)
    private var pickerReply: PickerPolicyReply? = null
    private var disconnected = false

    // A read asked for while a reply was pending; it runs once that reply arrives.
    private var pickerReadQueued = false

    var isolated by mutableStateOf(manager.isolated)
        private set
    var pickingChecked by mutableStateOf(false)
        private set
    var pickingEnabled by mutableStateOf(false)
        private set
    var pickingSummary by mutableIntStateOf(R.string.settings_cross_profile_picking_desc)
        private set
    var fileShuttle by mutableStateOf(manager.crossProfileFileChooserEnabled)
        private set
    // Whether the work profile reported the same File Shuttle setting as this profile.
    var fileShuttleConfirmed by mutableStateOf(false)
        private set
    var blockContactsSearching by mutableStateOf(manager.blockContactsSearchingEnabled)
        private set
    var paymentStub by mutableStateOf(manager.paymentStubEnabled)
        private set
    var autoFreezeService by mutableStateOf(manager.autoFreezeServiceEnabled)
        private set
    var autoFreezeDelay by mutableIntStateOf(manager.autoFreezeDelay)
        private set
    var skipForeground by mutableStateOf(manager.skipForegroundEnabled)
        private set
    var accessRequest by mutableStateOf<AccessRequest?>(null)

    // File Shuttle needs Android 11 or later, and the overlay permission that Android Go doesn't allow.
    val fileShuttleAvailable = Build.VERSION.SDK_INT != Build.VERSION_CODES.Q
        && !context.getSystemService(ActivityManager::class.java).isLowRamDevice

    val version: String? = context.packageManager.getPackageInfo(context.packageName, 0).versionName

    /** Read again what may have changed in another screen, such as Android's special access settings. */
    fun onResume() {
        autoFreezeDelay = manager.autoFreezeDelay
        isolated = manager.isolated
        blockContactsSearching = manager.blockContactsSearchingEnabled
        fileShuttle = manager.crossProfileFileChooserEnabled
        if (isolated) {
            pickingChecked = false
            pickingEnabled = false
            return
        }
        updateCrossProfilePicking(null)
        readWorkFileShuttle()
    }

    /**
     * Each profile's File Shuttle service enforces its own setting. The work value counts only once the work
     * profile has applied this profile's latest request. An off it reports then turns this profile off too,
     * locally, so neither provider stays enabled.
     */
    private fun reportDisconnected() {
        if (disconnected) return
        disconnected = true
        onDisconnected()
    }

    private fun readWorkFileShuttle() {
        val work = try {
            workService?.let(manager::workFileShuttle)
        } catch (e: RemoteException) {
            reportDisconnected()
            null
        } catch (e: RuntimeException) {
            null
        }
        if (work == false && fileShuttle && !manager.isolated) {
            manager.setCrossProfileFileChooserLocally(false)
            fileShuttle = false
        }
        fileShuttleConfirmed = work == fileShuttle
    }

    fun dispose() {
        pickerReply?.cancel()
        pickerReply = null
        pickerReadQueued = false
    }

    /** Reads the picker policy from the work profile, or asks it to change when [enabled] is set. */
    fun updateCrossProfilePicking(enabled: Boolean?) {
        if (pickerReply != null) {
            if (enabled == null) pickerReadQueued = true
            return
        }
        pickingEnabled = false
        if (workService == null) {
            pickingSummary = R.string.settings_cross_profile_picking_unavailable
            return
        }
        pickingSummary = if (enabled == null) {
            R.string.settings_cross_profile_picking_working
        } else {
            R.string.settings_cross_profile_picking_saving
        }
        val reply = PickerPolicyReply(PICKER_ACK_TIMEOUT_MS) {
            showPickingState(it)
            // After the work profile answered, so the backup reads the new policy.
            if (enabled != null) backups.onSettingsChanged(workService)
        }
        pickerReply = reply
        try {
            // One-way calls to the same Binder are ordered, including a recreated screen's read.
            workService.requestCrossProfilePicking(
                enabled?.let { SettingsManager.signedCrossProfilePickingRequest(it) }, reply)
        } catch (e: RemoteException) {
            reply.unconfirmed()
            reportDisconnected()
        } catch (e: RuntimeException) {
            reply.unconfirmed()
        }
    }

    private fun showPickingState(state: Int) {
        pickerReply = null
        if (pickerReadQueued) {
            pickerReadQueued = false
            updateCrossProfilePicking(null)
            return
        }
        if (state < 0) {
            pickingSummary = R.string.settings_cross_profile_picking_unavailable
            return
        }
        val checked = state and IShelterService.CROSS_PROFILE_PICKING_ENABLED != 0
        val restricted = state and IShelterService.CROSS_PROFILE_PICKING_RESTRICTED != 0
        pickingChecked = checked
        pickingEnabled = !restricted || checked
        pickingSummary = if (restricted) {
            R.string.settings_cross_profile_picking_restricted
        } else {
            R.string.settings_cross_profile_picking_desc
        }
    }

    fun changeFileShuttle(enabled: Boolean) {
        if (manager.isolated) return
        if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // All files access, in both profiles.
            if (!ensureAccess(R.string.request_storage_manager, Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION) {
                    it.hasAllFileAccessPermission() && Utility.checkAllFileAccessPermission()
                }) return
            // File Shuttle starts its services from the background. Enabling this permission can hide
            // bugs with background activities; test with it disabled.
            if (!ensureAccess(R.string.request_system_alert, Settings.ACTION_MANAGE_OVERLAY_PERMISSION) {
                    it.hasSystemAlertPermission() && Utility.checkSystemAlertPermission(context)
                }) return
        }
        fileShuttle = enabled
        // The work profile applies the change in its own activity; this screen reads it back on resume.
        fileShuttleConfirmed = false
        try {
            manager.crossProfileFileChooserEnabled = enabled
        } catch (e: RuntimeException) {
            // The work profile is unreachable. This profile changed; the row stays unconfirmed.
        }
        backups.onSettingsChanged(workService)
    }

    fun changeBlockContactsSearching(enabled: Boolean) {
        if (manager.isolated) return
        manager.blockContactsSearchingEnabled = enabled
        blockContactsSearching = enabled
        backups.onSettingsChanged(workService)
    }

    fun changePaymentStub(enabled: Boolean) {
        manager.paymentStubEnabled = enabled
        paymentStub = enabled
    }

    fun changeAutoFreezeService(enabled: Boolean) {
        manager.autoFreezeServiceEnabled = enabled
        autoFreezeService = enabled
        backups.onSettingsChanged(workService)
    }

    fun changeAutoFreezeDelay(seconds: Int) {
        manager.autoFreezeDelay = seconds
        autoFreezeDelay = manager.autoFreezeDelay
        backups.onSettingsChanged(workService)
    }

    fun changeSkipForeground(enabled: Boolean) {
        if (enabled && !ensureAccess(R.string.request_usage_stats, Settings.ACTION_USAGE_ACCESS_SETTINGS) {
                it.hasUsageStatsPermission() && Utility.checkUsageStatsPermission(context)
            }) return
        manager.skipForegroundEnabled = enabled
        skipForeground = enabled
        backups.onSettingsChanged(workService)
    }

    /**
     * Whether both profiles have the access; otherwise asks the user to grant it in Android's settings.
     * A lost work service is not a missing access: changing some accesses restarts the work process.
     */
    private fun ensureAccess(@StringRes message: Int, settingsAction: String, granted: (IShelterService) -> Boolean): Boolean {
        val ok = try {
            workService != null && granted(workService)
        } catch (e: RemoteException) {
            reportDisconnected()
            return false
        }
        if (!ok) accessRequest = AccessRequest(message, settingsAction)
        return ok
    }
}

@Composable
fun SettingsScreen(
    workService: IShelterService?,
    onBack: () -> Unit,
    onDisconnected: () -> Unit,
    onOpenBackups: () -> Unit,
    onOpenSecurity: () -> Unit,
) {
    val context = LocalContext.current
    val state = remember(workService) { SettingsState(context, workService, onDisconnected) }
    DisposableEffect(state) { onDispose { state.dispose() } }
    LifecycleResumeEffect(state) {
        state.onResume()
        onPauseOrDispose { }
    }
    val hazeState = rememberHazeState()
    Scaffold(
        topBar = {
            GlassSurface(hazeState, BarShape) {
                TopAppBar(
                    title = { Text(stringResource(R.string.settings)) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(painterResource(R.drawable.ic_arrow_back_24dp), stringResource(R.string.back))
                        }
                    },
                    colors = glassBarColors(),
                )
            }
        },
    ) { padding ->
        LazyColumn(
            Modifier
                .fillMaxSize()
                .glassSource(hazeState, MaterialTheme.colorScheme.background),
            contentPadding = padding,
        ) {
            item { SectionHeader(R.string.settings_interaction) }
            if (state.isolated) item { Note(stringResource(R.string.strict_isolation_locked)) }
            item {
                SwitchRow(R.string.settings_cross_profile_picking,
                    if (state.isolated) R.string.settings_cross_profile_picking_desc else state.pickingSummary,
                    !state.isolated && state.pickingChecked, enabled = !state.isolated && state.pickingEnabled) { state.updateCrossProfilePicking(it) }
            }
            item {
                SwitchRow(R.string.settings_cross_profile_file_chooser,
                    when {
                        !state.fileShuttleAvailable -> R.string.settings_cross_profile_file_chooser_unavailable
                        !state.isolated && !state.fileShuttleConfirmed -> R.string.settings_cross_profile_file_chooser_unconfirmed
                        else -> R.string.settings_cross_profile_file_chooser_desc
                    },
                    // Shown on while the work profile may still share files, so "off" can be sent again.
                    !state.isolated && (state.fileShuttle || (state.fileShuttleAvailable && !state.fileShuttleConfirmed)),
                    enabled = !state.isolated && state.fileShuttleAvailable,
                    onChange = state::changeFileShuttle)
            }
            item {
                SwitchRow(R.string.settings_block_contacts_searching, R.string.settings_block_contacts_searching_desc,
                    state.blockContactsSearching, enabled = !state.isolated, onChange = state::changeBlockContactsSearching)
            }
            item {
                SwitchRow(R.string.settings_payment_stub, R.string.settings_payment_stub_desc, state.paymentStub,
                    onChange = state::changePaymentStub)
            }
            item { SectionHeader(R.string.security) }
            item {
                InfoRow(R.string.work_security, stringResource(R.string.work_security_open_summary),
                    enabled = workService != null, onClick = onOpenSecurity)
            }
            item { SectionHeader(R.string.settings_services) }
            item {
                SwitchRow(R.string.settings_auto_freeze_service, R.string.settings_auto_freeze_service_desc,
                    state.autoFreezeService, onChange = state::changeAutoFreezeService)
            }
            item { AutoFreezeDelayRow(state) }
            item {
                SwitchRow(R.string.settings_dont_freeze_foreground, R.string.settings_dont_freeze_foreground_desc,
                    state.skipForeground, enabled = state.autoFreezeService, onChange = state::changeSkipForeground)
            }
            item { SectionHeader(R.string.backups) }
            item {
                InfoRow(R.string.backups_open, stringResource(
                    if (state.backups.enabled) R.string.backups_automatic_on else R.string.backups_automatic_off),
                    enabled = workService != null, onClick = onOpenBackups)
            }
            item { SectionHeader(R.string.settings_about) }
            item { InfoRow(R.string.settings_version, state.version.orEmpty()) }
            item {
                val url = stringResource(R.string.settings_source_code_url)
                InfoRow(R.string.settings_latest_release, stringResource(R.string.settings_latest_release_summary)) {
                    openProjectPage(context, "$url/releases/latest")
                }
            }
            item {
                val url = stringResource(R.string.settings_source_code_url)
                InfoRow(R.string.settings_source_code, url) { openProjectPage(context, url) }
            }
        }
    }
    state.accessRequest?.let { request ->
        SiloDialog(
            hazeState,
            title = null,
            text = textResource(request.message),
            dismissLabel = stringResource(android.R.string.cancel),
            onDismiss = { state.accessRequest = null },
            confirmLabel = stringResource(android.R.string.ok),
            onConfirm = {
                state.accessRequest = null
                context.startActivity(Intent(request.settingsAction))
            },
        )
    }
}

private fun openProjectPage(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
        return
    } catch (_: ActivityNotFoundException) {
        // No browser installed.
    } catch (_: SecurityException) {
        // The device policy may block external links.
    }
    Toast.makeText(context, R.string.settings_no_browser, Toast.LENGTH_SHORT).show()
}

@Composable
private fun AutoFreezeDelayRow(state: SettingsState) {
    var expanded by remember { mutableStateOf(false) }
    val enabled = state.autoFreezeService
    Box {
        InfoRow(R.string.settings_auto_freeze_delay, stringResource(R.string.format_minutes, state.autoFreezeDelay / 60),
            enabled = enabled) { expanded = true }
        DropdownMenu(expanded = expanded && enabled, onDismissRequest = { expanded = false }) {
            for (seconds in SettingsManager.getAutoFreezeDelayOptions()) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.format_minutes, seconds / 60)) },
                    onClick = {
                        expanded = false
                        state.changeAutoFreezeDelay(seconds)
                    },
                )
            }
        }
    }
}

@Composable
internal fun InfoRow(@StringRes title: Int, summary: String, enabled: Boolean = true, onClick: (() -> Unit)? = null) {
    Column(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA),
    ) {
        Text(stringResource(title), style = MaterialTheme.typography.bodyLarge)
        Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
