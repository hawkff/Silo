package xyz.serenitty.silo.ui

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import xyz.serenitty.silo.R
import xyz.serenitty.silo.backup.AutomaticBackups
import xyz.serenitty.silo.firewall.Firewall
import xyz.serenitty.silo.services.IGetAppsCallback
import xyz.serenitty.silo.services.ILoadIconCallback
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.services.ShelterService
import xyz.serenitty.silo.util.AppCopier
import xyz.serenitty.silo.util.ApplicationInfoWrapper
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.Utility
import java.lang.ref.WeakReference
import kotlin.concurrent.thread

enum class AppAction {
    CLONE, UNFREEZE, FREEZE, LAUNCH, ALLOW_WIDGETS, ALLOW_INTERACTION, AUTO_FREEZE, RESTART_FREEZE, REFREEZE_NOTIFICATION,
    ALLOW_NETWORK, CREATE_SHORTCUT, PERMISSIONS, COPY, UPDATE_COPY, UNINSTALL,
}

/** One entry of an app's action sheet. [checked] is null for plain actions. */
class AppMenuItem(val action: AppAction, @StringRes val label: Int, val checked: Boolean? = null)

class AppMenu(val app: ApplicationInfoWrapper, val items: List<AppMenuItem>)

/** The label ShelterService loaded, or the package name if a snapshot arrived without one. */
val ApplicationInfoWrapper.displayLabel: String get() = label ?: packageName

