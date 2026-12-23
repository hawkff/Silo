package xyz.serenitty.silo.ui

import android.content.Intent
import android.os.Bundle
import android.os.ResultReceiver
import xyz.serenitty.silo.services.IAppInstallCallback
import xyz.serenitty.silo.services.IGetAppsCallback
import xyz.serenitty.silo.services.ILoadIconCallback
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.services.IStartActivityProxy
import xyz.serenitty.silo.util.ApplicationInfoWrapper
import xyz.serenitty.silo.util.UriForwardProxy

// An in-process IShelterService. Tests override what they use; other calls fail.
open class FakeShelterService : IShelterService.Stub() {
    override fun stopShelterService(kill: Boolean) {}
    override fun getApps(callback: IGetAppsCallback?, showAll: Boolean, includeWorkPolicy: Boolean, deadline: Long) {}
    override fun loadIcon(info: ApplicationInfoWrapper?, callback: ILoadIconCallback?) {}
    override fun installApp(app: ApplicationInfoWrapper?, callback: IAppInstallCallback?, blockNetwork: Boolean) {
        unused()
    }
    override fun installApk(uri: UriForwardProxy?, callback: IAppInstallCallback?, blockNetwork: Boolean) {
        unused()
    }
    override fun copyApp(app: ApplicationInfoWrapper?, callback: IAppInstallCallback?, blockNetwork: Boolean) {
        unused()
    }
    override fun uninstallApp(app: ApplicationInfoWrapper?, callback: IAppInstallCallback?) {
        unused()
    }
    override fun freezeApp(app: ApplicationInfoWrapper?): Boolean = unused()
    override fun unfreezeApp(app: ApplicationInfoWrapper?): Boolean = unused()
    override fun unfreezeAllApps(): IntArray = unused()
    override fun hasUsageStatsPermission(): Boolean = unused()
    override fun hasSystemAlertPermission(): Boolean = unused()
    override fun hasAllFileAccessPermission(): Boolean = unused()
    override fun isFileShuttleEnabled(): Boolean = unused()
    override fun getFileShuttleRevision(): Long = unused()
    override fun setCrossProfileWidgetProviderEnabled(pkgName: String?, enabled: Boolean): Boolean = unused()
    override fun setStartActivityProxy(proxy: IStartActivityProxy?) {}
    override fun setCrossProfilePackages(packages: MutableList<String>?) {
        unused()
    }
    override fun getRefreezeNotificationSetting(packageName: String?): Int = unused()
    override fun setRefreezeNotificationEnabled(packageName: String?, enabled: Boolean): Boolean = unused()
    override fun requestCrossProfilePicking(request: Intent?, reply: ResultReceiver?) {}
    override fun getWorkSecurityRestrictions(): Int = unused()
    override fun setWorkSecurityRestriction(restriction: Int, blocked: Boolean): Boolean = unused()
    override fun getWorkLockState(): Int = unused()
    override fun getPermissionPolicy(): Int = unused()
    override fun setPermissionPolicy(policy: Int): Boolean = unused()
    override fun getAppPermissions(packageName: String?): Bundle? = unused()
    override fun setAppPermissionGrantState(packageName: String?, permission: String?, grantState: Int): Boolean = unused()
    override fun getPermissionWatcherState(): Int = unused()
    override fun setPermissionWatcherEnabled(enabled: Boolean): Boolean = unused()
    override fun requestPermissionWatcherCheck() {}
    override fun getVpnApps(): MutableList<ApplicationInfoWrapper> = unused()
    override fun getAlwaysOnVpnPackage(): String? = unused()
    override fun getAlwaysOnVpnLockdown(): Int = unused()
    override fun setAlwaysOnVpn(packageName: String?, lockdown: Boolean): Boolean = unused()
    override fun getCrossProfileLinks(): Int = unused()
    override fun setCrossProfileLinks(link: Int, enabled: Boolean): Boolean = unused()
    override fun getCrossProfileCalendarPackages(): MutableList<String>? = unused()
    override fun setCrossProfileCalendarPackages(packages: MutableList<String>?): Boolean = unused()

    override fun getRestartFreezePackages(): MutableList<String> = unused()
    override fun setRestartFreezePackages(packages: MutableList<String>?): Boolean = unused()
    override fun getFirewallPackages(): MutableList<String> = unused()
    override fun changeFirewallPackages(added: MutableList<String>?, removed: MutableList<String>?): Boolean = unused()
    override fun getFirewallUids(packages: MutableList<String>?): IntArray = unused()
    override fun getFirewallHeld(): MutableList<String> = unused()
    override fun releaseFirewallApps(uids: IntArray?): Boolean = unused()
    override fun setMeteredDataBlocked(packageName: String?, blocked: Boolean): Boolean = unused()
    override fun getIsolationState(): Int = IShelterService.ISOLATION_OFF
    override fun setIsolationEnabled(enabled: Boolean): Boolean = unused()

    private fun unused(): Nothing = throw UnsupportedOperationException()
}
