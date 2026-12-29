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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.kyant.backdrop.backdrops.LayerBackdrop
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.kyant.backdrop.drawBackdrop
import com.kyant.backdrop.effects.blur
import com.kyant.backdrop.effects.lens
import com.kyant.backdrop.highlight.Highlight

internal val LocalGlassBlurAvailable = compositionLocalOf { false }

/** One recording per scrolling scene. A null backdrop skips recording altogether. */
@Composable
fun rememberGlassBackdrop(): LayerBackdrop? {
    val settings = AppearanceSettings.get(LocalContext.current)
    if (!LocalGlassBlurAvailable.current) return null
    val needsCapture by remember(settings) {
        derivedStateOf { settings.glassBlur > 0 && settings.glassOpacity < 100 }
    }
    return if (needsCapture) rememberLayerBackdrop() else null
}

fun Modifier.glassSource(backdrop: LayerBackdrop?, color: Color): Modifier =
    (if (backdrop == null) this else layerBackdrop(backdrop)).background(color)

/** Sheets and dialogs have separate windows. Keep the underlying app list out of them. */
@Composable
fun DialogSurface(
    shape: RoundedCornerShape,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
        Box(modifier.background(colors.surfaceContainer, shape), content = content)
    }
}

@Composable
fun GlassSurface(
    backdrop: LayerBackdrop?,
    modifier: Modifier = Modifier,
    floating: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val settings = AppearanceSettings.get(LocalContext.current)
    val colors = MaterialTheme.colorScheme
    val shape = if (floating) CircleShape else RectangleShape
    val surface = if (floating) modifier.shadow(3.dp, shape, clip = false) else modifier
    val glass = if (!settings.glassEnabled) {
        surface.background(colors.surfaceContainer, shape)
    } else {
        val rim = settings.glassRim / 100f
        val tinted = settings.glassTint
        val tint = if (tinted) colors.primary else colors.surface
        val opacity = settings.glassOpacity
        val edge = if (colors.surface.luminance() < 0.5f) Color.White else colors.outline
        val fill = if (!LocalGlassBlurAvailable.current || settings.glassBlur == 0) {
            remember(tint, colors, opacity) { fallbackFill(tint, colors, opacity) }
        } else {
            val floor = remember(colors, tinted) { glassTextFloor(colors, tinted) }
            remember(tint, colors, opacity, floor) {
                val alpha = maxOf(opacity, floor) / 100f
                readableFill(tint, colors.surface, listOf(colors.onSurface), alpha).copy(alpha = alpha)
            }
        }
        val plate = if (backdrop == null) {
            val flat = surface.background(fill, shape)
            if (floating) flat.border(1.dp, edge.copy(alpha = rim * 0.55f), shape) else flat
        } else {
            val radius = settings.glassBlur.dp
            val glint = remember(rim) { Highlight(width = 1.dp, alpha = rim) }
            surface.drawBackdrop(
                backdrop = backdrop,
                shape = { shape },
                effects = {
                    blur(radius.toPx())
                    // Only the small floating capsule needs a lens. Kyant skips it before Android 13.
                    if (floating) lens(14.dp.toPx(), 18.dp.toPx(), depthEffect = true)
                },
                highlight = if (floating && rim > 0f) ({ glint }) else null,
                shadow = null,
                // Content can be missing on the first frame, before the source has coordinates.
                onDrawBehind = { drawRect(colors.surface) },
                onDrawSurface = { drawRect(fill) },
            )
        }
        if (floating || rim == 0f) plate else plate.drawWithContent {
            drawContent()
            val y = size.height - 0.5f
            drawLine(edge.copy(alpha = rim * 0.45f), Offset(0f, y), Offset(size.width, y), 1f)
        }
    }
    CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
        Box(glass, content = content)
    }
}

/** Leave room for a visible accent even at the lowest opacity. */
fun glassTextFloor(scheme: ColorScheme, tinted: Boolean): Int {
    val texts = listOf(scheme.onSurface)
    val base = if (tinted) lerp(scheme.surface, scheme.primary, 0.15f) else scheme.surface
    return (0..100).firstOrNull { isReadableGlass(base, texts, it / 100f) } ?: 100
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

// A blur over a solid patch of an app icon can still be pure black or white.
private val BACKDROPS = listOf(Color.White, Color.Black)

internal const val FALLBACK_MIN_ALPHA = 0.97f

/** The alpha the fallback fill draws at for a stored opacity percent: the user's range scaled above [FALLBACK_MIN_ALPHA]. */
fun fallbackAlpha(opacityPercent: Int): Float = FALLBACK_MIN_ALPHA + (1f - FALLBACK_MIN_ALPHA) * opacityPercent / 100f

/** Without blur, keep a denser fill over the sharp content. */
internal fun fallbackFill(tint: Color, scheme: ColorScheme, opacityPercent: Int): Color {
    val alpha = fallbackAlpha(opacityPercent)
    val texts = listOf(scheme.onSurface, scheme.onSurfaceVariant)
    return readableFill(tint, scheme.surface, texts, alpha).copy(alpha = alpha)
}

/** Move the tint toward the surface until all text meets WCAG AA. */
internal fun readableFill(tint: Color, surface: Color, texts: List<Color>, alpha: Float): Color {
    var fraction = 0f
    while (fraction < 1f && !isReadableGlass(lerp(tint, surface, fraction), texts, alpha)) fraction += 0.05f
    return lerp(tint, surface, fraction.coerceAtMost(1f))
}

private fun isReadableGlass(fill: Color, texts: List<Color>, alpha: Float): Boolean =
    BACKDROPS.all { behind ->
        val composite = fill.copy(alpha = alpha).compositeOver(behind)
        texts.all { contrast(it, composite) >= 4.5f }
    }

/** Android 12 supports hardware blur. Android 13 adds refraction. */
internal fun glassBlurAvailable(sdkInt: Int, hardwareAccelerated: Boolean, powerSave: Boolean, animations: Boolean) =
    sdkInt >= Build.VERSION_CODES.S && hardwareAccelerated && !powerSave && animations

/** [glassBlurAvailable] for this window, updated when battery saver or the lifecycle changes. */
@Composable
internal fun rememberGlassBlurAvailable(): Boolean {
    val hardwareAccelerated = LocalView.current.isHardwareAccelerated
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !hardwareAccelerated) return false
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
