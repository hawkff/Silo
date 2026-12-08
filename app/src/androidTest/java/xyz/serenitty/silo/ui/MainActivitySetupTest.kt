package xyz.serenitty.silo.ui

import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.Utility

@RunWith(AndroidJUnit4::class)
class MainActivitySetupTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun recreationWhileTheWizardIsOpenDoesNotStartAnotherOne() {
        assumeFalse(Utility.isProfileOwner(context))
        // A fresh install: no setup yet.
        LocalStorageManager.initialize(object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                super.getSharedPreferences("main_setup_test_$name", mode)
        })
        LocalStorageManager.getInstance().setBoolean(LocalStorageManager.PREF_HAS_SETUP, false)
        // Counts wizard starts without showing the wizard; its result stays pending.
        val wizard = instrumentation.addMonitor(SetupWizardActivity::class.java.name, null, true)
        try {
            val main = instrumentation.startActivitySync(
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            instrumentation.waitForIdleSync()
            assertEquals(1, wizard.hits)

            instrumentation.runOnMainSync { main.recreate() }
            instrumentation.waitForIdleSync()
            assertEquals(1, wizard.hits)
        } finally {
            instrumentation.removeMonitor(wizard)
            instrumentation.runOnMainSync {
                for (stage in enumValues<Stage>()) {
                    ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(stage)
                        .filterIsInstance<MainActivity>().forEach { it.finish() }
                }
            }
            instrumentation.waitForIdleSync()
            LocalStorageManager.initialize(context)
        }
    }
}
