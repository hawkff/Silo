@file:OptIn(ExperimentalMaterial3Api::class)

package xyz.serenitty.silo.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.rememberHazeState
import xyz.serenitty.silo.R
import xyz.serenitty.silo.ui.theme.AppearanceSettings
import xyz.serenitty.silo.ui.theme.GlassSurface
import xyz.serenitty.silo.ui.theme.fallbackAlpha
import xyz.serenitty.silo.ui.theme.glassBarColors
import xyz.serenitty.silo.ui.theme.glassSource
import xyz.serenitty.silo.ui.theme.glassTextFloor
import xyz.serenitty.silo.ui.theme.glassTint
import xyz.serenitty.silo.ui.theme.rememberFullGlassAvailable
import kotlin.math.roundToInt

// The preview stays in view only when at least this much room is left for the controls below it.
private val MIN_CONTROLS_HEIGHT = 240.dp
private val PREVIEW_HEIGHT = 280.dp
private val PREVIEW_MARGIN = 16.dp

@Composable
fun GlassScreen(onBack: () -> Unit) {
    val settings = AppearanceSettings.get(LocalContext.current)
    val hazeState = rememberHazeState()
    val fullGlass = rememberFullGlassAvailable()
    AppearanceScaffold(R.string.glass, hazeState, onBack) { padding ->
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .glassSource(hazeState, MaterialTheme.colorScheme.background)
                .padding(padding)
        ) {
            // A short window scrolls the preview away with the controls rather than squeezing its bars together.
            val sticky = maxHeight >= PREVIEW_HEIGHT + PREVIEW_MARGIN * 2 + MIN_CONTROLS_HEIGHT
            Column {
                if (sticky) GlassPreview()
                LazyColumn(Modifier.weight(1f)) {
                    if (!sticky) item { GlassPreview() }
                    item { SwitchRow(R.string.glass, R.string.glass_summary, settings.glassEnabled) { settings.glassEnabled = it } }
                    if (settings.glassEnabled) glassControls(settings, blurred = fullGlass && settings.glassBlur > 0, fullGlass)
                }
            }
        }
    }
}

/**
 * The glass options. With blur, opacity starts at this theme's readable floor. Without it, bars use the denser
 * fallback fill, so the note gives the opacity they really draw at. The stored values stay as set either way.
 */
private fun LazyListScope.glassControls(settings: AppearanceSettings, blurred: Boolean, blurAvailable: Boolean) {
    item {
        if (blurred) {
            val colors = MaterialTheme.colorScheme
            val tint = glassTint(settings, colors)
            val floor = remember(colors, tint) { glassTextFloor(colors, tint) }
            SliderRow(R.string.glass_opacity, R.string.value_percent, settings.glassOpacity.coerceAtLeast(floor),
                floor..AppearanceSettings.GLASS_OPACITY_RANGE.last) { settings.glassOpacity = it }
        } else {
            SliderRow(R.string.glass_opacity, R.string.value_percent, settings.glassOpacity,
                AppearanceSettings.GLASS_OPACITY_RANGE) { settings.glassOpacity = it }
        }
    }
    item {
        if (blurred) {
            Note(stringResource(R.string.glass_opacity_note))
        } else {
            Note(stringResource(R.string.glass_opacity_fallback, (fallbackAlpha(settings.glassOpacity) * 100).roundToInt()))
        }
    }
    item {
        SliderRow(R.string.glass_blur, R.string.value_dp, settings.glassBlur, AppearanceSettings.GLASS_BLUR_RANGE,
            enabled = blurAvailable) { settings.glassBlur = it }
    }
    item {
        SliderRow(R.string.glass_rim, R.string.value_percent, settings.glassRim,
            AppearanceSettings.GLASS_RIM_RANGE) { settings.glassRim = it }
    }
    item { SwitchRow(R.string.glass_tint, R.string.glass_tint_summary, settings.glassTint) { settings.glassTint = it } }
    item { Note(stringResource(R.string.glass_fallback_note)) }
}

/** The main screen in miniature, drawn by the same glass code with the current settings: bar, app rows, profile tabs. */
@Composable
private fun GlassPreview() {
    val colors = MaterialTheme.colorScheme
    val hazeState = rememberHazeState()
    var workTab by remember { mutableStateOf(false) }
    val description = stringResource(R.string.glass_preview)
    val shape = RoundedCornerShape(24.dp)
    // Labelled but not cleared, so TalkBack can still scroll the rows and switch tabs.
    Box(
        Modifier
            .padding(PREVIEW_MARGIN)
            .fillMaxWidth()
            .height(PREVIEW_HEIGHT)
            .clip(shape)
            .border(1.dp, colors.outlineVariant, shape)
            .semantics { contentDescription = description }
    ) {
        // Rows start under the bar so the blur has content to work on before any scrolling.
        LazyColumn(
            Modifier.fillMaxSize().glassSource(hazeState, colors.background),
            contentPadding = PaddingValues(top = 32.dp, bottom = 80.dp),
        ) {
            items(12) { row ->
                val accent = listOf(colors.primary, colors.tertiary, colors.secondary, colors.error)[row % 4]
                SampleAppRow(accent, nameWidth = listOf(0.55f, 0.4f, 0.7f, 0.5f, 0.35f)[row % 5])
            }
        }
        GlassSurface(hazeState, BarShape) {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                colors = glassBarColors(),
                windowInsets = WindowInsets(0),
            )
        }
        ProfileBar(hazeState, workTab, onSelect = { workTab = it }, modifier = Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun SampleAppRow(accent: Color, nameWidth: Float) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(accent))
        Spacer(Modifier.width(16.dp))
        Column {
            Box(Modifier.fillMaxWidth(nameWidth).height(12.dp).clip(CircleShape).background(colors.onSurface))
            Spacer(Modifier.height(8.dp))
            Box(Modifier.fillMaxWidth(nameWidth * 0.6f).height(8.dp).clip(CircleShape).background(colors.onSurfaceVariant))
        }
    }
}
