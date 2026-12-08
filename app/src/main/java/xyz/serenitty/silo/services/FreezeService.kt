package xyz.serenitty.silo.services

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageStats
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Icon
import android.os.IBinder
import xyz.serenitty.silo.R
import xyz.serenitty.silo.ui.DummyActivity
import xyz.serenitty.silo.util.SettingsManager
import xyz.serenitty.silo.util.Utility
import xyz.serenitty.silo.util.WorkSecurity

// This service simply registers a screen-off listener that will be called
// when the user locks the screen. When this happens, this service
// will freeze all the apps that the user launched through Unfreeze & Launch
// during the last session.
class FreezeService : Service() {
    // The actual receiver of the screen-off event
    private val lockReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Save usage statistics right now!
            // We need to use the statics at this moment
            // for "skipping foreground apps"
            // No app is foreground after the screen is locked.
            screenLockTime = System.currentTimeMillis()
            usageStats = emptyMap()
            if (SettingsManager.getInstance().skipForegroundEnabled &&
                Utility.checkUsageStatsPermission(this@FreezeService)) {
                val usm = getSystemService(UsageStatsManager::class.java)!!
                usageStats = usm.queryAndAggregateUsageStats(screenLockTime - APP_INACTIVE_TIMEOUT, screenLockTime)
            }

            // Delay the work so that it can be canceled if the screen
            // gets unlocked before the delay passes
            alarmManager.set(AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + SettingsManager.getInstance().autoFreezeDelay.toLong() * 1000,
                null, freezeWork, null)
            if (!unlockReceiverRegistered) {
                registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_SCREEN_ON))
                unlockReceiverRegistered = true
            }
        }
    }

    // The receiver of the screen-on event
    // Cancels the freeze job if the designated delay has not passed
    private val unlockReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            alarmManager.cancel(freezeWork)
        }
    }

    // Usage statistics when the screen was locked
    // We keep it here since we need the data AT THE MOMENT when screen gets locked
    // If we don't have the permission to use UsageStats
    // or "do not freeze foreground apps" is not enabled,
    // then we won't need any usage stats, so we just keep
    // it empty in those cases
    private var usageStats: Map<String, UsageStats> = emptyMap()
    private var screenLockTime = -1L
    private var unlockReceiverRegistered = false

    // Delayed work
    private lateinit var alarmManager: AlarmManager

    private val freezeWork: AlarmManager.OnAlarmListener = AlarmManager.OnAlarmListener {
        synchronized(appsToFreeze) {
            // Cancel the unlock receiver first - the delay has passed if this work is executed
            unregisterUnlockReceiver()

            if (appsToFreeze.isNotEmpty()) {
                for (app in appsToFreeze) {
                    val stats = usageStats[app]
                    // Don't freeze foreground apps if requested
                    val isForeground = stats != null && screenLockTime - stats.lastTimeUsed <= APP_INACTIVE_TIMEOUT
                            && stats.totalTimeInForeground >= APP_INACTIVE_TIMEOUT
                    if (!isForeground) WorkSecurity.hideUnlessAlwaysOnVpn(this, app)
                }
                appsToFreeze.clear()
            }
            stopSelf()
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (!Utility.isWorkProfileOwner(this)) {
            stopSelf()
            return
        }
        alarmManager = getSystemService(AlarmManager::class.java)!!
        // This is the only thing that we do
        registerReceiver(lockReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
        // Use foreground notification to keep this service alive until screen is locked
        setForeground()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!::alarmManager.isInitialized) return
        unregisterReceiver(lockReceiver)
        alarmManager.cancel(freezeWork)
        unregisterUnlockReceiver()
    }

    private fun unregisterUnlockReceiver() {
        if (!unlockReceiverRegistered) return
        unregisterReceiver(unlockReceiver)
        unlockReceiverRegistered = false
    }

    override fun onBind(intent: Intent): IBinder? = null

    private fun setForeground() {
        val notification = Utility.buildNotification(this,
            getString(R.string.service_auto_freeze_title),
            getString(R.string.service_auto_freeze_title),
            getString(R.string.service_auto_freeze_desc),
            R.drawable.ic_lock_open_white_24dp)

        // The private relay asks the parent for the current configured freeze list on tap.
        val intentFreeze = Intent(this, DummyActivity.FreezeAllNotificationActivity::class.java)
        notification.actions = arrayOf(
            Notification.Action.Builder(null as Icon?, getString(R.string.service_auto_freeze_now),
                PendingIntent.getActivity(this, 0, intentFreeze, PendingIntent.FLAG_IMMUTABLE)).build())

        // Show the notification and begin foreground operation
        startForeground(NOTIFICATION_ID, notification)
    }

    companion object {
        // DummyActivity adds apps here; the service runs in the same process, so a static list suffices.
        private val appsToFreeze = mutableListOf<String>()

        @JvmStatic
        fun registerAppToFreeze(app: String) {
            synchronized(appsToFreeze) {
                if (app !in appsToFreeze) appsToFreeze += app
            }
        }

        @JvmStatic
        fun clearAppsToFreeze() {
            synchronized(appsToFreeze) { appsToFreeze.clear() }
        }

        @JvmStatic
        fun hasPendingAppToFreeze(): Boolean = synchronized(appsToFreeze) { appsToFreeze.isNotEmpty() }

        // An app being inactive for this amount of time will be frozen
        private const val APP_INACTIVE_TIMEOUT = 1000L

        private const val NOTIFICATION_ID = 0xe49c0
    }
}
