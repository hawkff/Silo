package xyz.serenitty.silo.backup

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.ResultReceiver
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import xyz.serenitty.silo.BuildConfig
import xyz.serenitty.silo.R
import xyz.serenitty.silo.firewall.Firewall
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.AppListState
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.SettingsManager
import xyz.serenitty.silo.util.Utility
import kotlin.coroutines.resume

/** What an import can widen: sharing between profiles, or what [PROTECTION] keeps out. Each one needs its own opt-in. */
enum class Sharing { FILE_SHUTTLE, PICKER, CONTACT_SEARCH, INTERACTION, WIDGETS, LINKS, CALENDAR, VPN, PROTECTION }

/** The name of each setting a backup holds. */
internal val SETTING_LABELS = mapOf(
    LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER to R.string.settings_cross_profile_file_chooser,
    LocalStorageManager.PREF_CROSS_PROFILE_PICKING to R.string.settings_cross_profile_picking,
    LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING to R.string.settings_block_contacts_searching,
    LocalStorageManager.PREF_AUTO_FREEZE_SERVICE to R.string.settings_auto_freeze_service,
    LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND to R.string.settings_dont_freeze_foreground,
    LocalStorageManager.PREF_AUTO_FREEZE_DELAY to R.string.settings_auto_freeze_delay,
    "work_block_screenshots" to R.string.work_security_screen_capture,
    "work_block_copy" to R.string.work_security_copy,
    "work_block_debugging" to R.string.work_security_debugging,
    WorkSetting.UNKNOWN_SOURCES to R.string.work_security_unknown_sources,
    "work_links_to_personal" to R.string.links_work_to_personal,
    WorkSetting.PERSONAL_LINKS to R.string.links_personal_to_work,
    WorkSetting.PERMISSION_AUTO_DENY to R.string.backup_permission_auto_deny,
    WorkSetting.PERMISSION_WATCHER to R.string.permission_watcher,
    WorkSetting.VPN to R.string.always_on_vpn,
    WorkSetting.VPN_LOCKDOWN to R.string.always_on_vpn_lockdown,
    WorkSetting.CALENDAR to R.string.work_calendar,
    WorkSetting.RESTART_FREEZE to R.string.restart_freeze,
    WorkSetting.FIREWALL to R.string.firewall_blocked_apps,
)

/** A setting the import changes; [from] is null when the current value cannot be confirmed. */
data class SettingChange(val key: String, val from: JsonPrimitive?, val to: JsonPrimitive)

/**
 * What importing [payload] would change, read against the current state. The allowlist additions name only
 * packages installed in Work; [notInstalledGrants] are allowlist entries for other packages, which an import
 * never grants.
 */
data class ImportPlan(
    val payload: BackupPayload,
    val settingChanges: List<SettingChange>,
    val autoFreezeAdded: List<String>,
    val autoFreezeRemoved: List<String>,
    val refreezeAdded: List<String>,
    val refreezeRemoved: List<String>,
    val interactionAdded: List<String>,
    val interactionRemoved: List<String>,
    val widgetsAdded: List<String>,
    val widgetsRemoved: List<String>,
    val notInstalledGrants: List<String>,
) {
    /** The sharing this import would widen, which applies only with the user's opt-in. */
    val widenings: Set<Sharing> = buildSet {
        for (change in settingChanges) change.widening()?.let(::add)
        if (interactionAdded.isNotEmpty()) add(Sharing.INTERACTION)
        if (widgetsAdded.isNotEmpty()) add(Sharing.WIDGETS)
    }
}

private fun SettingChange.widening(): Sharing? = when (key) {
    LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER -> Sharing.FILE_SHUTTLE.takeIf { to.boolean }
    LocalStorageManager.PREF_CROSS_PROFILE_PICKING -> Sharing.PICKER.takeIf { to.boolean }
    LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING -> Sharing.CONTACT_SEARCH.takeUnless { to.boolean }
    in WorkSetting.LINKS -> Sharing.LINKS.takeIf { to.boolean }
    WorkSetting.CALENDAR -> Sharing.CALENDAR
        .takeUnless { from?.let(WorkSetting::packages).orEmpty().containsAll(WorkSetting.packages(to)) }
    // The app gets all of Work's traffic, so even a first one needs the user's choice.
    WorkSetting.VPN -> Sharing.VPN
    WorkSetting.RESTART_FREEZE, WorkSetting.FIREWALL -> Sharing.PROTECTION
        .takeUnless { from != null && WorkSetting.packages(to).containsAll(WorkSetting.packages(from)) }
    in WorkSetting.KEYS -> Sharing.PROTECTION.takeUnless { to.boolean }
    else -> null
}

