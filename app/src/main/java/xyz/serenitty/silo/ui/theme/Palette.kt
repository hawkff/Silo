package xyz.serenitty.silo.ui.theme

import androidx.annotation.StringRes
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import xyz.serenitty.silo.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/** The upstream colors a fixed palette is built from. */
data class PaletteSeeds(
    val background: Color,
    val foreground: Color,
    val primary: Color,
    val secondary: Color,
    val tertiary: Color,
    val error: Color,
)

enum class Palette(@StringRes val label: Int, private val lightSeeds: PaletteSeeds, private val darkSeeds: PaletteSeeds) {
    // Dynamic color replaces these teal seeds on Android 12 and later.
    MATERIAL_YOU(
        R.string.palette_material_you,
        PaletteSeeds(Color(0xFFF4FBFA), Color(0xFF161D1C), Color(0xFF00796B), Color(0xFF4A6360), Color(0xFF456179), Color(0xFFBA1A1A)),
        PaletteSeeds(Color(0xFF0E1514), Color(0xFFDDE4E2), Color(0xFF4DB6AC), Color(0xFFB1CCC7), Color(0xFFADCAE5), Color(0xFFFFB4AB)),
    ),

    // Alucard and Dracula.
    DRACULA(
        R.string.palette_dracula,
        PaletteSeeds(Color(0xFFFFFBEB), Color(0xFF1F1F1F), Color(0xFF644AC9), Color(0xFFA3144D), Color(0xFF036A96), Color(0xFFCB3A2A)),
        PaletteSeeds(Color(0xFF282A36), Color(0xFFF8F8F2), Color(0xFFBD93F9), Color(0xFFFF79C6), Color(0xFF8BE9FD), Color(0xFFFF5555)),
    ),

    // Snow Storm and Polar Night with Frost and Aurora accents.
    NORD(
        R.string.palette_nord,
        PaletteSeeds(Color(0xFFECEFF4), Color(0xFF2E3440), Color(0xFF5E81AC), Color(0xFF4C566A), Color(0xFFB48EAD), Color(0xFFBF616A)),
        PaletteSeeds(Color(0xFF2E3440), Color(0xFFECEFF4), Color(0xFF88C0D0), Color(0xFF81A1C1), Color(0xFFB48EAD), Color(0xFFBF616A)),
    ),

    // Ayu Light and Ayu Dark.
    AYU(
        R.string.palette_ayu,
        PaletteSeeds(Color(0xFFFCFCFC), Color(0xFF5C6166), Color(0xFFFFAA33), Color(0xFF55B4D4), Color(0xFF86B300), Color(0xFFE65050)),
        PaletteSeeds(Color(0xFF0D1017), Color(0xFFBFBDB6), Color(0xFFE6B450), Color(0xFF39BAE6), Color(0xFFAAD94C), Color(0xFFD95757)),
    ),

    // Dark green on pale paper, and phosphor green on near-black.
    TERMINAL(
        R.string.palette_terminal,
        PaletteSeeds(Color(0xFFF3F1E4), Color(0xFF0B3D0B), Color(0xFF1B6B1B), Color(0xFF4A6B2A), Color(0xFF7A5300), Color(0xFFB3261E)),
        PaletteSeeds(Color(0xFF0A0F0A), Color(0xFF4AF626), Color(0xFF39FF14), Color(0xFFA6E22E), Color(0xFFFFB000), Color(0xFFFF5F56)),
    );

    fun seeds(dark: Boolean): PaletteSeeds = if (dark) darkSeeds else lightSeeds
}

private const val AA_TEXT = 4.5f
private const val AA_GRAPHICS = 3f

/**
 * Builds a complete scheme. Accents move toward white or black until text in them, and text
 * set in them on every surface, meets WCAG AA.
 */
