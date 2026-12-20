package xyz.serenitty.silo.ui

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.RemoteException
import android.provider.Settings
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.serenitty.silo.R
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.theme.glassSource
import xyz.serenitty.silo.util.ApplicationInfoWrapper
import xyz.serenitty.silo.util.SettingsManager
import xyz.serenitty.silo.util.StrictIsolation
import xyz.serenitty.silo.util.Utility

// AOSP Settings screens, not in the public SDK. Trusted credentials lists work certificates in their own group.
// The work profile lock and "Use one lock" are under More security & privacy on Android 14 and later, and under
// Advanced security settings on Android 12 and 13; older versions show them on the security screen itself.
private const val ACTION_TRUSTED_CREDENTIALS = "com.android.settings.TRUSTED_CREDENTIALS"
private const val ACTION_MORE_SECURITY_PRIVACY = "com.android.settings.MORE_SECURITY_PRIVACY_SETTINGS"
private const val ACTION_SECURITY_ADVANCED = "com.android.settings.security.SECURITY_ADVANCED_SETTINGS"

private class RestrictionRow(val restriction: Int, @StringRes val title: Int, @StringRes val summary: Int)

private val RESTRICTION_ROWS = listOf(
    RestrictionRow(IShelterService.WORK_SECURITY_SCREEN_CAPTURE, R.string.work_security_screen_capture,
        R.string.work_security_screen_capture_summary),
    RestrictionRow(IShelterService.WORK_SECURITY_CROSS_PROFILE_COPY, R.string.work_security_copy,
        R.string.work_security_copy_summary),
    RestrictionRow(IShelterService.WORK_SECURITY_DEBUGGING, R.string.work_security_debugging,
        R.string.work_security_debugging_summary),
    RestrictionRow(IShelterService.WORK_SECURITY_UNKNOWN_SOURCES, R.string.work_security_unknown_sources,
        R.string.work_security_unknown_sources_summary),
)

/**
 * The work profile's security settings. Every value comes back from the work profile after each change. Calls run
 * off the main thread, one at a time; controls wait for the readback ([busy]).
 * [onDisconnected] runs once, when a call first finds the work service gone.
 */
