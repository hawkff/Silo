package xyz.serenitty.silo.ui.theme

import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.glass.GlassStyle
import dev.chrisbanes.haze.glass.OpticalSizeValue
import dev.chrisbanes.haze.glass.hazeGlass

/**
 * A surface drawn with the glass settings over content marked with `hazeSource(hazeState)`.
 * Without glass it is an opaque container. Without blur support, battery saver or animations,
 * it is a translucent tinted fill with a rim. Its content draws in onSurface.
 *
 * @param ownWindow For dialogs and sheets. Haze can't sample content in another window, and a translucent fill
 *   would show the content behind sharp, so these are always the opaque container.
 */
@Composable
fun GlassSurface(
    hazeState: HazeState,
    shape: RoundedCornerShape,
    modifier: Modifier = Modifier,
    ownWindow: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val settings = AppearanceSettings.get(LocalContext.current)
    val colors = MaterialTheme.colorScheme
    val fullGlass = rememberFullGlassAvailable()
    val glass = if (!settings.glassEnabled || ownWindow) {
        Modifier.background(colors.surfaceContainer, shape)
    } else {
        val opacity = settings.glassOpacity / 100f
        val rim = settings.glassRim / 100f
        val tint = glassTint(settings, colors)
        val floor = remember(colors, tint) { glassTextFloor(colors, tint) }
        // Without blur, real glass would show sharp content under a tint meant for blurred content.
        val realGlass = fullGlass && settings.glassBlur > 0
        val fallback = fallbackFill(tint, colors, settings.glassOpacity)
        if (realGlass) {
            // Real glass carries only onSurface text and keeps the user's opacity down to this theme's floor.
            val alpha = maxOf(opacity, floor / 100f)
            val base = readableFill(tint, colors.surface, listOf(colors.onSurface), alpha, BLURRED_BACKDROPS)
            val blur = settings.glassBlur.dp
            val style = remember(shape, base, alpha, rim, blur, fallback) {
                GlassStyle {
                    shape(shape)
                    optics { copy(blurRadius = OpticalSizeValue.Fixed(blur)) }
                    specularIntensity(rim)
                    // The rim setting is the only edge; drop the outline and band every style inherits from Regular.
                    edgeOutline(Color.Transparent, 0.dp)
                    rimHighlight(0f, 0.dp, 0f)
                    // Haze can still skip blur after a shader failure or over its render budget; cover sharp content then.
                    fallbackColor(fallback)
                    tint(base.copy(alpha = alpha))
                }
            }
            Modifier.hazeGlass(HazeInput.Sources(hazeState), style)
        } else {
            val rimColor = if (colors.surface.luminance() < 0.5f) Color.White else colors.outline
            Modifier
                .background(fallback, shape)
                .border(1.dp, rimColor.copy(alpha = rim), shape)
        }
    }
    // Dialogs composed outside a Surface would otherwise draw unstyled text in the default black.
    CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
        Box(modifier.then(glass), content = content)
    }
}

/** The tint the glass settings ask for, before it is made readable. */
fun glassTint(settings: AppearanceSettings, colors: ColorScheme): Color =
    if (settings.glassTint) colors.primary else colors.surface

/**
 * The lowest whole percent at which [ColorScheme.onSurface] meets WCAG AA on real glass tinted with [tint]
 * over [BLURRED_BACKDROPS]. Glass bars draw all text and icons in onSurface; see [glassBarColors].
 */
fun glassTextFloor(scheme: ColorScheme, tint: Color): Int {
    val texts = listOf(scheme.onSurface)
    return (0..100).firstOrNull { percent ->
        val alpha = percent / 100f
        isReadableGlass(readableFill(tint, scheme.surface, texts, alpha, BLURRED_BACKDROPS), texts, alpha, BLURRED_BACKDROPS)
    } ?: 100
}

/** Top bar colors on glass: transparent, with every title and icon in onSurface. */
@Composable
fun glassBarColors(): TopAppBarColors {
    val onSurface = MaterialTheme.colorScheme.onSurface
    return TopAppBarDefaults.topAppBarColors(
        containerColor = Color.Transparent,
        scrolledContainerColor = Color.Transparent,
        navigationIconContentColor = onSurface,
        titleContentColor = onSurface,
        actionIconContentColor = onSurface,
    )
}

