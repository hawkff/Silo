@file:OptIn(ExperimentalMaterial3Api::class)

package xyz.serenitty.silo.ui

import android.graphics.Typeface
import android.net.Uri
import android.text.Spanned
import android.text.style.StyleSpan
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.kyant.backdrop.backdrops.LayerBackdrop
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import xyz.serenitty.silo.R
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.theme.DialogSurface
import xyz.serenitty.silo.ui.theme.GlassSurface
import xyz.serenitty.silo.ui.theme.SiloTheme
import xyz.serenitty.silo.ui.theme.glassBarColors
import xyz.serenitty.silo.ui.theme.glassSource
import xyz.serenitty.silo.ui.theme.profileIndicatorColors
import xyz.serenitty.silo.ui.theme.rememberGlassBackdrop
import xyz.serenitty.silo.util.ApplicationInfoWrapper

/** Main screen state that MainActivity owns and the Compose shell observes. */
class MainShellState {
    var listReady by mutableStateOf(false)
    var workAvailable by mutableStateOf(false)

    /** The confirmed work service while it is alive. */
    var workService by mutableStateOf<IShelterService?>(null)
    var hasSetup by mutableStateOf(false)
    var showAll by mutableStateOf(false)
    var workTab by mutableStateOf(false)

    /** A restart turned the firewall off and the user hasn't answered yet. */
    var firewallOff by mutableStateOf(false)

    /** An APK to install in Work once the user has chosen whether it gets network access. */
    var apkChoice by mutableStateOf<Uri?>(null)

    // Search lives as long as the lists, which reload when the activity is recreated.
    var searching by mutableStateOf(false)
    var query by mutableStateOf("")

    fun closeSearch() {
        searching = false
        query = ""
    }
}

@Serializable
private data object AppsRoute

@Serializable
private data object AppearanceRoute

@Serializable
private data object AppIconRoute

@Serializable
private data object FirewallRoute

@Serializable
private data object GlassRoute

@Serializable
private data class AppPermissionsRoute(val packageName: String, val label: String)

fun setMainShellContent(activity: MainActivity) {
    activity.setContent {
        SiloTheme {
            val navController = rememberNavController()
            NavHost(
                navController,
                startDestination = AppsRoute,
                enterTransition = { fadeIn(tween(180)) },
                exitTransition = { fadeOut(tween(120)) },
            ) {
                composable<AppsRoute> {
                    AppsScreen(activity, onOpenAppearance = { navController.navigate(AppearanceRoute) },
                        onOpenFirewall = { navController.navigate(FirewallRoute) },
                        onOpenPermissions = { navController.navigate(AppPermissionsRoute(it.packageName, it.displayLabel)) })
                }
                composable<AppearanceRoute> {
                    AppearanceScreen(
                        onBack = { navController.popBackStack() },
                        onOpenAppIcon = { navController.navigate(AppIconRoute) },
                        onOpenGlass = { navController.navigate(GlassRoute) },
                    )
                }
                composable<FirewallRoute> {
                    FirewallScreen(activity.shell.workService, activity::turnOnFirewall, onBack = { navController.popBackStack() })
                }
                composable<AppIconRoute> { AppIconScreen(onBack = { navController.popBackStack() }) }
                composable<GlassRoute> { GlassScreen(onBack = { navController.popBackStack() }) }
                composable<AppPermissionsRoute> { entry ->
                    val route = entry.toRoute<AppPermissionsRoute>()
                    AppPermissionsScreen(activity.shell.workService, route.packageName, route.label,
                        onBack = { navController.popBackStack() })
                }
            }
        }
    }
}

private enum class ShellDialog { SHOW_ALL_WARNING, WORK_PROFILE_CONTROLS, WORK_PROFILE_DIRECTIONS, UNFREEZE_ALL }

