@file:OptIn(ExperimentalMaterial3Api::class)

package xyz.serenitty.silo.ui

import android.os.Bundle
import android.util.Log
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.serenitty.silo.R
import xyz.serenitty.silo.ui.theme.GlassSurface
import xyz.serenitty.silo.ui.theme.glassSource
import xyz.serenitty.silo.ui.theme.glassBarColors
import xyz.serenitty.silo.ui.theme.SiloTheme
import xyz.serenitty.silo.ui.theme.applyAppearance

/** Device-wide policies, shown when Silo is the device owner. */
class DeviceOwnerActivity : AppCompatActivity() {
    private lateinit var usbPolicy: UsbFileTransferPolicy

    /** Null while Android can't report the policy. */
    private var restricted by mutableStateOf<Boolean?>(null)

    /** A string resource, or 0 without an error. */
    private var error by mutableIntStateOf(0)

    /** The change waiting for confirmation: true to restrict, false to clear. */
    private var pendingChange by mutableStateOf<Boolean?>(null)

    private lateinit var deviceApps: DeviceOwnerApps

    /** Null until read, or when Android can't report them. */
    private var apps by mutableStateOf<List<DeviceOwnerApps.App>?>(null)

    /** Whether apps are being read or changed; the app switches wait for it. */
    private var appsBusy by mutableStateOf(false)

