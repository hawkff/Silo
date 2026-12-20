package xyz.serenitty.silo.util

import android.annotation.TargetApi
import android.app.AppOpsManager
import android.app.Notification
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
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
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
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import xyz.serenitty.silo.R
import xyz.serenitty.silo.receivers.ShelterDeviceAdminReceiver
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.CrossProfileLinkActivity
import xyz.serenitty.silo.ui.DummyActivity
import xyz.serenitty.silo.ui.LauncherIcon
import xyz.serenitty.silo.ui.MainActivity
import java.io.FileDescriptor
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

object Utility {
    // The system sends this to registered receivers; its constant is not in the public SDK.
    private const val ACTION_USER_RESTRICTIONS_CHANGED = "android.os.action.USER_RESTRICTIONS_CHANGED"
    // A sharing change and a policy rebuild must never interleave with an isolation transition.
    internal val policyLock = Any()
    private val pickingPolicy = CrossProfilePickingPolicy()
    private var pickingRestrictionsReceiver: BroadcastReceiver? = null
    private var workPolicyRebuildAttempted = false
    // A failed SharedPreferences commit can still change the value in memory.
    private var pickerOptInToRestore: Boolean? = null

    // Determine if the current app is the owner of the current profile
    @JvmStatic
    fun isProfileOwner(context: Context): Boolean =
        context.getSystemService(DevicePolicyManager::class.java)!!.isProfileOwnerApp(context.packageName)

    @JvmStatic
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
    @JvmStatic
    fun isSiloUid(uid: Int, user: UserHandle?): Boolean = isSiloAppId(uid) && UserHandle.getUserHandleForUid(uid) == user

    // The other profile's user from its saved serial, or null if none is saved or it no longer exists.
    @JvmStatic
    fun pairedProfile(context: Context): UserHandle? {
        val key = if (isWorkProfileOwner(context)) LocalStorageManager.PREF_PARENT_PROFILE_SERIAL
            else LocalStorageManager.PREF_WORK_PROFILE_SERIAL
        val serial = LocalStorageManager.getInstance().getLong(key, -1)
        return if (serial < 0) null else context.getSystemService(UserManager::class.java)!!.getUserForSerialNumber(serial)
    }

    // Silo in exactly the paired profile: never this profile, another profile, or an unknown pairing.
    @JvmStatic
    fun isPairedSilo(context: Context, uid: Int): Boolean =
        isPairedSilo(uid, pairedProfile(context), Process.myUserHandle())

    internal fun isPairedSilo(uid: Int, paired: UserHandle?, self: UserHandle): Boolean =
        paired != null && paired != self && isSiloUid(uid, paired)

    // A sibling profile running the same APK is not necessarily our paired endpoint.
    @JvmStatic
    fun isSiloCaller(context: Context, uid: Int): Boolean =
        uid == Process.myUid() || (isSiloAppId(uid) && isPairedSilo(context, uid))

    @JvmStatic
    fun stringJoin(delimiter: String, list: Array<String>): String = list.joinToString(delimiter)

    // Affiliate an Intent to another profile (i.e. the Work profile that we manage)
    // This method cares nothing about if the other profile even exists.
    // When there is no other profile, this method throws an IllegalStateException
    // which can be caught and resolved.
    @JvmStatic
    fun transferIntentToProfile(context: Context, intent: Intent) {
        transferIntentToProfileUnsigned(context, intent)
        // Add signature
        AuthenticationUtility.signIntent(intent)
    }

    @JvmStatic
    fun transferIntentToProfileUnsigned(context: Context, intent: Intent) {
        // Cross-profile matches are represented by a platform forwarder, not by the peer app.
        val forwarder = context.packageManager.queryIntentActivities(intent, 0)
            .firstOrNull { it.activityInfo.packageName == "android" }
            ?: throw IllegalStateException("Cannot find an intent in other profile")
        intent.component = ComponentName(forwarder.activityInfo.packageName, forwarder.activityInfo.name)
    }

    @JvmStatic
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

    @JvmStatic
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
    @JvmStatic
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
                pickerOptInToRestore = previous
                saveCrossProfilePickingOptIn(enabled)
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

    private fun crossProfilePickingOptIn(): Boolean = pickerOptInToRestore
        ?: LocalStorageManager.getInstance().getBoolean(LocalStorageManager.PREF_CROSS_PROFILE_PICKING)