/**
 * Silo's configuration in both profiles: this profile's settings and auto-freeze list, and through [workService]
 * the work apps, their freeze notifications, the cross-profile allowlists and the picker policy.
 */
class ProfileConfig(private val context: Context, private val workService: IShelterService) : ConfigSource {
    private val settings = SettingsManager.getInstance()
    private val storage = LocalStorageManager.getInstance()

    override suspend fun export(): BackupPayload = fromWork {
        val listed = workState(showAll = false)
        val work = workState(showAll = true)
        val autoFreeze = autoFreezeList()
        // Apps the Work tab leaves out still count when their freeze notification is on, so an import keeps it.
        val refreeze = work.installedPackages().filterTo(HashSet(), ::refreezeEnabled)
        val packages = LinkedHashSet(listed.installedPackages()).apply {
            addAll(work.installedPackages().filter { it in refreeze })
            addAll(autoFreeze)
        }.filter(BackupPayload::isPackageName)
        BackupPayload(
            createdAt = System.currentTimeMillis(),
            appVersion = BuildConfig.VERSION_NAME,
            settings = currentSettings(),
            workApps = packages.map { WorkApp(it, it in autoFreeze, it in refreeze) },
            crossProfile = CrossProfileAllowlists(
                work.packages.filter(BackupPayload::isPackageName).sorted(),
                work.widgets.filter(BackupPayload::isPackageName).sorted(),
            ),
        )
    }

    /** Compares [payload] with the current state of both profiles; changes nothing. */
    suspend fun plan(payload: BackupPayload): ImportPlan = fromWork {
        val work = workState(showAll = true)
        val installed = work.installedPackages()
        val current = currentSettings()
        // Work can hold the choice while Silo's link screen here is still off, for example after a lost reply.
        val linksSuspended = settings.isPersonalLinksSuspended(workService.crossProfileLinks)
        val interaction = work.packages.toSet()
        val widgets = work.widgets.toSet()
        val wantedInteraction = payload.crossProfile.packages.toSet()
        val wantedWidgets = payload.crossProfile.widgetProviders.toSet()
        val autoFreeze = autoFreezeList()
        val wantedAutoFreeze = payload.workApps.filter { it.autoFreeze }.mapTo(LinkedHashSet()) { it.packageName }
        val refreeze = installed.filterTo(LinkedHashSet(), ::refreezeEnabled)
        val wantedRefreeze = payload.workApps.filter { it.refreezeNotification && it.packageName in installed }
            .mapTo(LinkedHashSet()) { it.packageName }
        ImportPlan(
            payload = payload,
            settingChanges = payload.settings.filterKeys { !settings.isolated || it !in WorkSetting.KEYS }.mapNotNull { (key, value) ->
                SettingChange(key, current[key], value).takeIf {
                    it.from != value || key == WorkSetting.PERSONAL_LINKS && value.boolean && linksSuspended
                }
            },
            autoFreezeAdded = (wantedAutoFreeze - autoFreeze).toList(),
            autoFreezeRemoved = (autoFreeze - wantedAutoFreeze).toList(),
            refreezeAdded = (wantedRefreeze - refreeze).toList(),
            refreezeRemoved = (refreeze - wantedRefreeze).toList(),
            interactionAdded = (wantedInteraction - interaction).filter { it in installed },
            interactionRemoved = (interaction - wantedInteraction).toList(),
            widgetsAdded = (wantedWidgets - widgets).filter { it in installed },
            widgetsRemoved = (widgets - wantedWidgets).toList(),
            notInstalledGrants = ((wantedInteraction - interaction) + (wantedWidgets - widgets)).filter { it !in installed },
        )
    }

