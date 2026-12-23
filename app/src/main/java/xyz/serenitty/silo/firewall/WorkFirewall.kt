package xyz.serenitty.silo.firewall

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import xyz.serenitty.silo.R
import xyz.serenitty.silo.receivers.RestartFreezeReceiver
import xyz.serenitty.silo.ui.DummyActivity
import xyz.serenitty.silo.util.Utility
import xyz.serenitty.silo.util.WorkSecurity

/**
 * The firewall's list, kept in Work: the apps without network access. Android forgets the firewall's rules when it
 * restarts, so Silo holds these apps frozen from then on until Personal's Silo has set the rules again ([release]).
 */
object WorkFirewall {
    private const val KEY_PACKAGES = "packages"
    // Apps that nothing may unfreeze before the firewall is on, and the ones among them that Silo froze for it.
    private const val KEY_HELD = "held"
    private const val KEY_FROZEN = "frozen"
    private const val NOTIFICATION_ID = 0x5e571
    private const val PER_USER_RANGE = 100_000

    // Readable before the first unlock.
    private fun prefs(context: Context): SharedPreferences =
        context.createDeviceProtectedStorageContext().getSharedPreferences("firewall", Context.MODE_PRIVATE)

    private fun read(context: Context, key: String): Set<String> = prefs(context).getStringSet(key, null).orEmpty().toSet()

    fun packages(context: Context): Set<String> = read(context, KEY_PACKAGES)

    fun held(context: Context): Set<String> = read(context, KEY_HELD)

    // Null if it isn't installed in this profile. A frozen app counts as installed.
    private fun uid(context: Context, packageName: String): Int? = try {
        context.packageManager.getApplicationInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES)
            .takeIf { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 }?.uid
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    /** The UIDs to block. */
    fun uids(context: Context): IntArray = packages(context).mapNotNull { uid(context, it) }.distinct().toIntArray()

    /**
     * Saved on disk before it returns true. Leaves out parts of Android itself, which share a UID with the system. An
     * app that leaves the list is free again.
     */
    @Synchronized
    fun setPackages(context: Context, packages: Collection<String>): Boolean {
        val allowed = packages.filterTo(HashSet()) { name ->
            uid(context, name).let { it == null || it % PER_USER_RANGE >= Process.FIRST_APPLICATION_UID }
        }
        noRestartSince(context)
        val freed = read(context, KEY_FROZEN) - allowed
        val saved = prefs(context).edit().putStringSet(KEY_PACKAGES, allowed)
            .putStringSet(KEY_HELD, held(context) intersect allowed)
            .putStringSet(KEY_FROZEN, read(context, KEY_FROZEN) intersect allowed).commit()
        if (saved && freed.isNotEmpty()) Utility.unfreeze(context, freed)
        if (held(context).isEmpty()) cancelNotification(context)
        return saved
    }

    /** Freezes a newly installed app until the firewall blocks it. */
    @Synchronized
    fun hold(context: Context, packageName: String) {
        noRestartSince(context)
        // On the list first, so the app is held even if Silo ends here.
        prefs(context).edit().putStringSet(KEY_PACKAGES, packages(context) + packageName)
            .putStringSet(KEY_HELD, held(context) + packageName).commit()
        if (freeze(context, packageName)) {
            prefs(context).edit().putStringSet(KEY_FROZEN, read(context, KEY_FROZEN) + packageName).commit()
        }
    }

    /** After a restart, before the first unlock. */
    @Synchronized
    fun holdAll(context: Context) {
        val packages = packages(context)
        if (packages.isEmpty()) return
        prefs(context).edit().putStringSet(KEY_HELD, packages).commit()
        val frozen = packages.filterTo(HashSet()) { freeze(context, it) }
        // Apps that an earlier restart froze and nobody released are still Silo's to unfreeze.
        prefs(context).edit().putStringSet(KEY_FROZEN, (read(context, KEY_FROZEN) intersect packages) + frozen).commit()
        val shown = read(context, KEY_FROZEN)
        if (shown.isEmpty() || !Utility.canNotify(context, Utility.IMPORTANT_CHANNEL)) return
        val text = context.getString(R.string.firewall_restart_text, Utility.labels(context, shown).joinToString())
        val turnOn = PendingIntent.getActivity(context, 0, Intent(context, DummyActivity.TurnOnFirewallActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        context.getSystemService(NotificationManager::class.java)!!.notify(NOTIFICATION_ID,
            Utility.buildNotification(context, context.getString(R.string.firewall_restart_title), text,
                R.drawable.ic_notification_white_24dp, important = true)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setContentIntent(turnOn)
                .addAction(0, context.getString(R.string.firewall_turn_on), turnOn)
                .build())
    }

    /** The firewall blocks [uids] now. Unfreezes the apps that waited for it; false if Android refused one. */
    @Synchronized
    fun release(context: Context, uids: IntArray): Boolean {
        val ready = held(context).filterTo(HashSet()) { uid(context, it).let { uid -> uid == null || uid in uids } }
        val frozen = read(context, KEY_FROZEN) intersect ready
        val saved = prefs(context).edit().putStringSet(KEY_HELD, held(context) - ready)
            .putStringSet(KEY_FROZEN, read(context, KEY_FROZEN) - ready).commit()
        if (held(context).isEmpty()) cancelNotification(context)
        val installed = frozen.filter { uid(context, it) != null }
        return saved && (installed.isEmpty() || Utility.unfreeze(context, installed).isEmpty())
    }

    // Turning Work off and on looks like a restart to the receiver unless it knows this one.
    private fun noRestartSince(context: Context) =
        RestartFreezeReceiver.setPackages(context, RestartFreezeReceiver.packages(context))

    // False if it was frozen already, or Android or the always-on VPN refused.
    private fun freeze(context: Context, packageName: String): Boolean = try {
        WorkSecurity.hideUnlessAlwaysOnVpn(context, packageName) == true
    } catch (e: RuntimeException) {
        Log.w("WorkFirewall", "Could not freeze an app for the firewall", e)
        false
    }

    private fun cancelNotification(context: Context) =
        context.getSystemService(NotificationManager::class.java)!!.cancel(NOTIFICATION_ID)
}