private class SecurityState(
    private val context: Context,
    private val workService: IShelterService,
    private val scope: CoroutineScope,
    private val onDisconnected: () -> Unit,
) {
    private var disconnected = false

    /** Whether a call to the work profile is running. */
    var busy by mutableStateOf(false)
        private set

    /** Whether the last read reached the work profile, and whether a read finished at all. */
    var available by mutableStateOf(false)
        private set
    var readOnce by mutableStateOf(false)
        private set
    var isolation by mutableIntStateOf(IShelterService.ISOLATION_OFF)
        private set
    var isolationRequest by mutableStateOf<Boolean?>(null)
    val sharingEnabled get() = enabled && isolation == IShelterService.ISOLATION_OFF
    var restrictions by mutableIntStateOf(0)
        private set
    var lock by mutableIntStateOf(IShelterService.WORK_LOCK_UNKNOWN)
        private set
    var permissionPolicy by mutableIntStateOf(-1)
        private set
    var watcher by mutableIntStateOf(IShelterService.PERMISSION_WATCHER_OFF)
        private set
    var watcherNeedsNotifications by mutableStateOf(false)
    var vpnApps by mutableStateOf<List<ApplicationInfoWrapper>>(emptyList())
        private set
    var vpnPackage by mutableStateOf<String?>(null)
        private set
    var vpnLockdown by mutableIntStateOf(IShelterService.VPN_LOCKDOWN_OFF)
        private set

    /** A VPN app chosen in the picker, waiting for confirmation. */
    var vpnCandidate by mutableStateOf<ApplicationInfoWrapper?>(null)

    /** IShelterService.LINKS_*: the choices saved in Work, and whether Android routes Work to Personal. */
    var links by mutableIntStateOf(0)
        private set

    /** Personal to Work is chosen, but Android doesn't route it from here. */
    var personalLinksSuspended by mutableStateOf(false)
        private set

    /** Personal apps that Android lets read work calendar events, with labels; null if it allows every app. */
    var calendarApps by mutableStateOf<List<ApplicationInfoWrapper>?>(emptyList())
        private set

    /** Personal apps that request calendar access, loaded when the user wants to add one. */
    var calendarChoices by mutableStateOf<List<ApplicationInfoWrapper>?>(null)

    /** A personal app chosen for work calendar access, waiting for confirmation. */
    var calendarCandidate by mutableStateOf<ApplicationInfoWrapper?>(null)

    val enabled get() = available && !busy

    private val readBlock: suspend () -> Unit = { readNow() }

    fun read() = launch(readBlock)

    fun changeIsolation(enabled: Boolean) = change {
        val settings = SettingsManager.getInstance()
        if (enabled) settings.applyPersonalIsolation(true, 0)
        val applied = workService.setIsolationEnabled(enabled)
        // Finish the local change even if the screen closes while the call is in progress.
        if (applied && !enabled) settings.applyPersonalIsolation(false, workService.crossProfileLinks)
        applied
    }

    fun changeRestriction(restriction: Int, blocked: Boolean) = change { workService.setWorkSecurityRestriction(restriction, blocked) }

    fun changePermissionPolicy(policy: Int) = change { workService.setPermissionPolicy(policy) }

    fun changeVpn(packageName: String?, lockdown: Boolean) = change { workService.setAlwaysOnVpn(packageName, lockdown) }

    fun changeLinks(link: Int, enabled: Boolean) = change {
        if (link != IShelterService.LINKS_PERSONAL_TO_WORK) return@change workService.setCrossProfileLinks(link, enabled)
        // Off in Personal first, so a failure in Work can't leave Silo offering links to Work.
        if (!enabled) Utility.setLinkActivityEnabled(context, false)
        val applied = workService.setCrossProfileLinks(link, enabled)
        if (enabled && applied) Utility.setLinkActivityEnabled(context, true)
        applied && (!enabled || !isPersonalLinksSuspended(workService.crossProfileLinks))
    }

    fun changeCalendar(packages: List<String>) = change { workService.setCrossProfileCalendarPackages(packages) }

    fun loadCalendarChoices() = launch {
        val allowed = calendarApps?.map { it.packageName }.orEmpty()
        calendarChoices = call { personalCalendarApps() }?.filter { it.packageName !in allowed }
    }

    // Chosen, but Silo's link screen is off here or Android doesn't forward its request to Work, for example while
    // sharing into Work is restricted. The choice stays visible so it can be withdrawn.
    private fun isPersonalLinksSuspended(workLinks: Int): Boolean = workLinks and IShelterService.LINKS_PERSONAL_TO_WORK != 0
        && !(Utility.isLinkActivityEnabled(context) && Utility.hasProfileRoute(context, Intent(DummyActivity.OPEN_LINK_IN_WORK)))

    private fun personalApp(packageName: String): ApplicationInfoWrapper = try {
        ApplicationInfoWrapper(context.packageManager.getApplicationInfo(packageName, 0), context.packageManager)
    } catch (e: PackageManager.NameNotFoundException) {
        // Allowed in Work but not installed here, or hidden from Silo.
        ApplicationInfoWrapper(ApplicationInfo().also { it.packageName = packageName })
    }

    private fun personalCalendarApps(): List<ApplicationInfoWrapper> {
        val packages = context.packageManager
        @Suppress("DEPRECATION") // The flags overload needs Android 13.
        val installed = packages.getInstalledPackages(PackageManager.GET_PERMISSIONS)
        return installed
            .filter { it.packageName != context.packageName && it.requestedPermissions?.contains(Manifest.permission.READ_CALENDAR) == true }
            .mapNotNull { it.applicationInfo?.let { info -> ApplicationInfoWrapper(info, packages) } }
            .sortedBy { it.label }
    }

    fun changeWatcher(enabled: Boolean) = launch {
        // Turning it on takes a snapshot of every work app.
        if (call { workService.setPermissionWatcherEnabled(enabled) } == false) watcherNeedsNotifications = true
        if (!disconnected) readNow()
    }

    private fun change(apply: () -> Boolean) = launch {
        val applied = call(apply)
        if (disconnected) return@launch
        if (applied != true) Toast.makeText(context, R.string.work_security_not_applied, Toast.LENGTH_SHORT).show()
        readNow()
    }

    // A read asked for while another call ran; it runs when that call ends, so a resume is never lost.
    private var readQueued = false

    // Whether the call started; one that arrives while another runs is dropped, unless it is a read.
    private fun launch(block: suspend () -> Unit): Boolean {
        if (disconnected) return false
        if (busy) {
            if (block === readBlock) readQueued = true
            return false
        }
        busy = true
        scope.launch(Dispatchers.Main.immediate) {
            try {
                block()
            } finally {
                busy = false
                if (readQueued) {
                    readQueued = false
                    read()
                }
            }
        }
        return true
    }

    private suspend fun readNow() {
        // Reads every value off the main thread, then shows them together.
        val show = call {
            val restrictions = workService.workSecurityRestrictions
            val lock = workService.workLockState
            val permissionPolicy = workService.permissionPolicy
            val watcher = workService.permissionWatcherState
            val vpnApps = workService.vpnApps
            val vpnPackage = workService.alwaysOnVpnPackage
            val vpnLockdown = workService.alwaysOnVpnLockdown
            val isolation = workService.isolationState
            val links = workService.crossProfileLinks
            SettingsManager.getInstance().applyPersonalIsolation(isolation != IShelterService.ISOLATION_OFF, links)
            val personalLinksSuspended = isPersonalLinksSuspended(links)
            val calendarApps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                workService.crossProfileCalendarPackages?.map(::personalApp)
            } else emptyList()
            val readback: () -> Unit = {
                this.isolation = isolation
                this.restrictions = restrictions
                this.lock = lock
                this.permissionPolicy = permissionPolicy
                this.watcher = watcher
                this.vpnApps = vpnApps
                this.vpnPackage = vpnPackage
                this.vpnLockdown = vpnLockdown
                this.links = links
                this.personalLinksSuspended = personalLinksSuspended
                this.calendarApps = calendarApps
            }
            readback
        }
        readOnce = true
        available = show != null
        show?.invoke()
    }

    // Null if the call failed.
    private suspend fun <T> call(block: () -> T): T? = try {
        withContext(Dispatchers.IO) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: RemoteException) {
        if (!disconnected) {
            disconnected = true
            onDisconnected()
        }
        null
    } catch (e: RuntimeException) {
        // The work service refused, for example after Silo stopped being its profile owner.
        null
    }
}

