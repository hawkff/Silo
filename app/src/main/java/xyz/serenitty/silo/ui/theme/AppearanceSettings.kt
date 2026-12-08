package xyz.serenitty.silo.ui.theme

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import xyz.serenitty.silo.R
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

enum class ThemeMode(@StringRes val label: Int, val nightMode: Int) {
    SYSTEM(R.string.theme_mode_system, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
    LIGHT(R.string.theme_mode_light, AppCompatDelegate.MODE_NIGHT_NO),
    DARK(R.string.theme_mode_dark, AppCompatDelegate.MODE_NIGHT_YES),
}

/** Appearance preferences of this profile, observable from Compose. */
class AppearanceSettings internal constructor(private val prefs: SharedPreferences) {
    init {
        // The Silo palette was removed; its users get the new default, Material You.
        if (prefs.getString("palette", null) == "SILO") prefs.edit { putString("palette", Palette.MATERIAL_YOU.name) }
        // The light glass option was removed; its glass gets the default tint.
        if (prefs.contains("glass_light")) prefs.edit { remove("glass_light") }
    }

    var themeMode by enumPref("theme_mode", ThemeMode.SYSTEM) { AppCompatDelegate.setDefaultNightMode(it.nightMode) }
    var palette by enumPref("palette", Palette.MATERIAL_YOU)
    var pureBlack by booleanPref("pure_black", false)
    var blendWithWallpaper by booleanPref("blend_with_wallpaper", false)
    var glassEnabled by booleanPref("glass_enabled", false)
    // Kept as set; real glass draws it at no less than the theme's glassTextFloor.
    var glassOpacity by intPref("glass_opacity", 20, GLASS_OPACITY_RANGE)
    var glassBlur by intPref("glass_blur", 20, GLASS_BLUR_RANGE)
    var glassRim by intPref("glass_rim", 50, GLASS_RIM_RANGE)
    var glassTint by booleanPref("glass_tint", false)

    fun applyThemeMode() = AppCompatDelegate.setDefaultNightMode(themeMode.nightMode)

    private class Pref<T>(initial: T, private val normalize: (T) -> T, private val write: (T) -> Unit) :
        ReadWriteProperty<Any?, T> {
        private var state by mutableStateOf(normalize(initial))
        override fun getValue(thisRef: Any?, property: KProperty<*>): T = state
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
            val normalized = normalize(value)
            if (normalized == state) return
            state = normalized
            write(normalized)
        }
    }

    private fun booleanPref(key: String, default: Boolean) =
        Pref(prefs.getBoolean(key, default), { it }) { prefs.edit { putBoolean(key, it) } }

    private fun intPref(key: String, default: Int, range: IntRange) =
        Pref(prefs.getInt(key, default), { it.coerceIn(range) }) { prefs.edit { putInt(key, it) } }

    private inline fun <reified E : Enum<E>> enumPref(key: String, default: E, crossinline onChange: (E) -> Unit = {}) =
        Pref(enumValues<E>().firstOrNull { it.name == prefs.getString(key, null) } ?: default, { it }) {
            prefs.edit { putString(key, it.name) }
            onChange(it)
        }

    companion object {
        val GLASS_OPACITY_RANGE = 0..100
        val GLASS_BLUR_RANGE = 0..40
        val GLASS_RIM_RANGE = 0..100

        @Volatile
        private var instance: AppearanceSettings? = null

        @JvmStatic
        fun get(context: Context): AppearanceSettings = instance ?: synchronized(this) {
            instance ?: AppearanceSettings(
                context.applicationContext.getSharedPreferences("appearance", Context.MODE_PRIVATE)
            ).also { instance = it }
        }
    }
}
