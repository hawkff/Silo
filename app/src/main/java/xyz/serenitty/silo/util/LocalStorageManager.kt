package xyz.serenitty.silo.util

import android.content.Context
import android.content.SharedPreferences
import java.util.regex.Pattern

class LocalStorageManager private constructor(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("prefs", Context.MODE_PRIVATE)
    private val usedNonces: SharedPreferences = context.getSharedPreferences("used_nonces", Context.MODE_PRIVATE)

    // === Wrapper methods from SharedPreferences ===
    fun remove(pref: String) {
        prefs.edit().remove(pref).apply()
    }

    fun getBoolean(pref: String): Boolean = prefs.getBoolean(pref, false)

    fun setBoolean(pref: String, value: Boolean) {
        prefs.edit().putBoolean(pref, value).apply()
    }

    internal fun saveCrossProfilePicking(enabled: Boolean): Boolean =
        prefs.edit().putBoolean(PREF_CROSS_PROFILE_PICKING, enabled).commit()

    fun getInt(pref: String): Int = prefs.getInt(pref, Int.MIN_VALUE)

    fun setInt(pref: String, value: Int) {
        prefs.edit().putInt(pref, value).apply()
    }

    fun getLong(pref: String, defaultValue: Long): Long = prefs.getLong(pref, defaultValue)

    fun setLong(pref: String, value: Long) {
        prefs.edit().putLong(pref, value).apply()
    }

    fun getString(pref: String): String? = prefs.getString(pref, null)

    // Records a signed message's nonce on disk. False if it was used before, is not newer than an
    // evicted one, or could not be saved. Drops entries older than [windowMillis]; entries dated after
    // [now] (a clock set back) stay. The newest evicted timestamp is saved in the same commit, so a
    // clock set back after eviction cannot make an evicted message fresh again. The caller serializes calls.
    internal fun saveUsedNonce(nonce: String, timestamp: Long, now: Long, windowMillis: Long): Boolean {
        var cutoff = usedNonces.getLong(NONCE_EVICTION_CUTOFF, 0)
        if (timestamp <= cutoff || usedNonces.contains(nonce)) return false
        val editor = usedNonces.edit()
        for ((key, value) in usedNonces.all) {
            if (key == NONCE_EVICTION_CUTOFF) continue
            if (value !is Long) {
                editor.remove(key)
            } else if (now - value >= windowMillis) {
                editor.remove(key)
                cutoff = maxOf(cutoff, value)
            }
        }
        return editor.putLong(NONCE_EVICTION_CUTOFF, cutoff).putLong(nonce, timestamp).commit()
    }

    // Synchronized preference updates carry a revision per key, so a delayed older update cannot
    // undo a newer one. Starting from the clock keeps revisions increasing after a data reset.
    // Saves [value] with its next revision in one commit and returns that revision, or 0 if the
    // write failed; then nothing may be sent.
    @Synchronized
    internal fun saveSentPreference(name: String, value: Any): Long {
        val key = PREF_SENT_REVISION_PREFIX + name
        val revision = maxOf(prefs.getLong(key, 0) + 1, System.currentTimeMillis())
        return if (commitAll(mapOf(name to value, key to revision))) revision else 0
    }

    internal fun lastSyncRevision(name: String): Long = prefs.getLong(PREF_SENT_REVISION_PREFIX + name, 0)

    internal fun appliedSyncRevision(name: String): Long = prefs.getLong(PREF_APPLIED_REVISION_PREFIX + name, 0)

    // Stores a synchronized value with its revision. False for a revision at or below the applied one,
    // or if the write failed; then neither is reported as applied.
    @Synchronized
    internal fun saveSynchronizedPreference(name: String, value: Any, revision: Long): Boolean {
        val key = PREF_APPLIED_REVISION_PREFIX + name
        if (revision <= prefs.getLong(key, 0)) return false
        return commitAll(mapOf(name to value, key to revision))
    }

    // Commits [values] together. A failed commit has already changed the in-memory values, so the
    // previous ones are put back: nothing may read a value that is not on disk.
    private fun commitAll(values: Map<String, Any?>): Boolean {
        val current = prefs.all
        if (edit(values).commit()) return true
        edit(values.keys.associateWith { current[it] }).commit()
        return false
    }

    private fun edit(values: Map<String, Any?>): SharedPreferences.Editor = prefs.edit().apply {
        for ((key, value) in values) {
            when (value) {
                null -> remove(key)
                is String -> putString(key, value)
                is Boolean -> putBoolean(key, value)
                is Int -> putInt(key, value)
                is Long -> putLong(key, value)
                else -> throw IllegalArgumentException("Unsupported preference type")
            }
        }
    }

    // Saved to disk before it is applied, so a policy rebuild never reads an older choice.
    internal fun saveBoolean(pref: String, value: Boolean): Boolean = commitAll(mapOf(pref to value))

    internal fun saveLong(pref: String, value: Long): Boolean = commitAll(mapOf(pref to value))

    // Only Work stores a snapshot. Personal mirrors the lock for this profile pair only.
    internal var isolationSnapshot: String?
        get() = getString(PREF_ISOLATION_SNAPSHOT)
        set(value) { check(commitAll(mapOf(PREF_ISOLATION_SNAPSHOT to value))) }

    internal val isolated: Boolean
        get() = isolationSnapshot != null || (getLong(PREF_ISOLATED_WORK, -1) >= 0 &&
            getLong(PREF_ISOLATED_WORK, -1) == getLong(PREF_WORK_PROFILE_SERIAL, -1))

    internal fun setPersonalIsolation(enabled: Boolean) {
        val serial = if (enabled) getLong(PREF_WORK_PROFILE_SERIAL, -1) else -1
        check(!enabled || serial >= 0)
        check(saveLong(PREF_ISOLATED_WORK, serial))
    }

    internal fun saveParentProfileSerial(serial: Long): Boolean =
        serial >= 0 && (prefs.getLong(PREF_PARENT_PROFILE_SERIAL, -1) == serial
            || commitAll(mapOf(PREF_PARENT_PROFILE_SERIAL to serial)))

    internal fun saveProvisioningKey(key: String): Boolean {
        // The callback or launch can outlive this process, so persist before proceeding.
        if (prefs.edit().remove(PREF_WORK_PROFILE_SERIAL).putString(PREF_AUTH_KEY, key).commit()) return true
        remove(PREF_AUTH_KEY)
        return false
    }

    // Java's split semantics: drops trailing empty items, but "" stays [""].
    fun getStringList(pref: String): Array<String> =
        LIST_DIVIDER_PATTERN.split(prefs.getString(pref, "").orEmpty())

    fun setStringList(pref: String, list: Array<String>) {
        prefs.edit().putString(pref, Utility.stringJoin(LIST_DIVIDER, list)).apply()
    }

    fun stringListContains(pref: String, item: String): Boolean = item in getStringList(pref)

    fun appendStringList(pref: String, newItem: String) {
        val str = prefs.getString(pref, null)
        prefs.edit().putString(pref, if (str == null) newItem else str + LIST_DIVIDER + newItem).apply()
    }

    fun removeFromStringList(pref: String, item: String) {
        setStringList(pref, getStringList(pref).filter { it != item }.toTypedArray())
    }

    companion object {
        const val PREF_IS_SETTING_UP = "is_setting_up"
        const val PREF_HAS_SETUP = "has_setup"
        const val PREF_WORK_PROFILE_SERIAL = "work_profile_serial"
        // Saved in the work profile: the parent profile that pairs with it.
        const val PREF_PARENT_PROFILE_SERIAL = "parent_profile_serial"
        private const val PREF_ISOLATION_SNAPSHOT = "isolation_snapshot"
        private const val PREF_ISOLATED_WORK = "isolated_work"
        const val PREF_LAST_TAB_WORK = "last_tab_work"
        const val PREF_AUTO_FREEZE_LIST_WORK_PROFILE = "auto_freeze_list_work_profile"
        const val PREF_CROSS_PROFILE_FILE_CHOOSER = "cross_profile_file_chooser"
        const val PREF_CROSS_PROFILE_PICKING = "cross_profile_picking"
        const val PREF_AUTH_KEY = "auth_key"
        const val PREF_AUTO_FREEZE_SERVICE = "auto_freeze_service"
        const val PREF_DONT_FREEZE_FOREGROUND = "dont_freeze_foreground"
        const val PREF_AUTO_FREEZE_DELAY = "auto_freeze_delay"
        const val PREF_BLOCK_CONTACTS_SEARCHING = "block_contacts_searching"
        const val PREF_PAYMENT_STUB = "payment_stub"
        // Saved in the work profile: Silo's policy rebuild applies it.
        const val PREF_BLOCK_UNKNOWN_SOURCES = "block_unknown_sources"
        // Saved in the work profile: Silo's policy rebuild adds their link routes.
        const val PREF_WORK_LINKS_TO_PERSONAL = "work_links_to_personal"
        const val PREF_PERSONAL_LINKS_TO_WORK = "personal_links_to_work"
        // Saved in the work profile: the install time of the build whose policies were last rebuilt.
        const val PREF_POLICY_INSTALL_TIME = "policy_install_time"
        // Saved in the work profile: 0 while off, otherwise a random value for each opt-in.
        const val PREF_PERMISSION_WATCHER_GENERATION = "permission_watcher_generation"

        private const val NONCE_EVICTION_CUTOFF = "eviction_cutoff"
        private const val PREF_SENT_REVISION_PREFIX = "sync_revision_sent_"
        private const val PREF_APPLIED_REVISION_PREFIX = "sync_revision_applied_"

        private const val LIST_DIVIDER = ","
        private val LIST_DIVIDER_PATTERN = Pattern.compile(LIST_DIVIDER)

        private var instance: LocalStorageManager? = null

        // Should be called in Application class
        @JvmStatic
        fun initialize(context: Context) {
            instance = LocalStorageManager(context)
        }

        @JvmStatic
        fun getInstance(): LocalStorageManager =
            instance ?: throw IllegalStateException("LocalStorageManager must be initialized at start-up")
    }
}