@Composable
fun SecurityScreen(workService: IShelterService, onBack: () -> Unit, onDisconnected: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = remember(workService) { SecurityState(context, workService, scope, onDisconnected) }
    // Android's settings screens can change the lock and notification access.
    LifecycleResumeEffect(state) {
        state.read()
        onPauseOrDispose { }
    }
    val hazeState = rememberHazeState()
    AppearanceScaffold(R.string.work_security, hazeState, onBack) { padding ->
        LazyColumn(
            Modifier
                .fillMaxSize()
                .glassSource(hazeState, MaterialTheme.colorScheme.background),
            contentPadding = padding,
        ) {
            if (state.readOnce && !state.available) item { Note(stringResource(R.string.work_security_unavailable)) }
            item { SectionHeader(R.string.work_security_restrictions) }
            item {
                val unrestricted = state.isolation == IShelterService.ISOLATION_OFF && state.calendarApps == null
                val summary = when {
                    unrestricted -> R.string.strict_isolation_calendar
                    state.isolation == IShelterService.ISOLATION_INCOMPLETE -> R.string.strict_isolation_incomplete
                    else -> R.string.strict_isolation_summary
                }
                SwitchRow(R.string.strict_isolation, summary, state.isolation == IShelterService.ISOLATION_ON,
                    enabled = state.enabled && !unrestricted) {
                    state.isolationRequest = it
                }
            }
            if (state.isolation == IShelterService.ISOLATION_INCOMPLETE) {
                item {
                    TextButton(onClick = { state.isolationRequest = false }, enabled = state.enabled) {
                        Text(stringResource(R.string.strict_isolation_restore))
                    }
                }
            }
            for (row in RESTRICTION_ROWS) {
                item(key = row.restriction) {
                    SwitchRow(row.title, row.summary, state.restrictions and row.restriction != 0,
                        enabled = if (StrictIsolation.controls(row.restriction)) state.sharingEnabled else state.enabled) {
                        state.changeRestriction(row.restriction, it)
                    }
                }
            }
            item { SectionHeader(R.string.always_on_vpn) }
            item { VpnAppRow(state) }
            item {
                SwitchRow(R.string.always_on_vpn_lockdown,
                    if (state.vpnLockdown == IShelterService.VPN_LOCKDOWN_UNKNOWN) R.string.always_on_vpn_lockdown_unknown
                    else R.string.always_on_vpn_lockdown_summary,
                    state.vpnLockdown == IShelterService.VPN_LOCKDOWN_ON,
                    enabled = state.enabled && state.vpnPackage != null) { state.changeVpn(state.vpnPackage, it) }
            }
            item { Note(stringResource(R.string.always_on_vpn_note)) }
            item {
                TextButton(
                    onClick = { openAndroidSettings(context, Settings.ACTION_VPN_SETTINGS) },
                    modifier = Modifier.padding(horizontal = 4.dp),
                ) { Text(stringResource(R.string.always_on_vpn_settings)) }
            }
            item { SectionHeader(R.string.cross_profile_links) }
            for ((link, title, summary) in listOf(
                Triple(IShelterService.LINKS_WORK_TO_PERSONAL, R.string.links_work_to_personal,
                    R.string.links_work_to_personal_summary),
                Triple(IShelterService.LINKS_PERSONAL_TO_WORK, R.string.links_personal_to_work,
                    R.string.links_personal_to_work_summary),
            )) {
                item(key = "links$link") {
                    val suspended = if (link == IShelterService.LINKS_WORK_TO_PERSONAL) {
                        state.links and IShelterService.LINKS_WORK_TO_PERSONAL_SUSPENDED != 0
                    } else state.personalLinksSuspended
                    SwitchRow(title, if (suspended) R.string.links_suspended else summary, state.links and link != 0,
                        enabled = state.sharingEnabled) { state.changeLinks(link, it) }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) calendarSection(state)
            item { SectionHeader(R.string.work_security_lock_and_certificates) }
            item {
                InfoRow(R.string.work_lock, stringResource(when (state.lock) {
                    IShelterService.WORK_LOCK_SEPARATE -> R.string.work_lock_separate
                    IShelterService.WORK_LOCK_SAME_AS_SCREEN_LOCK -> R.string.work_lock_same
                    IShelterService.WORK_LOCK_NONE -> R.string.work_lock_none
                    else -> R.string.work_lock_unknown
                }), enabled = state.available)
            }
            item {
                TextButton(
                    onClick = { openAndroidSettings(context, ACTION_MORE_SECURITY_PRIVACY, ACTION_SECURITY_ADVANCED,
                        Settings.ACTION_SECURITY_SETTINGS) },
                    modifier = Modifier.padding(horizontal = 4.dp),
                ) { Text(stringResource(R.string.work_lock_open)) }
            }
            item {
                InfoRow(R.string.work_certificates, stringResource(R.string.work_certificates_summary)) {
                    openAndroidSettings(context, ACTION_TRUSTED_CREDENTIALS, Settings.ACTION_SECURITY_SETTINGS)
                }
            }
            item { SectionHeader(R.string.work_security_permissions) }
            item {
                Column(Modifier.selectableGroup()) {
                    Text(
                        stringResource(R.string.permission_policy),
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                    for ((policy, label) in listOf(
                        DevicePolicyManager.PERMISSION_POLICY_PROMPT to R.string.permission_policy_prompt,
                        DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY to R.string.permission_policy_auto_deny,
                    )) {
                        RadioRow(label, state.permissionPolicy == policy, state.sharingEnabled) { state.changePermissionPolicy(policy) }
                    }
                }
            }
            item { Note(stringResource(R.string.permission_policy_summary)) }
            item {
                SwitchRow(R.string.permission_watcher,
                    if (state.watcher == IShelterService.PERMISSION_WATCHER_PAUSED) R.string.permission_watcher_paused
                    else R.string.permission_watcher_summary,
                    state.watcher != IShelterService.PERMISSION_WATCHER_OFF, enabled = state.enabled,
                    onChange = state::changeWatcher)
            }
        }
    }
    state.isolationRequest?.let { enable ->
        SiloDialog(
            hazeState,
            title = stringResource(if (enable) R.string.strict_isolation_enable else R.string.strict_isolation_disable),
            text = textResource(if (enable) R.string.strict_isolation_confirm else R.string.strict_isolation_restore_summary),
            dismissLabel = stringResource(R.string.cancel),
            onDismiss = { state.isolationRequest = null },
            confirmLabel = stringResource(if (enable) R.string.strict_isolation_on else R.string.strict_isolation_restore),
            onConfirm = { if (state.changeIsolation(enable)) state.isolationRequest = null },
        )
    }
    state.vpnCandidate?.let { app ->
        // The choice goes with the app in one change, so Work is never without lockdown in between.
        var lockdown by remember(app) { mutableStateOf(state.vpnLockdown == IShelterService.VPN_LOCKDOWN_ON) }
        SiloDialog(
            hazeState,
            title = stringResource(R.string.always_on_vpn_confirm_title, app.displayLabel),
            text = AnnotatedString(stringResource(R.string.always_on_vpn_confirm_text, app.packageName)),
            dismissLabel = stringResource(R.string.cancel),
            onDismiss = { state.vpnCandidate = null },
            confirmLabel = stringResource(R.string.always_on_vpn_confirm),
            // While a read runs the change can't start yet; the dialog stays for another tap.
            onConfirm = { if (state.changeVpn(app.packageName, lockdown)) state.vpnCandidate = null },
        ) { CheckRow(stringResource(R.string.always_on_vpn_lockdown), lockdown) { lockdown = it } }
    }
    state.calendarCandidate?.let { app ->
        SiloDialog(
            hazeState,
            title = stringResource(R.string.work_calendar_confirm_title, app.displayLabel),
            text = AnnotatedString(stringResource(R.string.work_calendar_confirm_text, app.packageName, app.displayLabel)),
            dismissLabel = stringResource(R.string.cancel),
            onDismiss = { state.calendarCandidate = null },
            confirmLabel = stringResource(R.string.work_calendar_allow),
            onConfirm = {
                val allowed = state.calendarApps?.map { it.packageName }.orEmpty()
                if (state.changeCalendar(allowed + app.packageName)) state.calendarCandidate = null
            },
        )
    }
    if (state.watcherNeedsNotifications) {
        SiloDialog(
            hazeState,
            title = null,
            text = textResource(R.string.permission_watcher_needs_notifications),
            dismissLabel = stringResource(android.R.string.ok),
            onDismiss = { state.watcherNeedsNotifications = false },
        )
    }
}

@Composable
private fun VpnAppRow(state: SecurityState) {
    var expanded by remember { mutableStateOf(false) }
    val active = state.vpnPackage
    Box {
        InfoRow(R.string.always_on_vpn_app, when {
            !state.available -> stringResource(R.string.always_on_vpn_unknown)
            active == null -> stringResource(R.string.always_on_vpn_off)
            // App labels aren't unique, so the package name identifies the app. A frozen app isn't listed.
            else -> stringResource(R.string.always_on_vpn_app_summary,
                state.vpnApps.firstOrNull { it.packageName == active }?.displayLabel ?: active, active)
        }, enabled = state.enabled) { expanded = true }
        DropdownMenu(expanded = expanded && state.enabled, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(text = { Text(stringResource(R.string.always_on_vpn_off)) }, onClick = {
                expanded = false
                state.changeVpn(null, false)
            })
            for (app in state.vpnApps) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.always_on_vpn_app_summary, app.displayLabel, app.packageName)) },
                    onClick = {
                        expanded = false
                        state.vpnCandidate = app
                    },
                )
            }
        }
    }
}