fun PaletteSeeds.toColorScheme(): ColorScheme {
    val dark = background.luminance() < foreground.luminance()
    val surfaces = if (dark) {
        listOf(lerp(background, Color.Black, 0.3f)) + listOf(0.04f, 0.07f, 0.11f, 0.15f).map { lerp(background, foreground, it) }
    } else {
        listOf(lerp(background, Color.White, 0.7f)) + listOf(0.03f, 0.06f, 0.09f, 0.12f).map { lerp(background, foreground, it) }
    }
    val highest = surfaces[4]
    fun accent(color: Color) = readable(color, highest, AA_TEXT)
    fun on(color: Color) = if (contrast(color, background) >= contrast(color, foreground)) background else foreground
    fun container(color: Color) = lerp(background, color, if (dark) 0.3f else 0.2f)
    val primary = accent(this.primary)
    val secondary = accent(this.secondary)
    val tertiary = accent(this.tertiary)
    val error = accent(this.error)
    // Every role is set here, so the light builder serves dark schemes too.
    return lightColorScheme(
        primary = primary,
        onPrimary = on(primary),
        primaryContainer = container(primary),
        onPrimaryContainer = foreground,
        inversePrimary = readable(primary, foreground, AA_TEXT),
        secondary = secondary,
        onSecondary = on(secondary),
        secondaryContainer = container(secondary),
        onSecondaryContainer = foreground,
        tertiary = tertiary,
        onTertiary = on(tertiary),
        tertiaryContainer = container(tertiary),
        onTertiaryContainer = foreground,
        background = background,
        onBackground = foreground,
        surface = background,
        onSurface = foreground,
        surfaceVariant = highest,
        onSurfaceVariant = readable(lerp(foreground, background, 0.3f), highest, AA_TEXT),
        surfaceTint = primary,
        inverseSurface = foreground,
        inverseOnSurface = background,
        error = error,
        onError = on(error),
        errorContainer = container(error),
        onErrorContainer = foreground,
        outline = readable(lerp(foreground, background, 0.5f), background, AA_GRAPHICS),
        outlineVariant = lerp(background, foreground, 0.2f),
        scrim = Color.Black,
        // Bright and dim stay within the container range so accents keep AA on them.
        surfaceBright = if (dark) surfaces[4] else surfaces[0],
        surfaceContainer = surfaces[2],
        surfaceContainerHigh = surfaces[3],
        surfaceContainerHighest = surfaces[4],
        surfaceContainerLow = surfaces[1],
        surfaceContainerLowest = surfaces[0],
        surfaceDim = if (dark) surfaces[0] else surfaces[4],
        primaryFixed = container(primary),
        primaryFixedDim = container(primary),
        onPrimaryFixed = foreground,
        onPrimaryFixedVariant = foreground,
        secondaryFixed = container(secondary),
        secondaryFixedDim = container(secondary),
        onSecondaryFixed = foreground,
        onSecondaryFixedVariant = foreground,
        tertiaryFixed = container(tertiary),
        tertiaryFixedDim = container(tertiary),
        onTertiaryFixed = foreground,
        onTertiaryFixedVariant = foreground,
    )
}

// The indicator slides under both labels, so its colors must work with onSurface throughout the swipe.
internal fun ColorScheme.profileIndicatorColors() =
    listOf(primaryContainer, secondaryContainer).map { readable(it, onSurface, AA_TEXT) }

/** Black backgrounds and surfaces; containers keep their tone so they stay distinguishable. */
fun ColorScheme.pureBlack(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
)

/** Rotates the accents' hue toward [source], at most 15 degrees, like Material color harmonization. */
fun PaletteSeeds.harmonizedWith(source: Color): PaletteSeeds = copy(
    primary = primary.harmonizedWith(source),
    secondary = secondary.harmonizedWith(source),
    tertiary = tertiary.harmonizedWith(source),
)

internal fun Color.harmonizedWith(source: Color): Color {
    val (hue, saturation, lightness) = hsl()
    val (sourceHue, sourceSaturation) = source.hsl()
    if (saturation < 0.05f || sourceSaturation < 0.05f) return this
    val difference = (sourceHue - hue + 540f) % 360f - 180f
    val rotation = sign(difference) * min(abs(difference) * 0.5f, 15f)
    return Color.hsl((hue + rotation + 360f) % 360f, saturation, lightness, alpha)
}

internal fun Color.hsl(): FloatArray {
    val max = maxOf(red, green, blue)
    val min = minOf(red, green, blue)
    val lightness = (max + min) / 2f
    val delta = max - min
    if (delta == 0f) return floatArrayOf(0f, 0f, lightness)
    val saturation = delta / (1f - abs(2f * lightness - 1f))
    val hue = when (max) {
        red -> ((green - blue) / delta).mod(6f)
        green -> (blue - red) / delta + 2f
        else -> (red - green) / delta + 4f
    } * 60f
    return floatArrayOf(hue, saturation.coerceIn(0f, 1f), lightness)
}

/** WCAG 2 contrast ratio. */
internal fun contrast(a: Color, b: Color): Float {
    val la = a.luminance() + 0.05f
    val lb = b.luminance() + 0.05f
    return max(la, lb) / min(la, lb)
}

internal fun readable(color: Color, background: Color, target: Float): Color {
    // 0.18 is where black and white text have equal contrast.
    val toward = if (background.luminance() < 0.18f) Color.White else Color.Black
    var fraction = 0f
    while (fraction < 1f && contrast(lerp(color, toward, fraction), background) < target) fraction += 0.02f
    return lerp(color, toward, fraction.coerceAtMost(1f))
}