/** The Personal or Work app list: loading, icons, the action sheet and multi-select. */
class AppListState(
    private val context: Context,
    private val connection: WorkConnectionState,
    private val shell: MainShellState,
    val work: Boolean,
) {
    var apps by mutableStateOf<List<ApplicationInfoWrapper>>(emptyList())
        private set

    /** Whether [apps] holds a loaded snapshot, so an empty list means there are no apps. */
    var loaded by mutableStateOf(false)
        private set
    var refreshing by mutableStateOf(false)
        private set

    /** Nonzero while the load error is shown; a new error gets a new id. */
    var refreshErrorId by mutableIntStateOf(0)
        private set

    /** Whether the shown error is that the work profile is paused. */
    var refreshErrorPaused by mutableStateOf(false)
        private set
    var menu by mutableStateOf<AppMenu?>(null)
    /** Apps to clone once the user has read the MIUI warning. */
    var miuiCloneWarning by mutableStateOf<List<ApplicationInfoWrapper>?>(null)
    /** Apps to clone to Work once the user has chosen whether they get network access. */
    var cloneChoice by mutableStateOf<List<ApplicationInfoWrapper>?>(null)
    /** An app to copy, once the user has read what copies can't do. */
    var copyWarning by mutableStateOf<ApplicationInfoWrapper?>(null)

    /** An app to freeze after each restart, once the user has read what that does. */
    var restartFreezeWarning by mutableStateOf<ApplicationInfoWrapper?>(null)
    var selecting by mutableStateOf(false)
        private set

    /** Selected apps in selection order; the first one is launched by the shortcut. */
    val selection = mutableStateListOf<ApplicationInfoWrapper>()
    val icons = mutableStateMapOf<String, Bitmap>()
    var iconGeneration by mutableIntStateOf(0)
        private set
    private val iconRequests = HashSet<String>()

    /** Whether this list is the resumed, settled page. */
    var active by mutableStateOf(false)
        private set
    private var service: IShelterService? = connection.service(work)
    private var workPolicyLoaded = false
    private var request: RefreshRequest? = null

    // A refresh skipped or a snapshot dropped while selecting; reloaded when selection ends.
    private var staleDuringSelection = false
    private var timeout: Runnable? = null
    private var errorCount = 0
    private var widgetProviders = HashSet<String>()
    private var crossProfilePackages = HashSet<String>()
    private val storage = LocalStorageManager.getInstance()
    private val backups = AutomaticBackups.get(context)

    /** Called when the list becomes the resumed, settled page and when it stops being one. Only active lists load and act. */
    fun onActiveChanged(active: Boolean) {
        if (this.active == active) return
        this.active = active
        if (active) {
            ACTIVE.add(this)
            refresh()
            if (!work) cloneNext()
        } else {
            ACTIVE.remove(this)
            stopRefresh()
            refreshErrorId = 0
            menu = null
        }
    }

    fun onAppServiceChanged() {
        if (!work) cloneNext()
        if (!active || (!work && service === connection.mainService)) return
        refresh()
    }

    fun refresh(invalidated: Boolean = false) {
        if (!active || connection.isClosed) return
        val current = connection.service(work)
        if (service !== current) {
            stopRefresh()
            workPolicyLoaded = false
            service = current
            clearIcons()
        }
        if (invalidated) request?.invalidate()
        if (selecting) {
            refreshing = false
            staleDuringSelection = true
            return
        }
        if (current == null || !isServiceAlive(current)) {
            stopRefresh()
            refreshing = work && connection.isWorkServiceConnecting
            if (refreshing) refreshErrorId = 0 else showRefreshError()
            return
        }
        if (request != null) return

        refreshErrorId = 0
        refreshing = true
        val next = RefreshRequest(current, shell.showAll, work, SystemClock.elapsedRealtime() + REFRESH_TIMEOUT_MS)
        request = next
        val onTimeout = Runnable { finishRefresh(next, null) }
        timeout = onTimeout
        MAIN.postDelayed(onTimeout, REFRESH_TIMEOUT_MS)
        val owner = WeakReference(this)
        next.start { result -> MAIN.post { owner.get()?.finishRefresh(next, result) } }
    }

    private fun finishRefresh(finished: RefreshRequest, result: RefreshResult?) {
        if (request !== finished) return
        val current = finished.isCurrent(request, SystemClock.elapsedRealtime())
        stopRefresh()
        if (!active || connection.isClosed) return
        if (finished.needsRefresh(connection.service(work), shell.showAll)) {
            refresh()
            return
        }
        if (selecting) {
            staleDuringSelection = true
            return
        }
        if (!current || result == null || !isServiceAlive(finished.service)) {
            showRefreshError()
            return
        }
        if (work) {
            widgetProviders = HashSet(result.widgets)
            crossProfilePackages = HashSet(result.packages)
            workPolicyLoaded = true
        }
        // The display list cannot establish which packages are safe to prune from auto-freeze.
        clearIcons()
        apps = ArrayList(result.apps)
        loaded = true
    }

    private fun stopRefresh() {
        timeout?.let { MAIN.removeCallbacks(it) }
        timeout = null
        request = null
        refreshing = false
    }

    private fun showRefreshError() {
        workPolicyLoaded = false
        val paused = work && connection.isWorkPaused
        if (refreshErrorId == 0 || refreshErrorPaused != paused) {
            refreshErrorPaused = paused
            refreshErrorId = ++errorCount
        }
    }

    /** The Retry action of the load error. */
    fun retry() {
        refreshErrorId = 0
        if (!active) return
        if (work && !isServiceAlive(connection.workService)) connection.retryWorkService()
        refresh()
    }

    private fun clearIcons() {
        iconGeneration++
        icons.clear()
        iconRequests.clear()
    }

    fun loadIcon(app: ApplicationInfoWrapper) {
        val current = service
        if (current == null || !isServiceAlive(current) || !iconRequests.add(app.packageName)) return
        val owner = WeakReference(this)
        val generation = iconGeneration
        try {
            current.loadIcon(app, object : ILoadIconCallback.Stub() {
                override fun callback(icon: Bitmap?) {
                    MAIN.post {
                        val list = owner.get()
                        if (icon == null || list == null || list.service !== current || list.iconGeneration != generation
                            || !isServiceAlive(current)) return@post
                        list.icons[app.packageName] = icon
                    }
                }
            })
        } catch (ignored: RemoteException) {
            // Leave the default icon in place.
        }
    }

    // Work: freeze, mark or make a shortcut for several apps. Personal: clone them.
    fun startSelection(app: ApplicationInfoWrapper) {
        if (!active || selecting || !canAct(app)) return
        selecting = true
        selection.add(app)
    }

    fun toggleSelection(app: ApplicationInfoWrapper) {
        if (!active || !selecting) return
        val index = selection.indexOfFirst { it.packageName == app.packageName }
        if (index < 0) {
            selection.add(app)
            return
        }
        selection.removeAt(index)
        if (selection.isEmpty()) cancelSelection()
    }

    fun cancelSelection() {
        selecting = false
        selection.clear()
        if (staleDuringSelection) {
            staleDuringSelection = false
            refresh()
        }
    }

    /** What the menu offers for the selected apps. */
    fun selectionItems(): List<AppMenuItem> = if (work) listOf(
        AppMenuItem(AppAction.FREEZE, R.string.freeze_app),
        AppMenuItem(AppAction.UNFREEZE, R.string.unfreeze_app),
        AppMenuItem(AppAction.AUTO_FREEZE, R.string.auto_freeze, selection.all { it.packageName == FRAMEWORK_PACKAGE || isMarked(it) }),
        AppMenuItem(AppAction.CREATE_SHORTCUT, R.string.create_unfreeze_shortcut),
    ) + (if (choosesNetwork) listOf(AppMenuItem(AppAction.ALLOW_NETWORK, R.string.allow_network,
        firewallPackages().let { blocked -> selection.none { it.packageName in blocked } })) else emptyList())
    else listOf(AppMenuItem(AppAction.CLONE, R.string.clone_to_work_profile))

    fun performOnSelection(item: AppMenuItem) {
        val apps = selection.toList()
        val service = service
        if (!active || apps.isEmpty() || service == null) return
        when (item.action) {
            AppAction.FREEZE, AppAction.UNFREEZE -> freezeInBackground(service, apps, item.action == AppAction.FREEZE)
            AppAction.AUTO_FREEZE -> mark(apps, item.checked != true)
            AppAction.CLONE -> clone(apps)
            AppAction.ALLOW_NETWORK -> setNetwork(apps, item.checked != true)
            // The shortcut launches the first app after unfreezing all the others,
            // which helps apps that depend on each other.
            else -> loadIconAndAddUnfreezeShortcut(apps[0], apps)
        }
        cancelSelection()
    }

    /** Whether an app that comes to Work can start without network access. */
    val choosesNetwork: Boolean get() = Firewall.isSetUp(context)

    private fun firewallPackages(): List<String> = try {
        service?.firewallPackages.orEmpty()
    } catch (e: Exception) {
        emptyList()
    }

    private fun setNetwork(apps: List<ApplicationInfoWrapper>, allowed: Boolean) {
        val service = service ?: return
        val vpn = if (allowed) null else apps.firstOrNull { isAlwaysOnVpn(service, it.packageName) }
        if (vpn != null) {
            Toast.makeText(context, context.getString(R.string.firewall_refused_vpn, vpn.displayLabel), Toast.LENGTH_LONG).show()
            return
        }
        // The rules take a few seconds.
        Toast.makeText(context, R.string.firewall_changing, Toast.LENGTH_SHORT).show()
        val names = apps.joinToString { it.displayLabel }
        Firewall.inBackground(context, service, context.getString(if (allowed) R.string.firewall_allowed else R.string.firewall_blocked, names)) {
            Firewall.change(it, service, apps.map { app -> app.packageName }, !allowed)
        }
    }

    private fun freezeInBackground(service: IShelterService, apps: List<ApplicationInfoWrapper>, freeze: Boolean) {
        val app = context.applicationContext
        thread {
            val refused = apps.filterNot {
                try {
                    if (freeze) service.freezeApp(it) else service.unfreezeApp(it)
                } catch (e: Exception) {
                    false
                }
            }
            MAIN.post {
                val message = if (refused.isEmpty()) {
                    app.resources.getQuantityString(if (freeze) R.plurals.freeze_selection_done else R.plurals.unfreeze_selection_done,
                        apps.size, apps.size)
                } else {
                    app.getString(R.string.freeze_selection_refused, refused.joinToString { it.displayLabel })
                }
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
                refreshActive()
            }
        }
    }

    private fun isMarked(app: ApplicationInfoWrapper) =
        storage.stringListContains(LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE, app.packageName)

    private fun mark(apps: List<ApplicationInfoWrapper>, marked: Boolean) {
        val list = LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE
        // Android can't freeze its framework package.
        val names = apps.map { it.packageName } - FRAMEWORK_PACKAGE
        val others = storage.getStringList(list).toList() - names.toSet()
        storage.setStringList(list, (if (marked) others + names else others).toTypedArray())
        backups.onSettingsChanged(connection.workService)
    }

    private fun canAct(app: ApplicationInfoWrapper?) =
        app != null && (!work || workPolicyLoaded) && isServiceAlive(service)

    fun openMenu(app: ApplicationInfoWrapper) {
        if (!active || !canAct(app)) return
        val service = service!!
        val items = ArrayList<AppMenuItem>()
        if (work) {
            if (!app.isSystem && isServiceAlive(connection.mainService)) {
                items += AppMenuItem(AppAction.CLONE, R.string.clone_to_main_profile)
            }
            // Freezing is only available in the profile that Silo controls.
            if (app.isHidden) {
                items += AppMenuItem(AppAction.UNFREEZE, R.string.unfreeze_app)
                items += AppMenuItem(AppAction.LAUNCH, R.string.unfreeze_and_launch)
            } else {
                items += AppMenuItem(AppAction.FREEZE, R.string.freeze_app)
                items += AppMenuItem(AppAction.LAUNCH, R.string.launch)
            }
            if (!storage.isolated) {
                items += AppMenuItem(AppAction.ALLOW_WIDGETS, R.string.allow_cross_profile_widgets,
                    widgetProviders.contains(app.packageName))
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    items += AppMenuItem(AppAction.ALLOW_INTERACTION, R.string.allow_cross_profile_interaction,
                        crossProfilePackages.contains(app.packageName))
                }
            }
            // Show All lists the framework package "android", which cannot be frozen or backed up.
            if (app.packageName != FRAMEWORK_PACKAGE) {
                items += AppMenuItem(AppAction.AUTO_FREEZE, R.string.auto_freeze, isMarked(app))
            }
            try {
                if (app.packageName != FRAMEWORK_PACKAGE) {
                    items += AppMenuItem(AppAction.RESTART_FREEZE, R.string.restart_freeze,
                        app.packageName in service.restartFreezePackages)
                }
                val setting = service.getRefreezeNotificationSetting(app.packageName)
                if (setting != IShelterService.REFREEZE_NOTIFICATION_UNAVAILABLE) {
                    val blocked = setting == IShelterService.REFREEZE_NOTIFICATION_BLOCKED
                        || setting == IShelterService.REFREEZE_NOTIFICATION_PAUSED
                    items += AppMenuItem(AppAction.REFREEZE_NOTIFICATION,
                        if (blocked) R.string.refreeze_notification_blocked else R.string.refreeze_notification_setting,
                        setting == IShelterService.REFREEZE_NOTIFICATION_ENABLED
                            || setting == IShelterService.REFREEZE_NOTIFICATION_PAUSED)
                }
            } catch (ignored: RemoteException) {
            }
            if (Firewall.supported && app.packageName != FRAMEWORK_PACKAGE) {
                items += AppMenuItem(AppAction.ALLOW_NETWORK, R.string.allow_network, app.packageName !in firewallPackages())
            }
            items += AppMenuItem(AppAction.CREATE_SHORTCUT, R.string.create_unfreeze_shortcut)
            if (app.packageName != FRAMEWORK_PACKAGE) items += AppMenuItem(AppAction.PERMISSIONS, R.string.app_permissions)
        } else if (isServiceAlive(connection.workService)) {
            items += AppMenuItem(AppAction.CLONE, R.string.clone_to_work_profile)
        }
        if (!app.isSystem) items += if (AppCopier.originalOf(app.packageName) == null) {
            AppMenuItem(AppAction.COPY, R.string.copy_app)
        } else {
            AppMenuItem(AppAction.UPDATE_COPY, R.string.copy_update)
        }
        // System apps can't be uninstalled, only frozen.
        if (!app.isSystem) items += AppMenuItem(AppAction.UNINSTALL, R.string.uninstall_app)
        if (items.isNotEmpty()) menu = AppMenu(app, items)
    }

    fun perform(item: AppMenuItem) {
        val app = menu?.app
        menu = null
        if (app == null || !canAct(app)) return
        val service = service!!
        val packageName = app.packageName
        when (item.action) {
            AppAction.CLONE -> clone(listOf(app))
            AppAction.UNINSTALL -> installOrUninstall(app, false)
            AppAction.ALLOW_NETWORK -> setNetwork(listOf(app), item.checked != true)
            AppAction.COPY -> copyWarning = app
            AppAction.UPDATE_COPY -> copy(app)
            AppAction.FREEZE, AppAction.UNFREEZE -> {
                val freeze = item.action == AppAction.FREEZE
                val done = try {
                    if (freeze) service.freezeApp(app) else service.unfreezeApp(app)
                } catch (e: Exception) {
                    // The work profile is gone, or Android can refuse a protected system package.
                    false
                }
                val message = when {
                    // Silo doesn't freeze Work's always-on VPN app.
                    !done && freeze && isAlwaysOnVpn(service, packageName) -> R.string.freeze_refused_vpn
                    !done && !freeze && isHeld(service, packageName) -> R.string.firewall_waiting
                    !done -> R.string.freeze_state_unknown
                    freeze -> R.string.freeze_success
                    else -> R.string.unfreeze_success
                }
                Toast.makeText(context, context.getString(message, app.displayLabel), Toast.LENGTH_SHORT).show()
                // The list shows the outcome either way.
                refresh(true)
            }
            AppAction.LAUNCH -> {
                // DummyActivity's UNFREEZE_AND_LAUNCH also launches apps that aren't frozen.
                val intent = Intent(DummyActivity.UNFREEZE_AND_LAUNCH)
                    .setComponent(ComponentName(context, DummyActivity::class.java))
                    .putExtra(DummyActivity.EXTRA_PACKAGE_NAME, packageName)
                    .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                DummyActivity.registerSameProcessRequest(intent)
                context.startActivity(intent)
            }
            AppAction.CREATE_SHORTCUT -> loadIconAndAddUnfreezeShortcut(app, null)
            // The sheet opens the permissions screen itself.
            AppAction.PERMISSIONS -> Unit
            AppAction.AUTO_FREEZE -> mark(listOf(app), item.checked != true)
            AppAction.RESTART_FREEZE -> when {
                item.checked == true -> setRestartFreeze(app, false)
                isAlwaysOnVpn(service, packageName) -> Toast.makeText(context,
                    context.getString(R.string.freeze_refused_vpn, app.displayLabel), Toast.LENGTH_LONG).show()
                else -> restartFreezeWarning = app
            }
            AppAction.REFREEZE_NOTIFICATION -> {
                val ok = try {
                    service.setRefreezeNotificationEnabled(packageName, item.checked != true)
                } catch (e: RemoteException) {
                    false
                }
                if (ok) {
                    backups.onSettingsChanged(connection.workService)
                } else {
                    Toast.makeText(context, R.string.refreeze_notification_setting_failed, Toast.LENGTH_SHORT).show()
                }
            }
            AppAction.ALLOW_WIDGETS -> {
                val enable = item.checked != true
                val changed = try {
                    service.setCrossProfileWidgetProviderEnabled(packageName, enable)
                } catch (e: RemoteException) {
                    false
                }
                if (changed) {
                    if (enable) widgetProviders.add(packageName) else widgetProviders.remove(packageName)
                    backups.onSettingsChanged(connection.workService)
                } else {
                    Toast.makeText(context, context.getString(R.string.freeze_state_unknown, app.displayLabel),
                        Toast.LENGTH_SHORT).show()
                }
                // The list shows the outcome either way.
                refresh(true)
            }
            AppAction.ALLOW_INTERACTION -> {
                val packages = HashSet(crossProfilePackages)
                if (item.checked != true) packages.add(packageName) else packages.remove(packageName)
                try {
                    service.setCrossProfilePackages(ArrayList(packages))
                    crossProfilePackages = packages
                    backups.onSettingsChanged(connection.workService)
                    refresh(true)
                } catch (ignored: RemoteException) {
                } catch (ignored: IllegalStateException) {
                    Toast.makeText(context, R.string.work_security_not_applied, Toast.LENGTH_SHORT).show()
                    refresh(true)
                }
            }
        }
    }

    fun setRestartFreeze(app: ApplicationInfoWrapper, enabled: Boolean) {
        restartFreezeWarning = null
        val saved = try {
            val service = service!!
            val others = service.restartFreezePackages - app.packageName
            service.setRestartFreezePackages(if (enabled) others + app.packageName else others)
        } catch (e: Exception) {
            false
        }
        if (saved) backups.onSettingsChanged(connection.workService)
        else Toast.makeText(context, R.string.work_security_not_applied, Toast.LENGTH_SHORT).show()
    }

    private fun isAlwaysOnVpn(service: IShelterService, packageName: String) = try {
        service.alwaysOnVpnPackage == packageName
    } catch (e: Exception) {
        false
    }

    private fun isHeld(service: IShelterService, packageName: String) = try {
        packageName in service.firewallHeld
    } catch (e: Exception) {
        false
    }

    private fun clone(apps: List<ApplicationInfoWrapper>) {
        // MIUI can't clone non-system apps.
        if (Utility.isMIUI && apps.any { !it.isSystem }) miuiCloneWarning = apps else cloneAnyway(apps)
    }

    /** Clones [apps], after the MIUI warning where there is one. */
    fun cloneAnyway(apps: List<ApplicationInfoWrapper>) {
        miuiCloneWarning = null
        if (!work && choosesNetwork) cloneChoice = apps else startClone(apps, false)
    }

    /** Clones [apps]. With [blockNetwork], they stay frozen until the firewall blocks them. */
    fun startClone(apps: List<ApplicationInfoWrapper>, blockNetwork: Boolean) {
        cloneChoice = null
        if (apps.size == 1) {
            installOrUninstall(apps[0], true, blockNetwork = blockNetwork)
            return
        }
        if (!isServiceAlive(connection.workService)) {
            Toast.makeText(context, R.string.profile_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        CLONES.clear()
        CLONES.addAll(apps)
        clonesBlocked = blockNetwork
        cloneNext()
    }

    // The other profile runs one installer at a time, and Android asks about each app. A list that comes back to the
    // front, also after a rotation, goes on with the apps that are left once Work is connected.
    private fun cloneNext() {
        if (cloning || !active || !isServiceAlive(connection.workService)) return
        val app = CLONES.removeFirstOrNull() ?: return
        cloning = installOrUninstall(app, true, inQueue = true, blockNetwork = clonesBlocked)
        if (!cloning) CLONES.clear()
    }

    /** Whether the request was sent. */
    private fun installOrUninstall(
        app: ApplicationInfoWrapper, install: Boolean, inQueue: Boolean = false, blockNetwork: Boolean = false,
    ): Boolean {
        val target = if (install) connection.service(!work) else service
        // A clone into Work or an uninstall from Work changes the work apps a backup lists.
        val workTarget = target.takeIf { install != work }
        val callback = newInstallOrUninstallCallback(context.applicationContext, app, install, workTarget, inQueue)
        val sent = try {
            if (target == null || !isServiceAlive(target)) {
                false
            } else {
                if (install) target.installApp(app, callback, blockNetwork) else target.uninstallApp(app, callback)
                callback.watch(target.asBinder())
                true
            }
        } catch (e: RemoteException) {
            false
        }
        if (!sent) Toast.makeText(context, R.string.profile_unavailable, Toast.LENGTH_LONG).show()
        return sent
    }

    /** Makes a separate app from [app] in this profile, or updates [app] if it is such a copy. */
    fun copy(app: ApplicationInfoWrapper, blockNetwork: Boolean = false) {
        copyWarning = null
        val original = AppCopier.originalOf(app.packageName)
        if (original != null && apps.none { it.packageName == original }) {
            Toast.makeText(context, context.getString(R.string.copy_needs_original, original), Toast.LENGTH_LONG).show()
            return
        }
        val service = service?.takeIf(::isServiceAlive)
        if (service == null) {
            Toast.makeText(context, R.string.profile_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        val application = context.applicationContext
        val workTarget = service.takeIf { work }
        val callback = object : InstallReply() {
            override fun onResult(result: Int) {
                val message = when (result) {
                    Activity.RESULT_OK -> if (original == null) R.string.copy_done else R.string.copy_updated
                    ShelterService.RESULT_CANNOT_COPY -> R.string.copy_failed
                    ShelterService.RESULT_NOT_CONFIRMED -> R.string.install_result_unconfirmed
                    else -> return
                }
                MAIN.post {
                    if (result != ShelterService.RESULT_CANNOT_COPY) {
                        workTarget?.let { AutomaticBackups.get(application).onSettingsChanged(it) }
                    }
                    Toast.makeText(application, message, Toast.LENGTH_LONG).show()
                    refreshActive()
                    if (result == Activity.RESULT_OK) workTarget?.let { Firewall.afterInstall(application, it) }
                }
            }
        }
        try {
            service.copyApp(app, callback, blockNetwork)
            callback.watch(service.asBinder())
        } catch (e: RemoteException) {
            Toast.makeText(context, R.string.profile_unavailable, Toast.LENGTH_LONG).show()
        }
    }

    private fun loadIconAndAddUnfreezeShortcut(app: ApplicationInfoWrapper, linkedApps: List<ApplicationInfoWrapper>?) {
        val owner = WeakReference(this)
        try {
            // Ask the service for the current icon.
            service?.loadIcon(app, object : ILoadIconCallback.Stub() {
                override fun callback(icon: Bitmap?) {
                    if (icon == null) return
                    MAIN.post {
                        // Android pins shortcuts only for the app in front; a tab change since the request is fine.
                        val list = owner.get()
                        if (list != null && list.connection.isInFront) list.addUnfreezeShortcut(app, linkedApps, icon)
                    }
                }
            })
        } catch (ignored: RemoteException) {
        }
    }

    private fun addUnfreezeShortcut(app: ApplicationInfoWrapper, linkedApps: List<ApplicationInfoWrapper>?, icon: Bitmap) {
        var id = "shelter-" + app.packageName
        val launchIntent = Intent(DummyActivity.PUBLIC_UNFREEZE_AND_LAUNCH)
            .setComponent(ComponentName(context, DummyActivity::class.java))
            .putExtra(DummyActivity.EXTRA_PACKAGE_NAME, app.packageName)
        if (!linkedApps.isNullOrEmpty()) {
            val packages = linkedApps.joinToString(",") { it.packageName }
            id += packages.hashCode()
            launchIntent.putExtra(DummyActivity.EXTRA_LINKED_PACKAGES, packages)
        }
        launchIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
        try {
            Utility.createLauncherShortcut(context, launchIntent, Icon.createWithBitmap(icon), id, app.displayLabel)
        } catch (e: IllegalStateException) {
            // Silo left the foreground before Android took the request.
            Toast.makeText(context, R.string.shortcut_create_failed, Toast.LENGTH_SHORT).show()
        }
    }

    class RefreshRequest(
        val service: IShelterService,
        private val showAll: Boolean,
        private val includeWorkPolicy: Boolean,
        private val deadline: Long,
    ) {
        private var invalidated = false

        fun isCurrent(active: RefreshRequest?, now: Long) = this === active && !invalidated && now < deadline

        fun invalidate() {
            invalidated = true
        }

        fun needsRefresh(service: IShelterService?, showAll: Boolean) =
            invalidated || this.service !== service || this.showAll != showAll

        fun start(deliver: (RefreshResult?) -> Unit) {
            try {
                service.getApps(object : IGetAppsCallback.Stub() {
                    override fun callback(apps: List<ApplicationInfoWrapper>?, widgets: List<String>?, packages: List<String>?) {
                        deliver(if (apps == null || widgets == null || packages == null) null else RefreshResult(apps, widgets, packages))
                    }
                }, showAll, includeWorkPolicy, deadline)
            } catch (e: Exception) {
                deliver(null)
            }
        }
    }

    class RefreshResult(val apps: List<ApplicationInfoWrapper>, val widgets: List<String>, val packages: List<String>)

    companion object {
        private const val REFRESH_TIMEOUT_MS = 5_000L
        private const val FRAMEWORK_PACKAGE = "android"
        private val MAIN = Handler(Looper.getMainLooper())

        // Lists on screen; main thread only.
        private val ACTIVE = LinkedHashSet<AppListState>()

        // Selected apps still to clone to Work, and whether one is being cloned; main thread only.
        private val CLONES = ArrayDeque<ApplicationInfoWrapper>()
        private var cloning = false
        private var clonesBlocked = false

        /** Reload the lists on screen and drop any snapshot that is still loading. */
        fun refreshActive() {
            for (list in ACTIVE.toList()) list.refresh(true)
        }

        private fun newInstallOrUninstallCallback(
            context: Context, app: ApplicationInfoWrapper, install: Boolean, workService: IShelterService?, inQueue: Boolean,
        ) =
            object : InstallReply() {
                override fun onResult(result: Int) {
                    ContextCompat.getMainExecutor(context).execute {
                        if (result == ShelterService.RESULT_NOT_CONFIRMED) {
                            // It may have happened; a backup then covers it, once the work profile is reachable.
                            workService?.let { AutomaticBackups.get(context).onSettingsChanged(it) }
                            Toast.makeText(context, R.string.install_result_unconfirmed, Toast.LENGTH_LONG).show()
                            refreshActive()
                        } else if (result == Activity.RESULT_OK) {
                            workService?.let { AutomaticBackups.get(context).onSettingsChanged(it) }
                            Toast.makeText(context, context.getString(
                                if (install) R.string.clone_success else R.string.uninstall_success, app.displayLabel),
                                Toast.LENGTH_SHORT).show()
                            refreshActive()
                            if (install) workService?.let { Firewall.afterInstall(context, it) }
                        } else if (result == ShelterService.RESULT_ALWAYS_ON_VPN) {
                            Toast.makeText(context, context.getString(R.string.freeze_refused_vpn, app.displayLabel),
                                Toast.LENGTH_LONG).show()
                        } else if (result == ShelterService.RESULT_NETWORK_PROTECTED) {
                            Toast.makeText(context, R.string.firewall_protected, Toast.LENGTH_LONG).show()
                        } else if (result == ShelterService.RESULT_CANNOT_INSTALL_SYSTEM_APP) {
                            Toast.makeText(context, if (install) R.string.clone_fail_system_app
                                else R.string.uninstall_fail_system_app, Toast.LENGTH_SHORT).show()
                        }
                        if (inQueue) {
                            cloning = false
                            // Nothing says whether the installer is free again.
                            if (result == ShelterService.RESULT_NOT_CONFIRMED) CLONES.clear()
                            ACTIVE.firstOrNull { !it.work }?.cloneNext()
                        }
                    }
                }
            }
    }
}
