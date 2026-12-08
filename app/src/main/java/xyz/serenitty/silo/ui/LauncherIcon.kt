package xyz.serenitty.silo.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.os.UserManager
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import xyz.serenitty.silo.R
import xyz.serenitty.silo.util.Utility

/**
 * Launcher entries: one `activity-alias` of MainActivity per icon, named `ui.Launcher` plus the
 * camel-cased constant name. Exactly one alias is enabled at a time.
 */
enum class LauncherIcon(@DrawableRes val icon: Int, @StringRes val label: Int) {
    DARK(R.mipmap.ic_launcher_dark, R.string.theme_mode_dark),
    LIGHT(R.mipmap.ic_launcher_light, R.string.theme_mode_light);

    val className: String =
        "xyz.serenitty.silo.ui.Launcher" + name.split('_').joinToString("") { it.lowercase().replaceFirstChar(Char::uppercase) }

    private fun component(context: Context) = ComponentName(context, className)

    companion object {
        /** Enabled in the manifest. */
        val DEFAULT = DARK

        @JvmStatic
        fun current(context: Context): LauncherIcon {
            val pm = context.packageManager
            return entries.firstOrNull {
                when (pm.getComponentEnabledSetting(it.component(context))) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                    PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> it == DEFAULT
                    else -> false
                }
            } ?: DEFAULT
        }

        /**
         * Enables [icon] and disables the others in one batch on Android 13 and later. Before that, enables [icon]
         * first so the launcher always has an entry; [ensureLauncherEntry] repairs an interrupted switch.
         */
        @JvmStatic
        fun select(context: Context, icon: LauncherIcon) {
            val pm = context.packageManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.setComponentEnabledSettings(entries.map {
                    PackageManager.ComponentEnabledSetting(it.component(context),
                        if (it == icon) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP)
                })
                return
            }
            pm.setComponentEnabledSetting(icon.component(context),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            for (other in entries) {
                if (other == icon) continue
                pm.setComponentEnabledSetting(other.component(context),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            }
        }

        /**
         * Leaves exactly one Silo launcher entry: keeps [current] when an interrupted [select] left two enabled, and
         * enables [DEFAULT] when none resolves, as after an update that removed the chosen alias while [DEFAULT]
         * kept a disabled override. Only in a [isPersonalUser].
         */
        @JvmStatic
        fun ensureLauncherEntry(context: Context) {
            if (!isPersonalUser(context)) return
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
            if (context.packageManager.queryIntentActivities(launcher, 0).size != 1) select(context, current(context))
        }

        /**
         * Not a managed profile: Silo's own work profile hides the launcher, and one under another admin is not
         * Silo's to change. Secondary users count as personal.
         */
        @JvmStatic
        fun isPersonalUser(context: Context): Boolean {
            if (Utility.isProfileOwner(context)) return false
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                !context.getSystemService(UserManager::class.java).isManagedProfile
            } else {
                !hasProfileBadge(context)
            }
        }

        /** Android badges labels in a managed profile and in no other user; before Android 11 apps can't ask directly. */
        internal fun hasProfileBadge(context: Context): Boolean =
            context.packageManager.getUserBadgedLabel(BADGE_PROBE, Process.myUserHandle()).toString() != BADGE_PROBE

        private const val BADGE_PROBE = "Silo"

        /** Removes every launcher entry; the work profile has no Silo launcher icon. */
        @JvmStatic
        fun disableAll(context: Context) {
            val pm = context.packageManager
            for (icon in entries) {
                pm.setComponentEnabledSetting(icon.component(context),
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
            }
        }
    }
}
