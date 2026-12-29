@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)

package xyz.serenitty.silo.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import xyz.serenitty.silo.R
import xyz.serenitty.silo.ui.theme.DialogSurface
import xyz.serenitty.silo.util.ApplicationInfoWrapper

private val SheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)

/**
 * One profile's app list. It is active, and loads, reports errors and opens actions, only while it is the
 * [settled] page and its screen is resumed.
 */
@Composable
fun AppList(
    list: AppListState,
    query: String,
    settled: Boolean,
    contentPadding: PaddingValues,
    snackbar: SnackbarHostState,
    onOpenPermissions: (ApplicationInfoWrapper) -> Unit,
) {
    // Selection belongs to this page; it ends when the page leaves the pager.
    DisposableEffect(list) { onDispose { list.cancelSelection() } }
    if (settled) {
        // Lifecycle callbacks, not observed state, so pausing stops the snapshot and closes the sheet at once.
        LifecycleResumeEffect(list) {
            list.onActiveChanged(true)
            onPauseOrDispose { list.onActiveChanged(false) }
        }
    }
    val errorId = list.refreshErrorId
    if (errorId != 0) {
        val message = stringResource(when {
            !list.work -> R.string.app_list_refresh_failed
            list.refreshErrorPaused -> R.string.app_list_work_paused
            else -> R.string.app_list_work_refresh_failed
        })
        val retry = stringResource(R.string.app_list_retry)
        LaunchedEffect(errorId) {
            if (snackbar.showSnackbar(message, retry, duration = SnackbarDuration.Indefinite) == SnackbarResult.ActionPerformed) {
                list.retry()
            }
        }
    }
    val context = LocalContext.current
    val defaultIcon = remember(context) { context.packageManager.defaultActivityIcon.toBitmap().asImageBitmap() }
    val apps = list.apps
    val filtered = remember(apps, query) {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) {
            apps
        } else {
            apps.filter { it.packageName.lowercase().contains(needle) || it.displayLabel.lowercase().contains(needle) }
        }
    }
    val pullState = rememberPullToRefreshState()
    PullToRefreshBox(
        isRefreshing = list.refreshing,
        onRefresh = { list.refresh() },
        state = pullState,
        modifier = Modifier.fillMaxSize(),
        indicator = {
            PullToRefreshDefaults.Indicator(
                state = pullState,
                isRefreshing = list.refreshing,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = contentPadding.calculateTopPadding()),
            )
        },
    ) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = contentPadding) {
            items(filtered, key = { it.packageName }) { app -> AppRow(list, app, defaultIcon) }
            // The snackbar reports load errors and the pull indicator shows loading.
            if (list.loaded && filtered.isEmpty() && !list.refreshing && list.refreshErrorId == 0) {
                item {
                    Text(
                        if (apps.isEmpty()) stringResource(R.string.app_list_empty)
                        else stringResource(R.string.app_list_no_match, query.trim()),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 48.dp),
                    )
                }
            }
        }
    }
    list.menu?.let { AppMenuSheet(list, it, onOpenPermissions) }
    list.cloneChoice?.let { apps ->
        InstallChoiceDialog(
            if (apps.size == 1) stringResource(R.string.install_in_work_title, apps[0].displayLabel)
            else pluralStringResource(R.plurals.install_in_work_title, apps.size, apps.size),
            onDismiss = { list.cloneChoice = null }) { allowed -> list.startClone(apps, !allowed) }
    }
    list.copyWarning?.let { app ->
        var allowed by remember(app) { mutableStateOf(true) }
        SiloDialog(
            title = stringResource(R.string.copy_confirm_title, app.displayLabel),
            text = textResource(R.string.copy_confirm_text),
            dismissLabel = stringResource(R.string.cancel),
            onDismiss = { list.copyWarning = null },
            confirmLabel = stringResource(R.string.copy_confirm),
            onConfirm = { list.copy(app, !allowed) },
            controls = { if (list.work && list.choosesNetwork) AllowNetworkCheckbox(allowed) { allowed = it } },
        )
    }
    list.restartFreezeWarning?.let { app ->
        SiloDialog(
            title = stringResource(R.string.restart_freeze_confirm_title, app.displayLabel),
            text = textResource(R.string.restart_freeze_confirm_text),
            dismissLabel = stringResource(R.string.cancel),
            onDismiss = { list.restartFreezeWarning = null },
            confirmLabel = stringResource(R.string.always_on_vpn_confirm),
            onConfirm = { list.setRestartFreeze(app, true) },
        )
    }
    list.miuiCloneWarning?.let { apps ->
        SiloDialog(
            title = null,
            text = textResource(R.string.miui_cannot_clone),
            dismissLabel = stringResource(android.R.string.ok),
            onDismiss = { list.miuiCloneWarning = null },
            confirmLabel = stringResource(R.string.continue_anyway),
            onConfirm = { list.cloneAnyway(apps) },
        )
    }
}

