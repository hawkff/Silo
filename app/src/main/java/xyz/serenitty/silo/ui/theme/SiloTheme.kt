package xyz.serenitty.silo.ui.theme

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext

/** The night mode comes from [AppearanceSettings.themeMode] through AppCompat's configuration. */
@Composable
fun SiloTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val settings = AppearanceSettings.get(context)
    val dark = isSystemInDarkTheme()
    val palette = settings.palette
    val pureBlack = settings.pureBlack
    val blend = settings.blendWithWallpaper
    val colorScheme = remember(context, dark, palette, pureBlack, blend) {
        colorScheme(context, palette, dark, pureBlack, blend)
    }
    val blurAvailable = settings.glassEnabled && rememberGlassBlurAvailable()
    CompositionLocalProvider(LocalGlassBlurAvailable provides blurAvailable) {
        MaterialTheme(colorScheme = colorScheme, content = content)
    }
}

fun colorScheme(context: Context, palette: Palette, dark: Boolean, pureBlack: Boolean, blend: Boolean): ColorScheme {
    val dynamic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        null
    }
    val scheme = if (palette == Palette.MATERIAL_YOU && dynamic != null) {
        dynamic
    } else {
        val seeds = palette.seeds(dark)
        (if (blend && dynamic != null) seeds.harmonizedWith(dynamic.primary) else seeds).toColorScheme()
    }
    return if (pureBlack && dark) scheme.pureBlack() else scheme
}

private val LIGHT_SCRIM = android.graphics.Color.argb(0xe6, 0xff, 0xff, 0xff)
private val DARK_SCRIM = android.graphics.Color.argb(0x80, 0x1b, 0x1b, 0x1b)

/** Applies the theme mode and draws edge to edge. Call before `super.onCreate`. */
fun ComponentActivity.applyAppearance() {
    val settings = AppearanceSettings.get(this)
    settings.applyThemeMode()
    // Decided here because AppCompat applies the night mode to this activity's resources only later.
    val dark = when (settings.themeMode) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        ThemeMode.SYSTEM ->
            Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }
    val transparent = android.graphics.Color.TRANSPARENT
    enableEdgeToEdge(
        if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent),
        if (dark) SystemBarStyle.dark(DARK_SCRIM) else SystemBarStyle.light(LIGHT_SCRIM, DARK_SCRIM),
    )
}
