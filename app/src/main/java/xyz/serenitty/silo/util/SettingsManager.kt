package xyz.serenitty.silo.util

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import xyz.serenitty.silo.BuildConfig
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.services.PaymentStubService
import xyz.serenitty.silo.ui.DummyActivity

class SettingsManager private constructor(private val context: Context) {
    private val storage = LocalStorageManager.getInstance()

    // Saves the value with its new revision on disk before anything is sent.
    private fun saveForSync(name: String, value: Any): Long =
        storage.saveSentPreference(name, value).also { check(it > 0) { "Could not save $name" } }

    private fun syncSettingsToProfile(name: String, value: Any, revision: Long) {
        val intent = Intent(DummyActivity.SYNCHRONIZE_PREFERENCE)
            .putExtra(EXTRA_PREFERENCE_NAME, name).putExtra(EXTRA_PREFERENCE_REVISION, revision)
        if (value is Boolean) intent.putExtra(EXTRA_PREFERENCE_BOOLEAN, value)
        else intent.putExtra(EXTRA_PREFERENCE_INT, value as Int)
        intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
        Utility.transferIntentToProfile(context, intent)
        context.startActivity(intent)
    }

    private fun saveAndSync(name: String, value: Any) = syncSettingsToProfile(name, value, saveForSync(name, value))

    fun applySynchronizedPreference(request: Intent): Boolean = synchronized(Utility.policyLock) {
        if (DummyActivity.SYNCHRONIZE_PREFERENCE != request.action
            || !AuthenticationUtility.checkIntent(request)) return false
        val value = getPreferenceRequestValue(request) ?: return false
        val name = request.getStringExtra(EXTRA_PREFERENCE_NAME)!!
        if (storage.isolated && (name == LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER ||
                name == LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING)) return false
        storage.saveSynchronizedPreference(name, value,
            request.getLongExtra(EXTRA_PREFERENCE_REVISION, 0))
    }

    fun applyCrossProfilePickingRequest(request: Intent?): Int {
        if (!Utility.isWorkProfileOwner(context) || request == null
            || SET_CROSS_PROFILE_PICKING != request.action
            || !AuthenticationUtility.checkIntent(request)) {
            throw SecurityException("Invalid work-profile picking request")
        }
        return Utility.setCrossProfilePickingEnabled(context, getPreferenceRequestValue(request) as Boolean)
    }

    val crossProfilePickingState: Int
        get() {
            if (!Utility.isWorkProfileOwner(context)) {
                throw SecurityException("Cross-profile picking requires a managed work profile")
            }
            return Utility.getCrossProfilePickingState(context)
        }

    val isolated get() = storage.isolated

    // Close Personal before Work changes. Reconcile on readback too, including after a lost reply.
    fun applyPersonalIsolation(enabled: Boolean, links: Int) {
        if (!enabled && !isolated) return
        if (enabled && !isolated) storage.setPersonalIsolation(true)
        applyCrossProfileFileChooser(enabled)
        Utility.setLinkActivityEnabled(context, !enabled && links and IShelterService.LINKS_PERSONAL_TO_WORK != 0)
        if (!enabled) storage.setPersonalIsolation(false)
    }

    fun applyAll(isolated: Boolean = storage.isolated) {
        applyCrossProfileFileChooser(isolated)
        applyPaymentStub()
    }

