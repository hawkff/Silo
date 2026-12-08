package xyz.serenitty.silo.receivers

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import xyz.serenitty.silo.R
import xyz.serenitty.silo.ui.FinalizeActivity
import xyz.serenitty.silo.util.AuthenticationUtility
import xyz.serenitty.silo.util.Utility

class ShelterDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        super.onProfileProvisioningComplete(context, intent)
        if (ACTION_PROFILE_PROVISIONING_COMPLETE != intent.action
            || !AuthenticationUtility.acceptWorkProfileProvisioningKey(context, intent)) return

        // Oreo and later finalize in a protected activity, which fails if it runs before
        // this broadcast seeds the key. Finalizing again here is idempotent.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                FinalizeActivity.finalizeWorkProfile(context, intent)
            } catch (e: RuntimeException) {
                Log.e("ShelterDeviceAdmin", "Work profile finalization failed", e)
            }
            return
        }
        val i = Intent(context, FinalizeActivity::class.java)
        i.action = FinalizeActivity.ACTION_RESUME_PROFILE_PROVISIONING
        i.flags = Intent.FLAG_ACTIVITY_NEW_TASK
        // Delegate starting activity to notification to work around background limitations
        // And also maybe this will fix bugs on stupid custom OSes like MIUI / EMUI
        val notification = Utility.buildNotification(context, true,
            "shelter-finish-provision",
            context.getString(R.string.finish_provision_title),
            context.getString(R.string.finish_provision_desc),
            R.drawable.ic_notification_white_24dp)
        notification.contentIntent = PendingIntent.getActivity(context, 0, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        // FinalizeActivity dismisses it only after the completion launch is accepted.
        context.getSystemService(NotificationManager::class.java)!!.notify(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val NOTIFICATION_ID = 114514

        @JvmStatic
        fun cancelProvisioningNotification(context: Context) {
            context.getSystemService(NotificationManager::class.java)!!.cancel(NOTIFICATION_ID)
        }
    }
}
