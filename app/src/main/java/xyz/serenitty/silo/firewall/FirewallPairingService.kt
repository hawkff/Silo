package xyz.serenitty.silo.firewall

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import xyz.serenitty.silo.R
import xyz.serenitty.silo.ui.MainActivity
import xyz.serenitty.silo.util.Utility
import kotlin.concurrent.thread

/**
 * Takes the pairing code from a notification: Android's code dialog closes when the user leaves it for another app, but
 * not for the notification shade. A service, because pairing can take longer than Android lets a receiver run.
 */
class FirewallPairingService : Service() {
    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.let(RemoteInput::getResultsFromIntent)?.getCharSequence(KEY_CODE)?.filter { it.isDigit() }?.toString()
        if (code == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        show(this, getString(R.string.firewall_pairing), withInput = false)
        thread {
            val result = Firewall.pair(this, code)
            if (result == Firewall.Result.DONE) show(this, getString(R.string.firewall_paired), withInput = false)
            else show(this, getString(result.message), withInput = true)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    companion object {
        private const val KEY_CODE = "code"
        private const val NOTIFICATION_ID = 0x5e572

        fun ask(context: Context) = show(context, context.getString(R.string.firewall_pair_steps), withInput = true)

        private fun show(context: Context, text: String, withInput: Boolean) {
            val open = PendingIntent.getActivity(context, 0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
            val notification = Utility.buildNotification(context,
                context.getString(if (withInput) R.string.firewall_enter_pairing_code else R.string.firewall), text,
                R.drawable.ic_notification_white_24dp, important = true)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setOnlyAlertOnce(true)
                .setAutoCancel(!withInput)
            if (!withInput) notification.setContentIntent(open)
            if (withInput) notification.addAction(NotificationCompat.Action.Builder(0, context.getString(R.string.firewall_enter_code),
                // Android adds the code to the intent.
                PendingIntent.getService(context, 0, Intent(context, FirewallPairingService::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0))
                .addRemoteInput(RemoteInput.Builder(KEY_CODE).setLabel(context.getString(R.string.firewall_enter_code)).build())
                .build())
            context.getSystemService(NotificationManager::class.java)!!.notify(NOTIFICATION_ID, notification.build())
        }
    }
}