    private fun saveCrossProfilePickingOptIn(enabled: Boolean) {
        check(LocalStorageManager.getInstance().saveCrossProfilePicking(enabled)) {
            "Could not save the work-profile picker setting"
        }
        pickerOptInToRestore = null
    }

    private fun reapplyWorkProfilePolicies(context: Context, enabled: Boolean) {
        pickingPolicy.apply {
            try {
                if (pickerOptInToRestore != null) saveCrossProfilePickingOptIn(enabled)
            } catch (failure: RuntimeException) {
                // Even if we cannot restore the saved opt-in, try to restore the routes.
                try {
                    rebuildWorkProfilePolicies(context, enabled)
                } catch (rebuildFailure: RuntimeException) {
                    failure.addSuppressed(rebuildFailure)
                }
                throw failure
            }
            rebuildWorkProfilePolicies(context, enabled)
        }
    }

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
        context.packageManager.setComponentEnabledSetting(
            ComponentName(context.applicationContext, MainActivity::class.java),
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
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

    internal fun setLinkActivityEnabled(context: Context, enabled: Boolean) = context.packageManager.setComponentEnabledSetting(
        linkActivity(context),
        if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
        PackageManager.DONT_KILL_APP)

    /**
     * An update keeps the routes of the older build until the next policy rebuild, so the work profile rebuilds once
     * after each install: on MY_PACKAGE_REPLACED, and again at process start if that failed. Only after setup paired
     * the profiles, so an unfinished setup doesn't publish its routes early. Under the rebuild's lock, so a caller
     * waiting on another rebuild sees its result.
     */
    @JvmStatic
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

    // Detect if the device is MIUI
    @JvmStatic
    fun isMIUI(): Boolean = try {
        val proc = Runtime.getRuntime().exec("getprop ro.miui.ui.version.name")
        proc.inputStream.bufferedReader().readLine()!!.trim().isNotEmpty()
    } catch (e: Exception) {
        false
    }

    // From <https://stackoverflow.com/questions/3035692/how-to-convert-a-drawable-to-a-bitmap>
    @JvmStatic
    fun drawableToBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable) return drawable.bitmap

