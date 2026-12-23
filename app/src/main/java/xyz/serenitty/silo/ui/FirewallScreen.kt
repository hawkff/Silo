package xyz.serenitty.silo.ui

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.serenitty.silo.R
import xyz.serenitty.silo.firewall.Firewall
import xyz.serenitty.silo.firewall.FirewallPairingService
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.services.ShelterService
import xyz.serenitty.silo.ui.theme.glassSource
import xyz.serenitty.silo.util.Utility

/** Sets up the firewall's helper and turns the firewall on again after a restart. */
@Composable
fun FirewallScreen(workService: IShelterService?, onTurnOn: () -> Unit, onBack: () -> Unit) {
    val activity = LocalActivity.current!!
    // Raised to read everything again.
    var generation by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        generation++
        onPauseOrDispose { }
    }
    val installed = remember(generation) { Firewall.isHelperInstalled(activity) }
    val setUp = remember(generation, Firewall.changes) { Firewall.isSetUp(activity) }
    var blocked by remember { mutableStateOf<Int?>(null) }
    var off by remember { mutableStateOf(false) }
    LaunchedEffect(generation, Firewall.changes, workService) {
        blocked = withContext(Dispatchers.IO) {
            try {
                workService?.let {
                    off = Firewall.isOff(it, activity)
                    it.firewallPackages.size
                }
            } catch (e: Exception) {
                null
            }
        }
    }
    val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { startPairing(activity) }
    val hazeState = rememberHazeState()
    AppearanceScaffold(R.string.firewall, hazeState, onBack) { padding ->
        LazyColumn(
            Modifier
                .fillMaxSize()
                .glassSource(hazeState, MaterialTheme.colorScheme.background),
            contentPadding = padding,
        ) {
            item { Note(stringResource(R.string.firewall_about)) }
            item { Note(stringResource(R.string.firewall_limits)) }
            if (!Firewall.supported) {
                item { Note(stringResource(R.string.firewall_unsupported)) }
                return@LazyColumn
            }
            item { SectionHeader(R.string.firewall_setup) }
            item {
                InfoRow(R.string.firewall_install, stringResource(
                    if (installed) R.string.firewall_installed else R.string.firewall_install_summary), enabled = !installed) {
                    Firewall.installHelper(activity, object : InstallReply() {
                        override fun onResult(result: Int) = ContextCompat.getMainExecutor(activity).execute {
                            generation++
                            if (result == ShelterService.RESULT_CANNOT_COPY) {
                                Toast.makeText(activity, R.string.firewall_install_failed, Toast.LENGTH_LONG).show()
                            }
                        }
                    })
                }
            }
            item {
                InfoRow(R.string.firewall_pair, stringResource(
                    if (setUp) R.string.firewall_pair_done else R.string.firewall_pair_summary), enabled = installed) {
                    notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            if (setUp) {
                item { SectionHeader(R.string.firewall_blocked_apps) }
                item {
                    val count = blocked
                    InfoRow(if (off) R.string.firewall_turn_on else R.string.firewall_status, when {
                        count == null -> stringResource(R.string.work_security_unavailable)
                        off -> stringResource(R.string.firewall_off_summary)
                        count == 0 -> stringResource(R.string.firewall_none_blocked)
                        else -> pluralStringResource(R.plurals.firewall_blocked_count, count, count)
                    }, enabled = count != null, onClick = if (off) onTurnOn else null)
                }
            }
        }
    }
}

private fun startPairing(activity: Activity) {
    if (!Utility.canNotify(activity, Utility.IMPORTANT_CHANNEL)) {
        Toast.makeText(activity, R.string.firewall_needs_notifications, Toast.LENGTH_LONG).show()
        return
    }
    // The setting itself can read as off to apps when it's on. Android opens a stand-in page while it is off.
    val page = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).resolveActivity(activity.packageManager)
    val developer = page != null && "Disabled" !in page.className
    if (developer) FirewallPairingService.ask(activity)
    else Toast.makeText(activity, R.string.firewall_needs_developer_options, Toast.LENGTH_LONG).show()
    openSettings(activity, if (developer) Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS else Settings.ACTION_DEVICE_INFO_SETTINGS)
}

private fun openSettings(context: Context, action: String) {
    // Android's Settings scrolls to this switch and highlights it.
    val key = "toggle_adb_wireless"
    val intent = Intent(action).putExtra(":settings:fragment_args_key", key)
        .putExtra(":settings:show_fragment_args", Bundle().apply { putString(":settings:fragment_args_key", key) })
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, R.string.firewall_needs_developer_options, Toast.LENGTH_LONG).show()
    }
}

/** The network choice for an app that is about to be installed in Work. */
@Composable
fun AllowNetworkCheckbox(allowed: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(value = allowed, role = Role.Checkbox, onValueChange = onChange).heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.allow_network), style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
        Checkbox(checked = allowed, onCheckedChange = null)
    }
}
