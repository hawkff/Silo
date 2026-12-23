package xyz.serenitty.silo.firewall

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import xyz.serenitty.silo.BuildConfig
import xyz.serenitty.silo.R
import xyz.serenitty.silo.backup.AutomaticBackups
import xyz.serenitty.silo.services.IAppInstallCallback
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.AppListState
import xyz.serenitty.silo.ui.DummyActivity
import xyz.serenitty.silo.util.AppCopier
import xyz.serenitty.silo.util.LocalStorageManager
import kotlin.concurrent.thread

/**
 * Blocks work apps' network access with Android's own per-app firewall, so the VPN slot stays free. Only the shell user
 * may change it. Silo has no internet permission, so a small helper app reaches the phone's wireless debugging for it.
 * Runs in Personal; [WorkFirewall] keeps the list.
 */
object Firewall {
    const val HELPER = BuildConfig.APPLICATION_ID + ".helper"
    const val HELPER_ASSET = "firewall-helper.apk"
    private val lock = Any()

    /** Raised after each change, so an open screen reads the state again. */
    var changes by mutableIntStateOf(0)
        private set

    /** Android 12 and earlier don't let the shell user set these rules. */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    enum class Result(@StringRes val message: Int) {
        DONE(R.string.firewall_is_on),
        NOT_SET_UP(R.string.firewall_not_set_up),
        WRONG_CODE(R.string.firewall_wrong_code),
        DEBUGGING_OFF(R.string.firewall_needs_wifi),
        PROTECTED(R.string.firewall_protected),
        WORK_UNAVAILABLE(R.string.profile_unavailable),
        FAILED(R.string.firewall_failed),
    }

