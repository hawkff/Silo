package xyz.serenitty.silo.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import xyz.serenitty.silo.ui.LauncherIcon
import xyz.serenitty.silo.util.Utility

/**
 * After an update, hides launcher aliases that an older build left enabled in the work profile, and restores a
 * launcher entry in the personal profile if the update removed the chosen one. In Work, replaces the older build's
 * cross-profile routes.
 */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (Utility.isProfileOwner(context)) LauncherIcon.disableAll(context) else LauncherIcon.ensureLauncherEntry(context)
        Utility.reconcileWorkPoliciesAfterUpdate(context)
    }
}
