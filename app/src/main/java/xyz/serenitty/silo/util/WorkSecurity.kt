package xyz.serenitty.silo.util

import android.Manifest
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.net.VpnService
import android.os.Bundle
import android.os.UserManager
import android.provider.Settings
import xyz.serenitty.silo.backup.BackupPayload
import xyz.serenitty.silo.firewall.WorkFirewall
import xyz.serenitty.silo.receivers.ShelterDeviceAdminReceiver
import xyz.serenitty.silo.services.IShelterService

/** Work profile security policies. Runs in the work profile, where Silo is profile owner; every value is read back. */
object WorkSecurity {
    const val KEY_NAMES = "names"
    const val KEY_LABELS = "labels"
    const val KEY_GRANT_STATES = "grantStates"
    const val KEY_GRANTED = "granted"
    const val KEY_METERED_BLOCKED = "meteredBlocked"
    const val KEY_METERED_FROZEN = "meteredFrozen"

    private val USER_RESTRICTIONS = mapOf(
        IShelterService.WORK_SECURITY_CROSS_PROFILE_COPY to UserManager.DISALLOW_CROSS_PROFILE_COPY_PASTE,
        IShelterService.WORK_SECURITY_DEBUGGING to UserManager.DISALLOW_DEBUGGING_FEATURES,
        IShelterService.WORK_SECURITY_UNKNOWN_SOURCES to UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
    )
    private val GRANT_STATES = setOf(
        DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT,
        DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
        DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED,
    )

    private fun policy(context: Context) = context.getSystemService(DevicePolicyManager::class.java)!!

    private fun admin(context: Context) = ComponentName(context.applicationContext, ShelterDeviceAdminReceiver::class.java)

    fun restrictions(context: Context): Int {
        val users = context.getSystemService(UserManager::class.java)!!
        var blocked = if (policy(context).getScreenCaptureDisabled(admin(context))) {
            IShelterService.WORK_SECURITY_SCREEN_CAPTURE
        } else 0
        for ((restriction, key) in USER_RESTRICTIONS) {
            if (users.hasUserRestriction(key)) blocked = blocked or restriction
        }
        return blocked
    }

    fun setRestriction(context: Context, restriction: Int, blocked: Boolean): Boolean {
        val policy = policy(context)
        val admin = admin(context)
        when (restriction) {
            IShelterService.WORK_SECURITY_SCREEN_CAPTURE -> policy.setScreenCaptureDisabled(admin, blocked)
            // Silo's policy rebuild sets this one too, from the saved choice.
            IShelterService.WORK_SECURITY_UNKNOWN_SOURCES -> Utility.setUnknownSourcesBlocked(context, blocked)
            else -> {
                val key = requireNotNull(USER_RESTRICTIONS[restriction]) { "Unknown restriction $restriction" }
                if (blocked) policy.addUserRestriction(admin, key) else policy.clearUserRestriction(admin, key)
            }
        }
        return (restrictions(context) and restriction != 0) == blocked
    }

    fun lockState(context: Context): Int {
        // For a work profile without its own lock, Android answers for the screen lock.
        if (!context.getSystemService(KeyguardManager::class.java)!!.isDeviceSecure) return IShelterService.WORK_LOCK_NONE
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return IShelterService.WORK_LOCK_UNKNOWN
        return if (policy(context).isUsingUnifiedPassword(admin(context))) {
            IShelterService.WORK_LOCK_SAME_AS_SCREEN_LOCK
        } else {
            IShelterService.WORK_LOCK_SEPARATE
        }
    }