    /** Not just any app with its name, since the helper gets the pairing code. */
    fun isHelperInstalled(context: Context): Boolean = supported && try {
        context.packageManager.getPackageInfo(HELPER, 0).longVersionCode >= BuildConfig.HELPER_VERSION
            && AppCopier.signed(context, HELPER)
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    fun isSetUp(context: Context): Boolean =
        isHelperInstalled(context) && LocalStorageManager.getInstance().getBoolean(LocalStorageManager.PREF_FIREWALL_PAIRED)

    /** Installs or updates the helper in this profile. Android asks the user. */
    fun installHelper(activity: Activity, callback: IAppInstallCallback) {
        val intent = Intent(activity, DummyActivity::class.java).setAction(DummyActivity.INSTALL_PACKAGE)
            .putExtra(DummyActivity.EXTRA_FIREWALL_HELPER, true)
            .putExtra("callback", Bundle().apply { putBinder("callback", callback.asBinder()) })
        DummyActivity.registerSameProcessRequest(intent)
        activity.startActivity(intent)
    }

    /** Whether a listed app isn't blocked now, or waits for that. Not on the main thread. */
    fun isOff(work: IShelterService, context: Context): Boolean {
        val applied = applied(context).orEmpty()
        return work.firewallHeld.isNotEmpty() || work.firewallUids.any { it !in applied }
    }

    /** Takes the network from [packageNames] or gives it back. Changes nothing if that fails. Not on the main thread. */
    fun change(context: Context, work: IShelterService, packageNames: Collection<String>, block: Boolean): Result = synchronized(lock) {
        try {
            val before = work.firewallPackages
            val uids = work.firewallUids
            val after = if (block) (before + packageNames).distinct() else before - packageNames.toSet()
            if (!work.setFirewallPackages(after)) return Result.FAILED
            if (!work.firewallPackages.containsAll(after)) {
                work.setFirewallPackages(before)
                return Result.PROTECTED
            }
            val freed = uids.toSet() - work.firewallUids.toSet()
            // No rule was set since the restart, so there is none to remove.
            if (!block && applied(context) == null) return Result.DONE
            apply(context, work, freed).also { if (it != Result.DONE) work.setFirewallPackages(before) }
        } catch (e: Exception) {
            Log.w("Firewall", "Work did not answer", e)
            Result.WORK_UNAVAILABLE
        }
    }

    /** Sets the rules for every listed app again and unfreezes the ones that waited. Not on the main thread. */
    fun turnOn(context: Context, work: IShelterService): Result = synchronized(lock) {
        try {
            apply(context, work, emptySet())
        } catch (e: Exception) {
            Log.w("Firewall", "Work did not answer", e)
            Result.WORK_UNAVAILABLE
        }
    }

    /** [turnOn] or [change] in the background. Reports the result, with [done] as the message if it worked. */
    fun inBackground(context: Context, work: IShelterService, done: String?, action: (Context) -> Result) {
        val app = context.applicationContext
        thread {
            val result = action(app)
            ContextCompat.getMainExecutor(app).execute {
                changes++
                if (result == Result.DONE) AutomaticBackups.get(app).onSettingsChanged(work)
                Toast.makeText(app, done.takeIf { result == Result.DONE } ?: app.getString(result.message), Toast.LENGTH_LONG).show()
                AppListState.refreshActive()
            }
        }
    }

    /** After an install in Work: blocks a listed app that was just installed, which Work froze until then. */
    fun afterInstall(context: Context, work: IShelterService) {
        val app = context.applicationContext
        thread {
            val off = try {
                isOff(work, app)
            } catch (e: Exception) {
                false
            }
            if (off) inBackground(app, work, app.getString(R.string.firewall_installed_blocked)) { turnOn(it, work) }
        }
    }

    /** Pairs the helper with the [code] that Android shows, then lets it turn wireless debugging on by itself. */
    fun pair(context: Context, code: String): Result = synchronized(lock) {
        if (!isHelperInstalled(context)) return Result.NOT_SET_UP
        val result = call(context, "pair", code, Bundle.EMPTY).first
        if (result != Result.DONE) return result
        LocalStorageManager.getInstance().setBoolean(LocalStorageManager.PREF_FIREWALL_PAIRED, true)
        call(context, "apply", null, rules(applied(context).orEmpty(), emptySet())).first
    }

    private fun apply(context: Context, work: IShelterService, freed: Set<Int>): Result {
        if (!isSetUp(context)) return Result.NOT_SET_UP
        val wanted = work.firewallUids.toSet()
        val old = applied(context)
        if (old == wanted && freed.isEmpty()) {
            work.releaseFirewallApps(wanted.toIntArray())
            return Result.DONE
        }
        // From here on, a rule may be set even if Silo ends before it hears so.
        if (old == null) saveApplied(context, emptySet())
        val (result, blocked) = call(context, "apply", null, rules(wanted, old.orEmpty() + freed - wanted))
        if (result != Result.DONE) return result
        if (!blocked.containsAll(wanted)) return Result.FAILED
        saveApplied(context, wanted)
        work.releaseFirewallApps(wanted.toIntArray())
        return Result.DONE
    }

    private fun rules(block: Set<Int>, allow: Set<Int>) = Bundle().apply {
        putIntArray("block", block.toIntArray())
        putIntArray("allow", allow.toIntArray())
    }

    private fun call(context: Context, method: String, argument: String?, extras: Bundle): Pair<Result, Set<Int>> {
        val reply = try {
            context.contentResolver.call(Uri.parse("content://$HELPER"), method, argument, extras)
        } catch (e: Exception) {
            Log.w("Firewall", "The helper did not answer", e)
            null
        } ?: return Result.FAILED to emptySet()
        val result = when (val error = reply.getString("error")) {
            null -> Result.DONE
            "wrong_code" -> Result.WRONG_CODE
            "debugging_off" -> Result.DEBUGGING_OFF
            "not_paired" -> {
                // For example, the user removed it from Android's paired devices.
                LocalStorageManager.getInstance().setBoolean(LocalStorageManager.PREF_FIREWALL_PAIRED, false)
                Result.NOT_SET_UP
            }
            else -> {
                Log.w("Firewall", "The helper failed: $error")
                Result.FAILED
            }
        }
        return result to reply.getIntArray("block")?.toSet().orEmpty()
    }

    // The UIDs that the firewall blocks, or null if Silo set no rule since Android started: "boot count:uid,uid".
    private fun applied(context: Context): Set<Int>? =
        parseApplied(LocalStorageManager.getInstance().getString(LocalStorageManager.PREF_FIREWALL_APPLIED), bootCount(context))

    internal fun parseApplied(saved: String?, boot: Int): Set<Int>? = saved?.split(':')
        ?.takeIf { it.size == 2 && it[0] == boot.toString() }
        ?.let { (_, uids) -> uids.split(',').mapNotNullTo(HashSet()) { it.toIntOrNull() } }

    private fun saveApplied(context: Context, uids: Set<Int>) =
        LocalStorageManager.getInstance().setString(LocalStorageManager.PREF_FIREWALL_APPLIED, "${bootCount(context)}:${uids.joinToString(",")}")

    private fun bootCount(context: Context) = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
}
