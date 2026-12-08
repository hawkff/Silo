package xyz.serenitty.silo.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.UserManager
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.receivers.PackageReplacedReceiver
import xyz.serenitty.silo.util.Utility

@RunWith(AndroidJUnit4::class)
class LauncherIconTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private val savedAliases = saveLauncherAliases(context)

    @After
    fun restoreAliases() = restoreLauncherAliases(context, savedAliases)

    private fun launcherEntries() = context.packageManager.queryIntentActivities(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName), 0,
    ).map { it.activityInfo }

    @Test
    fun everyIconHasAnAliasOfMainActivity() {
        for (icon in LauncherIcon.entries) {
            val info = context.packageManager.getActivityInfo(
                ComponentName(context, icon.className), PackageManager.MATCH_DISABLED_COMPONENTS)
            assertEquals(MainActivity::class.java.name, info.targetActivity)
            assertEquals(icon.icon, info.icon)
        }
    }

    @Test
    fun exactlyTheSelectedAliasIsALauncherEntry() {
        for (icon in LauncherIcon.entries) {
            LauncherIcon.select(context, icon)
            assertEquals(listOf(icon.className), launcherEntries().map { it.name })
            assertEquals(icon, LauncherIcon.current(context))
        }
    }

    @Test
    fun manifestDefaultsLeaveExactlyTheDefaultAsLauncherEntry() {
        // The state a fresh install starts in.
        for (icon in LauncherIcon.entries) {
            context.packageManager.setComponentEnabledSetting(ComponentName(context, icon.className),
                PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, PackageManager.DONT_KILL_APP)
        }
        assertEquals(listOf(LauncherIcon.DEFAULT.className), launcherEntries().map { it.name })
        assertEquals(LauncherIcon.DEFAULT, LauncherIcon.current(context))
    }

    @Test
    fun darkIsTheDefaultAndTheAppIcon() {
        assertEquals(LauncherIcon.DARK, LauncherIcon.DEFAULT)
        assertEquals(LauncherIcon.DARK.icon, context.applicationInfo.icon)
    }

    @Test
    fun disableAllLeavesNoLauncherEntry() {
        LauncherIcon.select(context, LauncherIcon.LIGHT)
        LauncherIcon.disableAll(context)
        assertEquals(emptyList<String>(), launcherEntries().map { it.name })
    }

    @Test
    fun ensureLauncherEntryEnablesTheDefaultWhenNoAliasResolves() {
        assumeTrue(LauncherIcon.isPersonalUser(context))
        // What an update leaves when it removes the chosen alias and the default keeps its disabled override.
        LauncherIcon.disableAll(context)
        LauncherIcon.ensureLauncherEntry(context)
        assertEquals(listOf(LauncherIcon.DEFAULT.className), launcherEntries().map { it.name })
    }

    @Test
    fun ensureLauncherEntryKeepsTheChosenAlias() {
        assumeTrue(LauncherIcon.isPersonalUser(context))
        LauncherIcon.select(context, LauncherIcon.LIGHT)
        LauncherIcon.ensureLauncherEntry(context)
        assertEquals(listOf(LauncherIcon.LIGHT.className), launcherEntries().map { it.name })
    }

    @Test
    fun ensureLauncherEntryLeavesOneAliasWhenAnInterruptedSwitchLeftTwo() {
        assumeTrue(LauncherIcon.isPersonalUser(context))
        for (icon in LauncherIcon.entries) {
            context.packageManager.setComponentEnabledSetting(ComponentName(context, icon.className),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        }
        val shown = LauncherIcon.current(context)
        LauncherIcon.ensureLauncherEntry(context)
        assertEquals(listOf(shown.className), launcherEntries().map { it.name })
        assertEquals(shown, LauncherIcon.current(context))
    }

    @Test
    fun packageReplacedInThePersonalProfileRestoresALauncherEntry() {
        assumeTrue(LauncherIcon.isPersonalUser(context))
        LauncherIcon.disableAll(context)
        PackageReplacedReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(listOf(LauncherIcon.DEFAULT.className), launcherEntries().map { it.name })
    }

    @Test
    fun theProfileBadgeMarksExactlyAManagedProfile() {
        // The check Android 7-10 rely on, compared with the direct answer Android 11 and later give.
        assumeTrue(Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        assertEquals(context.getSystemService(UserManager::class.java).isManagedProfile, LauncherIcon.hasProfileBadge(context))
    }

    @Test
    fun packageReplacedInSilosWorkProfileHidesEveryLauncherEntry() {
        assumeTrue(Utility.isProfileOwner(context))
        LauncherIcon.select(context, LauncherIcon.DEFAULT)
        PackageReplacedReceiver().onReceive(context, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(emptyList<String>(), launcherEntries().map { it.name })
    }
}

/** Each alias's enabled setting, so a test can put back exactly what it found, including in a work profile. */
internal fun saveLauncherAliases(context: Context): Map<ComponentName, Int> = LauncherIcon.entries.associate {
    val alias = ComponentName(context, it.className)
    alias to context.packageManager.getComponentEnabledSetting(alias)
}

internal fun restoreLauncherAliases(context: Context, saved: Map<ComponentName, Int>) = saved.forEach { (alias, state) ->
    context.packageManager.setComponentEnabledSetting(alias, state, PackageManager.DONT_KILL_APP)
}
