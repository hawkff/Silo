package xyz.serenitty.silo.ui

import android.app.admin.DevicePolicyManager
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import xyz.serenitty.silo.R
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.theme.glassSource
import xyz.serenitty.silo.util.WorkSecurity

/** A runtime permission of a work app: its policy grant state and whether Android grants it now. */
class AppPermission(val name: String, val label: String, val grantState: Int, val granted: Boolean)

/** Reads IShelterService.getAppPermissions; null if the arrays are missing or differ in length. */
internal fun appPermissions(bundle: Bundle): List<AppPermission>? {
    val names = bundle.getStringArray(WorkSecurity.KEY_NAMES) ?: return null
    val labels = bundle.getStringArray(WorkSecurity.KEY_LABELS) ?: return null
    val states = bundle.getIntArray(WorkSecurity.KEY_GRANT_STATES) ?: return null
    val granted = bundle.getBooleanArray(WorkSecurity.KEY_GRANTED) ?: return null
    if (setOf(names.size, labels.size, states.size, granted.size).size != 1) return null
    return names.indices.map { AppPermission(names[it], labels[it], states[it], granted[it]) }
}

private val GRANT_CHOICES = listOf(
    DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT to R.string.permission_grant_default,
    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED to R.string.permission_grant_allow,
    DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED to R.string.permission_grant_deny,
)

/**
 * Default, Allow or Deny for each runtime permission a work app requests, read back from the work profile.
 * [workService] is the confirmed work service, or null while there is none: the rows clear when it goes away and
 * load again from its replacement.
 */
@Composable
fun AppPermissionsScreen(workService: IShelterService?, packageName: String, appLabel: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Null until loaded, and when the work profile can't answer.
    var permissions by remember(workService, packageName) { mutableStateOf<List<AppPermission>?>(null) }
    var meteredBlocked by remember(workService, packageName) { mutableStateOf<Boolean?>(null) }
    var meteredFrozen by remember(workService, packageName) { mutableStateOf(false) }
    var unavailable by remember(workService, packageName) { mutableStateOf(workService == null) }
    var busy by remember(workService, packageName) { mutableStateOf(false) }
    // Loads and changes run one at a time, so a change's readback is never replaced by an older load.
    val calls = remember(workService, packageName) { Mutex() }
    suspend fun load() {
        val bundle = try {
            withContext(Dispatchers.IO) { workService?.getAppPermissions(packageName) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: RemoteException) {
            null
        } catch (e: RuntimeException) {
            null
        }
        permissions = bundle?.let(::appPermissions)
        meteredBlocked = bundle?.takeIf { it.containsKey(WorkSecurity.KEY_METERED_BLOCKED) }
            ?.getBoolean(WorkSecurity.KEY_METERED_BLOCKED)
        meteredFrozen = bundle?.getBoolean(WorkSecurity.KEY_METERED_FROZEN) == true
        unavailable = permissions == null
    }
    fun change(apply: (IShelterService) -> Boolean) {
        if (busy || workService == null) return
        busy = true
        scope.launch(Dispatchers.Main.immediate) {
            try {
                calls.withLock {
                    val applied = try {
                        withContext(Dispatchers.IO) { apply(workService) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: RemoteException) {
                        false
                    } catch (e: RuntimeException) {
                        false
                    }
                    if (!applied) Toast.makeText(context, R.string.work_security_not_applied, Toast.LENGTH_SHORT).show()
                    load()
                }
            } finally {
                busy = false
            }
        }
    }
    LifecycleResumeEffect(workService, packageName) {
        val loading = scope.launch(Dispatchers.Main.immediate) { calls.withLock { load() } }
        onPauseOrDispose { loading.cancel() }
    }
    val hazeState = rememberHazeState()
    AppearanceScaffold(R.string.app_permissions, hazeState, onBack) { padding ->
        LazyColumn(
            Modifier
                .fillMaxSize()
                .glassSource(hazeState, MaterialTheme.colorScheme.background),
            contentPadding = padding,
        ) {
            item {
                // The package ID tells apart apps that use the same name.
                Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp).semantics(mergeDescendants = true) { heading() }) {
                    Text(appLabel, style = MaterialTheme.typography.titleLarge)
                    Text(
                        packageName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.fragment_profile_work),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            val shown = permissions
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && shown != null) {
                item {
                    val blocked = meteredBlocked
                    if (blocked == null) Note(stringResource(R.string.metered_data_unavailable))
                    else SwitchRow(R.string.metered_data_block,
                        if (meteredFrozen) R.string.metered_data_frozen else R.string.metered_data_summary,
                        blocked, enabled = !busy && !meteredFrozen) { value ->
                        change { it.setMeteredDataBlocked(packageName, value) }
                    }
                }
            }
            when {
                unavailable -> item { Note(stringResource(R.string.work_security_unavailable)) }
                shown == null -> Unit
                shown.isEmpty() -> item { Note(stringResource(R.string.app_permissions_empty)) }
                else -> {
                    item { Note(stringResource(R.string.app_permissions_note)) }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        item { Note(stringResource(R.string.app_permissions_sensors)) }
                    }
                    items(shown, key = { it.name }) { permission ->
                        PermissionRow(permission, enabled = !busy) { grantState ->
                            change { it.setAppPermissionGrantState(packageName, permission.name, grantState) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionRow(permission: AppPermission, enabled: Boolean, onChoose: (Int) -> Unit) {
    val title = permission.label.replaceFirstChar { it.uppercase() }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Text(
            permission.name,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            stringResource(if (permission.granted) R.string.permission_granted else R.string.permission_not_granted),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            GRANT_CHOICES.forEachIndexed { index, (grantState, label) ->
                // Each choice names its permission, so it is clear on its own in a screen reader.
                val description = stringResource(R.string.permission_grant_choice, stringResource(label), title)
                SegmentedButton(
                    modifier = Modifier.semantics { contentDescription = description },
                    selected = permission.grantState == grantState,
                    onClick = { if (permission.grantState != grantState) onChoose(grantState) },
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(index, GRANT_CHOICES.size),
                ) { Text(stringResource(label)) }
            }
        }
    }
}
