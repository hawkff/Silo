@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.util

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.ui.DummyActivity

@RunWith(AndroidJUnit4::class)
class SettingsManagerTest {
    @Volatile
    private var failPreferenceWrites = false

    private val testContext = object : ContextWrapper(InstrumentationRegistry.getTargetContext()) {
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val real = super.getSharedPreferences("settings_test_$name", Context.MODE_PRIVATE)
            return if (name == "prefs") FailingPreferences(real) else real
        }
    }

    // Can fail a commit after changing memory, as SharedPreferences does when the disk write fails.
    private inner class FailingPreferences(private val real: SharedPreferences) : SharedPreferences by real {
        override fun edit(): SharedPreferences.Editor = FailingEditor(real.edit())
    }

    private inner class FailingEditor(private val real: SharedPreferences.Editor) : SharedPreferences.Editor by real {
        override fun putString(key: String?, value: String?) = apply { real.putString(key, value) }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { real.putStringSet(key, values) }
        override fun putInt(key: String?, value: Int) = apply { real.putInt(key, value) }
        override fun putLong(key: String?, value: Long) = apply { real.putLong(key, value) }
        override fun putFloat(key: String?, value: Float) = apply { real.putFloat(key, value) }
        override fun putBoolean(key: String?, value: Boolean) = apply { real.putBoolean(key, value) }
        override fun remove(key: String?) = apply { real.remove(key) }
        override fun clear() = apply { real.clear() }
        override fun commit(): Boolean {
            if (!failPreferenceWrites) return real.commit()
            real.apply()
            return false
        }
    }

    @Before
    fun setUp() {
        // Keep the test's keys and revisions apart from the app's real preferences.
        for (name in arrayOf("prefs", "used_nonces")) {
            testContext.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
        LocalStorageManager.initialize(testContext)
        SettingsManager.initialize(testContext)
        assertNotNull(AuthenticationUtility.createProvisioningKey())
    }

    @After
    fun tearDown() {
        AuthenticationUtility.clearProvisioningKey()
        LocalStorageManager.initialize(InstrumentationRegistry.getTargetContext())
        SettingsManager.initialize(InstrumentationRegistry.getTargetContext())
    }

    private fun fileShuttleUpdate(enabled: Boolean, revision: Long): Intent {
        val update = Intent(DummyActivity.SYNCHRONIZE_PREFERENCE)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_NAME, LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_BOOLEAN, enabled)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_REVISION, revision)
        AuthenticationUtility.signIntent(update)
        return update
    }

    @Test
    fun aDelayedOlderUpdateCannotUndoANewerOne() {
        val settings = SettingsManager.getInstance()
        val storage = LocalStorageManager.getInstance()
        val olderEnable = fileShuttleUpdate(true, 1)
        assertTrue(settings.applySynchronizedPreference(fileShuttleUpdate(false, 2)))
        assertFalse(settings.applySynchronizedPreference(olderEnable))
        assertFalse(settings.applySynchronizedPreference(fileShuttleUpdate(true, 2)))
        assertFalse(storage.getBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER))

        assertTrue(settings.applySynchronizedPreference(fileShuttleUpdate(true, 3)))
        assertTrue(storage.getBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER))
        // The revision is signed.
        assertFalse(settings.applySynchronizedPreference(fileShuttleUpdate(false, 4)
            .putExtra(SettingsManager.EXTRA_PREFERENCE_REVISION, 5L)))
        assertTrue(storage.getBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER))
    }

    @Test
    fun isolationSurvivesRestartAndDoesNotReplaceSharingPreferences() {
        val settings = SettingsManager.getInstance()
        val storage = LocalStorageManager.getInstance()
        assertTrue(settings.applySynchronizedPreference(fileShuttleUpdate(true, 1)))
        storage.isolationSnapshot = "saved"
        assertFalse(settings.crossProfileFileChooserEnabled)
        assertTrue(settings.blockContactsSearchingEnabled)
        assertFalse(settings.applySynchronizedPreference(fileShuttleUpdate(false, 2)))

        LocalStorageManager.initialize(testContext)
        SettingsManager.initialize(testContext)
        val restarted = SettingsManager.getInstance()
        assertTrue(restarted.isolated)
        val restored = LocalStorageManager.getInstance()
        failPreferenceWrites = true
        try {
            restored.isolationSnapshot = null
            fail("A failed restore discarded the saved settings")
        } catch (_: IllegalStateException) {
            assertTrue(restarted.isolated)
        }
        failPreferenceWrites = false
        restored.isolationSnapshot = null
        assertTrue(restarted.crossProfileFileChooserEnabled)
        assertFalse(restarted.blockContactsSearchingEnabled)
    }

    @Test
    fun personalIsolationDoesNotCarryOverToAReplacementWorkProfile() {
        val storage = LocalStorageManager.getInstance()
        storage.setLong(LocalStorageManager.PREF_WORK_PROFILE_SERIAL, 10)
        storage.setPersonalIsolation(true)
        assertTrue(storage.isolated)
        storage.setLong(LocalStorageManager.PREF_WORK_PROFILE_SERIAL, 11)
        assertFalse(storage.isolated)
    }

    @Test
    fun sentRevisionsIncreasePerKey() {
        val storage = LocalStorageManager.getInstance()
        val first = storage.saveSentPreference(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER, true)
        val second = storage.saveSentPreference(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER, false)
        assertTrue(second > first)
        assertEquals(second, storage.lastSyncRevision(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER))
    }

    @Test
    fun aParentSerialThatFailedToSaveIsSavedOnTheNextTry() {
        val storage = LocalStorageManager.getInstance()
        failPreferenceWrites = true
        assertFalse(storage.saveParentProfileSerial(7))
        assertEquals(-1L, storage.getLong(LocalStorageManager.PREF_PARENT_PROFILE_SERIAL, -1))

        failPreferenceWrites = false
        assertTrue(storage.saveParentProfileSerial(7))
        LocalStorageManager.initialize(testContext)
        assertEquals(7L, LocalStorageManager.getInstance().getLong(LocalStorageManager.PREF_PARENT_PROFILE_SERIAL, -1))
    }

    @Test
    fun aFailedWriteIsNeitherReportedAsAppliedNorSentAndARestartKeepsThePreviousState() {
        val name = LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER
        assertTrue(SettingsManager.getInstance().applySynchronizedPreference(fileShuttleUpdate(true, 1)))
        val sent = LocalStorageManager.getInstance().saveSentPreference(LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING, false)
        assertTrue(sent > 0)

        failPreferenceWrites = true
        val settings = SettingsManager.getInstance()
        val storage = LocalStorageManager.getInstance()
        assertFalse(settings.applySynchronizedPreference(fileShuttleUpdate(false, 2)))
        assertEquals(1L, settings.crossProfileFileChooserAppliedRevision)
        assertTrue(settings.crossProfileFileChooserEnabled)
        try {
            settings.blockContactsSearchingEnabled = true
            fail("A setting that could not be saved was sent")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.startsWith("Could not save"))
        }
        assertFalse(settings.blockContactsSearchingEnabled)
        assertEquals(sent, storage.lastSyncRevision(LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING))

        // A restart reads what was saved before the failure.
        failPreferenceWrites = false
        LocalStorageManager.initialize(testContext)
        SettingsManager.initialize(testContext)
        val restarted = SettingsManager.getInstance()
        assertEquals(1L, restarted.crossProfileFileChooserAppliedRevision)
        assertTrue(LocalStorageManager.getInstance().getBoolean(name))
        assertEquals(sent, LocalStorageManager.getInstance().lastSyncRevision(LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING))
        // The update that failed was not recorded as applied, so it can still be applied.
        assertTrue(restarted.applySynchronizedPreference(fileShuttleUpdate(false, 2)))
        assertFalse(LocalStorageManager.getInstance().getBoolean(name))
    }
}