    /**
     * Applies [plan], widening only the sharing listed in [allowed]. Reads the work profile first, so an unreachable
     * work profile changes nothing. A setting that needs an access Silo lacks, or that the work profile does not
     * confirm, is reported.
     */
    suspend fun apply(plan: ImportPlan, allowed: Set<Sharing>): ImportResult {
        val payload = plan.payload
        val work = fromWork { workState(showAll = true) }
        val notApplied = LinkedHashSet<Int>()
        for (change in plan.settingChanges) {
            val widening = change.widening()
            if (widening != null && widening !in allowed) continue
            if (widening != null && settings.isolated) {
                notApplied += R.string.strict_isolation_locked
                continue
            }
            applySetting(change.key, change.to, notApplied)
        }
        // Strict isolation holds its own copy of these and restores it later.
        if (settings.isolated && payload.settings.keys.any { it in WorkSetting.KEYS }) notApplied += R.string.strict_isolation_locked
        applyVpn(plan.settingChanges.filter { it.widening().let { sharing -> sharing == null || sharing in allowed } }, notApplied)

        storage.setStringList(LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE,
            payload.workApps.filter { it.autoFreeze }.map { it.packageName }.toTypedArray())

        val installed = work.installedPackages()
        val refreeze = payload.workApps.filter { it.refreezeNotification }.mapTo(HashSet()) { it.packageName }
        for (packageName in installed) {
            val wanted = packageName in refreeze
            attempt(R.string.refreeze_notification_setting, notApplied) {
                val setting = workService.getRefreezeNotificationSetting(packageName)
                setting == IShelterService.REFREEZE_NOTIFICATION_UNAVAILABLE && !wanted
                    || isRefreezeOn(setting) == wanted
                    || workService.setRefreezeNotificationEnabled(packageName, wanted)
            }
        }

        val widgets = work.widgets.toSet()
        for (name in plan.widgetsRemoved.filter { it in widgets }) {
            attempt(R.string.allow_cross_profile_widgets, notApplied) {
                workService.setCrossProfileWidgetProviderEnabled(name, false)
            }
        }
        if (Sharing.WIDGETS in allowed) {
            for (name in plan.widgetsAdded.filter { it in installed && it !in widgets }) {
                attempt(R.string.allow_cross_profile_widgets, notApplied) {
                    workService.setCrossProfileWidgetProviderEnabled(name, true)
                }
            }
        }

        val interaction = work.packages.toSet()
        val added = if (Sharing.INTERACTION in allowed) plan.interactionAdded.filter { it in installed } else emptyList()
        val packages = interaction - plan.interactionRemoved.toSet() + added
        if (packages != interaction) {
            attempt(R.string.allow_cross_profile_interaction, notApplied) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@attempt false
                workService.setCrossProfilePackages(packages.toList())
                true
            }
        }