        val width = drawable.intrinsicWidth.coerceAtLeast(1)
        val height = drawable.intrinsicHeight.coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }

    @JvmStatic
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

    @JvmStatic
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
                .putExtra(Intent.EXTRA_SHORTCUT_ICON, drawableToBitmap(icon.loadDrawable(context)!!))
            context.sendBroadcast(shortcutIntent)
            Toast.makeText(context, R.string.shortcut_create_success, Toast.LENGTH_SHORT).show()
        }
    }

    // Functions to load scaled down version of Bitmap
    // from <https://developer.android.com/topic/performance/graphics/load-bitmap>
    @JvmStatic
    fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
        // Raw height and width of image
        val height = options.outHeight
        val width = options.outWidth
        var inSampleSize = 1

        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2

            // Bound the longest edge, including panoramic images.
            while (halfHeight / inSampleSize >= reqHeight || halfWidth / inSampleSize >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    @JvmStatic
    fun decodeSampledBitmap(filePath: String, reqWidth: Int, reqHeight: Int): Bitmap? =
        decodeSampled(reqWidth, reqHeight) { BitmapFactory.decodeFile(filePath, it) }

    @JvmStatic
    fun decodeSampledBitmap(fd: FileDescriptor, reqWidth: Int, reqHeight: Int): Bitmap? =
        decodeSampled(reqWidth, reqHeight) { BitmapFactory.decodeFileDescriptor(fd, null, it) }

    private inline fun decodeSampled(reqWidth: Int, reqHeight: Int, decode: (BitmapFactory.Options) -> Bitmap?): Bitmap? {
        // First decode with inJustDecodeBounds=true to check dimensions
        val options = BitmapFactory.Options()
        options.inJustDecodeBounds = true
        decode(options)
        options.inSampleSize = calculateInSampleSize(options, reqWidth, reqHeight)
        options.inJustDecodeBounds = false
        return decode(options)
    }

    // Get file's extension name
    @JvmStatic
    fun getFileExtension(filePath: String): String? {
        val index = filePath.lastIndexOf('.')
        return if (index > 0) filePath.substring(index + 1) else null
    }

    // Check if USAGE_STATS is granted
    @JvmStatic
    fun checkUsageStatsPermission(context: Context): Boolean =
        checkSpecialAccessPermission(context, AppOpsManager.OPSTR_GET_USAGE_STATS)

    // Check if SYSTEM_ALERT_WINDOW is granted
    @JvmStatic
    fun checkSystemAlertPermission(context: Context): Boolean =
        checkSpecialAccessPermission(context, AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW)

    // Check if all file access r/w is granted
    @JvmStatic
    @TargetApi(Build.VERSION_CODES.R)
    fun checkAllFileAccessPermission(): Boolean = Environment.isExternalStorageManager()

    // Check special access permission through AppOps
    @JvmStatic
    fun checkSpecialAccessPermission(context: Context, name: String): Boolean {
        val appops = context.getSystemService(AppOpsManager::class.java)!!
        @Suppress("DEPRECATION")
        val mode = appops.checkOpNoThrow(name, Process.myUid(), context.packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    // Pipe an InputStream to OutputStream
    @JvmStatic
    @Throws(IOException::class)
    fun pipe(input: InputStream, output: OutputStream) {
        input.copyTo(output, 65536)
    }

    // Utilities to build notifications for cross-version compatibility
    private const val NOTIFICATION_CHANNEL_ID = "ShelterService"
    private const val NOTIFICATION_CHANNEL_IMPORTANT = "ShelterService-Important"

    @JvmStatic
    fun buildNotification(context: Context, ticker: String, title: String, desc: String, icon: Int): Notification =
        buildNotification(context, false, ticker, title, desc, icon)

    @JvmStatic
    fun buildNotification(
        context: Context, important: Boolean, ticker: String, title: String, desc: String, icon: Int,
    ): Notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        buildNotificationOreo(context, important, ticker, title, desc, icon)
    } else {
        buildNotificationLollipop(context, important, ticker, title, desc, icon)
    }

    @Suppress("DEPRECATION")
    private fun buildNotificationLollipop(
        context: Context, important: Boolean, ticker: String, title: String, desc: String, icon: Int,
    ): Notification = Notification.Builder(context)
        .setTicker(ticker)
        .setContentTitle(title)
        .setContentText(desc)
        .setSmallIcon(icon)
        .setPriority(if (important) Notification.PRIORITY_MAX else Notification.PRIORITY_MIN)
        .build()

    @TargetApi(Build.VERSION_CODES.O)
    private fun buildNotificationOreo(
        context: Context, important: Boolean, ticker: String, title: String, desc: String, icon: Int,
    ): Notification {
        val id = if (important) NOTIFICATION_CHANNEL_IMPORTANT else NOTIFICATION_CHANNEL_ID
        // Android O and later: Notification Channel
        val nm = context.getSystemService(NotificationManager::class.java)!!
        if (nm.getNotificationChannel(id) == null) {
            nm.createNotificationChannel(NotificationChannel(
                id,
                context.getString(if (important) R.string.notifications_important else R.string.app_name),
                if (important) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_MIN))
        }

        // Disable everything: do not disturb the user
        val chan = nm.getNotificationChannel(id)
        if (!important) {
            chan.enableVibration(false)
            chan.enableLights(false)
            chan.importance = NotificationManager.IMPORTANCE_MIN
        } else {
            chan.enableVibration(true)
            chan.importance = NotificationManager.IMPORTANCE_HIGH
        }
        nm.createNotificationChannel(chan)

        // Create foreground notification to keep the service alive
        return Notification.Builder(context, id)
            .setTicker(ticker)
            .setContentTitle(title)
            .setContentText(desc)
            .setSmallIcon(icon)
            .build()
    }

    // A wrapper over arbitrary ActivityResultContract that provides
    // hardcoded input parameters and do not accept input with launch()
    class ActivityResultContractInputWrapper<I, O, T : ActivityResultContract<I, O>>(
        private val inner: T,
        private val input: I,
    ) : ActivityResultContract<Void?, O>() {
        override fun createIntent(context: Context, input: Void?): Intent = inner.createIntent(context, this.input)

        override fun parseResult(resultCode: Int, intent: Intent?): O = inner.parseResult(resultCode, intent)
    }
}
