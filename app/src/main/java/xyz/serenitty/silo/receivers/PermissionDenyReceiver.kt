package xyz.serenitty.silo.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import xyz.serenitty.silo.services.PermissionWatcher

/** The Deny action of a permission watcher notification. Not exported: only Silo's own notification sends it. */
class PermissionDenyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val data = intent.data
        if (intent.action != PermissionWatcher.ACTION_DENY || data == null || data.scheme != "package") return
        val packageName = data.schemeSpecificPart
        val permission = data.fragment
        if (packageName.isNullOrEmpty() || permission.isNullOrEmpty()) return
        // Package and policy calls stay off the broadcast thread.
        val pending = goAsync()
        PermissionWatcher.denyInBackground(context, packageName, permission,
            intent.getLongExtra(PermissionWatcher.EXTRA_GENERATION, 0),
            intent.getLongExtra(PermissionWatcher.EXTRA_FIRST_INSTALL_TIME, -1)) { pending.finish() }
    }
}
