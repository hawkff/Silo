package xyz.serenitty.silo.util

import android.annotation.TargetApi
import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.UserHandle
import android.os.UserManager
import android.os.ext.SdkExtensions
import android.provider.MediaStore
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import xyz.serenitty.silo.R
import xyz.serenitty.silo.firewall.WorkFirewall
import xyz.serenitty.silo.receivers.RestartFreezeReceiver
import xyz.serenitty.silo.receivers.ShelterDeviceAdminReceiver
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.CrossProfileLinkActivity
import xyz.serenitty.silo.ui.DummyActivity
import xyz.serenitty.silo.ui.LauncherIcon
import xyz.serenitty.silo.ui.MainActivity

object Utility {
    // The system sends this to registered receivers; its constant is not in the public SDK.
    private const val ACTION_USER_RESTRICTIONS_CHANGED = "android.os.action.USER_RESTRICTIONS_CHANGED"
    // A sharing change and a policy rebuild must never interleave with an isolation transition.
    internal val policyLock = Any()
    private val pickingPolicy = CrossProfilePickingPolicy()
    private var pickingRestrictionsReceiver: BroadcastReceiver? = null
    private var workPolicyRebuildAttempted = false

    // Determine if the current app is the owner of the current profile
    fun isProfileOwner(context: Context): Boolean =
        context.getSystemService(DevicePolicyManager::class.java)!!.isProfileOwnerApp(context.packageName)

    fun isWorkProfileOwner(context: Context): Boolean {
        val policy = context.getSystemService(DevicePolicyManager::class.java)
        return policy != null && policy.isProfileOwnerApp(context.packageName)
                && policy.isManagedProfile(ComponentName(context, ShelterDeviceAdminReceiver::class.java))
    }

    // UserHandle.PER_USER_RANGE, which the public SDK does not expose.
    private const val PER_USER_RANGE = 100_000

    // Android gives an app the same app ID in every user.
    private fun isSiloAppId(uid: Int): Boolean = uid % PER_USER_RANGE == Process.myUid() % PER_USER_RANGE

    // Silo's own UID in [user].
    fun isSiloUid(uid: Int, user: UserHandle?): Boolean = isSiloAppId(uid) && UserHandle.getUserHandleForUid(uid) == user

    // The other profile's user from its saved serial, or null if none is saved or it no longer exists.
    fun pairedProfile(context: Context): UserHandle? {
        val key = if (isWorkProfileOwner(context)) LocalStorageManager.PREF_PARENT_PROFILE_SERIAL
            else LocalStorageManager.PREF_WORK_PROFILE_SERIAL
        val serial = LocalStorageManager.getInstance().getLong(key, -1)
        return if (serial < 0) null else context.getSystemService(UserManager::class.java)!!.getUserForSerialNumber(serial)
    }

    // Silo in exactly the paired profile: never this profile, another profile, or an unknown pairing.
    fun isPairedSilo(context: Context, uid: Int): Boolean =
        isPairedSilo(uid, pairedProfile(context), Process.myUserHandle())

    internal fun isPairedSilo(uid: Int, paired: UserHandle?, self: UserHandle): Boolean =
        paired != null && paired != self && isSiloUid(uid, paired)

    // A sibling profile running the same APK is not necessarily our paired endpoint.
    fun isSiloCaller(context: Context, uid: Int): Boolean =
        uid == Process.myUid() || (isSiloAppId(uid) && isPairedSilo(context, uid))

    // Affiliate an Intent to another profile (i.e. the Work profile that we manage)
    // This method cares nothing about if the other profile even exists.
    // When there is no other profile, this method throws an IllegalStateException
    // which can be caught and resolved.
    fun transferIntentToProfile(context: Context, intent: Intent) {
        transferIntentToProfileUnsigned(context, intent)
        // Add signature
        AuthenticationUtility.signIntent(intent)
    }

    fun transferIntentToProfileUnsigned(context: Context, intent: Intent) {
        // Cross-profile matches are represented by a platform forwarder, not by the peer app.
        val forwarder = context.packageManager.queryIntentActivities(intent, 0)
            .firstOrNull { it.activityInfo.packageName == "android" }
            ?: throw IllegalStateException("Cannot find an intent in other profile")
        intent.component = ComponentName(forwarder.activityInfo.packageName, forwarder.activityInfo.name)
    }