/** What real glass shows behind its tint: blurred content, which averages toward mid tones. */
internal val BLURRED_BACKDROPS = listOf(0.15f, 0.85f).map { luminance ->
    Color(luminance, luminance, luminance, colorSpace = ColorSpaces.LinearSrgb).convert(ColorSpaces.Srgb)
}

/** What the fallback fill covers: sharp content of any color. */
internal val SHARP_BACKDROPS = listOf(Color.White, Color.Black)

/** The fallback fill's lowest alpha, where the surface keeps text readable over [SHARP_BACKDROPS]; see PaletteTest. */
internal const val FALLBACK_MIN_ALPHA = 0.91f

/** The alpha the fallback fill draws at for a stored opacity percent: the user's range scaled above [FALLBACK_MIN_ALPHA]. */
fun fallbackAlpha(opacityPercent: Int): Float = FALLBACK_MIN_ALPHA + (1f - FALLBACK_MIN_ALPHA) * opacityPercent / 100f

/**
 * Glass without blur: [tint] made readable over [SHARP_BACKDROPS] at [fallbackAlpha]. Sharp content shows through,
 * so it is denser than real glass and checks both onSurface and onSurfaceVariant.
 */
internal fun fallbackFill(tint: Color, scheme: ColorScheme, opacityPercent: Int): Color {
    val alpha = fallbackAlpha(opacityPercent)
    val texts = listOf(scheme.onSurface, scheme.onSurfaceVariant)
    return readableFill(tint, scheme.surface, texts, alpha, SHARP_BACKDROPS).copy(alpha = alpha)
}

/**
 * Moves [tint] toward [surface] until every [texts] color meets WCAG AA on the fill drawn at [alpha] over each
 * of [backdrops]. The surface itself passes at the minimum opacity for its backdrops.
 */
internal fun readableFill(tint: Color, surface: Color, texts: List<Color>, alpha: Float, backdrops: List<Color>): Color {
    var fraction = 0f
    while (fraction < 1f && !isReadableGlass(lerp(tint, surface, fraction), texts, alpha, backdrops)) fraction += 0.05f
    return lerp(tint, surface, fraction.coerceAtMost(1f))
}

internal fun isReadableGlass(fill: Color, texts: List<Color>, alpha: Float, backdrops: List<Color>): Boolean =
    backdrops.all { behind ->
        val composite = fill.copy(alpha = alpha).compositeOver(behind)
        texts.all { contrast(it, composite) >= 4.5f }
    }

/**
 * Marks the content that glass surfaces blur, drawn over [color]. The color must be inside the source: glass
 * scales its tint by the alpha of what it samples, so over a transparent source it shows the sharp content beneath.
 */
fun Modifier.glassSource(hazeState: HazeState, color: Color): Modifier = hazeSource(hazeState).background(color)

/**
 * Whether glass really blurs. Haze draws glass with runtime shaders, which need Android 13 and a hardware
 * canvas; without them it draws sharp content under the tint. Battery saver and disabled animations also
 * turn blur off.
 */
internal fun glassBlurAvailable(sdkInt: Int, hardwareAccelerated: Boolean, powerSave: Boolean, animations: Boolean) =
    sdkInt >= Build.VERSION_CODES.TIRAMISU && hardwareAccelerated && !powerSave && animations

/** [glassBlurAvailable] for this window, updated when battery saver or the lifecycle changes. */
@Composable
fun rememberFullGlassAvailable(): Boolean {
    val hardwareAccelerated = LocalView.current.isHardwareAccelerated
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || !hardwareAccelerated) return false
    val context = LocalContext.current
    val power = remember(context) { context.getSystemService(PowerManager::class.java) }
    var powerSave by remember(power) { mutableStateOf(power.isPowerSaveMode) }
    DisposableEffect(context, power) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                powerSave = power.isPowerSaveMode
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    // The animator scale has no change broadcast; read it again on every lifecycle change and when
    // battery saver, which can turn animations off, changes.
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val animations = remember(lifecycle, powerSave) { ValueAnimator.areAnimatorsEnabled() }
    return glassBlurAvailable(Build.VERSION.SDK_INT, hardwareAccelerated, powerSave, animations)
}
