package xyz.serenitty.silo.ui.theme

import android.content.Context
import androidx.core.content.edit
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppearanceSettingsTest {
    private val prefs = InstrumentationRegistry.getInstrumentation().targetContext
        .getSharedPreferences("appearance_settings_test", Context.MODE_PRIVATE)

    @Test
    fun aStoredSiloPaletteBecomesMaterialYou() {
        prefs.edit(commit = true) { putString("palette", "SILO") }
        try {
            assertEquals(Palette.MATERIAL_YOU, AppearanceSettings(prefs).palette)
            assertEquals(Palette.MATERIAL_YOU.name, prefs.getString("palette", null))
        } finally {
            prefs.edit(commit = true) { clear() }
        }
    }

    @Test
    fun aStoredLightGlassChoiceIsRemoved() {
        prefs.edit(commit = true) { putBoolean("glass_light", true).putBoolean("glass_tint", true) }
        try {
            assertTrue(AppearanceSettings(prefs).glassTint)
            assertFalse(prefs.contains("glass_light"))
        } finally {
            prefs.edit(commit = true) { clear() }
        }
    }
}
