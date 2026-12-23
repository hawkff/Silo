package xyz.serenitty.silo.services

import android.app.Activity
import android.app.Service
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.os.ResultReceiver
import android.os.SystemClock
import androidx.core.graphics.drawable.toBitmap
import xyz.serenitty.silo.R
import xyz.serenitty.silo.ShelterApplication
import xyz.serenitty.silo.firewall.WorkFirewall
import xyz.serenitty.silo.receivers.RefreezeNotificationReceiver
import xyz.serenitty.silo.receivers.RestartFreezeReceiver
import xyz.serenitty.silo.receivers.ShelterDeviceAdminReceiver
import xyz.serenitty.silo.ui.DummyActivity
import xyz.serenitty.silo.util.AppCopier
import xyz.serenitty.silo.util.ApplicationInfoWrapper
import xyz.serenitty.silo.util.FileProviderProxy
import xyz.serenitty.silo.util.SettingsManager
import xyz.serenitty.silo.util.UriForwardProxy
import xyz.serenitty.silo.util.StrictIsolation
import xyz.serenitty.silo.util.Utility
import xyz.serenitty.silo.util.WorkSecurity
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

class ShelterService : Service() {
    private lateinit var policyManager: DevicePolicyManager
    private var isProfileOwner = false
    private lateinit var adminComponent: ComponentName
    // An adaptive icon's own 72 dp. Some apps ship far larger bitmaps, and the lists keep every icon they load.
    private val iconSize by lazy { (72 * resources.displayMetrics.density).toInt() }
    // When we need to start an activity, we need something else to do it for us
    // as per background limitation of Android 10
    // We mostly need this for app cloning / installation
    // (we could probably just invoke DummyActivity directly from the other side,
    //  but there are cases where DummyActivity isn't needed, e.g. when cloning
    //  system applications. These cases can be handled without DummyActivity
    //  and without any visual interference.)
    // Note that this proxy can only start activity that is accessible to the
    // main profile and within the application itself.
    private var startActivityProxy: IStartActivityProxy? = null
    private val binder = object : IShelterService.Stub() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            // The work service's Binder crosses profiles; only Silo may use it.
            if (!Utility.isSiloCaller(this@ShelterService, Binder.getCallingUid())) {
                throw SecurityException("Caller is not Silo")
            }
            return super.onTransact(code, data, reply, flags)
        }

        override fun stopShelterService(kill: Boolean) {
            thread {
                val app = application as ShelterApplication
                val connection = app.shelterServiceConnection
                // An install or uninstall keeps this service bound, and in the foreground, until it has answered.
                DummyActivity.runAfterInstallers {
                    // A newer START_SERVICE took the service over meanwhile.
                    if (!app.unbindShelterService(connection)) return@runAfterInstallers
                    if (kill && !(isProfileOwner && FreezeService.hasPendingAppToFreeze())) {
                        // Just kill the entire process if this signal is received and the process has nothing to do
                        exitProcess(0)
                    }
                }
            }
        }

        override fun getApps(callback: IGetAppsCallback?, showAll: Boolean, includeWorkPolicy: Boolean, deadline: Long) {
            if (callback == null) return
            if (includeWorkPolicy && !isProfileOwner) {
                replyWithApps(callback, null, null, null)
                return
            }
            try {
                APP_SNAPSHOTS.execute {
                    if (SystemClock.elapsedRealtime() >= deadline) return@execute
                    try {
                        val apps = loadApps(showAll)
                        val widgets = if (includeWorkPolicy) {
                            policyManager.getCrossProfileWidgetProviders(adminComponent)
                        } else emptyList()
                        val packages = if (includeWorkPolicy && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            ArrayList(policyManager.getCrossProfilePackages(adminComponent))
                        } else emptyList()
                        replyWithApps(callback, apps, widgets, packages)
                    } catch (e: RuntimeException) {
                        replyWithApps(callback, null, null, null)
                    }
                }
            } catch (e: RejectedExecutionException) {
                replyWithApps(callback, null, null, null)
            }
        }

        override fun loadIcon(info: ApplicationInfoWrapper, callback: ILoadIconCallback) {
            ICONS.execute {
                val icon = try {
                    val app = packageManager.getApplicationInfo(info.packageName, APP_FLAGS)
                    app.loadUnbadgedIcon(packageManager).toBitmap(iconSize, iconSize)
                } catch (e: PackageManager.NameNotFoundException) {
                    return@execute // Uninstalled since the list loaded.
                } catch (e: RuntimeException) {
                    return@execute // Keep the default icon if the package's resources can't load.
                }
                try {
                    callback.callback(icon)
                } catch (e: RemoteException) {
                    // The caller is gone.
                }
            }
        }

        override fun installApp(app: ApplicationInfoWrapper, callback: IAppInstallCallback, blockNetwork: Boolean) {
            if (!app.isSystem) {
                // Installing a non-system app requires firing up PackageInstaller
                // Delegate this operation to DummyActivity because
                // Only it can receive a result
                val intent = Intent(DummyActivity.INSTALL_PACKAGE)
                intent.component = ComponentName(this@ShelterService, DummyActivity::class.java)
                intent.putExtra("package", app.packageName)
                intent.putExtra("apk", app.sourceDir)
                intent.putExtra("split_apks", app.splitApks)
                intent.putExtra(DummyActivity.EXTRA_BLOCK_NETWORK, blockNetwork)
                startInDummyActivityOrCancel(intent, callback)
            } else if (isProfileOwner && blockNetwork && WorkFirewall.isPartOfAndroid(this@ShelterService, app.packageName)) {
                callback.callback(RESULT_NETWORK_PROTECTED)
            } else if (isProfileOwner) {
                // We can only enable system apps in our own profile
                policyManager.enableSystemApp(adminComponent, app.packageName)
                if (blockNetwork || app.packageName in WorkFirewall.packages(this@ShelterService)) {
                    WorkFirewall.hold(this@ShelterService, app.packageName)
                }
                // Also set the hidden state to false, unless the app waits for the firewall.
                Utility.unfreeze(this@ShelterService, listOf(app.packageName))
                callback.callback(Activity.RESULT_OK)
            } else {
                callback.callback(RESULT_CANNOT_INSTALL_SYSTEM_APP)
            }
        }

        override fun installApk(uri: UriForwardProxy, callback: IAppInstallCallback, blockNetwork: Boolean) {
            // Directly install an APK through a given Fd
            // instead of installing an existing one
            val intent = Intent(DummyActivity.INSTALL_PACKAGE)
            intent.component = ComponentName(this@ShelterService, DummyActivity::class.java)
            // Generate a content Uri pointing to the Fd
            // DummyActivity is expected to release the Fd after finishing
            val forward = FileProviderProxy.registerForward(this@ShelterService, uri, "apk")
            intent.putExtra("direct_install_apk", forward)
            intent.putExtra("apk_archive", uri.archive)
            intent.putExtra(DummyActivity.EXTRA_BLOCK_NETWORK, blockNetwork)
            if (!startInDummyActivity(intent, callback)) {
                FileProviderProxy.releaseForward(this@ShelterService, forward)
                throw IllegalStateException("Could not start the installer")
            }
        }

        override fun copyApp(app: ApplicationInfoWrapper, callback: IAppInstallCallback, blockNetwork: Boolean) {
            val original = AppCopier.originalOf(app.packageName)
            val name = if (original != null) app.packageName else AppCopier.nextName(packageManager, app.packageName)
            if (name == null) {
                callback.callback(RESULT_CANNOT_COPY)
                return
            }
            val intent = Intent(DummyActivity.INSTALL_PACKAGE)
            intent.component = ComponentName(this@ShelterService, DummyActivity::class.java)
            intent.putExtra("package", name)
            intent.putExtra("copy_of", original ?: app.packageName)
            intent.putExtra(DummyActivity.EXTRA_BLOCK_NETWORK, blockNetwork)
            startInDummyActivityOrCancel(intent, callback, RESULT_CANNOT_COPY)
        }

        override fun uninstallApp(app: ApplicationInfoWrapper, callback: IAppInstallCallback) {
            if (!app.isSystem) {
                // Similarly, fire up DummyActivity to do uninstallation for us
                val intent = Intent(DummyActivity.UNINSTALL_PACKAGE)
                intent.component = ComponentName(this@ShelterService, DummyActivity::class.java)
                intent.putExtra("package", app.packageName)
                startInDummyActivityOrCancel(intent, callback)
            } else if (isProfileOwner) {
                // This is essentially the same as disabling the system app
                // There is no way to reverse the "enableSystemApp" operation here
                val hidden = WorkSecurity.hideUnlessAlwaysOnVpn(this@ShelterService, app.packageName)
                callback.callback(if (hidden == null) RESULT_ALWAYS_ON_VPN else Activity.RESULT_OK)
            } else {
                callback.callback(RESULT_CANNOT_INSTALL_SYSTEM_APP)
            }
        }

        override fun freezeApp(app: ApplicationInfoWrapper): Boolean {
            require(isProfileOwner) { "Cannot freeze app without being profile owner" }
            return WorkSecurity.hideUnlessAlwaysOnVpn(this@ShelterService, app.packageName) ?: false
        }

        override fun unfreezeApp(app: ApplicationInfoWrapper): Boolean {
            require(isProfileOwner) { "Cannot unfreeze app without being profile owner" }
            return Utility.unfreeze(this@ShelterService, listOf(app.packageName)).isEmpty()
        }

        override fun unfreezeAllApps(): IntArray {
            require(isProfileOwner) { "Cannot unfreeze apps without being profile owner" }
            val frozen = installedApps().map { it.packageName }.filter(::isHidden).toList()
            val refused = Utility.unfreeze(this@ShelterService, frozen).size
            return intArrayOf(frozen.size - refused, refused)
        }

        override fun hasUsageStatsPermission(): Boolean = Utility.checkUsageStatsPermission(this@ShelterService)

        override fun hasSystemAlertPermission(): Boolean = Utility.checkSystemAlertPermission(this@ShelterService)

        override fun hasAllFileAccessPermission(): Boolean = Utility.checkAllFileAccessPermission()

        override fun isFileShuttleEnabled(): Boolean = SettingsManager.getInstance().crossProfileFileChooserEnabled

        override fun getFileShuttleRevision(): Long = SettingsManager.getInstance().crossProfileFileChooserAppliedRevision

        override fun setCrossProfileWidgetProviderEnabled(pkgName: String, enabled: Boolean): Boolean =
            synchronized(Utility.policyLock) {
                workProfile()
                if (StrictIsolation.active) return false
                if (enabled) {
                    policyManager.addCrossProfileWidgetProvider(adminComponent, pkgName)
                } else {
                    policyManager.removeCrossProfileWidgetProvider(adminComponent, pkgName)
                }
            }

        override fun setStartActivityProxy(proxy: IStartActivityProxy?) {
            // Store first: the client may use this service as soon as it sees the confirmation.
            startActivityProxy = proxy
            // Calling back from this process lets the client check our UID before it adopts this Binder.
            proxy?.confirmEndpoint()
        }

        override fun setCrossProfilePackages(packages: List<String>) = synchronized(Utility.policyLock) {
            workProfile()
            check(!StrictIsolation.active) { "Strict isolation is on" }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                throw IllegalStateException("Cross-profile packages support is only available on Android 11 and later")
            }
            policyManager.setCrossProfilePackages(adminComponent, HashSet(packages))
        }

        override fun getRefreezeNotificationSetting(packageName: String?): Int =
            RefreezeNotificationReceiver.getSetting(this@ShelterService, packageName)

        override fun setRefreezeNotificationEnabled(packageName: String?, enabled: Boolean): Boolean =
            RefreezeNotificationReceiver.setEnabled(this@ShelterService, packageName, enabled)

        override fun requestCrossProfilePicking(request: Intent?, reply: ResultReceiver?) {
            if (reply == null) return
            val identity = Binder.clearCallingIdentity()
            val state = try {
                val settings = SettingsManager.getInstance()
                if (request == null) settings.crossProfilePickingState
                else settings.applyCrossProfilePickingRequest(request)
            } catch (e: RuntimeException) {
                IShelterService.CROSS_PROFILE_PICKING_UNKNOWN
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
            reply.send(state, null)
        }

        override fun getWorkSecurityRestrictions(): Int = WorkSecurity.restrictions(workProfile())

        override fun setWorkSecurityRestriction(restriction: Int, blocked: Boolean): Boolean =
            synchronized(Utility.policyLock) {
                if (StrictIsolation.active && StrictIsolation.controls(restriction)) return false
                WorkSecurity.setRestriction(workProfile(), restriction, blocked)
            }

        override fun getWorkLockState(): Int = WorkSecurity.lockState(workProfile())

        override fun getPermissionPolicy(): Int = WorkSecurity.permissionPolicy(workProfile())

        override fun setPermissionPolicy(policy: Int): Boolean = synchronized(Utility.policyLock) {
            !StrictIsolation.active && WorkSecurity.setPermissionPolicy(workProfile(), policy)
        }

        override fun getIsolationState(): Int = StrictIsolation.state(workProfile())

        override fun setIsolationEnabled(enabled: Boolean): Boolean = StrictIsolation.change(workProfile(), enabled)

        override fun setMeteredDataBlocked(packageName: String, blocked: Boolean): Boolean =
            WorkSecurity.setMeteredDataBlocked(workProfile(), packageName, blocked)

        override fun getRestartFreezePackages(): List<String> = RestartFreezeReceiver.packages(workProfile()).sorted()

        override fun setRestartFreezePackages(packages: List<String>): Boolean =
            RestartFreezeReceiver.setPackages(workProfile(), packages)

        override fun getFirewallPackages(): List<String> = WorkFirewall.packages(workProfile()).sorted()

        override fun setFirewallPackages(packages: List<String>): Boolean {
            val vpn = WorkSecurity.alwaysOnVpnPackage(workProfile())
            return WorkFirewall.setPackages(workProfile(), packages.filter { it != vpn })
        }

        override fun getFirewallUids(packages: List<String>): IntArray = WorkFirewall.uids(workProfile(), packages)

        override fun getFirewallHeld(): List<String> = WorkFirewall.held(workProfile()).toList()

        override fun releaseFirewallApps(uids: IntArray): Boolean = WorkFirewall.release(workProfile(), uids)

        override fun getAppPermissions(packageName: String): Bundle? =
            WorkSecurity.appPermissions(workProfile(), packageName)

        override fun setAppPermissionGrantState(packageName: String, permission: String, grantState: Int): Boolean =
            WorkSecurity.setAppPermissionGrantState(workProfile(), packageName, permission, grantState)

        override fun getPermissionWatcherState(): Int = PermissionWatcher.state(workProfile())

        override fun setPermissionWatcherEnabled(enabled: Boolean): Boolean =
            PermissionWatcher.setEnabled(workProfile(), enabled)

        // The comparison itself checks the opt-in and that this is the work profile.
        override fun requestPermissionWatcherCheck() = PermissionWatcher.checkInBackground(this@ShelterService)

        override fun getVpnApps(): List<ApplicationInfoWrapper> = WorkSecurity.vpnApps(workProfile())

        override fun getAlwaysOnVpnPackage(): String? = WorkSecurity.alwaysOnVpnPackage(workProfile())

        override fun getAlwaysOnVpnLockdown(): Int = WorkSecurity.alwaysOnVpnLockdown(workProfile())

        override fun setAlwaysOnVpn(packageName: String?, lockdown: Boolean): Boolean =
            WorkSecurity.setAlwaysOnVpn(workProfile(), packageName, lockdown)

        override fun getCrossProfileLinks(): Int = Utility.crossProfileLinks(workProfile())

        override fun setCrossProfileLinks(link: Int, enabled: Boolean): Boolean =
            Utility.setCrossProfileLinks(workProfile(), link, enabled)

        override fun getCrossProfileCalendarPackages(): List<String>? = WorkSecurity.calendarPackages(workProfile())

        override fun setCrossProfileCalendarPackages(packages: List<String>): Boolean =
            synchronized(Utility.policyLock) {
                !StrictIsolation.active && WorkSecurity.setCalendarPackages(workProfile(), packages)
            }
    }

    // The work profile's own policies; Silo in a personal profile or as device owner has none of these.
    private fun workProfile(): ShelterService {
        check(isProfileOwner && Utility.isWorkProfileOwner(this)) { "Not the work profile owner" }
        return this
    }

    // These requests register no forwarder; a failed launch only needs an answer, so the caller isn't left waiting.
    private fun startInDummyActivityOrCancel(intent: Intent, callback: IAppInstallCallback, failure: Int = Activity.RESULT_CANCELED) {
        if (startInDummyActivity(intent, callback)) return
        try {
            callback.callback(failure)
        } catch (ignored: RemoteException) {
        }
    }

    // Hands the request and its result callback to DummyActivity through the start proxy.
    // False if the client could not start it.
    private fun startInDummyActivity(intent: Intent, callback: IAppInstallCallback): Boolean {
        val callbackExtra = Bundle()
        callbackExtra.putBinder("callback", callback.asBinder())
        intent.putExtra("callback", callbackExtra)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        DummyActivity.registerSameProcessRequest(intent)
        val proxy = startActivityProxy ?: return false
        return try {
            proxy.startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun onCreate() {
        policyManager = getSystemService(DevicePolicyManager::class.java)!!
        isProfileOwner = policyManager.isProfileOwnerApp(packageName)
        adminComponent = ComponentName(applicationContext, ShelterDeviceAdminReceiver::class.java)
    }

    override fun onBind(intent: Intent): IBinder {
        if (intent.getBooleanExtra("foreground", false) && Utility.isWorkProfileOwner(this)) {
            setForeground()
        }
        return binder
    }

    override fun onUnbind(intent: Intent): Boolean {
        // Stop our foreground notification (if it was created at all) when
        // all clients have disconnected.
        // This helps to ensure no notification is left when the Shelter activity
        // is closed.
        stopForeground(STOP_FOREGROUND_REMOVE)
        return false
    }

    // MATCH_UNINSTALLED_PACKAGES includes frozen apps, but also apps installed only in other profiles.
    private fun installedApps() = packageManager.getInstalledApplications(APP_FLAGS).asSequence()
        .filter { it.packageName != packageName && it.flags and ApplicationInfo.FLAG_INSTALLED != 0 }

    private fun loadApps(showAll: Boolean): List<ApplicationInfoWrapper> {
        // Match both getLaunchIntentForPackage categories in two queries instead of two per system app.
        val launchable = if (showAll) emptySet() else buildSet {
            for (category in listOf(Intent.CATEGORY_INFO, Intent.CATEGORY_LAUNCHER)) {
                val intent = Intent(Intent.ACTION_MAIN).addCategory(category)
                packageManager.queryIntentActivities(intent, PackageManager.MATCH_SYSTEM_ONLY)
                    .mapTo(this) { it.activityInfo.packageName }
            }
        }
        val apps = mutableListOf<ApplicationInfoWrapper>()
        for (info in installedApps()) {
            val hidden = isHidden(info.packageName)
            if (showAll || hidden || info.flags and ApplicationInfo.FLAG_SYSTEM == 0 || info.packageName in launchable) {
                apps += ApplicationInfoWrapper(info, packageManager, hidden)
            }
        }
        apps.sortWith(compareBy<ApplicationInfoWrapper> { it.isHidden }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.label.orEmpty() })
        return apps
    }

    private fun isHidden(packageName: String): Boolean =
        isProfileOwner && policyManager.isApplicationHidden(adminComponent, packageName)

    private fun setForeground() {
        startForeground(NOTIFICATION_ID, Utility.buildNotification(this, getString(R.string.service_title),
            getString(R.string.service_desc), R.drawable.ic_notification_white_24dp).build())
    }

    companion object {
        const val RESULT_CANNOT_INSTALL_SYSTEM_APP = 100001
        const val RESULT_ALWAYS_ON_VPN = 100002
        // Android didn't answer, or the process waiting for it ended; the install or uninstall may still have happened.
        const val RESULT_NOT_CONFIRMED = 100003

        const val RESULT_CANNOT_COPY = 100004
        // The app is part of Android, so the firewall can't block it.
        const val RESULT_NETWORK_PROTECTED = 100005

        private const val APP_FLAGS = PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES
        private const val NOTIFICATION_ID = 0x49a11
        // Scrolling a long list asks for hundreds of icons.
        private val ICONS = Executors.newFixedThreadPool(4)
        // Keep one slot for a follow-up that arrives before the last callback's worker exits.
        private val APP_SNAPSHOTS = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(1))

        private fun replyWithApps(
            callback: IGetAppsCallback, apps: List<ApplicationInfoWrapper>?,
            widgets: List<String>?, packages: List<String>?,
        ) {
            try {
                callback.callback(apps, widgets, packages)
            } catch (ignored: Exception) {
                // The client deadline still applies if the reply cannot be delivered.
            }
        }
    }
}
