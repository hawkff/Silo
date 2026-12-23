package xyz.serenitty.silo.backup

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.SettingsManager

/**
 * Settings that Work's Android policies or Work's own storage hold, unlike the preferences the other keys name.
 * An older Silo drops keys it doesn't know.
 */
internal object WorkSetting {
    const val PERMISSION_AUTO_DENY = "work_permission_auto_deny"
    const val PERMISSION_WATCHER = "work_permission_watcher"
    /** A package name, or empty for none. */
    const val VPN = "work_always_on_vpn"
    const val VPN_LOCKDOWN = "work_vpn_lockdown"
    /** Package names separated by commas. */
    const val CALENDAR = "work_calendar_packages"
    /** Package names separated by commas. */
    const val RESTART_FREEZE = "work_restart_freeze_packages"
    /** Package names separated by commas. */
    const val FIREWALL = "work_firewall_packages"
    const val UNKNOWN_SOURCES = "work_block_unknown_sources"
    const val PERSONAL_LINKS = "personal_links_to_work"

    val RESTRICTIONS = mapOf(
        "work_block_screenshots" to IShelterService.WORK_SECURITY_SCREEN_CAPTURE,
        "work_block_copy" to IShelterService.WORK_SECURITY_CROSS_PROFILE_COPY,
        "work_block_debugging" to IShelterService.WORK_SECURITY_DEBUGGING,
        UNKNOWN_SOURCES to IShelterService.WORK_SECURITY_UNKNOWN_SOURCES,
    )
    val LINKS = mapOf(
        "work_links_to_personal" to IShelterService.LINKS_WORK_TO_PERSONAL,
        PERSONAL_LINKS to IShelterService.LINKS_PERSONAL_TO_WORK,
    )
    val KEYS = RESTRICTIONS.keys + LINKS.keys + PERMISSION_AUTO_DENY + PERMISSION_WATCHER + VPN + VPN_LOCKDOWN + CALENDAR +
        RESTART_FREEZE + FIREWALL

    fun packages(value: JsonPrimitive): List<String> = value.content.split(',').filter { it.isNotEmpty() }
}

/** Exported configuration. Never holds the auth key, profile serial, owner state or any token. */
@Serializable
data class BackupPayload(
    val schemaVersion: Int = SCHEMA_VERSION,
    val createdAt: Long,
    val appVersion: String,
    /** Keys of [SETTING_VALIDATORS] to JSON booleans, integers or package names. */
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
                !value.isString && value.intOrNull?.let { it in SettingsManager.AUTO_FREEZE_DELAY_SECONDS } == true
            },
        ) + WorkSetting.KEYS.associateWith { isBoolean } + mapOf(
            WorkSetting.VPN to { value -> value.isString && (value.content.isEmpty() || isPackageName(value.content)) },
        ) + listOf(WorkSetting.CALENDAR, WorkSetting.RESTART_FREEZE, WorkSetting.FIREWALL).associateWith {
            { value -> value.isString && WorkSetting.packages(value).all(::isPackageName) }
        }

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

/** What an import would change; nothing is applied until the caller passes [payload] to [ProfileConfig]. */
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

/**
 * What an import left out: [notApplied] holds string resources naming settings Android or a missing access
 * refused; [missingWorkApps] lists the backup's work apps that are not installed in Work.
 */
data class ImportResult(val notApplied: List<Int>, val missingWorkApps: List<WorkApp>)
