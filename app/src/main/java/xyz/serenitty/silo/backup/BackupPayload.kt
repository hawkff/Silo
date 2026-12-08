package xyz.serenitty.silo.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.SettingsManager

/** Exported configuration. Never holds the auth key, profile serial, owner state or any token. */
@Serializable
data class BackupPayload(
    val schemaVersion: Int = SCHEMA_VERSION,
    val createdAt: Long,
    val appVersion: String,
    /** Keys of [SETTING_VALIDATORS] to JSON booleans or integers. */
    val settings: Map<String, JsonPrimitive> = emptyMap(),
    val workApps: List<WorkApp> = emptyList(),
    val crossProfile: CrossProfileAllowlists = CrossProfileAllowlists(),
) {
    companion object {
        const val SCHEMA_VERSION = 1

        private val isBoolean = { value: JsonPrimitive -> !value.isString && value.booleanOrNull != null }

        val SETTING_VALIDATORS: Map<String, (JsonPrimitive) -> Boolean> = mapOf(
            LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER to isBoolean,
            LocalStorageManager.PREF_CROSS_PROFILE_PICKING to isBoolean,
            LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING to isBoolean,
            LocalStorageManager.PREF_AUTO_FREEZE_SERVICE to isBoolean,
            LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND to isBoolean,
            LocalStorageManager.PREF_AUTO_FREEZE_DELAY to { value ->
                !value.isString && value.intOrNull?.let { it in SettingsManager.getAutoFreezeDelayOptions() } == true
            },
        )

        private val PACKAGE_NAME = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

        /** Whether a backup can hold [name]; the framework package `android` has no dot and cannot. */
        fun isPackageName(name: String) = PACKAGE_NAME.matches(name)
    }

    /** Drops unknown setting keys and rejects anything else that does not fit the schema. */
    internal fun validated(): BackupPayload {
        if (schemaVersion != SCHEMA_VERSION) {
            throw BackupException(BackupError.UNSUPPORTED_VERSION, "Unsupported schema version $schemaVersion")
        }
        val known = settings.filterKeys { it in SETTING_VALIDATORS }
        known.forEach { (key, value) ->
            if (!SETTING_VALIDATORS.getValue(key)(value)) {
                throw BackupException(BackupError.INVALID_SETTING, "Invalid value for $key")
            }
        }
        (workApps.map { it.packageName } + crossProfile.packages + crossProfile.widgetProviders).forEach {
            if (!isPackageName(it)) throw BackupException(BackupError.INVALID_PACKAGE_NAME, "Invalid package name")
        }
        return copy(settings = known)
    }
}

@Serializable
data class WorkApp(
    val packageName: String,
    val autoFreeze: Boolean = false,
    val refreezeNotification: Boolean = false,
)

@Serializable
data class CrossProfileAllowlists(
    val packages: List<String> = emptyList(),
    val widgetProviders: List<String> = emptyList(),
)

/** What an import would change; nothing is applied until the caller passes [payload] to a [ConfigSink]. */
data class BackupPreview(val encrypted: Boolean, val payload: BackupPayload) {
    val settingCount get() = payload.settings.size
    val workAppCount get() = payload.workApps.size
    val autoFreezeCount get() = payload.workApps.count { it.autoFreeze }
    val refreezeNotificationCount get() = payload.workApps.count { it.refreezeNotification }
    val crossProfilePackageCount get() = payload.crossProfile.packages.size
    val widgetProviderCount get() = payload.crossProfile.widgetProviders.size
}

/** Produces the current configuration for export. */
fun interface ConfigSource {
    suspend fun export(): BackupPayload
}

/** Plans an import against the current state, then applies the plan the user confirmed. */
interface ConfigSink {
    suspend fun plan(payload: BackupPayload): ImportPlan

    suspend fun apply(plan: ImportPlan, allowed: Set<Sharing>): ImportResult
}

/**
 * What an import left out: [notApplied] holds string resources naming settings Android or a missing access
 * refused; [missingWorkApps] lists the backup's work apps that are not installed in Work.
 */
data class ImportResult(val notApplied: List<Int>, val missingWorkApps: List<WorkApp>)