private fun LazyListScope.calendarSection(state: SecurityState) {
    item { SectionHeader(R.string.work_calendar) }
    val apps = state.calendarApps
    if (!state.available) {
        // An empty list means none only once Work has answered.
        item { Note(stringResource(R.string.work_calendar_unverified)) }
    } else if (apps == null) {
        // Silo never sets this; it can only come from outside Silo.
        item {
            val text = stringResource(R.string.work_calendar_every_app)
            CalendarAppRow(text, text, state) { state.changeCalendar(emptyList()) }
        }
    } else {
        if (apps.isEmpty()) item { Note(stringResource(R.string.work_calendar_none)) }
        for (app in apps) {
            item(key = "calendar" + app.packageName) {
                CalendarAppRow(stringResource(R.string.always_on_vpn_app_summary, app.displayLabel, app.packageName),
                    app.displayLabel, state) {
                    state.changeCalendar(apps.map { it.packageName } - app.packageName)
                }
            }
        }
    }
    item { CalendarAddRow(state) }
    item { Note(stringResource(R.string.work_calendar_note)) }
}

@Composable
private fun CalendarAppRow(text: String, target: String, state: SecurityState, onRevoke: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        // Screen readers name the app, since every row has the same button.
        val description = stringResource(R.string.work_calendar_revoke_app, target)
        TextButton(onClick = onRevoke, enabled = state.sharingEnabled,
            modifier = Modifier.semantics { contentDescription = description }) {
            Text(stringResource(R.string.work_calendar_revoke))
        }
    }
}

