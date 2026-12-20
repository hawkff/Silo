package xyz.serenitty.silo.services

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import xyz.serenitty.silo.BuildConfig
import xyz.serenitty.silo.R
import xyz.serenitty.silo.receivers.PermissionDenyReceiver
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.Utility
import xyz.serenitty.silo.util.WorkSecurity
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Opt-in, in the work profile: notifies when a work app gains a runtime permission. It compares the granted runtime
 * permissions of every work app with a saved snapshot when an app is installed or updated while Silo's work process
 * runs, when that process starts, and from a periodic job. This includes services without a launcher entry.
 */
object PermissionWatcher {
    private const val TAG = "PermissionWatcher"
    private const val CHANNEL_ID = "permission_watcher"
    private const val JOB_ID = 0x5113
    private const val ALL_PACKAGES_SNAPSHOT = "all_packages"
    private val JOB_PERIOD_MS = TimeUnit.MINUTES.toMillis(15)
    internal const val ACTION_DENY = BuildConfig.APPLICATION_ID + ".action.DENY_PERMISSION"
    internal const val EXTRA_GENERATION = "generation"
    internal const val EXTRA_FIRST_INSTALL_TIME = "firstInstallTime"
    private val random = SecureRandom()
    private val worker = Executors.newSingleThreadExecutor()
    private var packageReceiver: BroadcastReceiver? = null
    // A failed commit still changed SharedPreferences in memory. Retry even if the next comparison is equal.
    private var snapshotWritePending = false

    // Not under the lock, so a reader never waits behind a comparison.
    fun state(context: Context): Int =
        when {
            !isEnabled() -> IShelterService.PERMISSION_WATCHER_OFF
            canNotify(context) -> IShelterService.PERMISSION_WATCHER_ON
            else -> IShelterService.PERMISSION_WATCHER_PAUSED
        }

    fun setEnabled(context: Context, enabled: Boolean): Boolean = synchronized(this) {
        val app = context.applicationContext
        if (enabled) {
            createChannel(app)
            if (!canNotify(app)) return@synchronized false
            // What apps hold now is the baseline; only later grants are reported.
            snapshotWritePending = !saveSnapshot(app, currentGrants(app))
            if (snapshotWritePending) return@synchronized false
        }
        // A new generation for each opt-in, so alerts from an earlier one can no longer deny anything.
        val generation = if (enabled) generateSequence { random.nextLong() }.first { it != 0L } else 0L
        if (!LocalStorageManager.getInstance().saveLong(LocalStorageManager.PREF_PERMISSION_WATCHER_GENERATION, generation)) {
            return@synchronized false
        }
        if (enabled) {
            if (!schedule(app)) {
                // Without its periodic check the watcher would miss grants; leave it off.
                LocalStorageManager.getInstance().saveLong(LocalStorageManager.PREF_PERMISSION_WATCHER_GENERATION, 0)
                snapshot(app).edit { clear() }
                return@synchronized false
            }
            watchPackages(app)
        } else {
            // Only once it is off, so a failed save cannot leave the watcher on with an empty snapshot.
            snapshot(app).edit { clear() }
            app.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
            packageReceiver?.let(app::unregisterReceiver)
            packageReceiver = null
            cancelAlerts(app)
        }
        true
    }