    // Read and apply the enabled state of the cross profile file chooser
    fun applyCrossProfileFileChooser(isolated: Boolean = storage.isolated) {
        setComponentEnabled(CrossProfileDocumentsProvider::class.java,
            !isolated && storage.getBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER))
    }

    // Enabled state of the cross profile file chooser
    var crossProfileFileChooserEnabled: Boolean
        get() = !isolated && storage.getBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER)
        set(enabled) {
            check(!isolated)
            val name = LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER
            val revision = saveForSync(name, enabled)
            applyCrossProfileFileChooser()
            syncSettingsToProfile(name, enabled, revision)
        }

    // Changes this profile only, without sending an update to the other profile.
    fun setCrossProfileFileChooserLocally(enabled: Boolean) {
        storage.setBoolean(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER, enabled)
        applyCrossProfileFileChooser()
    }

    // The revision of the last File Shuttle update applied here and the last one sent from here.
    val crossProfileFileChooserAppliedRevision: Long
        get() = storage.appliedSyncRevision(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER)
    val crossProfileFileChooserSentRevision: Long
        get() = storage.lastSyncRevision(LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER)

    /**
     * The work profile's File Shuttle setting once it has applied this profile's latest update, or null. The same
     * revision on both sides of the read means the value belongs to it.
     */
    fun workFileShuttle(service: IShelterService): Boolean? {
        val revision = service.fileShuttleRevision
        val enabled = service.isFileShuttleEnabled
        return enabled.takeIf { revision >= crossProfileFileChooserSentRevision && service.fileShuttleRevision == revision }
    }

    /** Changes a link route in Work and, for Personal to Work, Silo's link screen here. True once Android routes it. */
    fun changeLinks(service: IShelterService, link: Int, enabled: Boolean): Boolean {
        if (link != IShelterService.LINKS_PERSONAL_TO_WORK) return service.setCrossProfileLinks(link, enabled)
        // Off in Personal first, so a failure in Work can't leave Silo offering links to Work.
        if (!enabled) Utility.setLinkActivityEnabled(context, false)
        val applied = service.setCrossProfileLinks(link, enabled)
        if (enabled && applied) Utility.setLinkActivityEnabled(context, true)
        return applied && (!enabled || !isPersonalLinksSuspended(service.crossProfileLinks))
    }

    // Chosen, but Silo's link screen is off here or Android doesn't forward its request to Work, for example while
    // sharing into Work is restricted. The choice stays visible so it can be withdrawn.
    fun isPersonalLinksSuspended(workLinks: Int): Boolean = workLinks and IShelterService.LINKS_PERSONAL_TO_WORK != 0
        && !(Utility.isLinkActivityEnabled(context) && Utility.hasProfileRoute(context, Intent(DummyActivity.OPEN_LINK_IN_WORK)))

    // Blocked state of cross-profile contacts searching
    var blockContactsSearchingEnabled: Boolean
        get() = isolated || storage.getBoolean(LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING)
        set(enabled) {
            check(!isolated)
            saveAndSync(LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING, enabled)
        }

    // Enabled state of the auto freeze service.
    // This does NOT need to be synchronized nor applied across profile
    var autoFreezeServiceEnabled: Boolean
        get() = storage.getBoolean(LocalStorageManager.PREF_AUTO_FREEZE_SERVICE)
        set(enabled) = storage.setBoolean(LocalStorageManager.PREF_AUTO_FREEZE_SERVICE, enabled)

    // Delay for auto freeze service (in seconds); the default is 0
    var autoFreezeDelay: Int
        get() = storage.getInt(LocalStorageManager.PREF_AUTO_FREEZE_DELAY)
        set(seconds) {
            saveAndSync(LocalStorageManager.PREF_AUTO_FREEZE_DELAY, seconds)
        }

    // Enabled state of "skip foreground"
    var skipForegroundEnabled: Boolean
        get() = storage.getBoolean(LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND)
        set(enabled) {
            saveAndSync(LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND, enabled)
        }

    var paymentStubEnabled: Boolean
        get() = storage.getBoolean(LocalStorageManager.PREF_PAYMENT_STUB)
        set(enabled) {
            storage.setBoolean(LocalStorageManager.PREF_PAYMENT_STUB, enabled)
            applyPaymentStub()
        }

    // Enable / disable the payment stub component based on settings in local storage
    fun applyPaymentStub() {
        setComponentEnabled(PaymentStubService::class.java, paymentStubEnabled)
    }

    private fun setComponentEnabled(component: Class<*>, enabled: Boolean) =
        Utility.setComponentEnabled(context, ComponentName(context, component), enabled)

    companion object {
        internal const val SET_CROSS_PROFILE_PICKING = BuildConfig.APPLICATION_ID + ".action.SET_CROSS_PROFILE_PICKING"
        internal const val EXTRA_PREFERENCE_NAME = "name"
        internal const val EXTRA_PREFERENCE_BOOLEAN = "boolean"
        internal const val EXTRA_PREFERENCE_INT = "int"
        internal const val EXTRA_PREFERENCE_REVISION = "revision"
        internal val AUTO_FREEZE_DELAY_SECONDS = listOf(0, 60, 120, 300)

        private lateinit var instance: SettingsManager

        fun initialize(context: Context) {
            instance = SettingsManager(context)
        }

        fun getInstance(): SettingsManager = instance

        @Suppress("DEPRECATION") // Bundle.get keeps the extra's runtime type for validation.
        internal fun getPreferenceRequestValue(request: Intent): Any? {
            val extras = request.extras ?: return null
            val name = extras.getString(EXTRA_PREFERENCE_NAME)
            val hasBoolean = extras.containsKey(EXTRA_PREFERENCE_BOOLEAN)
            val hasInt = extras.containsKey(EXTRA_PREFERENCE_INT)
            if (name == null || hasBoolean == hasInt) return null

            val value = extras.get(if (hasBoolean) EXTRA_PREFERENCE_BOOLEAN else EXTRA_PREFERENCE_INT)
            if (SET_CROSS_PROFILE_PICKING == request.action) {
                return if (LocalStorageManager.PREF_CROSS_PROFILE_PICKING == name && value is Boolean && hasBoolean) value
                else null
            }
            if (DummyActivity.SYNCHRONIZE_PREFERENCE != request.action) return null
            return when (name) {
                LocalStorageManager.PREF_CROSS_PROFILE_FILE_CHOOSER,
                LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING,
                LocalStorageManager.PREF_DONT_FREEZE_FOREGROUND -> if (hasBoolean && value is Boolean) value else null
                LocalStorageManager.PREF_AUTO_FREEZE_DELAY ->
                    if (hasInt && value is Int && value in AUTO_FREEZE_DELAY_SECONDS) value else null
                else -> null
            }
        }

        fun signedCrossProfilePickingRequest(enabled: Boolean): Intent {
            val request = Intent(SET_CROSS_PROFILE_PICKING)
                .putExtra(EXTRA_PREFERENCE_NAME, LocalStorageManager.PREF_CROSS_PROFILE_PICKING)
                .putExtra(EXTRA_PREFERENCE_BOOLEAN, enabled)
            AuthenticationUtility.signIntent(request)
            return request
        }
    }
}
