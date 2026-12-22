package xyz.serenitty.silo.receivers

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import xyz.serenitty.silo.BuildConfig
import xyz.serenitty.silo.R
import xyz.serenitty.silo.util.Utility
import xyz.serenitty.silo.util.WorkSecurity

/**
 * Freezes the chosen work apps each time the device restarts, for users whose firewall loses its rules then. Android
 * sends LOCKED_BOOT_COMPLETED before the first unlock, when only apps built for it can run. This receiver has its own
 * process, because the rest of Silo reads storage that is still locked.
 */
class RestartFreezeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!Utility.isWorkProfileOwner(context)) return
        when (intent.action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> freeze(context)
            ACTION_UNFREEZE -> unfreeze(context)
        }
    }

    private fun freeze(context: Context) {
        val prefs = prefs(context)
        val boot = bootCount(context)
        // Android sends the broadcast each time Work is turned on, too. No restart happened then.
        if (boot == prefs.getInt(KEY_BOOT, -1)) return
        val packages = context.packageManager
        val frozen = packages(context).filter { hide(context, it) }.map {
            try {
                packages.getApplicationLabel(packages.getApplicationInfo(it, PackageManager.MATCH_UNINSTALLED_PACKAGES))
            } catch (e: PackageManager.NameNotFoundException) {
                it
            }
        }
        prefs.edit().putInt(KEY_BOOT, boot).commit()
        if (frozen.isEmpty() || !Utility.canNotify(context, Utility.IMPORTANT_CHANNEL)) return
        val text = context.getString(R.string.restart_freeze_text, frozen.joinToString())
        val unfreeze = PendingIntent.getBroadcast(context, 0,
            Intent(context, RestartFreezeReceiver::class.java).setAction(ACTION_UNFREEZE), PendingIntent.FLAG_IMMUTABLE)
        context.getSystemService(NotificationManager::class.java)!!.notify(NOTIFICATION_ID, Utility.buildNotification(context,
            context.getString(R.string.restart_freeze_title), text, R.drawable.ic_notification_white_24dp, important = true)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .addAction(NotificationCompat.Action.Builder(0, context.getString(R.string.unfreeze_app), unfreeze)
                .setAuthenticationRequired(true).build())
            .build())
    }

    // False for an app that isn't in Work or that Silo never freezes, the always-on VPN.
    private fun hide(context: Context, packageName: String): Boolean = try {
        WorkSecurity.hideUnlessAlwaysOnVpn(context, packageName) == true
    } catch (e: RuntimeException) {
        Log.w("RestartFreeze", "Could not freeze an app after a restart", e)
        false
    }

    private fun unfreeze(context: Context) {
        Utility.unfreeze(context, packages(context))
        context.getSystemService(NotificationManager::class.java)!!.cancel(NOTIFICATION_ID)
    }

    companion object {
        /** The android:process of this receiver. */
        const val PROCESS = ":restart"
        private const val ACTION_UNFREEZE = BuildConfig.APPLICATION_ID + ".action.UNFREEZE_AFTER_RESTART"
        private const val KEY_PACKAGES = "packages"
        private const val KEY_BOOT = "boot_count"
        private const val NOTIFICATION_ID = 0x5e570

        // Readable before the first unlock.
        private fun prefs(context: Context): SharedPreferences =
            context.createDeviceProtectedStorageContext().getSharedPreferences("restart_freeze", Context.MODE_PRIVATE)

        private fun bootCount(context: Context) = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

        fun packages(context: Context): Set<String> = prefs(context).getStringSet(KEY_PACKAGES, null).orEmpty()

        /** Saved on disk before it returns true. Marking an app doesn't freeze it until the next restart. */
        fun setPackages(context: Context, packages: Collection<String>): Boolean =
            prefs(context).edit().putStringSet(KEY_PACKAGES, packages.toSet()).putInt(KEY_BOOT, bootCount(context)).commit()
    }
}
