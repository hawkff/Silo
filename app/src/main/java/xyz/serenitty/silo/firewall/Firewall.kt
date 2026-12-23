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

    // The install time of the helper whose signature was right.
    @Volatile
    private var trustedHelper = -1L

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

        /** It worked, but Android refused to unfreeze an app that waited. */
        STILL_FROZEN(R.string.firewall_still_frozen),

        /** The app is free, but a failed change can have left its rule. */
        RULE_LEFT(R.string.firewall_rule_left);

        val on: Boolean get() = this == DONE || this == STILL_FROZEN || this == RULE_LEFT
    }

    /** Not just any app with its name, since the helper gets the pairing code. */
    fun isHelperInstalled(context: Context): Boolean = supported && try {
        val helper = context.packageManager.getPackageInfo(HELPER, 0)
        // The keystore is slow, and screens ask often.
        if (helper.lastUpdateTime != trustedHelper && AppCopier.signed(context, HELPER)) trustedHelper = helper.lastUpdateTime
        helper.lastUpdateTime == trustedHelper && helper.longVersionCode >= BuildConfig.HELPER_VERSION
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

    /** Whether a listed app isn't blocked now or waits for that, or a rule may be left over. Not on the main thread. */
    fun isOff(work: IShelterService, context: Context): Boolean {
        val rules = savedRules(context)
        val set = rules?.set.orEmpty()
        return work.firewallHeld.isNotEmpty() || rules?.unsure?.isNotEmpty() == true ||
            work.getFirewallUids(work.firewallPackages).any { it !in set }
    }

    /** Takes the network from [packageNames] or gives it back. Changes nothing if that fails. Not on the main thread. */
    fun change(context: Context, work: IShelterService, packageNames: Collection<String>, block: Boolean): Result = synchronized(lock) {
        try {
            if (block) {
                val added = packageNames - work.firewallPackages.toSet()
                // Listed first, so a restart in between freezes them.
                if (!work.changeFirewallPackages(added, emptyList())) return Result.FAILED
                val result = if (work.firewallPackages.containsAll(packageNames)) turnOn(context, work) else Result.PROTECTED
                if (!result.on) work.changeFirewallPackages(emptyList(), added)
                return result
            }
            val names = packageNames.toList()
            val wanted = work.getFirewallUids(work.firewallPackages - names.toSet()).toSet()
            val freed = work.getFirewallUids(names).toSet() - wanted
            val rules = savedRules(context)
            // Without a rule to remove, this needs no Wi-Fi.
            var result = if (rules == null || freed.none { it in rules.set || it in rules.unsure }) Result.DONE
                else apply(context, work, wanted, freed)
            // An app that still waits has to be free without Wi-Fi too. The next change removes a rule that is left.
            if (!result.on && work.firewallHeld.containsAll(names)) {
                savedRules(context)?.let { save(context, Rules(it.set - freed, it.unsure + freed)) }
                result = Result.RULE_LEFT
            }
            if (!result.on) return result
            // Last, since it unfreezes the ones that waited.
            if (!work.changeFirewallPackages(emptyList(), names)) return Result.FAILED
            val set = savedRules(context)?.set.orEmpty()
            if (work.releaseFirewallApps(set.toIntArray())) result else Result.STILL_FROZEN
        } catch (e: Exception) {
            Log.w("Firewall", "Work did not answer", e)
            Result.WORK_UNAVAILABLE
        }
    }

    /** Sets the rules for every listed app and unfreezes the ones that waited. Not on the main thread. */
    fun turnOn(context: Context, work: IShelterService): Result = synchronized(lock) {
        try {
            apply(context, work, work.getFirewallUids(work.firewallPackages).toSet(), emptySet())
        } catch (e: Exception) {
            Log.w("Firewall", "Work did not answer", e)
            Result.WORK_UNAVAILABLE
        }
    }

    /**
     * Replaces the list with a backup's. False if a rule isn't set yet; added apps stay listed then, and Silo offers to
     * turn the firewall on.
     */
    fun restore(context: Context, work: IShelterService, packageNames: List<String>): Boolean = synchronized(lock) {
        if (!supported) return false
        val current = work.firewallPackages
        val added = packageNames - current.toSet()
        val removed = current - packageNames.toSet()
        if (!work.changeFirewallPackages(added, emptyList())) return false
        val blocked = added.isEmpty() || turnOn(context, work).on
        val allowed = removed.isEmpty() || change(context, work, removed, block = false).on
        blocked && allowed && work.firewallPackages.containsAll(packageNames)
    }

    /** [turnOn] or [change] in the background. Reports the result, with [done] as the message if it worked. */
    fun inBackground(context: Context, work: IShelterService, done: String?, action: (Context) -> Result) {
        val app = context.applicationContext
        thread {
            val result = action(app)
            ContextCompat.getMainExecutor(app).execute {
                changes++
                if (result.on) AutomaticBackups.get(app).onSettingsChanged(work)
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
            if (off) inBackground(app, work, null) { turnOn(it, work) }
        }
    }

    /** Pairs the helper with the [code] that Android shows, then lets it turn wireless debugging on by itself. */
    fun pair(context: Context, code: String): Result = synchronized(lock) {
        if (!isHelperInstalled(context)) return Result.NOT_SET_UP
        val result = call(context, "pair", code, Bundle.EMPTY).first
        if (result != Result.DONE) return result
        LocalStorageManager.getInstance().setBoolean(LocalStorageManager.PREF_FIREWALL_PAIRED, true)
        call(context, "apply", null, rules(savedRules(context)?.set.orEmpty(), emptySet())).first
    }

    private fun apply(context: Context, work: IShelterService, wanted: Set<Int>, freed: Set<Int>): Result {
        val saved = savedRules(context)
        val old = saved ?: Rules(emptySet(), emptySet())
        if (old.set != wanted || old.unsure.isNotEmpty()) {
            if (!isSetUp(context)) return Result.NOT_SET_UP
            val touched = old.set + old.unsure + freed + wanted
            // Until the helper has answered, only the rules that stay are certain.
            save(context, Rules(old.set intersect wanted, touched))
            val (result, blocked) = call(context, "apply", null, rules(wanted, touched - wanted))
            when {
                // It didn't get as far as the rules.
                result == Result.DEBUGGING_OFF || result == Result.NOT_SET_UP -> save(context, saved)
                result == Result.DONE && blocked.containsAll(wanted) -> save(context, Rules(wanted, emptySet()))
            }
            if (result != Result.DONE) return result
            if (!blocked.containsAll(wanted)) return Result.FAILED
        }
        return if (work.releaseFirewallApps(wanted.toIntArray())) Result.DONE else Result.STILL_FROZEN
    }

    private fun rules(block: Set<Int>, allow: Set<Int>) = Bundle().apply {
        putIntArray("block", block.toIntArray())
        putIntArray("allow", allow.toIntArray())
    }

    private fun call(context: Context, method: String, argument: String?, extras: Bundle): Pair<Result, Set<Int>> {
        val reply = try {
            // Unstable, or Android would end Silo along with the helper if that crashed.
            context.contentResolver.acquireUnstableContentProviderClient(Uri.parse("content://$HELPER"))
                ?.use { it.call(method, argument, extras) }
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

    /** The UIDs that the firewall blocks, and the ones for which a failed change can have set or removed a rule. */
    internal data class Rules(val set: Set<Int>, val unsure: Set<Int>) {
        fun save(boot: Int) = "$boot:${set.joinToString(",")}:${unsure.joinToString(",")}"

        companion object {
            /** Null if Silo set no rule since Android started. */
            fun parse(saved: String?, boot: Int): Rules? = saved?.split(':')?.takeIf { it.size == 3 && it[0] == boot.toString() }
                ?.drop(1)?.map { uids -> uids.split(',').mapNotNullTo(HashSet()) { it.toIntOrNull() } }
                ?.let { (set, unsure) -> Rules(set, unsure) }
        }
    }

    private fun savedRules(context: Context): Rules? =
        Rules.parse(LocalStorageManager.getInstance().getString(LocalStorageManager.PREF_FIREWALL_RULES), bootCount(context))

    private fun save(context: Context, rules: Rules?) =
        LocalStorageManager.getInstance().setString(LocalStorageManager.PREF_FIREWALL_RULES, rules?.save(bootCount(context)).orEmpty())

    private fun bootCount(context: Context) = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)
}