@Composable
private fun AppsScreen(
    activity: MainActivity,
    onOpenAppearance: () -> Unit,
    onOpenFirewall: () -> Unit,
    onOpenPermissions: (ApplicationInfoWrapper) -> Unit,
) {
    val state = activity.shell
    val lists = listOf(activity.personalApps, activity.workApps)
    val backdrop = rememberGlassBackdrop()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var dialog by rememberSaveable { mutableStateOf<ShellDialog?>(null) }
    val pager = if (state.listReady) rememberPagerState(if (state.workTab) 1 else 0) { lists.size } else null
    // The batch bar and its actions belong to the active page.
    val selecting = lists.firstOrNull { it.selecting && it.active }
    BackHandler(state.searching) { state.closeSearch() }
    // Registered last, so Back ends a selection before it closes search.
    BackHandler(selecting != null) { selecting?.cancelSelection() }
    Scaffold(
        topBar = {
            GlassSurface(backdrop) {
                if (selecting != null) {
                    SelectionTopBar(selecting)
                } else {
                    AppsTopBar(activity, state, onOpenAppearance, onOpenFirewall, onShowDialog = { dialog = it })
                }
            }
        },
        bottomBar = {
            ProfileBar(
                backdrop,
                workTab = pager?.let { it.currentPage == 1 } ?: state.workTab,
                progress = {
                    if (pager != null) pager.currentPage + pager.currentPageOffsetFraction
                    else if (state.workTab) 1f else 0f
                },
                onSelect = { work ->
                    if (pager != null) scope.launch {
                        pager.animateScrollToPage(if (work) 1 else 0, animationSpec = tween(260))
                    }
                },
                modifier = Modifier.navigationBarsPadding(),
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .glassSource(backdrop, MaterialTheme.colorScheme.background)
        ) {
            if (pager == null) {
                // Until the personal profile's service connects.
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            } else {
                LaunchedEffect(pager) {
                    snapshotFlow { pager.settledPage }.collect { activity.onTabSettled(it == 1) }
                }
                HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
                    AppList(
                        lists[page],
                        query = state.query,
                        settled = pager.settledPage == page,
                        contentPadding = padding,
                        snackbar = snackbar,
                        onOpenPermissions = onOpenPermissions,
                    )
                }
            }
        }
    }
    if (state.apkChoice != null) {
        InstallChoiceDialog(stringResource(R.string.install_apk_in_work_title),
            onDismiss = { state.apkChoice = null }, onInstall = activity::installChosenApk)
    } else if (state.firewallOff) {
        SiloDialog(
            title = stringResource(R.string.firewall_off_title),
            text = textResource(R.string.firewall_off_text),
            dismissLabel = stringResource(R.string.firewall_later),
            onDismiss = { state.firewallOff = false },
            confirmLabel = stringResource(R.string.firewall_turn_on),
            onConfirm = activity::turnOnFirewall,
        )
    }
    when (dialog) {
        ShellDialog.SHOW_ALL_WARNING -> SiloDialog(
            title = null,
            text = AnnotatedString(stringResource(R.string.show_all_warning)),
            dismissLabel = stringResource(R.string.cancel),
            onDismiss = { dialog = null },
            confirmLabel = stringResource(R.string.first_run_alert_continue),
            onConfirm = {
                dialog = null
                activity.setShowAll(true)
            },
        )
        ShellDialog.UNFREEZE_ALL -> SiloDialog(
            title = stringResource(R.string.unfreeze_all_title),
            text = AnnotatedString(stringResource(R.string.unfreeze_all_message)),
            dismissLabel = stringResource(R.string.cancel),
            onDismiss = { dialog = null },
            confirmLabel = stringResource(R.string.unfreeze_all_confirm),
            onConfirm = {
                dialog = null
                activity.unfreezeAllWorkApps()
            },
        )
        ShellDialog.WORK_PROFILE_CONTROLS, ShellDialog.WORK_PROFILE_DIRECTIONS -> {
            val workAppsIntent = remember(dialog) {
                if (dialog == ShellDialog.WORK_PROFILE_CONTROLS) activity.resolveWorkAppsIntent() else null
            }
            SiloDialog(
                title = stringResource(R.string.work_profile_controls),
                text = AnnotatedString(stringResource(R.string.work_profile_controls_directions)),
                dismissLabel = stringResource(R.string.close),
                onDismiss = { dialog = null },
                confirmLabel = workAppsIntent?.let { stringResource(R.string.work_profile_controls_show_work_apps) },
                onConfirm = {
                    dialog = if (workAppsIntent != null && activity.showWorkApps(workAppsIntent)) {
                        null
                    } else {
                        ShellDialog.WORK_PROFILE_DIRECTIONS
                    }
                },
            )
        }
        null -> Unit
    }
}

