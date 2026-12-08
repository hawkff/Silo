package xyz.serenitty.silo.ui

import android.graphics.drawable.Drawable
import androidx.appcompat.content.res.AppCompatResources
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import dev.chrisbanes.haze.rememberHazeState
import xyz.serenitty.silo.R
import xyz.serenitty.silo.ui.theme.glassSource

// Shrinks to the option's width on narrow screens.
private val ICON_SIZE = 96.dp

@Composable
fun AppIconScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val hazeState = rememberHazeState()
    var current by remember { mutableStateOf(LauncherIcon.current(context)) }
    var chosen by rememberSaveable { mutableStateOf(current) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    val sizePx = with(LocalDensity.current) { ICON_SIZE.roundToPx() }
    val colors = MaterialTheme.colorScheme
    // The system masks adaptive icons into the launcher's shape when they draw.
    val icons = remember(sizePx) {
        LauncherIcon.entries.associateWith { AppCompatResources.getDrawable(context, it.icon)!!.toImage(sizePx) }
    }
    AppearanceScaffold(R.string.app_icon, hazeState, onBack) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .glassSource(hazeState, colors.background)
                .verticalScroll(rememberScrollState())
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (icon in LauncherIcon.entries) {
                    IconOption(icons.getValue(icon), stringResource(icon.label), selected = icon == chosen,
                        Modifier.weight(1f)) { chosen = icon }
                }
            }
            Button(onClick = { confirming = true }, enabled = chosen != current, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.app_icon_change_confirm))
            }
        }
    }
    if (confirming) {
        // Android closes a task whose launcher alias gets disabled.
        SiloDialog(
            hazeState,
            title = null,
            text = AnnotatedString(stringResource(R.string.app_icon_change)),
            dismissLabel = stringResource(R.string.cancel),
            onDismiss = { confirming = false },
            confirmLabel = stringResource(R.string.app_icon_change_confirm),
            onConfirm = {
                confirming = false
                current = chosen
                LauncherIcon.select(context, chosen)
            },
        )
    }
}

@Composable
private fun IconOption(image: ImageBitmap, label: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val ring = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent
    // A rounded square frames every launcher mask shape.
    val shape = RoundedCornerShape(16.dp)
    // selectable merges the label into the radio button, so it is announced once.
    Column(
        modifier
            .clip(shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .border(3.dp, ring, shape)
            .padding(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Image(image, contentDescription = null, modifier = Modifier.size(ICON_SIZE))
        Text(label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
}

private fun Drawable.toImage(sizePx: Int): ImageBitmap = toBitmap(sizePx, sizePx).asImageBitmap()
