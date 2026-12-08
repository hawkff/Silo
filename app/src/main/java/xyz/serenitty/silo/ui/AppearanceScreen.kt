@file:OptIn(ExperimentalMaterial3Api::class)

package xyz.serenitty.silo.ui

import android.os.Build
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberSliderState
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.rememberHazeState
import xyz.serenitty.silo.R
import xyz.serenitty.silo.ui.theme.AppearanceSettings
import xyz.serenitty.silo.ui.theme.GlassSurface
import xyz.serenitty.silo.ui.theme.glassSource
import xyz.serenitty.silo.ui.theme.glassBarColors
import xyz.serenitty.silo.ui.theme.Palette
import xyz.serenitty.silo.ui.theme.ThemeMode
import xyz.serenitty.silo.ui.theme.colorScheme
import kotlin.math.roundToInt

private val DYNAMIC_COLOR = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

// Material's opacity for disabled content.
internal const val DISABLED_ALPHA = 0.38f

@Composable
fun AppearanceScreen(onBack: () -> Unit, onOpenAppIcon: () -> Unit, onOpenGlass: () -> Unit) {
    val context = LocalContext.current
    val settings = AppearanceSettings.get(context)
    val hazeState = rememberHazeState()
    AppearanceScaffold(R.string.appearance, hazeState, onBack) { padding ->
        LazyColumn(
            Modifier
                .fillMaxSize()
                .glassSource(hazeState, MaterialTheme.colorScheme.background),
            contentPadding = padding,
        ) {
            item { SectionHeader(R.string.appearance_theme) }
            item { ModeSelector(settings) }
            item { PaletteSelector(settings) }
            item {
                SwitchRow(R.string.pure_black, R.string.pure_black_summary, settings.pureBlack) { settings.pureBlack = it }
            }
            if (DYNAMIC_COLOR && settings.palette != Palette.MATERIAL_YOU) {
                item {
                    SwitchRow(R.string.blend_wallpaper, R.string.blend_wallpaper_summary, settings.blendWithWallpaper) {
                        settings.blendWithWallpaper = it
                    }
                }
            }
            item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
            item {
                val icon = remember { LauncherIcon.current(context) }
                InfoRow(R.string.app_icon, stringResource(icon.label), onClick = onOpenAppIcon)
            }
            item {
                InfoRow(R.string.glass, stringResource(if (settings.glassEnabled) R.string.on else R.string.off), onClick = onOpenGlass)
            }
        }
    }
}

/** A screen under Appearance: a glass top bar with a back button over content marked with [hazeState]. */
@Composable
internal fun AppearanceScaffold(
    @StringRes title: Int,
    hazeState: HazeState,
    onBack: () -> Unit,
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        topBar = {
            GlassSurface(hazeState, BarShape) {
                TopAppBar(
                    title = { Text(stringResource(title)) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(painterResource(R.drawable.ic_arrow_back_24dp), stringResource(R.string.back))
                        }
                    },
                    colors = glassBarColors(),
                )
            }
        },
        content = content,
    )
}

@Composable
internal fun SectionHeader(@StringRes title: Int) {
    Text(
        stringResource(title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 8.dp)
            .semantics { heading() },
    )
}

@Composable
internal fun Note(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun ModeSelector(settings: AppearanceSettings) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        ThemeMode.entries.forEachIndexed { index, mode ->
            SegmentedButton(
                selected = settings.themeMode == mode,
                onClick = { settings.themeMode = mode },
                shape = SegmentedButtonDefaults.itemShape(index, ThemeMode.entries.size),
            ) { Text(stringResource(mode.label)) }
        }
    }
}

@Composable
private fun PaletteSelector(settings: AppearanceSettings) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    Column(Modifier.selectableGroup()) {
        for (palette in Palette.entries) {
            val selected = settings.palette == palette
            val swatches = remember(context, palette, dark, settings.blendWithWallpaper) {
                colorScheme(context, palette, dark, pureBlack = false, blend = settings.blendWithWallpaper)
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .selectable(selected = selected, role = Role.RadioButton, onClick = { settings.palette = palette })
                    .heightIn(min = 56.dp)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected, onClick = null)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(palette.label), style = MaterialTheme.typography.bodyLarge)
                    if (palette == Palette.MATERIAL_YOU && !DYNAMIC_COLOR) {
                        Text(
                            stringResource(R.string.palette_material_you_unavailable),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                for (color in listOf(swatches.primary, swatches.secondary, swatches.tertiary)) {
                    Box(
                        Modifier
                            .padding(start = 4.dp)
                            .size(20.dp)
                            .clip(CircleShape)
                            .background(color)
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape)
                    )
                }
            }
        }
    }
}

@Composable
internal fun SwitchRow(
    @StringRes title: Int,
    @StringRes summary: Int,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).alpha(if (enabled) 1f else DISABLED_ALPHA)) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(summary),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(16.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
internal fun SliderRow(
    @StringRes title: Int,
    @StringRes format: Int,
    value: Int,
    range: IntRange,
    enabled: Boolean = true,
    onChange: (Int) -> Unit,
) {
    val label = stringResource(title)
    val valueText = stringResource(format, value)
    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        Row(Modifier.alpha(if (enabled) 1f else DISABLED_ALPHA), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(valueText, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val state = key(range) { rememberSliderState(value.toFloat(), trackRange = range.first.toFloat()..range.last.toFloat()) }
        Slider(
            state,
            onValueChange = {
                state.value = it
                onChange(it.roundToInt())
            },
            enabled = enabled,
            modifier = Modifier.semantics {
                contentDescription = label
                stateDescription = valueText
            },
        )
    }
}