        val missing = payload.workApps.filter { it.packageName !in installed }
        if (plan.settingChanges.any { it.key == WorkSetting.UNKNOWN_SOURCES && it.to.boolean }) {
            val label = SETTING_LABELS.getValue(WorkSetting.UNKNOWN_SOURCES)
            // On, it would stop Silo from cloning the missing apps it offers next.
            if (missing.isNotEmpty()) notApplied += label
            else attempt(label, notApplied) { workService.setWorkSecurityRestriction(IShelterService.WORK_SECURITY_UNKNOWN_SOURCES, true) }
        }
        return ImportResult(notApplied.toList(), missing)
    }

    // The app and its lockdown go to Android together. A part the user didn't allow keeps its current value.
    private fun applyVpn(changes: List<SettingChange>, notApplied: MutableSet<Int>) {
        val app = changes.firstOrNull { it.key == WorkSetting.VPN }
        val lockdown = changes.firstOrNull { it.key == WorkSetting.VPN_LOCKDOWN }
        if (app == null && lockdown == null) return
        attempt(R.string.always_on_vpn, notApplied) {
            val packageName = if (app != null) app.to.content.ifEmpty { null } else workService.alwaysOnVpnPackage
            // Lockdown means nothing without an app.
            if (app == null && packageName == null) return@attempt true
            workService.setAlwaysOnVpn(packageName, lockdown?.to?.boolean ?: (workService.alwaysOnVpnLockdown == IShelterService.VPN_LOCKDOWN_ON))
        }
    }

    private suspend fun applySetting(key: String, value: JsonPrimitive, notApplied: MutableSet<Int>) {
        when (key) {
            LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER -> attempt(R.string.settings_cross_profile_file_chooser, notApplied) {
                val on = value.boolean
                if (on && !fileShuttleAccess()) return@attempt false
                if (settings.crossProfileFileChooserEnabled != on || settings.workFileShuttle(workService) != on) {
                    settings.crossProfileFileChooserEnabled = on
                }
                awaitWorkFileShuttle(on)
            }
            LocalStorageManager.PREF_CROSS_PROFILE_PICKING -> attempt(R.string.settings_cross_profile_picking, notApplied) {
                val state = picking(SettingsManager.signedCrossProfilePickingRequest(value.boolean))
                state >= 0 && (state and IShelterService.CROSS_PROFILE_PICKING_ENABLED != 0) == value.boolean
            }
            LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING -> attempt(R.string.settings_block_contacts_searching, notApplied) {
                settings.blockContactsSearchingEnabled = value.boolean
                true
            }
            LocalStorageManager.PREF_AUTO_FREEZE_SERVICE -> settings.autoFreezeServiceEnabled = value.boolean
            LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND -> attempt(R.string.settings_dont_freeze_foreground, notApplied) {
                val on = value.boolean
                if (on && !(workService.hasUsageStatsPermission() && Utility.checkUsageStatsPermission(context))) {
                    return@attempt false
                }
                settings.skipForegroundEnabled = on
                true
            }
            LocalStorageManager.PREF_AUTO_FREEZE_DELAY -> attempt(R.string.settings_auto_freeze_delay, notApplied) {
                settings.autoFreezeDelay = value.int
                true
            }
            // Applied last, after the missing apps are known, and together.
            WorkSetting.VPN, WorkSetting.VPN_LOCKDOWN -> Unit
            in WorkSetting.KEYS -> if (key != WorkSetting.UNKNOWN_SOURCES || !value.boolean) {
                attempt(SETTING_LABELS.getValue(key), notApplied) { applyWorkSetting(key, value) }
            }
        }
    }

    private fun applyWorkSetting(key: String, value: JsonPrimitive): Boolean = when (key) {
        WorkSetting.PERMISSION_WATCHER -> workService.setPermissionWatcherEnabled(value.boolean)
        WorkSetting.CALENDAR -> workService.setCrossProfileCalendarPackages(WorkSetting.packages(value))
        WorkSetting.RESTART_FREEZE -> workService.setRestartFreezePackages(WorkSetting.packages(value))
        // Silo offers to turn the firewall on for them when it next opens. Without one, they could never be unfrozen.
        WorkSetting.FIREWALL -> Firewall.supported && workService.setFirewallPackages(WorkSetting.packages(value))
        WorkSetting.PERMISSION_AUTO_DENY -> workService.setPermissionPolicy(
            if (value.boolean) DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY else DevicePolicyManager.PERMISSION_POLICY_PROMPT)
        in WorkSetting.LINKS -> settings.changeLinks(workService, WorkSetting.LINKS.getValue(key), value.boolean)
        else -> workService.setWorkSecurityRestriction(WorkSetting.RESTRICTIONS.getValue(key), value.boolean)
    }

    /** Work's own settings. Strict isolation replaces them for a while, so they are left out then. */
    private fun workSettings(): Map<String, JsonPrimitive> = buildMap {
        if (settings.isolated || workService.isolationState != IShelterService.ISOLATION_OFF) return@buildMap
        val restrictions = workService.workSecurityRestrictions
        for ((key, flag) in WorkSetting.RESTRICTIONS) put(key, JsonPrimitive(restrictions and flag != 0))
        val links = workService.crossProfileLinks
        for ((key, link) in WorkSetting.LINKS) put(key, JsonPrimitive(links and link != 0))
        put(WorkSetting.PERMISSION_AUTO_DENY,
            JsonPrimitive(workService.permissionPolicy == DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY))
        put(WorkSetting.PERMISSION_WATCHER,
            JsonPrimitive(workService.permissionWatcherState != IShelterService.PERMISSION_WATCHER_OFF))
        put(WorkSetting.VPN, JsonPrimitive(workService.alwaysOnVpnPackage.orEmpty()))
        val lockdown = workService.alwaysOnVpnLockdown
        if (lockdown != IShelterService.VPN_LOCKDOWN_UNKNOWN) {
            put(WorkSetting.VPN_LOCKDOWN, JsonPrimitive(lockdown == IShelterService.VPN_LOCKDOWN_ON))
        }
        put(WorkSetting.RESTART_FREEZE,
            JsonPrimitive(workService.restartFreezePackages.filter(BackupPayload::isPackageName).joinToString(",")))
        put(WorkSetting.FIREWALL,
            JsonPrimitive(workService.firewallPackages.filter(BackupPayload::isPackageName).joinToString(",")))
        // Null lets every app read it, which Silo never sets.
        workService.crossProfileCalendarPackages?.let { put(WorkSetting.CALENDAR, JsonPrimitive(it.sorted().joinToString(","))) }
    }

    // The work profile applies a File Shuttle update in its own activity; only its read-back counts.
    private suspend fun awaitWorkFileShuttle(on: Boolean): Boolean {
        repeat(FILE_SHUTTLE_POLLS) {
            if (settings.crossProfileFileChooserEnabled == on && settings.workFileShuttle(workService) == on) return true
            delay(FILE_SHUTTLE_POLL_MS)
        }
        return false
    }

    // As in Settings: File Shuttle needs Android 11 or later outside Android 10, no low-RAM device, and two
    // accesses in both profiles.
    private fun fileShuttleAccess(): Boolean =
        Build.VERSION.SDK_INT != Build.VERSION_CODES.Q
            && !context.getSystemService(ActivityManager::class.java).isLowRamDevice
            && (Build.VERSION.SDK_INT < Build.VERSION_CODES.R
                || workService.hasAllFileAccessPermission() && Utility.checkAllFileAccessPermission()
                && workService.hasSystemAlertPermission() && Utility.checkSystemAlertPermission(context))

    /** Settings the work profile cannot confirm, File Shuttle and the picker, are left out. */
    private suspend fun currentSettings(): Map<String, JsonPrimitive> = buildMap {
        val fileShuttle = settings.crossProfileFileChooserEnabled
        if (settings.workFileShuttle(workService) == fileShuttle) {
            put(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER, JsonPrimitive(fileShuttle))
        }
        val picking = picking(null)
        if (picking >= 0) {
            put(LocalStorageManager.PREF_CROSS_PROFILE_PICKING,
                JsonPrimitive(picking and IShelterService.CROSS_PROFILE_PICKING_ENABLED != 0))
        }
        put(LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING, JsonPrimitive(settings.blockContactsSearchingEnabled))
        put(LocalStorageManager.PREF_AUTO_FREEZE_SERVICE, JsonPrimitive(settings.autoFreezeServiceEnabled))
        put(LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND, JsonPrimitive(settings.skipForegroundEnabled))
        put(LocalStorageManager.PREF_AUTO_FREEZE_DELAY, JsonPrimitive(settings.autoFreezeDelay))
        putAll(workSettings())
    }

    private fun autoFreezeList(): Set<String> =
        storage.getStringList(LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE).toSet()

    private fun AppListState.RefreshResult.installedPackages(): Set<String> = apps
        .filter { it.isInstalled }.mapTo(LinkedHashSet()) { it.packageName }

    private fun refreezeEnabled(packageName: String) = isRefreezeOn(workService.getRefreezeNotificationSetting(packageName))

    private fun isRefreezeOn(setting: Int) = setting == IShelterService.REFREEZE_NOTIFICATION_ENABLED
        || setting == IShelterService.REFREEZE_NOTIFICATION_PAUSED

    /** The work apps with the work policy; [showAll] includes system apps without a launcher entry. */
    private suspend fun workState(showAll: Boolean): AppListState.RefreshResult =
        withTimeoutOrNull(WORK_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                AppListState.RefreshRequest(workService, showAll, true, SystemClock.elapsedRealtime() + WORK_TIMEOUT_MS)
                    .start { continuation.resume(it) }
            }
        } ?: throw workUnavailable(null)

    /** Reads the picker policy, or changes it with a signed [request]; negative when it cannot be confirmed. */
    private suspend fun picking(request: Intent?): Int = withTimeoutOrNull(WORK_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            workService.requestCrossProfilePicking(request, object : ResultReceiver(null) {
                override fun onReceiveResult(state: Int, unused: Bundle?) {
                    continuation.resume(state)
                }
            })
        }
    } ?: IShelterService.CROSS_PROFILE_PICKING_UNKNOWN

    private companion object {
        const val WORK_TIMEOUT_MS = 10_000L
        const val FILE_SHUTTLE_POLLS = 20
        const val FILE_SHUTTLE_POLL_MS = 250L

        fun workUnavailable(cause: Throwable?) =
            BackupException(BackupError.WORK_PROFILE_UNAVAILABLE, "The work profile did not answer", cause)

        /** Runs [block] and reports any failure to reach the work profile as [BackupError.WORK_PROFILE_UNAVAILABLE]. */
        inline fun <T> fromWork(block: () -> T): T = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw workUnavailable(e)
        }

        /** Adds [item] to [notApplied] unless [block] confirms the change. */
        inline fun attempt(item: Int, notApplied: MutableSet<Int>, block: () -> Boolean) {
            val applied = try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!applied) notApplied += item
        }
    }
}