    private fun cancelAlerts(context: Context) {
        try {
            val notifications = context.getSystemService(NotificationManager::class.java) ?: return
            for (alert in notifications.activeNotifications) {
                if (alert.tag?.startsWith("$CHANNEL_ID:") == true) notifications.cancel(alert.tag, alert.id)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not clear permission notifications", e)
        }
    }

    /** When Silo's work process starts: compare now and keep watching. */
    fun onProcessStart(context: Context) {
        if (!isEnabled() || !Utility.isWorkProfileOwner(context)) return
        synchronized(this) {
            schedule(context.applicationContext)
            watchPackages(context.applicationContext)
        }
        checkInBackground(context)
    }

    fun checkInBackground(context: Context, done: () -> Unit = {}) {
        val app = context.applicationContext
        worker.execute {
            try {
                compare(app)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not compare work app permissions", e)
            } finally {
                done()
            }
        }
    }

    private fun compare(context: Context): Unit = synchronized(this) {
        if (!isEnabled() || !Utility.isWorkProfileOwner(context)) return@synchronized
        val previous = snapshot(context).all.mapValues { (_, value) -> (value as? Set<*>)?.filterIsInstance<String>()?.toSet().orEmpty() }
        val expanded = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && ALL_PACKAGES_SNAPSHOT !in previous
        val systemApps = if (expanded) HashSet<String>() else null
        val current = currentGrants(context, systemApps)
        val gained = if (systemApps == null) newGrants(previous, current) else {
            // The old manifest queried MAIN, including activities outside the launcher.
            val flags = PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES
            val mainApps = context.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN), flags)
                .mapTo(HashSet()) { it.activityInfo.packageName }
            newGrants(previous, current, migrationBaseline(previous.keys, systemApps, mainApps))
        }
        val undelivered = when {
            gained.isEmpty() -> gained
            !canNotify(context) -> gained
            else -> {
                val notifications = context.getSystemService(NotificationManager::class.java)!!
                gained.filterNot { (install, permission) -> post(context, notifications, install, permission) }
            }
        }
        // A grant that could not be reported stays out of the snapshot, so it is reported once Silo can notify.
        val next = withoutGrants(current, undelivered)
        if (snapshotWritePending || ALL_PACKAGES_SNAPSHOT !in previous || next != previous - ALL_PACKAGES_SNAPSHOT) {
            snapshotWritePending = !saveSnapshot(context, next)
        }
    }

    /** [current] without the listed package and permission pairs. */
    internal fun withoutGrants(current: Map<String, Set<String>>, grants: List<Pair<String, String>>): Map<String, Set<String>> {
        if (grants.isEmpty()) return current
        val removed = grants.groupBy({ it.first }, { it.second })
        return current.mapValues { (packageName, granted) -> granted - removed[packageName].orEmpty().toSet() }
            .filterValues { it.isNotEmpty() }
    }

    // A missing key can also mean the only alert is pending. Skip only untracked, headless system packages once.
    internal fun migrationBaseline(previous: Set<String>, systemApps: Set<String>, mainApps: Set<String>): Set<String> =
        systemApps - mainApps - previous.mapTo(HashSet()) { it.substringBefore('@') }

    /** The permissions in [current] that [previous] did not hold, as snapshot key and permission pairs. */
    internal fun newGrants(
        previous: Map<String, Set<String>>, current: Map<String, Set<String>>, baseline: Set<String> = emptySet(),
    ): List<Pair<String, String>> = current.flatMap { (install, granted) ->
        if (baseline.isNotEmpty() && install.substringBefore('@') in baseline) emptyList()
        else (granted - previous[install].orEmpty()).map { install to it }
    }

    // Snapshot keys name the installation, so a reinstalled app does not inherit its predecessor's grants.
    // Package names can't contain the separator.
    private fun installKey(packageName: String, firstInstallTime: Long) = "$packageName@$firstInstallTime"

    // The granted runtime permissions of every app installed in this profile, frozen apps included, by installation.
    private fun currentGrants(context: Context, systemApps: MutableSet<String>? = null): Map<String, Set<String>> {
        val packages = context.packageManager
        val isDangerous = WorkSecurity.dangerousPermissionCheck(packages)
        val grants = HashMap<String, Set<String>>()
        for (app in packages.getInstalledPackages(PackageManager.GET_PERMISSIONS or PackageManager.MATCH_UNINSTALLED_PACKAGES)) {
            val flags = app.applicationInfo?.flags ?: continue
            if (app.packageName == context.packageName || flags and ApplicationInfo.FLAG_INSTALLED == 0) continue
            val granted = WorkSecurity.runtimePermissions(app, isDangerous).filterValues { it }.keys
            if (granted.isEmpty()) continue
            if (flags and ApplicationInfo.FLAG_SYSTEM != 0) systemApps?.add(app.packageName)
            grants[installKey(app.packageName, app.firstInstallTime)] = granted
        }
        return grants
    }

    private fun snapshot(context: Context): SharedPreferences =
        context.getSharedPreferences("permission_snapshot", Context.MODE_PRIVATE)

    // Committed, so a comparison never runs against a snapshot that is not on disk.
    @SuppressLint("UseKtx")
    private fun saveSnapshot(context: Context, grants: Map<String, Set<String>>): Boolean =
        snapshot(context).edit().clear().putBoolean(ALL_PACKAGES_SNAPSHOT, true).apply {
            for ((install, granted) in grants) putStringSet(install, granted)
        }.commit()

    private fun generation() =
        LocalStorageManager.getInstance().getLong(LocalStorageManager.PREF_PERMISSION_WATCHER_GENERATION, 0)

    private fun isEnabled() = generation() != 0L

    private fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val notifications = context.getSystemService(NotificationManager::class.java) ?: return
        if (notifications.getNotificationChannel(CHANNEL_ID) != null) return
        notifications.createNotificationChannel(NotificationChannel(CHANNEL_ID,
            context.getString(R.string.permission_watcher_channel), NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun canNotify(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (notifications == null || !notifications.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        val channel = notifications.getNotificationChannel(CHANNEL_ID)
        return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    // Whether the notification was posted.
    private fun post(context: Context, notifications: NotificationManager, install: String, permission: String): Boolean {
        val packageName = install.substringBefore('@')
        val packages = context.packageManager
        val app = try {
            packages.getPackageInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
        } catch (e: PackageManager.NameNotFoundException) {
            return true // Removed since the comparison: nothing to report.
        }
        // Replaced since the comparison: the next one reports the new installation.
        if (installKey(packageName, app.firstInstallTime) != install) return true
        val label = app.applicationInfo?.loadLabel(packages) ?: packageName
        val text = context.getString(R.string.permission_watcher_text,
            WorkSecurity.permissionLabel(packages, permission), permission, packageName)
        val deny = PendingIntent.getBroadcast(context, 0,
            denyIntent(context, packageName, permission)
                .putExtra(EXTRA_GENERATION, generation())
                .putExtra(EXTRA_FIRST_INSTALL_TIME, app.firstInstallTime),
            // Not one-shot, so Deny can be tried again after a failure; deny() rejects stale taps.
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return try {
            notifications.notify(notificationTag(packageName, permission), 0,
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_notification_white_24dp)
                    .setContentTitle(context.getString(R.string.permission_watcher_title, label))
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .addAction(0, context.getString(R.string.permission_watcher_deny), deny)
                    .build())
            true
        } catch (e: RuntimeException) {
            // Including if Android revokes the notification permission during this call.
            Log.w(TAG, "Could not post a permission notification", e)
            false
        }
    }

    // The data names the app and permission, so each notification's action is its own PendingIntent.
    internal fun denyIntent(context: Context, packageName: String, permission: String): Intent =
        Intent(context, PermissionDenyReceiver::class.java).setAction(ACTION_DENY)
            .setData(Uri.fromParts("package", packageName, permission))

    private fun notificationTag(packageName: String, permission: String) = "$CHANNEL_ID:$packageName:$permission"

    /**
     * The notification's Deny action: deny the permission through policy, which the app screen in Silo can undo.
     * Only for the opt-in and the installation the alert was about; a stale alert is just cleared.
     */
    internal fun denyInBackground(
        context: Context, packageName: String, permission: String, generation: Long, firstInstallTime: Long,
        done: () -> Unit,
    ) {
        val app = context.applicationContext
        worker.execute {
            try {
                deny(app, packageName, permission, generation, firstInstallTime)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not handle a Deny action", e)
            } finally {
                done()
            }
        }
    }

    // Under the lock, so turning the watcher off waits for a denial already running and stops later ones.
    private fun deny(context: Context, packageName: String, permission: String, generation: Long, firstInstallTime: Long) =
        synchronized(this) { denyLocked(context, packageName, permission, generation, firstInstallTime) }

    private fun denyLocked(context: Context, packageName: String, permission: String, generation: Long, firstInstallTime: Long) {
        val current = try {
            generation != 0L && generation == generation() && Utility.isWorkProfileOwner(context)
                && context.packageManager.getPackageInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
                    .firstInstallTime == firstInstallTime
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
        val denied = current && try {
            WorkSecurity.setAppPermissionGrantState(context, packageName, permission,
                DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not deny a permission", e)
            false
        }
        if (denied || !current) {
            context.getSystemService(NotificationManager::class.java)?.cancel(notificationTag(packageName, permission), 0)
        }
        if (!denied) {
            val message = if (current) R.string.work_security_not_applied else R.string.permission_watcher_stale
            ContextCompat.getMainExecutor(context).execute { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
        }
    }

    // Whether the periodic check is scheduled.
    private fun schedule(context: Context): Boolean {
        val jobs = context.getSystemService(JobScheduler::class.java) ?: return false
        if (jobs.getPendingJob(JOB_ID) != null) return true
        return jobs.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, PermissionWatcherJob::class.java))
            .setPeriodic(JOB_PERIOD_MS)
            .setPersisted(true)
            .build()) == JobScheduler.RESULT_SUCCESS
    }

    private fun watchPackages(context: Context) {
        if (packageReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            // Installs and updates; an update arrives as an add that replaces the app.
            override fun onReceive(context: Context, intent: Intent) = checkInBackground(context)
        }
        val filter = IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        packageReceiver = receiver
    }
}

class PermissionWatcherJob : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        PermissionWatcher.checkInBackground(this) { jobFinished(params, false) }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = false
}