@Composable
private fun AppsTopBar(
    activity: MainActivity,
    state: MainShellState,
    onOpenAppearance: () -> Unit,
    onOpenFirewall: () -> Unit,
    onShowDialog: (ShellDialog) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    TopAppBar(
        title = {
            if (state.searching) {
                val focus = remember { FocusRequester() }
                TextField(
                    value = state.query,
                    onValueChange = { state.query = it },
                    placeholder = { Text(stringResource(R.string.search)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    // On the glass bar, text uses only onSurface.
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedPlaceholderColor = MaterialTheme.colorScheme.onSurface,
                        unfocusedPlaceholderColor = MaterialTheme.colorScheme.onSurface,
                    ),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
                LaunchedEffect(Unit) { focus.requestFocus() }
            } else {
                Text(stringResource(R.string.app_name))
            }
        },
        navigationIcon = {
            if (state.searching) {
                IconButton(onClick = state::closeSearch) {
                    Icon(painterResource(R.drawable.ic_close_24dp), stringResource(R.string.close_search))
                }
            }
        },
        actions = {
            if (!state.searching) {
                IconButton(onClick = { state.searching = true }) {
                    Icon(painterResource(R.drawable.ic_search_tinted_24dp), stringResource(R.string.search))
                }
            }
            IconButton(onClick = activity::freezeAll) {
                Icon(painterResource(R.drawable.ic_freeze_all_24dp), stringResource(R.string.freeze_all))
            }
            IconButton(onClick = activity::openSettings, enabled = state.workAvailable) {
                Icon(painterResource(R.drawable.ic_settings_tinted_24dp), stringResource(R.string.settings))
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(painterResource(R.drawable.ic_more_vert_24dp), stringResource(R.string.more_options))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    if (state.hasSetup) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.work_profile_controls)) }, onClick = {
                            menuOpen = false
                            onShowDialog(ShellDialog.WORK_PROFILE_CONTROLS)
                        })
                    }
                    DropdownMenuItem(text = { Text(stringResource(R.string.create_freeze_all_shortcut)) }, onClick = {
                        menuOpen = false
                        activity.createFreezeAllShortcut()
                    })
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.unfreeze_all)) },
                        enabled = state.workAvailable,
                        onClick = {
                            menuOpen = false
                            onShowDialog(ShellDialog.UNFREEZE_ALL)
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.install_app_to_profile)) },
                        enabled = state.workAvailable,
                        onClick = {
                            menuOpen = false
                            activity.installApkToWork()
                        },
                    )
                    DropdownMenuItem(text = { Text(stringResource(R.string.documents_ui)) }, onClick = {
                        menuOpen = false
                        activity.openDocumentsUi()
                    })
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.show_all)) },
                        trailingIcon = { Checkbox(checked = state.showAll, onCheckedChange = null) },
                        onClick = {
                            menuOpen = false
                            if (state.showAll) activity.setShowAll(false) else onShowDialog(ShellDialog.SHOW_ALL_WARNING)
                        },
                    )
                    DropdownMenuItem(text = { Text(stringResource(R.string.firewall)) }, onClick = {
                        menuOpen = false
                        onOpenFirewall()
                    })
                    DropdownMenuItem(text = { Text(stringResource(R.string.appearance)) }, onClick = {
                        menuOpen = false
                        onOpenAppearance()
                    })
                }
            }
        },
        colors = glassBarColors(),
    )
}

/** The top bar while apps are selected. */
@Composable
private fun SelectionTopBar(list: AppListState) {
    var menuOpen by remember { mutableStateOf(false) }
    TopAppBar(
        title = { Text(pluralStringResource(R.plurals.apps_selected, list.selection.size, list.selection.size)) },
        navigationIcon = {
            IconButton(onClick = list::cancelSelection) {
                Icon(painterResource(R.drawable.ic_close_24dp), stringResource(R.string.cancel))
            }
        },
        actions = {
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(painterResource(R.drawable.ic_more_vert_24dp), stringResource(R.string.more_options))
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    for (item in list.selectionItems()) {
                        DropdownMenuItem(
                            text = { Text(stringResource(item.label)) },
                            trailingIcon = item.checked?.let { { Checkbox(checked = it, onCheckedChange = null) } },
                            onClick = {
                                menuOpen = false
                                list.performOnSelection(item)
                            },
                        )
                    }
                }
            }
        },
        colors = glassBarColors(),
    )
}

