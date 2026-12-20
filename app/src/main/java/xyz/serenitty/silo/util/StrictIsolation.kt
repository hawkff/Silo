package xyz.serenitty.silo.util

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import android.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import xyz.serenitty.silo.receivers.ShelterDeviceAdminReceiver
import xyz.serenitty.silo.services.IShelterService
import java.security.MessageDigest

/** Work keeps its sharing preferences unchanged and suppresses their routes until an explicit restore. */
internal object StrictIsolation {
    private val storage get() = LocalStorageManager.getInstance()
    val active get() = storage.isolationSnapshot != null

    fun controls(restriction: Int) = restriction == IShelterService.WORK_SECURITY_SCREEN_CAPTURE ||
        restriction == IShelterService.WORK_SECURITY_CROSS_PROFILE_COPY

    @Serializable
    private data class Policy(
        val screenshotsBlocked: Boolean,
        val copyBlocked: Boolean,
        val sharingIntoWorkBlocked: Boolean,
        val permissionPolicy: Int,
        val widgets: Set<String>,
        val connected: Set<String>,
        val calendar: Set<String>,
    )

    @Serializable
    private data class Snapshot(val policy: Policy, val signers: Map<String, String>)

    private val strict = Policy(true, true, Build.VERSION.SDK_INT >= Build.VERSION_CODES.P,
        DevicePolicyManager.PERMISSION_POLICY_AUTO_DENY, emptySet(), emptySet(), emptySet())

    fun state(context: Context): Int = synchronized(Utility.policyLock) {
        if (!active) return@synchronized IShelterService.ISOLATION_OFF
        val confirmed = try {
            Work(context).confirmed(strict, true)
        } catch (_: RuntimeException) {
            false
        }
        if (confirmed) IShelterService.ISOLATION_ON else IShelterService.ISOLATION_INCOMPLETE
    }

    fun change(context: Context, enabled: Boolean): Boolean = synchronized(Utility.policyLock) {
        val work = Work(context)
        val saved = storage.isolationSnapshot
        if (enabled) {
            // Commit before touching Android. A retry or process restart must not replace the original settings.
            if (saved == null) storage.isolationSnapshot = Json.encodeToString(work.snapshot())
            work.apply(strict, true)
        } else {
            if (saved == null) return@synchronized true
            val previous = work.restorePolicy(Json.decodeFromString<Snapshot>(saved))
            try {
                if (work.apply(previous, false)) {
                    storage.isolationSnapshot = null
                    return@synchronized true
                }
            } catch (_: RuntimeException) {
                // Keep the snapshot and close any routes opened by a partial restore.
            }
            work.apply(strict, true)
            false
        }
    }

    @Suppress("DEPRECATION") // These getters and setters also cover Android 7 through 13.
    private class Work(private val context: Context) {
        private val manager = context.getSystemService(DevicePolicyManager::class.java)!!
        private val admin = ComponentName(context, ShelterDeviceAdminReceiver::class.java)

        private fun current(): Policy {
            // Only undo restrictions Silo owns, not ones imposed by another administrator.
            val restrictions = manager.getUserRestrictions(admin)
            return Policy(
                manager.getScreenCaptureDisabled(admin),
                restrictions.getBoolean(UserManager.DISALLOW_CROSS_PROFILE_COPY_PASTE),
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    restrictions.getBoolean(UserManager.DISALLOW_SHARE_INTO_MANAGED_PROFILE),
                manager.getPermissionPolicy(admin),
                manager.getCrossProfileWidgetProviders(admin).toSet(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) manager.getCrossProfilePackages(admin) else emptySet(),
                // Null grants every app access. Only the owner can explicitly revoke that policy.
                checkNotNull(WorkSecurity.calendarPackages(context)) { "Unrestricted work calendar" }.toSet(),
            )
        }

        fun snapshot(): Snapshot {
            val policy = current()
            val names = policy.widgets + policy.connected + policy.calendar
            return Snapshot(policy, names.mapNotNull { name -> signer(name)?.let { name to it } }.toMap())
        }

        // The same package name can belong to a different app after an uninstall. Calendar apps may be Personal-only.
        private fun signer(name: String): String? = try {
            val info = context.packageManager.getPackageInfo(name,
                PackageManager.GET_SIGNATURES or PackageManager.MATCH_UNINSTALLED_PACKAGES)
            info.signatures?.takeIf { it.isNotEmpty() }?.map {
                Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(it.toByteArray()), Base64.NO_WRAP)
            }?.sorted()?.joinToString(",")
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }

        fun restorePolicy(saved: Snapshot): Policy {
            val known = saved.signers.filter { (name, signature) -> signer(name) == signature }.keys
            val policy = saved.policy
            return policy.copy(widgets = policy.widgets intersect known, connected = policy.connected intersect known,
                calendar = policy.calendar intersect known)
        }

        private fun restrict(key: String, blocked: Boolean) {
            if (blocked) manager.addUserRestriction(admin, key) else manager.clearUserRestriction(admin, key)
        }

        fun apply(policy: Policy, isolated: Boolean): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                restrict(UserManager.DISALLOW_SHARE_INTO_MANAGED_PROFILE, policy.sharingIntoWorkBlocked)
            }
            Utility.applyIsolationRoutes(context, isolated)
            manager.setScreenCaptureDisabled(admin, policy.screenshotsBlocked)
            restrict(UserManager.DISALLOW_CROSS_PROFILE_COPY_PASTE, policy.copyBlocked)
            manager.setPermissionPolicy(admin, policy.permissionPolicy)
            val widgets = manager.getCrossProfileWidgetProviders(admin).toSet()
            for (name in widgets - policy.widgets) manager.removeCrossProfileWidgetProvider(admin, name)
            for (name in policy.widgets - widgets) manager.addCrossProfileWidgetProvider(admin, name)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) manager.setCrossProfilePackages(admin, policy.connected)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) manager.setCrossProfileCalendarPackages(admin, policy.calendar)
            return confirmed(policy, isolated)
        }

        fun confirmed(policy: Policy, isolated: Boolean): Boolean = current() == policy &&
            manager.getCrossProfileContactsSearchDisabled(admin) ==
                (isolated || storage.getBoolean(LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING)) &&
            (!isolated || !Utility.isLinkActivityEnabled(context))
    }
}