    /** See IShelterService.getVpnApps. Only apps that support always-on VPN, as Android decides it. */
    fun vpnApps(context: Context): List<ApplicationInfoWrapper> {
        val packages = context.packageManager
        return packages.queryIntentServices(Intent(VpnService.SERVICE_INTERFACE), PackageManager.GET_META_DATA)
            .map { it.serviceInfo }
            .filter { it.packageName != context.packageName }
            .groupBy { it.packageName }
            .filterValues { services ->
                // Android binds only a VPN service that requires this permission, and refuses an app that targets
                // Android 6 or earlier or opts out in any of its VPN services.
                services.any { it.permission == Manifest.permission.BIND_VPN_SERVICE }
                    && services[0].applicationInfo.targetSdkVersion >= Build.VERSION_CODES.N
                    && services.none { it.metaData?.getBoolean(VpnService.SERVICE_META_DATA_SUPPORTS_ALWAYS_ON, true) == false }
            }
            .map { (_, services) -> ApplicationInfoWrapper(services[0].applicationInfo, packages) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label.orEmpty() })
    }

    fun alwaysOnVpnPackage(context: Context): String? = policy(context).getAlwaysOnVpnPackage(admin(context))

    /** Whether [packageName] is this profile's always-on VPN app, which Silo never freezes. */
    private fun isAlwaysOnVpn(context: Context, packageName: String): Boolean = try {
        alwaysOnVpnPackage(context) == packageName
    } catch (e: SecurityException) {
        // Not an owner, so Silo can't freeze apps here either.
        false
    }

    /** IShelterService.VPN_LOCKDOWN_*. */
    fun alwaysOnVpnLockdown(context: Context): Int {
        val on = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            policy(context).isAlwaysOnVpnLockdownEnabled(admin(context))
        } else {
            // Android 7 to 9 have no getter; their VPN code saves the choice in this per-user setting.
            try {
                Settings.Secure.getInt(context.contentResolver, "always_on_vpn_lockdown") != 0
            } catch (e: Settings.SettingNotFoundException) {
                return if (alwaysOnVpnPackage(context) == null) IShelterService.VPN_LOCKDOWN_OFF
                else IShelterService.VPN_LOCKDOWN_UNKNOWN
            }
        }
        return if (on) IShelterService.VPN_LOCKDOWN_ON else IShelterService.VPN_LOCKDOWN_OFF
    }

    fun setAlwaysOnVpn(context: Context, packageName: String?, lockdown: Boolean): Boolean {
        if (packageName != null && vpnApps(context).none { it.packageName == packageName }) return false
        // Without network access, it would take Work offline.
        if (packageName != null && packageName in WorkFirewall.packages(context)) return false
        val blocked = lockdown && packageName != null
        synchronized(packagePolicyLock) {
            val replaced = replaceAlwaysOnVpn(alwaysOnVpnPackage(context),
                alwaysOnVpnLockdown(context) == IShelterService.VPN_LOCKDOWN_ON, { alwaysOnVpnPackage(context) },
                { app, appLockdown -> applyAlwaysOnVpn(context, app, appLockdown) }, packageName, blocked)
            return replaced && alwaysOnVpnPackage(context) == packageName && alwaysOnVpnLockdown(context) ==
                if (blocked) IShelterService.VPN_LOCKDOWN_ON else IShelterService.VPN_LOCKDOWN_OFF
        }
    }

    // A freeze must not interleave with a VPN change or a metered package list replacement.
    private val packagePolicyLock = Any()

    /**
     * Freezes [packageName] unless it is this profile's always-on VPN app: Android treats a hidden app as removed and
     * turns always-on VPN and its lockdown off. Null if skipped, otherwise Android's result.
     */
    fun hideUnlessAlwaysOnVpn(context: Context, packageName: String): Boolean? = synchronized(packagePolicyLock) {
        if (isAlwaysOnVpn(context, packageName)) null
        else policy(context).setApplicationHidden(admin(context), packageName, true)
    }

    // False if Android refused the app: it isn't installed or doesn't support always-on VPN.
    private fun applyAlwaysOnVpn(context: Context, packageName: String?, lockdown: Boolean): Boolean = try {
        policy(context).setAlwaysOnVpnPackage(admin(context), packageName, lockdown)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    } catch (e: UnsupportedOperationException) {
        false
    }

    /** See IShelterService.getCrossProfileCalendarPackages. Android 9 and earlier have no such policy: none. */
    @Suppress("DEPRECATION") // Deprecated in API 34; the calendar provider still enforces it on API 34 and 37.
    fun calendarPackages(context: Context): List<String>? =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) emptyList()
        else policy(context).getCrossProfileCalendarPackages(admin(context))?.sorted()

    @Suppress("DEPRECATION")
    fun setCalendarPackages(context: Context, packages: List<String>): Boolean {
        require(packages.all { BackupPayload.isPackageName(it) }) { "Invalid package name" }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        // Never null, which would allow every personal app.
        policy(context).setCrossProfileCalendarPackages(admin(context), packages.toSet())
        return calendarPackages(context)?.toSet() == packages.toSet()
    }

    fun permissionPolicy(context: Context): Int = policy(context).getPermissionPolicy(admin(context))

    fun setPermissionPolicy(context: Context, value: Int): Boolean {
        require(value == DevicePolicyManager.PERMISSION_POLICY_PROMPT
            || value == DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY) { "Unsupported permission policy $value" }
        policy(context).setPermissionPolicy(admin(context), value)
        return permissionPolicy(context) == value
    }

    /** See IShelterService.getAppPermissions. */
    fun appPermissions(context: Context, packageName: String): Bundle? {
        val packages = context.packageManager
        val app = installedApp(context, packageName) ?: return null
        val permissions = runtimePermissions(app, dangerousPermissionCheck(packages))
        val policy = policy(context)
        val admin = admin(context)
        val grantStates = permissions.keys.map { policy.getPermissionGrantState(admin, packageName, it) }
        // Apps built before runtime permissions keep the grant; Android enforces a denial through app ops instead.
        val legacy = (app.applicationInfo?.targetSdkVersion ?: 0) < Build.VERSION_CODES.M
        return Bundle().apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    val blocked = policy.getMeteredDataDisabledPackages(admin).toSet()
                    val wanted = if (packageName in blocked) blocked - packageName else blocked + packageName
                    putBoolean(KEY_METERED_FROZEN, wanted.any { policy.isApplicationHidden(admin, it) })
                    putBoolean(KEY_METERED_BLOCKED, packageName in blocked)
                } catch (_: RuntimeException) {
                    // A missing network policy must not hide runtime permissions.
                }
            }
            putStringArray(KEY_NAMES, permissions.keys.toTypedArray())
            putStringArray(KEY_LABELS, permissions.keys.map { permissionLabel(packages, it) }.toTypedArray())
            putIntArray(KEY_GRANT_STATES, grantStates.toIntArray())
            putBooleanArray(KEY_GRANTED, permissions.values.mapIndexed { i, granted ->
                granted && !(legacy && grantStates[i] == DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED)
            }.toBooleanArray())
        }
    }

    fun setMeteredDataBlocked(context: Context, packageName: String, blocked: Boolean): Boolean =
        synchronized(packagePolicyLock) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || installedApp(context, packageName) == null) return false
            val policy = policy(context)
            val admin = admin(context)
            updateMeteredPackages(packageName, blocked,
                { policy.getMeteredDataDisabledPackages(admin) },
                { policy.isApplicationHidden(admin, it) },
                { policy.setMeteredDataDisabledPackages(admin, it) })
        }

    fun setAppPermissionGrantState(context: Context, packageName: String, permission: String, grantState: Int): Boolean {
        require(grantState in GRANT_STATES) { "Unknown grant state $grantState" }
        val app = installedApp(context, packageName) ?: return false
        // Only a runtime permission the app requests.
        if (permission !in runtimePermissions(app, dangerousPermissionCheck(context.packageManager))) return false
        val policy = policy(context)
        val admin = admin(context)
        policy.setPermissionGrantState(admin, packageName, permission, grantState)
        return policy.getPermissionGrantState(admin, packageName, permission) == grantState
    }

    // An app installed in this profile, frozen or not; never Silo itself.
    private fun installedApp(context: Context, packageName: String): PackageInfo? {
        if (packageName == context.packageName) return null
        val app = try {
            context.packageManager.getPackageInfo(packageName,
                PackageManager.GET_PERMISSIONS or PackageManager.MATCH_UNINSTALLED_PACKAGES)
        } catch (e: PackageManager.NameNotFoundException) {
            return null
        }
        return app.takeIf { (it.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_INSTALLED != 0 }
    }

    fun permissionLabel(packages: PackageManager, name: String): String = try {
        packages.getPermissionInfo(name, 0).loadLabel(packages).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        name
    }

    /** Whether a permission is a runtime (dangerous) one, remembered for one pass over the apps. */
    fun dangerousPermissionCheck(packages: PackageManager): (String) -> Boolean {
        val known = HashMap<String, Boolean>()
        return { name ->
            known.getOrPut(name) {
                try {
                    isDangerous(packages.getPermissionInfo(name, 0))
                } catch (e: PackageManager.NameNotFoundException) {
                    false
                }
            }
        }
    }

    private fun isDangerous(info: PermissionInfo): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        info.protection == PermissionInfo.PROTECTION_DANGEROUS
    } else {
        @Suppress("DEPRECATION")
        info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE == PermissionInfo.PROTECTION_DANGEROUS
    }

    /** The runtime permissions [app] requests, in order, each with whether Android granted it. */
    fun runtimePermissions(app: PackageInfo, isDangerous: (String) -> Boolean): Map<String, Boolean> {
        val names = app.requestedPermissions ?: return emptyMap()
        val flags = app.requestedPermissionsFlags
        val permissions = LinkedHashMap<String, Boolean>()
        names.forEachIndexed { i, name ->
            if (!isDangerous(name)) return@forEachIndexed
            val granted = flags != null && flags[i] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
            permissions[name] = permissions[name] == true || granted
        }
        return permissions
    }
}

internal fun updateMeteredPackages(
    packageName: String,
    blocked: Boolean,
    read: () -> List<String>,
    hidden: (String) -> Boolean,
    write: (List<String>) -> List<String>,
): Boolean {
    val previous = read().toSet()
    if ((packageName in previous) == blocked) return true
    val wanted = if (blocked) previous + packageName else previous - packageName
    // Android drops hidden packages from the whole list, even when trying to roll back a failed write.
    if (wanted.any(hidden)) return false
    val refused = write(wanted.toList())
    val actual = read().toSet()
    if (actual == wanted && refused.isEmpty()) return true
    if (actual != previous) write(previous.toList())
    return false
}

/**
 * Sets the always-on VPN through [apply], which returns false when Android refuses the app. Android 9 turns the
 * [previous] VPN off before it refuses a new one, so a refusal puts the previous app and lockdown back.
 */
internal fun replaceAlwaysOnVpn(
    previous: String?,
    previousLockdown: Boolean,
    current: () -> String?,
    apply: (packageName: String?, lockdown: Boolean) -> Boolean,
    packageName: String?,
    lockdown: Boolean,
): Boolean {
    if (apply(packageName, lockdown)) return true
    if (current() != previous) apply(previous, previousLockdown)
    return false
}