/** Asks before an app comes to Work, with the choice whether it gets network access. */
@Composable
fun InstallChoiceDialog(title: String, onDismiss: () -> Unit, onInstall: (allowNetwork: Boolean) -> Unit) {
    var allowed by remember { mutableStateOf(true) }
    SiloDialog(
        title = title,
        text = textResource(R.string.install_in_work_text),
        dismissLabel = stringResource(R.string.cancel),
        onDismiss = onDismiss,
        confirmLabel = stringResource(R.string.install),
        onConfirm = { onInstall(allowed) },
        controls = { AllowNetworkCheckbox(allowed) { allowed = it } },
    )
}

@Composable
private fun AppRowIcon(list: AppListState, app: ApplicationInfoWrapper, defaultIcon: ImageBitmap) {
    // The shared icon map changes whenever any package's icon arrives.
    val bitmap by remember(list, app.packageName) { derivedStateOf { list.icons[app.packageName] } }
    if (bitmap == null) {
        LaunchedEffect(list, app.packageName, list.iconGeneration) { list.loadIcon(app) }
    }
    val icon = remember(bitmap) { bitmap?.asImageBitmap() } ?: defaultIcon
    Image(icon, contentDescription = null, modifier = Modifier.size(48.dp))
}

@Composable
private fun AppRow(list: AppListState, app: ApplicationInfoWrapper, defaultIcon: ImageBitmap) {
    val order = if (list.selecting) list.selection.indexOfFirst { it.packageName == app.packageName } + 1 else 0
    val colors = MaterialTheme.colorScheme
    val background = when {
        order > 0 -> colors.secondaryContainer
        app.isHidden -> colors.surfaceContainerHighest
        else -> Color.Transparent
    }
    val primaryText = if (order > 0) colors.onSecondaryContainer else colors.onSurface
    val secondaryText = if (order > 0) colors.onSecondaryContainer else colors.onSurfaceVariant
    Row(
        Modifier
            .fillMaxWidth()
            .background(background)
            .combinedClickable(
                onClickLabel = if (list.selecting) null else stringResource(R.string.app_actions),
                onLongClickLabel = if (!list.selecting) stringResource(R.string.select) else null,
                onClick = { if (list.selecting) list.toggleSelection(app) else list.openMenu(app) },
                onLongClick = { list.startSelection(app) },
            )
            .semantics { if (list.selecting) selected = order > 0 }
            .heightIn(min = 72.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppRowIcon(list, app, defaultIcon)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                if (app.isHidden) stringResource(R.string.list_item_disabled, app.displayLabel) else app.displayLabel,
                style = MaterialTheme.typography.titleMedium,
                color = primaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                app.packageName,
                style = MaterialTheme.typography.bodySmall,
                color = secondaryText,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (order > 0) {
            Box(
                // Grows with the font size.
                Modifier
                    .padding(start = 16.dp)
                    .sizeIn(minWidth = 24.dp, minHeight = 24.dp)
                    .clip(CircleShape)
                    .background(colors.primary)
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(order.toString(), color = colors.onPrimary, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun AppMenuSheet(
    list: AppListState,
    menu: AppMenu,
    onOpenPermissions: (ApplicationInfoWrapper) -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = { list.menu = null },
        // Show every action at once, like the context menu it replaces.
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Color.Transparent,
        dragHandle = null,
        // The surface reaches the screen bottom; its content keeps clear of the navigation bar.
        contentWindowInsets = { BottomSheetDefaults.modalWindowInsets.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal) },
    ) {
        DialogSurface(SheetShape) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(bottom = 16.dp)
            ) {
                BottomSheetDefaults.DragHandle(Modifier.align(Alignment.CenterHorizontally))
                // Name the app and its profile before any action.
                Column(
                    Modifier
                        .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp)
                        .semantics(mergeDescendants = true) { heading() }
                ) {
                    Text(menu.app.displayLabel, style = MaterialTheme.typography.titleLarge)
                    Text(
                        stringResource(if (list.work) R.string.fragment_profile_work else R.string.fragment_profile_main),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                for (item in menu.items) {
                    val checked = item.checked
                    val action = if (checked == null) {
                        Modifier.clickable(role = Role.Button) {
                            if (item.action == AppAction.PERMISSIONS) {
                                list.menu = null
                                onOpenPermissions(menu.app)
                            } else {
                                list.perform(item)
                            }
                        }
                    } else {
                        Modifier.toggleable(value = checked, role = Role.Checkbox) { list.perform(item) }
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .then(action)
                            .heightIn(min = 56.dp)
                            .padding(horizontal = 24.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(item.label), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        if (checked != null) Checkbox(checked = checked, onCheckedChange = null)
                    }
                }
            }
        }
    }
}
