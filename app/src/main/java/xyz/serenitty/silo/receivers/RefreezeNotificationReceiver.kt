package xyz.serenitty.silo.receivers

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import xyz.serenitty.silo.BuildConfig
import xyz.serenitty.silo.R
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.util.Utility
import xyz.serenitty.silo.util.WorkSecurity

class RefreezeNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val data = intent.data
        if (ACTION_FREEZE != intent.action || data == null || "package" != data.scheme) return
        val packageName = data.schemeSpecificPart
        if (packageName.isNullOrEmpty()) return
        freezeIfAuthorized(context, packageName, intent.getLongExtra(EXTRA_FIRST_INSTALL_TIME, -1))
    }

    // Every entry point holds the companion's monitor, like the former static synchronized methods.
    companion object {
        private const val TAG = "RefreezeNotification"
        private const val ACTION_FREEZE = BuildConfig.APPLICATION_ID + ".action.REFREEZE_APP"
        private const val EXTRA_FIRST_INSTALL_TIME = "firstInstallTime"
        private const val CHANNEL_ID = "app_refreeze"
        private const val NOTIFICATION_ID = 0
        private const val ACTION_FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT

        @JvmStatic
        fun getSetting(context: Context, packageName: String?): Int = synchronized(this) {
            val app = getConfigurableApp(context, packageName)
                ?: return@synchronized IShelterService.REFREEZE_NOTIFICATION_UNAVAILABLE
            val selected = isEnabled(context, app)
            if (!canNotify(context.getSystemService(NotificationManager::class.java))) {
                return@synchronized if (selected) IShelterService.REFREEZE_NOTIFICATION_PAUSED
                else IShelterService.REFREEZE_NOTIFICATION_BLOCKED
            }
            if (selected) IShelterService.REFREEZE_NOTIFICATION_ENABLED else IShelterService.REFREEZE_NOTIFICATION_DISABLED
        }

        @JvmStatic
        fun setEnabled(context: Context, packageName: String?, enabled: Boolean): Boolean = synchronized(this) {
            val app = getConfigurableApp(context, packageName) ?: return@synchronized false
            val name = app.packageName
            val settings = settings(context).edit()
            if (enabled) {
                if (!canNotify(context.getSystemService(NotificationManager::class.java))) return@synchronized false
                settings.putLong(name, app.firstInstallTime).apply()
            } else {
                settings.remove(name).apply()
                PendingIntent.getBroadcast(context, 0, actionIntent(context, name),
                    ACTION_FLAGS or PendingIntent.FLAG_NO_CREATE)?.cancel()
                cancel(context, name)
            }
            true
        }

        @JvmStatic
        fun postIfEnabled(context: Context, packageName: String?): Unit = synchronized(this) {
            try {
                if (packageName == null || !settings(context).contains(packageName)) return@synchronized
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) return@synchronized
                val policy = getWorkPolicy(context) ?: return@synchronized
                val app = getEligibleApp(context, policy, packageName, 0)
                if (app == null || !isEnabled(context, app)) return@synchronized

                val notifications = context.getSystemService(NotificationManager::class.java)
                if (notifications == null || !notifications.areNotificationsEnabled()) return@synchronized
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && notifications.getNotificationChannel(CHANNEL_ID) == null) {
                    notifications.createNotificationChannel(NotificationChannel(CHANNEL_ID,
                        context.getString(R.string.refreeze_notification_channel), NotificationManager.IMPORTANCE_LOW))
                }
                if (!canNotify(notifications)) return@synchronized

                val label = app.applicationInfo!!.loadLabel(context.packageManager)
                val body = context.getString(R.string.refreeze_notification_body)
                val action = createAction(context, packageName, app.firstInstallTime)
                notifications.notify(notificationTag(packageName), NOTIFICATION_ID,
                    NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_notification_white_24dp)
                        .setContentTitle(context.getString(R.string.refreeze_notification_title, label))
                        .setContentText(body)
                        .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                        .setPriority(NotificationCompat.PRIORITY_LOW)
                        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                        .setOnlyAlertOnce(true)
                        .addAction(0, context.getString(R.string.refreeze_notification_action), action)
                        .build())
            } catch (e: RuntimeException) {
                // Posting is optional, including if Android revokes notification permission during this call.
                Log.w(TAG, "Could not post freeze notification", e)
            }
        }

        private fun freezeIfAuthorized(context: Context, packageName: String, firstInstallTime: Long): Unit =
            synchronized(this) {
                var policy: DevicePolicyManager? = null
                try {
                    policy = getWorkPolicy(context) ?: return@synchronized
                    val notifications = context.getSystemService(NotificationManager::class.java)
                    if (notifications == null || !canNotify(notifications)) return@synchronized

                    val app = getEligibleApp(context, policy, packageName, 0)
                    if (app == null || app.firstInstallTime != firstInstallTime || !isEnabled(context, app)
                        || context.packageManager.getLaunchIntentForPackage(packageName) == null) return@synchronized
                    val admin = ComponentName(context, ShelterDeviceAdminReceiver::class.java)
                    if (!policy.isApplicationHidden(admin, packageName)) {
                        WorkSecurity.hideUnlessAlwaysOnVpn(context, packageName)
                    }
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Could not freeze work app", e)
                } finally {
                    if (policy != null) cancel(context, packageName)
                }
            }

        private fun getWorkPolicy(context: Context): DevicePolicyManager? =
            if (Utility.isWorkProfileOwner(context)) context.getSystemService(DevicePolicyManager::class.java) else null

        private fun getConfigurableApp(context: Context, packageName: String?): PackageInfo? {
            val policy = getWorkPolicy(context) ?: return null
            // Hidden work apps still need a way to opt in before their next launch.
            val flags = PackageManager.MATCH_UNINSTALLED_PACKAGES
            val app = getEligibleApp(context, policy, packageName, flags) ?: return null
            val packages = context.packageManager
            val launch = Intent(Intent.ACTION_MAIN).setPackage(packageName).addCategory(Intent.CATEGORY_LAUNCHER)
            if (packages.queryIntentActivities(launch, flags).isNotEmpty()) return app
            launch.removeCategory(Intent.CATEGORY_LAUNCHER)
            launch.addCategory(Intent.CATEGORY_INFO)
            return if (packages.queryIntentActivities(launch, flags).isEmpty()) null else app
        }

        private fun getEligibleApp(
            context: Context, policy: DevicePolicyManager, packageName: String?, flags: Int,
        ): PackageInfo? {
            if (packageName.isNullOrEmpty() || packageName == context.packageName) return null
            return try {
                val app = context.packageManager.getPackageInfo(packageName, flags)
                val info = app.applicationInfo
                if (info == null || !info.enabled || (info.flags and ApplicationInfo.FLAG_INSTALLED) == 0
                    || (info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) {
                    return null
                }
                if (policy.activeAdmins?.any { it.packageName == packageName } == true) return null
                app
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
        }

        private fun settings(context: Context): SharedPreferences =
            context.getSharedPreferences("refreeze_notifications", Context.MODE_PRIVATE)

        private fun isEnabled(context: Context, app: PackageInfo): Boolean =
            settings(context).getLong(app.packageName, -1) == app.firstInstallTime

        private fun canNotify(notifications: NotificationManager?): Boolean {
            if (notifications == null || !notifications.areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
            val channel = notifications.getNotificationChannel(CHANNEL_ID)
            // The channel is created when the first reminder is posted.
            return channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
        }

        internal fun createAction(context: Context, packageName: String, firstInstallTime: Long): PendingIntent {
            val intent = actionIntent(context, packageName).putExtra(EXTRA_FIRST_INSTALL_TIME, firstInstallTime)
            return PendingIntent.getBroadcast(context, 0, intent, ACTION_FLAGS or PendingIntent.FLAG_CANCEL_CURRENT)
        }

        internal fun actionIntent(context: Context, packageName: String): Intent =
            Intent(context, RefreezeNotificationReceiver::class.java).setAction(ACTION_FREEZE)
                .setData(Uri.fromParts("package", packageName, null))

        internal fun notificationTag(packageName: String): String = "$CHANNEL_ID:$packageName"

        private fun cancel(context: Context, packageName: String) {
            try {
                context.getSystemService(NotificationManager::class.java)?.cancel(notificationTag(packageName), NOTIFICATION_ID)
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not clear freeze notification", e)
            }
        }
    }
}