@Composable
internal fun ProfileBar(
    backdrop: LayerBackdrop?,
    workTab: Boolean,
    progress: () -> Float,
    onSelect: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(
        modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        val stacked = maxWidth < 252.dp || LocalDensity.current.fontScale > 1.3f
        GlassSurface(backdrop, Modifier.widthIn(max = 296.dp), floating = true) {
            Row(
                Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup().padding(6.dp).drawWithCache {
                    val fill = Brush.verticalGradient(colors.profileIndicatorColors())
                    val radius = CornerRadius(size.height / 2)
                    val half = size.width / 2
                    onDrawBehind {
                        // Stretch between stops without recomposing on every swipe frame.
                        val fraction = progress().coerceIn(0f, 1f)
                        val x = if (layoutDirection == LayoutDirection.Rtl) 1f - fraction else fraction
                        val stretch = half * 0.32f * x * (1f - x)
                        drawRoundRect(fill, Offset(x * half - stretch, 0f), Size(half + stretch * 2, size.height), radius)
                    }
                },
            ) {
                ProfileTab(Modifier.weight(1f), R.drawable.ic_home, R.string.tab_personal, !workTab, stacked) { onSelect(false) }
                ProfileTab(Modifier.weight(1f), R.drawable.ic_work, R.string.tab_work, workTab, stacked) { onSelect(true) }
            }
        }
    }
}

@Composable
private fun ProfileTab(
    modifier: Modifier,
    @DrawableRes icon: Int,
    @StringRes label: Int,
    selected: Boolean,
    stacked: Boolean,
    onClick: () -> Unit,
) {
    val tab = modifier
        .fillMaxHeight()
        .clip(CircleShape)
        .selectable(selected = selected, role = Role.Tab, onClick = onClick)
        .heightIn(min = 48.dp)
        .padding(horizontal = 6.dp, vertical = 4.dp)
    val content = @Composable {
        Icon(painterResource(icon), contentDescription = null, modifier = Modifier.size(22.dp))
        Text(
            stringResource(label),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            textAlign = TextAlign.Center,
        )
    }
    if (stacked) {
        Column(tab, verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) { content() }
    } else {
        Row(
            tab,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) { content() }
    }
}

/** An opaque dialog with optional controls below the message. */
@Composable
fun SiloDialog(
    title: String?,
    text: AnnotatedString,
    dismissLabel: String,
    onDismiss: () -> Unit,
    confirmLabel: String? = null,
    onConfirm: () -> Unit = {},
    controls: @Composable () -> Unit = {},
) {
    BasicAlertDialog(onDismissRequest = onDismiss) {
        DialogSurface(RoundedCornerShape(28.dp)) {
            Column(Modifier.padding(24.dp)) {
                if (title != null) {
                    Text(title, style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(16.dp))
                }
                Text(
                    text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    // Takes only the height the buttons leave.
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                )
                controls()
                FlowRow(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text(dismissLabel) }
                    if (confirmLabel != null) TextButton(onClick = onConfirm) { Text(confirmLabel) }
                }
            }
        }
    }
}

/** A string resource with the bold spans that [stringResource] drops. */
@Composable
fun textResource(@StringRes id: Int): AnnotatedString {
    val text = LocalResources.current.getText(id)
    if (text !is Spanned) return AnnotatedString(text.toString())
    return buildAnnotatedString {
        append(text.toString())
        for (span in text.getSpans(0, text.length, StyleSpan::class.java)) {
            if (span.style and Typeface.BOLD != 0) {
                addStyle(SpanStyle(fontWeight = FontWeight.Bold), text.getSpanStart(span), text.getSpanEnd(span))
            }
        }
    }
}
