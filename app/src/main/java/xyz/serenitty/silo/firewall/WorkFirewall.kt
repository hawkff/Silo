package xyz.serenitty.silo.firewall

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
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
    // The UIDs that the firewall blocks.
    private const val KEY_BLOCKED = "blocked_uids"
    private const val NOTIFICATION_ID = 0x5e571
    private const val PER_USER_RANGE = 100_000

    // Readable before the first unlock.
    // The receiver after a restart has a process of its own, so the others have to notice what it wrote.
    @Suppress("DEPRECATION")
    private fun prefs(context: Context): SharedPreferences =
        context.createDeviceProtectedStorageContext().getSharedPreferences("firewall", Context.MODE_MULTI_PROCESS)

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

    /** The UIDs of [packageNames] that are installed. */
    fun uids(context: Context, packageNames: Collection<String>): IntArray =
        packageNames.mapNotNull { uid(context, it) }.distinct().toIntArray()

    // Work's always-on VPN carries the other apps' traffic.
    private fun staysOnline(context: Context, packageName: String) = isPartOfAndroid(context, packageName) || try {
        WorkSecurity.alwaysOnVpnPackage(context) == packageName
    } catch (e: SecurityException) {
        false // Not the work profile's owner.
    }

    /** Whether [packageName] shares its UID with the system, which has to stay online. Also for one not enabled in Work yet. */
    fun isPartOfAndroid(context: Context, packageName: String): Boolean = try {
        context.packageManager.getApplicationInfo(packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES).uid % PER_USER_RANGE <
            Process.FIRST_APPLICATION_UID
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /** Saved on disk before it returns true. Leaves out what has to stay online. An app that leaves the list is free again. */
    @Synchronized
    fun change(context: Context, added: Collection<String>, removed: Collection<String>): Boolean {
        val allowed = (packages(context) + added - removed.toSet()).filterNotTo(HashSet()) { staysOnline(context, it) }
        noRestartSince(context)
        val saved = prefs(context).edit().putStringSet(KEY_PACKAGES, allowed)
            .putStringSet(KEY_HELD, held(context) intersect allowed).commit()
        if (saved) unfreezeReady(context)
        return saved
    }

    /** Freezes a newly installed app until the firewall blocks it. */
    @Synchronized
    fun hold(context: Context, packageName: String) {
        if (staysOnline(context, packageName)) return
        noRestartSince(context)
        // On the list first, so the app is held even if Silo ends here.
        prefs(context).edit().putStringSet(KEY_PACKAGES, packages(context) + packageName)
            .putStringSet(KEY_HELD, held(context) + packageName).commit()
        if (freeze(context, packageName)) {
            prefs(context).edit().putStringSet(KEY_FROZEN, read(context, KEY_FROZEN) + packageName).commit()
        }
    }

    /**
     * Holds a listed app that another installer, such as an app store in Work, installs again: it has a new UID. Works
     * only while Work's Silo runs, since Android starts no app for this broadcast.
     */
    fun watchInstalls(context: Context) {
        if (!Utility.isWorkProfileOwner(context)) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val name = intent.data?.schemeSpecificPart ?: return
                if (name !in packages(context)) return
                val uid = uid(context, name) ?: return
                if (uid.toString() !in read(context, KEY_BLOCKED)) hold(context, name)
            }
        }
        ContextCompat.registerReceiver(context, receiver,
            IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply { addDataScheme("package") }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    /** After a restart, before the first unlock. */
    @Synchronized
    fun holdAll(context: Context) {
        val packages = packages(context)
        if (packages.isEmpty()) return
        prefs(context).edit().putStringSet(KEY_HELD, packages).remove(KEY_BLOCKED).commit()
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

    /** The firewall blocks exactly [uids] now. Unfreezes the apps that waited for it; false if Android refused one. */
    @Synchronized
    fun release(context: Context, uids: IntArray): Boolean {
        val waiting = held(context).filterTo(HashSet()) { uid(context, it).let { uid -> uid != null && uid !in uids } }
        return prefs(context).edit().putStringSet(KEY_HELD, waiting)
            .putStringSet(KEY_BLOCKED, uids.mapTo(HashSet()) { it.toString() }).commit() && unfreezeReady(context)
    }

    // Keeps the ones that Android refuses, for the next time.
    private fun unfreezeReady(context: Context): Boolean {
        val held = held(context)
        if (held.isEmpty()) context.getSystemService(NotificationManager::class.java)!!.cancel(NOTIFICATION_ID)
        val frozen = read(context, KEY_FROZEN)
        val ready = (frozen - held).filter { uid(context, it) != null }
        val refused = if (ready.isEmpty()) emptyList() else Utility.unfreeze(context, ready)
        prefs(context).edit().putStringSet(KEY_FROZEN, (frozen intersect held) + refused).commit()
        return refused.isEmpty()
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
}