    // A read asked for while another call ran; it runs when that call ends.
    private var appsReadQueued = false

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppearance()
        super.onCreate(savedInstanceState)
        usbPolicy = UsbFileTransferPolicy(this)
        deviceApps = DeviceOwnerApps(this)
        setContent { SiloTheme { DeviceOwnerScreen() } }
    }

    override fun onResume() {
        super.onResume()
        refreshPolicy()
        updateApps(null)
    }

    // Runs [change], if any, and reads every app again, off the main thread, one at a time. A change that arrives
    // while busy is dropped, since the switches are disabled then; a read waits.
    private fun updateApps(change: (() -> Boolean)?) {
        if (appsBusy) {
            if (change == null) appsReadQueued = true
            return
        }
        appsBusy = true
        lifecycleScope.launch {
            val (applied, list) = withContext(Dispatchers.IO) {
                try {
                    (change?.invoke() ?: true) to deviceApps.list()
                } catch (e: SecurityException) {
                    Log.w("DeviceOwnerActivity", "Cannot read or change apps", e)
                    false to null
                }
            }
            apps = list
            appsBusy = false
            if (!applied && change != null) Toast.makeText(this@DeviceOwnerActivity, R.string.work_security_not_applied, Toast.LENGTH_SHORT).show()
            if (appsReadQueued) {
                appsReadQueued = false
                updateApps(null)
            }
        }
    }

    private fun refreshPolicy() {
        restricted = null
        error = 0
        try {
            restricted = usbPolicy.isRestricted
        } catch (e: SecurityException) {
            Log.w("DeviceOwnerActivity", "USB file transfer policy access denied", e)
            error = R.string.device_owner_usb_owner_required
        } catch (e: IllegalStateException) {
            Log.w("DeviceOwnerActivity", "Cannot read USB file transfer policy", e)
            error = R.string.device_owner_usb_read_failed
        } catch (e: UnsupportedOperationException) {
            Log.w("DeviceOwnerActivity", "Cannot read USB file transfer policy", e)
            error = R.string.device_owner_usb_read_failed
        }
    }

    private fun applyPolicy(restrict: Boolean) {
        var rejected = false
        try {
            usbPolicy.isRestricted = restrict
        } catch (e: SecurityException) {
            Log.w("DeviceOwnerActivity", "Cannot change USB file transfer policy", e)
            rejected = true
        } catch (e: IllegalStateException) {
            Log.w("DeviceOwnerActivity", "Cannot change USB file transfer policy", e)
            rejected = true
        } catch (e: UnsupportedOperationException) {
            Log.w("DeviceOwnerActivity", "Cannot change USB file transfer policy", e)
            rejected = true
        }
        refreshPolicy()
        val current = restricted
        if (current != null && (rejected || current != restrict)) error = R.string.device_owner_usb_write_failed
    }

    @Composable
    private fun DeviceOwnerScreen() {
        val hazeState = rememberHazeState()
        val colors = MaterialTheme.colorScheme
        val restricted = restricted
        val apps = apps
        Scaffold(
            topBar = {
                GlassSurface(hazeState, BarShape) {
                    TopAppBar(
                        title = { Text(stringResource(R.string.device_owner_title)) },
                        colors = glassBarColors(),
                    )
                }
            },
        ) { padding ->
            LazyColumn(
                Modifier
                    .fillMaxSize()
                    .glassSource(hazeState, colors.background),
                contentPadding = padding,
            ) {
                item {
                    Column(Modifier.padding(24.dp).widthIn(max = 560.dp)) {
                        Text(
                            stringResource(R.string.device_owner_usb_heading),
                            style = MaterialTheme.typography.headlineSmall,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            stringResource(R.string.device_owner_scope),
                            style = MaterialTheme.typography.labelLarge,
                            color = colors.primary,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                        Text(
                            stringResource(when (restricted) {
                                null -> R.string.device_owner_usb_unknown
                                true -> R.string.device_owner_usb_restricted
                                false -> R.string.device_owner_usb_unset
                            }),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(top = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        Text(
                            stringResource(R.string.device_owner_usb_scope),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 16.dp),
                        )
                        if (error != 0) {
                            Text(
                                stringResource(error),
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.error,
                                modifier = Modifier.padding(top = 16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                        Button(
                            onClick = { if (restricted == null) refreshPolicy() else pendingChange = !restricted },
                            modifier = Modifier.padding(top = 16.dp).heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(when (restricted) {
                                null -> R.string.device_owner_usb_check_again
                                true -> R.string.device_owner_usb_clear
                                false -> R.string.device_owner_usb_restrict
                            }))
                        }
                    }
                }
                item { SectionHeader(R.string.device_owner_apps) }
                item { Note(stringResource(R.string.device_owner_apps_note)) }
                if (apps == null) {
                    item { Note(stringResource(if (appsBusy) R.string.device_owner_apps_loading else R.string.device_owner_apps_unavailable)) }
                }
                for (app in apps.orEmpty()) {
                    item(key = app.packageName) { FreezeRow(app) }
                }
            }
        }
        pendingChange?.let { restrict ->
            val action = stringResource(if (restrict) R.string.device_owner_usb_restrict else R.string.device_owner_usb_clear)
            SiloDialog(
                hazeState,
                title = action,
                text = AnnotatedString(stringResource(
                    if (restrict) R.string.device_owner_usb_confirm_restrict else R.string.device_owner_usb_confirm_clear)),
                dismissLabel = stringResource(android.R.string.cancel),
                onDismiss = { pendingChange = null },
                confirmLabel = action,
                onConfirm = {
                    pendingChange = null
                    applyPolicy(restrict)
                },
            )
        }
    }

    @Composable
    private fun FreezeRow(app: DeviceOwnerApps.App) {
        val state = stringResource(if (app.frozen) R.string.device_owner_app_frozen else R.string.device_owner_app_not_frozen)
        Row(
            Modifier
                .fillMaxWidth()
                .toggleable(value = app.frozen, enabled = !appsBusy, role = Role.Switch) { frozen ->
                    updateApps { deviceApps.setFrozen(app.packageName, frozen) }
                }
                .semantics { stateDescription = state }
                .heightIn(min = 56.dp)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).alpha(if (appsBusy) DISABLED_ALPHA else 1f)) {
                Text(app.label, style = MaterialTheme.typography.bodyLarge)
                Text(
                    stringResource(R.string.device_owner_app_id, app.packageName),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(16.dp))
            Switch(checked = app.frozen, onCheckedChange = null, enabled = !appsBusy)
        }
    }
}
