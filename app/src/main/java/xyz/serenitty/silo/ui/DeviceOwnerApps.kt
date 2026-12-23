package xyz.serenitty.silo.ui

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import xyz.serenitty.silo.receivers.ShelterDeviceAdminReceiver
import xyz.serenitty.silo.util.Utility

/**
 * Freezing apps on a fully managed device, where Silo is the device owner. Android keeps an app frozen across
 * reboots; Silo reads the state back from Android every time, so a frozen app can always be unfrozen here.
 */
internal class DeviceOwnerApps(private val context: Context) {
    class App(val packageName: String, val label: String, val frozen: Boolean)

    private val policy = context.getSystemService(DevicePolicyManager::class.java)!!
    private val admin = ComponentName(context, ShelterDeviceAdminReceiver::class.java)
    private val packages = context.packageManager

    /** Apps Silo may freeze, plus every frozen app, so each can be unfrozen. Frozen apps first, then by label. */
    fun list(): List<App> {
        requireDeviceOwner()
        val apps = installedApps()
        val kept = keptPackages(apps.map { it.packageName })
        return apps.mapNotNull { info ->
            val frozen = policy.isApplicationHidden(admin, info.packageName)
            if (frozen || isFreezable(info.packageName, info.flags, context.packageName, kept)) {
                App(info.packageName, packages.getApplicationLabel(info).toString(), frozen)
            } else null
        }.sortedWith(compareBy<App> { !it.frozen }.thenBy { it.label.lowercase() })
    }

    /** Whether Android reports the requested state afterwards. */
    fun setFrozen(packageName: String, frozen: Boolean): Boolean {
        requireDeviceOwner()
        val info = installedApps().firstOrNull { it.packageName == packageName } ?: return false
        // Checked again now: the launcher, an admin, a delegate or the VPN app may have changed since the list was read.
        if (frozen && !isFreezable(packageName, info.flags, context.packageName, keptPackages(listOf(packageName)))) {
            return false
        }
        if (frozen) policy.setApplicationHidden(admin, packageName, true) else Utility.unfreeze(context, listOf(packageName))
        return policy.isApplicationHidden(admin, packageName) == frozen
    }

    private fun installedApps(): List<ApplicationInfo> = packages
        .getInstalledApplications(PackageManager.MATCH_UNINSTALLED_PACKAGES or PackageManager.MATCH_DISABLED_COMPONENTS)
        // Frozen apps stay installed; packages only installed for another user do not.
        .filter { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 }

    // The active launcher, every active admin, any of [candidates] that hold management scopes delegated by Silo, and
    // the always-on VPN app: freezing one locks the user out, removes device management, or cuts the network.
    private fun keptPackages(candidates: List<String>): Set<String> = buildSet {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        packages.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName?.let(::add)
        policy.activeAdmins?.forEach { add(it.packageName) }
        policy.getAlwaysOnVpnPackage(admin)?.let(::add)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            candidates.filterTo(this) { policy.getDelegatedScopes(admin, it).isNotEmpty() }
        }
    }

    private fun requireDeviceOwner() {
        if (!policy.isDeviceOwnerApp(context.packageName)) throw SecurityException("Silo is not the device owner")
    }

    companion object {
        /** Silo, system apps (which Android protects) and [kept] packages are never frozen. */
        internal fun isFreezable(packageName: String, flags: Int, self: String, kept: Set<String>): Boolean =
            packageName != self && flags and ApplicationInfo.FLAG_SYSTEM == 0 && packageName !in kept
    }
}