    fun hasWorkProfileRoute(context: Context): Boolean = hasProfileRoute(context, Intent(DummyActivity.TRY_START_SERVICE))

    // Whether Android forwards [intent] to the other profile.
    internal fun hasProfileRoute(context: Context, intent: Intent): Boolean = try {
        transferIntentToProfileUnsigned(context, intent)
        true
    } catch (e: IllegalStateException) {
        false
    }

    // An absolute http or https address with a host, or null.
    internal fun webLink(value: String?): Uri? {
        if (value == null || value.any { it.isISOControl() || it == '\\' }) return null
        val uri = value.toUri().normalizeScheme()
        return uri.takeIf {
            (it.scheme == "http" || it.scheme == "https") && !it.host.isNullOrEmpty() && it.userInfo == null
        }
    }

    fun watchCrossProfilePickingRestrictions(context: Context): Unit = synchronized(policyLock) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || pickingRestrictionsReceiver != null) return@synchronized
        val app = context.applicationContext
        try {
            if (!isWorkProfileOwner(app)) return@synchronized
            // One registration for the work process, including after its activities finish.
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (ACTION_USER_RESTRICTIONS_CHANGED == intent.action) {
                        onCrossProfilePickingRestrictionsChanged(context)
                    }
                }
            }
            ContextCompat.registerReceiver(app, receiver, IntentFilter(ACTION_USER_RESTRICTIONS_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED)
            pickingRestrictionsReceiver = receiver
        } catch (e: RuntimeException) {
            Log.w("Utility", "Could not watch work-profile picker restrictions", e)
        }
    }

    private fun onCrossProfilePickingRestrictionsChanged(context: Context): Unit = synchronized(policyLock) {
        try {
            if (!isWorkProfileOwner(context)) {
                context.applicationContext.unregisterReceiver(pickingRestrictionsReceiver!!)
                pickingRestrictionsReceiver = null
                workPolicyRebuildAttempted = false
                pickingPolicy.invalidate()
                return@synchronized
            }
            // The restriction also suspends Personal to Work links, so either opt-in needs the routes checked.
            if (!workPolicyRebuildAttempted && (!AuthenticationUtility.hasProvisioningKey() || (!crossProfilePickingOptIn()
                    && !LocalStorageManager.getInstance().getBoolean(LocalStorageManager.PREF_PERSONAL_LINKS_TO_WORK)))) {
                return@synchronized
            }
            // Only a completed rebuild confirms the routes. A failed attempt can leave them cleared.
            getCrossProfilePickingState(context)
        } catch (e: RuntimeException) {
            Log.w("Utility", "Could not reconcile work-profile picker restrictions", e)
        }
    }

    // Enforce policies and configurations in the work profile
    fun enforceWorkProfilePolicies(context: Context): Unit = synchronized(policyLock) {
        // The process may have started before becoming profile owner during enrollment.
        watchCrossProfilePickingRestrictions(context)
        reapplyWorkProfilePolicies(context, crossProfilePickingOptIn())
    }

    internal fun getCrossProfilePickingState(context: Context): Int = synchronized(policyLock) {
        val enabled = !StrictIsolation.active && crossProfilePickingOptIn()
        val state = CrossProfilePickingPolicy.stateFor(enabled, isShareIntoWorkRestricted(context))
        if (pickingPolicy.isApplied(state)) return@synchronized state
        reapplyWorkProfilePolicies(context, enabled)
        confirmedCrossProfilePickingState(context, enabled)
    }

    internal fun setCrossProfilePickingEnabled(context: Context, enabled: Boolean): Int = synchronized(policyLock) {
        if (StrictIsolation.active) return@synchronized IShelterService.CROSS_PROFILE_PICKING_UNKNOWN
        val previous = crossProfilePickingOptIn()
        if (enabled == previous || (enabled && isShareIntoWorkRestricted(context))) {
            return@synchronized getCrossProfilePickingState(context)
        }
        try {
            pickingPolicy.apply {
                val state = rebuildWorkProfilePolicies(context, enabled)
                check(LocalStorageManager.getInstance().saveBoolean(LocalStorageManager.PREF_CROSS_PROFILE_PICKING, enabled)) {
                    "Could not save the work-profile picker setting"
                }
                state
            }
        } catch (failure: RuntimeException) {
            try {
                reapplyWorkProfilePolicies(context, previous)
            } catch (rollbackFailure: RuntimeException) {
                failure.addSuppressed(rollbackFailure)
            }
            throw failure
        }
        confirmedCrossProfilePickingState(context, enabled)
    }

    private fun crossProfilePickingOptIn(): Boolean =
        LocalStorageManager.getInstance().getBoolean(LocalStorageManager.PREF_CROSS_PROFILE_PICKING)

    private fun reapplyWorkProfilePolicies(context: Context, enabled: Boolean) =
        pickingPolicy.apply { rebuildWorkProfilePolicies(context, enabled) }

    private fun confirmedCrossProfilePickingState(context: Context, enabled: Boolean): Int {
        val state = CrossProfilePickingPolicy.stateFor(enabled, isShareIntoWorkRestricted(context))
        check(pickingPolicy.isApplied(state)) { "Work-profile picker restrictions changed during policy rebuild" }
        return state
    }

    internal class CrossProfilePickingPolicy {
        private var appliedState = -1

        fun isApplied(state: Int): Boolean = appliedState == state

        fun invalidate() {
            appliedState = -1
        }

        fun apply(rebuild: () -> Int) {
            invalidate()
            appliedState = rebuild()
        }

        companion object {
            // Keep the saved opt-in visible and revocable even while its routes are suppressed.
            fun stateFor(enabled: Boolean, restricted: Boolean): Int =
                (if (enabled) IShelterService.CROSS_PROFILE_PICKING_ENABLED else 0) or
                        (if (restricted) IShelterService.CROSS_PROFILE_PICKING_RESTRICTED else 0)
        }
    }

    // Android's sharing restriction doesn't remove filters installed by a profile owner.
    internal fun isShareIntoWorkRestricted(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && context.getSystemService(UserManager::class.java)!!
            .hasUserRestriction(UserManager.DISALLOW_SHARE_INTO_MANAGED_PROFILE)

    internal fun applyIsolationRoutes(context: Context, isolated: Boolean) {
        pickingPolicy.apply { rebuildWorkProfilePolicies(context, crossProfilePickingOptIn(), isolated) }
    }

    private fun rebuildWorkProfilePolicies(
        context: Context, crossProfilePickingEnabled: Boolean, isolated: Boolean = StrictIsolation.active,
    ): Int {
        workPolicyRebuildAttempted = true
        // Saved again only when this rebuild completes, so a failed one is retried after an update.
        LocalStorageManager.getInstance().remove(LocalStorageManager.PREF_POLICY_INSTALL_TIME)
        val manager = context.getSystemService(DevicePolicyManager::class.java)!!
        val adminComponent = ComponentName(context.applicationContext, ShelterDeviceAdminReceiver::class.java)
        fun allow(filter: IntentFilter, flags: Int) = manager.addCrossProfileIntentFilter(adminComponent, filter, flags)

        // Hide the launcher without interrupting profile finalization.
        setComponentEnabled(context, ComponentName(context, MainActivity::class.java), false)
        // Aliases resolve by their own enabled state, not MainActivity's.
        LauncherIcon.disableAll(context)

        // Clear everything first to ensure our policies are set properly
        manager.clearCrossProfileIntentFilters(adminComponent)

        allow(IntentFilter(DummyActivity.START_SERVICE), DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT)
        allow(IntentFilter(DummyActivity.UNFREEZE_AND_LAUNCH), DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT)
        allow(IntentFilter(DummyActivity.FREEZE_ALL_IN_LIST), DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT)
        // Used by FreezeService in profile
        allow(IntentFilter(DummyActivity.PUBLIC_FREEZE_ALL), DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED)
        allow(IntentFilter(DummyActivity.FINALIZE_PROVISION), DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED)
        allow(IntentFilter(DummyActivity.TURN_ON_FIREWALL), DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED)
        if (!isolated) {
            allow(IntentFilter(DummyActivity.START_FILE_SHUTTLE), DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT)
            allow(IntentFilter(DummyActivity.START_FILE_SHUTTLE_2), DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED)
        }
        allow(IntentFilter(DummyActivity.SYNCHRONIZE_PREFERENCE), DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT)
        // Needed by ShelterService and has to be proxied by the MainActivity in main profile
        allow(IntentFilter(DummyActivity.INSTALL_PACKAGE), DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT)
        allow(IntentFilter(DummyActivity.UNINSTALL_PACKAGE), DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT)

        if (!isolated) {
            val send = IntentFilter(Intent.ACTION_SEND, "*/*").apply {
                addAction(Intent.ACTION_SEND_MULTIPLE)
                addCategory(Intent.CATEGORY_DEFAULT)
            }
            allow(send, DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED)
        }

        // Web links cross only as Silo's signed, sealed request after the user confirms the address, so no intent
        // extras, ClipData or grants go along. Android's restriction on sharing into Work suspends Personal to Work.
        val storage = LocalStorageManager.getInstance()
        val workLinksToPersonal = !isolated && storage.getBoolean(LocalStorageManager.PREF_WORK_LINKS_TO_PERSONAL)
        setLinkActivityEnabled(context, workLinksToPersonal)
        if (workLinksToPersonal) {
            allow(IntentFilter(DummyActivity.OPEN_LINK_IN_PERSONAL), DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED)
        }
        // One reading for both the link and picker routes, so the cached state describes the routes installed here.
        val shareIntoWorkRestricted = isShareIntoWorkRestricted(context)
        if (!isolated && storage.getBoolean(LocalStorageManager.PREF_PERSONAL_LINKS_TO_WORK) && !shareIntoWorkRestricted) {
            allow(IntentFilter(DummyActivity.OPEN_LINK_IN_WORK), DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT)
        }

        // Block contacts searching optionally
        manager.setCrossProfileContactsSearchDisabled(adminComponent,
            isolated || storage.getBoolean(LocalStorageManager.PREF_BLOCK_CONTACTS_SEARCHING))

        enforceUserRestrictions(context)
        SettingsManager.getInstance().applyAll(isolated)
        manager.setProfileEnabled(adminComponent)

        val pickerState = CrossProfilePickingPolicy.stateFor(!isolated && crossProfilePickingEnabled, shareIntoWorkRestricted)
        if (pickerState == IShelterService.CROSS_PROFILE_PICKING_ENABLED) {
            val photoPickerAvailable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2)
            for (picker in crossProfilePickingFilters(photoPickerAvailable)) {
                allow(picker, DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED
                        or DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT)
            }
        }

        // The parent treats this route as readiness. Publish it only after setup succeeds.
        allow(IntentFilter(DummyActivity.TRY_START_SERVICE), DevicePolicyManager.FLAG_MANAGED_CAN_ACCESS_PARENT)
        storage.saveLong(LocalStorageManager.PREF_POLICY_INSTALL_TIME, installTime(context))
        return pickerState
    }

    internal fun crossProfilePickingFilters(photoPickerAvailable: Boolean): List<IntentFilter> {
        val documents = pickingFilter(Intent.ACTION_OPEN_DOCUMENT, "*/*")
        documents.addAction(Intent.ACTION_GET_CONTENT)
        documents.addCategory(Intent.CATEGORY_OPENABLE)
        val filters = mutableListOf(documents)
        if (photoPickerAvailable) {
            filters += pickingFilter(MediaStore.ACTION_PICK_IMAGES)
            filters += pickingFilter(MediaStore.ACTION_PICK_IMAGES, "image/*", "video/*")
        }
        return filters
    }

    private fun pickingFilter(action: String, vararg mimeTypes: String): IntentFilter {
        val filter = IntentFilter(action)
        filter.addCategory(Intent.CATEGORY_DEFAULT)
        try {
            for (type in mimeTypes) filter.addDataType(type)
        } catch (e: IntentFilter.MalformedMimeTypeException) {
            throw IllegalArgumentException(e)
        }
        return filter
    }

    private fun enforceUserRestrictions(context: Context) {
        val manager = context.getSystemService(DevicePolicyManager::class.java)!!
        val adminComponent = ComponentName(context.applicationContext, ShelterDeviceAdminReceiver::class.java)
        manager.clearUserRestriction(adminComponent, UserManager.DISALLOW_INSTALL_APPS)
        applyUnknownSourcesRestriction(manager, adminComponent,
            LocalStorageManager.getInstance().getBoolean(LocalStorageManager.PREF_BLOCK_UNKNOWN_SOURCES))
        manager.clearUserRestriction(adminComponent, UserManager.DISALLOW_UNINSTALL_APPS)

        // It would forward a work app's original intent, with its extras, to a verified personal app.
        manager.clearUserRestriction(adminComponent, UserManager.ALLOW_PARENT_PROFILE_APP_LINKING)
    }

    private fun applyUnknownSourcesRestriction(manager: DevicePolicyManager, admin: ComponentName, blocked: Boolean) {
        if (blocked) {
            manager.addUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
            return
        }
        manager.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            // Polyfill for UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES
            // Don't use this on Android Oreo and later, it will crash
            @Suppress("DEPRECATION")
            manager.setSecureSetting(admin, Settings.Secure.INSTALL_NON_MARKET_APPS, "1")
        }
    }

    // Under the rebuild's lock, so a rebuild cannot apply the choice from before this change.
    internal fun setUnknownSourcesBlocked(context: Context, blocked: Boolean): Unit = synchronized(policyLock) {
        check(LocalStorageManager.getInstance().saveBoolean(LocalStorageManager.PREF_BLOCK_UNKNOWN_SOURCES, blocked)) {
            "Could not save the unknown sources setting"
        }
        applyUnknownSourcesRestriction(context.getSystemService(DevicePolicyManager::class.java)!!,
            ComponentName(context.applicationContext, ShelterDeviceAdminReceiver::class.java), blocked)
    }

    /** See IShelterService.getCrossProfileLinks. Runs in the work profile. */
    internal fun crossProfileLinks(context: Context): Int {
        if (StrictIsolation.active) return 0
        val storage = LocalStorageManager.getInstance()
        var links = 0
        if (storage.getBoolean(LocalStorageManager.PREF_PERSONAL_LINKS_TO_WORK)) links = IShelterService.LINKS_PERSONAL_TO_WORK
        if (storage.getBoolean(LocalStorageManager.PREF_WORK_LINKS_TO_PERSONAL)) {
            links = links or IShelterService.LINKS_WORK_TO_PERSONAL
            if (!isLinkActivityEnabled(context) || !hasProfileRoute(context, Intent(DummyActivity.OPEN_LINK_IN_PERSONAL))) {
                links = links or IShelterService.LINKS_WORK_TO_PERSONAL_SUSPENDED
            }
        }
        return links
    }

    // Silo's screen that offers a web link to the other profile, in this profile.
    private fun linkActivity(context: Context) = ComponentName(context.applicationContext, CrossProfileLinkActivity::class.java)

    internal fun isLinkActivityEnabled(context: Context): Boolean =
        context.packageManager.getComponentEnabledSetting(linkActivity(context)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    internal fun setLinkActivityEnabled(context: Context, enabled: Boolean) =
        setComponentEnabled(context, linkActivity(context), enabled)

    internal fun setComponentEnabled(context: Context, component: ComponentName, enabled: Boolean) =
        context.packageManager.setComponentEnabledSetting(component,
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP)

    /**
     * An update keeps the routes of the older build until the next policy rebuild, so the work profile rebuilds once
     * after each install: on MY_PACKAGE_REPLACED, and again at process start if that failed. Only after setup paired
     * the profiles, so an unfinished setup doesn't publish its routes early. Under the rebuild's lock, so a caller
     * waiting on another rebuild sees its result.
     */
    fun reconcileWorkPoliciesAfterUpdate(context: Context): Unit = synchronized(policyLock) {
        val storage = LocalStorageManager.getInstance()
        try {
            if (!isWorkProfileOwner(context) || !AuthenticationUtility.hasProvisioningKey()
                || storage.getLong(LocalStorageManager.PREF_PARENT_PROFILE_SERIAL, -1) < 0
                || storage.getLong(LocalStorageManager.PREF_POLICY_INSTALL_TIME, -1) == installTime(context)) {
                return@synchronized
            }
            enforceWorkProfilePolicies(context)
        } catch (e: RuntimeException) {
            Log.w("Utility", "Could not rebuild work-profile policies after an update", e)
        }
    }

    private fun installTime(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime

    // Under the rebuild's lock, so a rebuild cannot apply the choice from before this change.
    internal fun setCrossProfileLinks(context: Context, link: Int, enabled: Boolean): Boolean = synchronized(policyLock) {
        if (StrictIsolation.active) return@synchronized false
        val pref = when (link) {
            IShelterService.LINKS_WORK_TO_PERSONAL -> LocalStorageManager.PREF_WORK_LINKS_TO_PERSONAL
            IShelterService.LINKS_PERSONAL_TO_WORK -> LocalStorageManager.PREF_PERSONAL_LINKS_TO_WORK
            else -> throw IllegalArgumentException("Unknown link route $link")
        }
        check(LocalStorageManager.getInstance().saveBoolean(pref, enabled)) { "Could not save the link setting" }
        reapplyWorkProfilePolicies(context, crossProfilePickingOptIn())
        val links = crossProfileLinks(context)
        (links and link != 0) == enabled && (!enabled || link != IShelterService.LINKS_WORK_TO_PERSONAL
            || links and IShelterService.LINKS_WORK_TO_PERSONAL_SUSPENDED == 0)
    }

    fun labels(context: Context, packageNames: Collection<String>): List<CharSequence> = packageNames.map {
        val packages = context.packageManager
        try {
            packages.getApplicationLabel(packages.getApplicationInfo(it, PackageManager.MATCH_UNINSTALLED_PACKAGES))
        } catch (e: PackageManager.NameNotFoundException) {
            it
        }
    }

    /**
     * Unfreezes [packageNames] and returns the ones that stay frozen: Android refused them, or they wait for Silo's
     * firewall. Android saves the policy at once, but the apps' state up to 10 seconds later. If the phone loses power
     * in between, Android 14 to 16 find the two at odds and crash each time it starts, so this saves the state right
     * away. Every unfreeze must go through here.
     */
    fun unfreeze(context: Context, packageNames: Collection<String>): List<String> {
        val policy = context.getSystemService(DevicePolicyManager::class.java)!!
        val admin = ComponentName(context, ShelterDeviceAdminReceiver::class.java)
        val held = WorkFirewall.held(context)
        try {
            return packageNames.filterNot {
                try {
                    // Android also answers false for an app that isn't frozen.
                    it !in held && (policy.setApplicationHidden(admin, it, false) || !policy.isApplicationHidden(admin, it))
                } catch (e: RuntimeException) {
                    false
                }
            }
        } finally {
            savePackageState(context)
            RestartFreezeReceiver.onUnfrozen(context)
        }
    }

    // Android offers this only with a change to a component, so an unused one goes back and forth.
    internal fun savePackageState(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val packages = context.packageManager
        val marker = ComponentName(context, "xyz.serenitty.silo.StateMarker")
        val disabled = packages.getComponentEnabledSetting(marker) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        packages.setComponentEnabledSetting(marker,
            if (disabled) PackageManager.COMPONENT_ENABLED_STATE_DEFAULT else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP or PackageManager.SYNCHRONOUS)
    }

    // Asked once: it starts a process, and the answer never changes.
    val isMIUI: Boolean by lazy {
        try {
            Runtime.getRuntime().exec("getprop ro.miui.ui.version.name").inputStream.bufferedReader()
                .use { it.readLine() }.isNotBlank()
        } catch (e: Exception) {
            false
        }
    }

    fun killShelterServices(serviceMain: IShelterService?, serviceWork: IShelterService?) {
        // Ensure that all our other services are killed at this point
        try {
            serviceWork?.stopShelterService(true)
        } catch (e: Exception) {
            // We are stopping anyway
        }

        try {
            serviceMain?.stopShelterService(false)
        } catch (e: Exception) {
            // We are stopping anyway
        }
    }

    fun createLauncherShortcut(context: Context, launchIntent: Intent, icon: Icon, id: String, label: String) {
        if (!AuthenticationUtility.issueShortcutCredential(launchIntent)) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val shortcutManager = context.getSystemService(ShortcutManager::class.java)!!
            if (shortcutManager.isRequestPinShortcutSupported) {
                val info = ShortcutInfo.Builder(context, id)
                    .setIntent(launchIntent)
                    .setIcon(icon)
                    .setShortLabel(label)
                    .setLongLabel(label)
                    .build()
                shortcutManager.requestPinShortcut(info, null)
            } else {
                Toast.makeText(context, context.getString(R.string.unsupported_launcher), Toast.LENGTH_LONG).show()
            }
        } else {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val launcher = context.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
            if (launcher?.activityInfo == null || "android" == launcher.activityInfo.packageName) {
                Toast.makeText(context, R.string.unsupported_launcher, Toast.LENGTH_LONG).show()
                return
            }
            // Do not broadcast the shortcut credential to unrelated receivers.
            val shortcutIntent = Intent("com.android.launcher.action.INSTALL_SHORTCUT")
                .setPackage(launcher.activityInfo.packageName)
            @Suppress("DEPRECATION")
            shortcutIntent.putExtra(Intent.EXTRA_SHORTCUT_INTENT, launchIntent)
                .putExtra(Intent.EXTRA_SHORTCUT_NAME, label)
                .putExtra(Intent.EXTRA_SHORTCUT_ICON, icon.loadDrawable(context)!!.toBitmap())
            context.sendBroadcast(shortcutIntent)
            Toast.makeText(context, R.string.shortcut_create_success, Toast.LENGTH_SHORT).show()
        }
    }

    // From <https://developer.android.com/topic/performance/graphics/load-bitmap>
    fun decodeSampledBitmap(filePath: String, reqWidth: Int, reqHeight: Int): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(filePath, options)
        options.inSampleSize = 1
        // Bound the longest edge, including panoramic images.
        while (options.outHeight / 2 / options.inSampleSize >= reqHeight || options.outWidth / 2 / options.inSampleSize >= reqWidth) {
            options.inSampleSize *= 2
        }
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeFile(filePath, options)
    }

    // Check if USAGE_STATS is granted
    fun checkUsageStatsPermission(context: Context): Boolean =
        checkSpecialAccessPermission(context, AppOpsManager.OPSTR_GET_USAGE_STATS)

    // Check if SYSTEM_ALERT_WINDOW is granted
    fun checkSystemAlertPermission(context: Context): Boolean =
        checkSpecialAccessPermission(context, AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW)

    // Check if all file access r/w is granted
    @TargetApi(Build.VERSION_CODES.R)
    fun checkAllFileAccessPermission(): Boolean = Environment.isExternalStorageManager()

    // Check special access permission through AppOps
    fun checkSpecialAccessPermission(context: Context, name: String): Boolean {
        val appops = context.getSystemService(AppOpsManager::class.java)!!
        @Suppress("DEPRECATION")
        val mode = appops.checkOpNoThrow(name, Process.myUid(), context.packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    // Whether a notification on [channelId] would show. A channel not created yet does not block it.
    fun canNotify(context: Context, channelId: String): Boolean {
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (notifications == null || !notifications.areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O
            || notifications.getNotificationChannel(channelId)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    const val IMPORTANT_CHANNEL = "ShelterService-Important"

    // A silent notification for Silo's services, or an [important] one that needs the user.
    fun buildNotification(
        context: Context, title: String, desc: String, icon: Int, important: Boolean = false,
    ): NotificationCompat.Builder {
        val id = if (important) IMPORTANT_CHANNEL else "ShelterService"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(id,
                context.getString(if (important) R.string.notifications_important else R.string.app_name),
                if (important) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_MIN)
            channel.enableVibration(important)
            context.getSystemService(NotificationManager::class.java)!!.createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(context, id)
            .setTicker(title)
            .setContentTitle(title)
            .setContentText(desc)
            .setSmallIcon(icon)
            .setShowWhen(false)
            .setPriority(if (important) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_MIN)
    }
}