@Composable
private fun CalendarAddRow(state: SecurityState) {
    val choices = state.calendarChoices
    Box {
        InfoRow(R.string.work_calendar_add, stringResource(R.string.work_calendar_add_summary),
            enabled = state.sharingEnabled && state.calendarApps != null) { state.loadCalendarChoices() }
        DropdownMenu(expanded = choices != null, onDismissRequest = { state.calendarChoices = null }) {
            if (choices.isNullOrEmpty()) {
                DropdownMenuItem(text = { Text(stringResource(R.string.work_calendar_no_choices)) }, enabled = false, onClick = {})
            }
            for (app in choices.orEmpty()) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.always_on_vpn_app_summary, app.displayLabel, app.packageName)) },
                    onClick = {
                        state.calendarChoices = null
                        state.calendarCandidate = app
                    },
                )
            }
        }
    }
}

@Composable
private fun RadioRow(@StringRes label: Int, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Spacer(Modifier.width(16.dp))
        Text(stringResource(label), style = MaterialTheme.typography.bodyLarge)
    }
}

/**
 * Opens the first of Android's settings [actions] that the system Settings app handles. The component is pinned, so
 * another app that declares the same action can't receive it.
 */
private fun openAndroidSettings(context: Context, vararg actions: String) {
    val packages = context.packageManager
    val flags = PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY
    fun systemHandler(action: String) = packages.queryIntentActivities(Intent(action), flags).firstOrNull()?.activityInfo
    // The system app that handles Android's main settings screen; every screen opened here must come from it.
    val settings = systemHandler(Settings.ACTION_SETTINGS)?.packageName
    for (action in actions) {
        val target = systemHandler(action)?.takeIf { it.packageName == settings } ?: continue
        try {
            context.startActivity(Intent(action).setClassName(target.packageName, target.name))
            return
        } catch (e: ActivityNotFoundException) {
            // Try the next one.
        } catch (e: SecurityException) {
            // A ROM may protect its screen; try the next one.
        }
    }
    Toast.makeText(context, R.string.android_settings_unavailable, Toast.LENGTH_SHORT).show()
}
