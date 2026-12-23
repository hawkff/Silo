package xyz.serenitty.silo.ui

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BadParcelableException
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcelable
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import xyz.serenitty.silo.BuildConfig
import xyz.serenitty.silo.R
import xyz.serenitty.silo.ShelterApplication
import xyz.serenitty.silo.firewall.Firewall
import xyz.serenitty.silo.firewall.WorkFirewall
import xyz.serenitty.silo.receivers.RefreezeNotificationReceiver
import xyz.serenitty.silo.receivers.ShelterDeviceAdminReceiver
import xyz.serenitty.silo.services.FreezeService
import xyz.serenitty.silo.services.IAppInstallCallback
import xyz.serenitty.silo.services.IFileShuttleService
import xyz.serenitty.silo.services.IFileShuttleServiceCallback
import xyz.serenitty.silo.services.ShelterService
import xyz.serenitty.silo.util.AppCopier
import xyz.serenitty.silo.util.AuthenticationUtility
import xyz.serenitty.silo.util.FileProviderProxy
import xyz.serenitty.silo.util.InstallationProgressListener
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.SettingsManager
import xyz.serenitty.silo.util.Utility
import xyz.serenitty.silo.util.WorkSecurity
import xyz.serenitty.silo.util.declaredSize
import xyz.serenitty.silo.util.isArchivedApk
import java.io.Closeable
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

// DummyActivity does nothing about presenting any UI
// It is a wrapper over various different operations
// that might be required to perform across user profiles
// which is only possible through Intents that are in
// the crossProfileIntentFilter
class DummyActivity : Activity() {
    private class SameProcessRequest(intent: Intent, val expiresAt: Long) {
        val intent = Intent(intent)
    }

    // An authorized START_SERVICE whose reply is pending. It survives a configuration change, not process death.
    private class StartServiceRequest(val intent: Intent) {
        // The instance that currently holds this request and sends its reply.
        var activity: StartServiceActivity? = null
    }

    // What a configuration change keeps: the running request, already authorized, and the requests behind it.
    private class RetainedRequests(
        val installer: InstallerRequest?,
        val active: Intent?,
        val awaitingPermission: Boolean,
        val queued: List<Intent>,
    )

    /**
     * An install or uninstall, from its authorized request until its requester has the answer. It ends only through
     * [complete], once: on Android's result, a cancel, a failure, Silo's own end, or Android not answering in time.
     */
    internal class InstallerRequest(context: Context, val intent: Intent) {
        private val app: Context = context.applicationContext
        var started = false
            private set
        // The instance that currently holds this request; results go to it.
        var activity: DummyActivity? = null
        private var completed = false
        var sessionId = -1
        // The APK being copied, so a cancel can stop the copy instead of waiting for its source.
        @Volatile
        var copySource: Closeable? = null
        var callbackId: Uri? = null
        var callback: PendingIntent? = null
        private var callbackReceiver: BroadcastReceiver? = null
        // Android's confirmation screen, kept until the holder is in front, since Android blocks background starts.
        private var confirmation: Intent? = null
        private var confirmationStarted = false
        // Android has the request, so ending it early can no longer tell the requester what happened.
        var handedOff = false
            private set
        private val answerTimeout = Runnable { end(ShelterService.RESULT_NOT_CONFIRMED) }

        init {
            synchronized(DummyActivity) { installerRequests++ }
        }

        fun startOnce(): Boolean {
            if (started) return false
            started = true
            return true
        }

        /**
         * A broadcast, not an activity start: Android blocks an installer's activity start while Silo is in the
         * background, for example after the user turned on installs from Silo in Settings.
         */
        fun createCallback(context: Context): PendingIntent {
            // Use data, not extras, to make each mutable PendingIntent distinct.
            val id = Uri.fromParts("silo-installer", UUID.randomUUID().toString(), null)
            callbackId = id
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val holder = activity
                    if (holder != null && holder.installerRequest === this@InstallerRequest
                        && isInstallerCallback(intent, callbackId)) holder.onInstallerStatus(intent)
                }
            }
            val filter = IntentFilter(PACKAGEINSTALLER_CALLBACK).apply { addDataScheme(id.scheme) }
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            callbackReceiver = receiver
            val intent = Intent(PACKAGEINSTALLER_CALLBACK).setPackage(context.packageName).setData(id)
            return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_MUTABLE)
                .also { callback = it }
        }

        // Keeps the confirmation from Android's result for [takeConfirmation]; one per request.
        fun offerConfirmation(result: Intent) {
            if (confirmationStarted || confirmation != null) return
            @Suppress("DEPRECATION")
            confirmation = result.getParcelableExtra<Parcelable>(Intent.EXTRA_INTENT) as? Intent
        }

        fun takeConfirmation(): Intent? = confirmation?.also {
            confirmation = null
            confirmationStarted = true
        }

        /** Android has the request now; it must answer within [timeoutMillis], or the result is not confirmed. */
        fun awaitAnswer(timeoutMillis: Long) {
            if (completed) return
            handedOff = true
            MAIN.removeCallbacks(answerTimeout)
            MAIN.postDelayed(answerTimeout, timeoutMillis)
        }

        fun clearCallback() {
            callbackId = null
            callback?.cancel()
            callback = null
            val receiver = callbackReceiver ?: return
            callbackReceiver = null
            app.unregisterReceiver(receiver)
        }

        fun releaseForwardedApk(context: Context) {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Uri>("direct_install_apk")?.let { FileProviderProxy.releaseForward(context, it) }
        }

        // Ends the request through the instance that holds it, which then finishes, or directly when none does.
        fun end(resultCode: Int) {
            val holder = activity
            if (holder != null && holder.installerRequest === this) holder.appInstallFinished(resultCode) else complete(resultCode)
        }

        // Ends the request once: drops its installer callback and APK forwarder, then tells the requester.
        fun complete(resultCode: Int) {
            if (completed) return
            completed = true
            MAIN.removeCallbacks(answerTimeout)
            confirmation = null
            if (resultCode == ShelterService.RESULT_NOT_CONFIRMED && intent.getBooleanExtra(EXTRA_BLOCK_NETWORK, false)) {
                // Nothing could freeze the app if Android installed it later.
                try {
                    app.packageManager.packageInstaller.abandonSession(sessionId)
                } catch (e: RuntimeException) {
                    // Android has finished it.
                }
            }
            try {
                clearCallback()
                releaseForwardedApk(app)
                val callback = intent.getBundleExtra("callback")
                    ?.let { IAppInstallCallback.Stub.asInterface(it.getBinder("callback")) }
                try {
                    callback?.callback(resultCode)
                } catch (ignored: RemoteException) {
                }
            } finally {
                val stop = synchronized(DummyActivity) {
                    installerRequests--
                    stopAfterInstallers.takeIf { installerRequests == 0 }.also { if (it != null) stopAfterInstallers = null }
                }
                // Posted, so the holder finishes first; a request that started meanwhile keeps it waiting.
                stop?.let { MAIN.post { runAfterInstallers(it) } }
            }
        }
    }

    private var isProfileOwner = false
    private lateinit var policyManager: DevicePolicyManager
    private var installerRequest: InstallerRequest? = null
    private var installerProgress: InstallationProgressListener? = null
    private var resumed = false

    // The authorized request this instance runs, other than an installer request, and whether it waits for a
    // permission result. Its signature is used up, so a recreated instance takes it over without checking again.
    private var activeRequest: Intent? = null
    private var awaitingPermission = false

    // Authorized requests that arrived while this instance was busy (see queuesWhileBusy). Each runs when the
    // one before it finishes.
    private val queuedRequests = ArrayDeque<Intent>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val retained = lastNonConfigurationInstance as RetainedRequests?
        installerRequest = retained?.installer?.also { it.activity = this }
        if (!AuthenticationUtility.hasProvisioningKey()) {
            finish()
            return
        }
        policyManager = getSystemService(DevicePolicyManager::class.java)
        isProfileOwner = policyManager.isProfileOwnerApp(packageName)
        // Restored only now: finish() runs the next one, which needs the state above.
        retained?.let { queuedRequests.addAll(it.queued) }
        installerRequest?.let {
            showInstallerProgress(packageManager.packageInstaller, it)
            return // Await the outstanding permission or installer result, not a new launch.
        }
        retained?.active?.let { active ->
            setIntent(active)
            activeRequest = active
            // A pending permission result is delivered to this instance; otherwise run the request again.
            if (retained.awaitingPermission) awaitingPermission = true else init()
            return
        }
        // A process recreation cannot recover the consumed request or its live capabilities.
        if (savedInstanceState != null && isInstallerAction(intent.action)) {
            finish()
            return
        }

        try {
            if (SYNCHRONIZE_PREFERENCE == intent.action) {
                actionSynchronizePreference(intent)
                finish()
                return
            }
            val request = authorizedRequest(intent)
            when {
                request == null -> {
                    finish()
                    return
                }
                isInstallerAction(request.action) -> installerRequest = InstallerRequest(this, request).also { it.activity = this }
                else -> {
                    setIntent(request)
                    activeRequest = request
                }
            }
        } catch (e: BadParcelableException) {
            finish()
            return
        }
        if (isProfileOwner) {
            // If we are the profile owner, we enforce all our policies
            // so that we can make sure those are updated with our app
            Utility.enforceWorkProfilePolicies(this)

            // Don't interrupt setup or an app launch with a notification permission dialog.
            val action = intent.action
            if (FINALIZE_PROVISION != action && !isOpenLinkAction(action) && !isUnfreezeAndLaunchAction(action)
                && requestNotificationPermissionOnce(this)) {
                awaitingPermission = true
                return // Continues in onRequestPermissionsResult.
            }
        }

        init()
    }

    // The request to run if [intent] is authorized: the intent itself, or the same-process request it refers to.
    private fun authorizedRequest(intent: Intent): Intent? {
        val action = intent.action
        // START_SERVICE has its own activity, StartServiceActivity.
        if (action == null || PACKAGEINSTALLER_CALLBACK == action || START_SERVICE == action) return null

        val request = takeSameProcessRequest(intent)
        if (request != null) return request.takeUnless { PUBLIC_FREEZE_ALL == action && isProfileOwner }
        if (isInstallerAction(action)) return null
        val authorized = if (PUBLIC_UNFREEZE_AND_LAUNCH == action) {
            !isProfileOwner && AuthenticationUtility.checkShortcutCredential(intent)
        } else if (PUBLIC_FREEZE_ALL == action) {
            !isProfileOwner && (AuthenticationUtility.checkShortcutCredential(intent)
                || AuthenticationUtility.checkIntent(intent)) // The private notification relay.
        } else if (isUnfreezeAndLaunchAction(action) || FREEZE_ALL_IN_LIST == action || OPEN_LINK_IN_WORK == action) {
            isProfileOwner && AuthenticationUtility.checkIntent(intent)
        } else if (OPEN_LINK_IN_PERSONAL == action || TURN_ON_FIREWALL == action) {
            !isProfileOwner && AuthenticationUtility.checkIntent(intent)
        } else {
            AuthenticationUtility.checkIntent(intent)
        }
        return if (authorized) intent else null
    }

    override fun finish() {
        // The activity stays for the next queued request instead, unless Back ends one still in progress.
        val next = if (installerRequest == null) queuedRequests.removeFirstOrNull() else null
        if (next == null) {
            super.finish()
            return
        }
        setIntent(next)
        activeRequest = next
        init()
    }

    private fun init() {
        installerRequest?.let { request ->
            if (isFinishing || !request.startOnce()) return
            if (INSTALL_PACKAGE == request.intent.action) {
                actionInstallPackage(request)
            } else {
                actionUninstallPackage(request)
            }
            return
        }

        when (intent.action) {
            TRY_START_SERVICE -> {
                // Dummy activity with dummy intent won't ever fail :)
                // This is used for testing if work mode is disabled from MainActivity
                setResult(RESULT_OK)
                finish()
            }
            FINALIZE_PROVISION -> actionFinalizeProvision()
            UNFREEZE_AND_LAUNCH, PUBLIC_UNFREEZE_AND_LAUNCH -> actionUnfreezeAndLaunch()
            PUBLIC_FREEZE_ALL -> forwardFreezeAllInList(this)
            FREEZE_ALL_IN_LIST -> actionFreezeAllInList()
            START_FILE_SHUTTLE, START_FILE_SHUTTLE_2 -> actionStartFileShuttle()
            OPEN_LINK_IN_WORK, OPEN_LINK_IN_PERSONAL -> actionOpenLink()
            TURN_ON_FIREWALL -> {
                startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_TURN_ON_FIREWALL, true))
                finish()
            }
            else -> finish()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        try {
            handleNewIntent(intent)
        } catch (e: BadParcelableException) {
            // This activity is exported: drop a malformed intent as the cold-start path does.
        }
    }

    private fun handleNewIntent(intent: Intent) {
        if (isInstallerAction(intent.action)) {
            // This instance is busy. Refuse the newer request explicitly instead of dropping it.
            takeSameProcessRequest(intent)?.let {
                InstallerRequest(this, it).complete(RESULT_CANCELED)
                Toast.makeText(this, R.string.install_in_progress, Toast.LENGTH_LONG).show()
            }
            return
        }
        if (isFinishing || !AuthenticationUtility.hasProvisioningKey()) return
        handleNewRequest(intent)
    }

    // Android's installer reports on the installer request this instance holds.
    private fun onInstallerStatus(intent: Intent) {
        val request = installerRequest
        if (request == null || isFinishing) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
        if (status == Int.MIN_VALUE) return
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            request.offerConfirmation(intent)
            if (resumed) startConfirmation()
            return
        }
        if (status == PackageInstaller.STATUS_SUCCESS && isProfileOwner && INSTALL_PACKAGE == request.intent.action) {
            val name = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME) ?: request.intent.getStringExtra("package")
            // Before anything can start the app. A listed app that comes back has a new UID, which no rule blocks yet.
            if (name != null && (request.intent.getBooleanExtra(EXTRA_BLOCK_NETWORK, false) || name in WorkFirewall.packages(this))) {
                WorkFirewall.hold(this, name)
            }
        }
        appInstallFinished(when (status) {
            PackageInstaller.STATUS_SUCCESS -> RESULT_OK
            PackageInstaller.STATUS_FAILURE_ABORTED -> RESULT_CANCELED
            else -> failure(request)
        })
    }

    // The user chose to copy an app that installs fine otherwise, so its failure needs an explanation.
    private fun failure(request: InstallerRequest) =
        if (request.intent.hasExtra("copy_of") || request.intent.hasExtra(EXTRA_FIREWALL_HELPER)) ShelterService.RESULT_CANNOT_COPY
        else RESULT_CANCELED

    private fun startConfirmation() {
        val request = installerRequest ?: return
        val confirmation = request.takeConfirmation() ?: return
        try {
            startActivity(confirmation)
        } catch (e: ActivityNotFoundException) {
            abandonAndCancel(packageManager.packageInstaller, request)
        } catch (e: SecurityException) {
            abandonAndCancel(packageManager.packageInstaller, request)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        startConfirmation()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    // A signed request for a busy instance gets the same authorization as a cold start, then runs now, waits,
    // or is refused with a message.
    private fun handleNewRequest(intent: Intent) {
        when (intent.action) {
            SYNCHRONIZE_PREFERENCE -> actionSynchronizePreference(intent)
            // This answers through this activity's result, which belongs to the request that started it.
            TRY_START_SERVICE, PACKAGEINSTALLER_CALLBACK -> Unit
            else -> {
                val request = authorizedRequest(intent) ?: return
                if (queuesWhileBusy(request.action)) {
                    queuedRequests.addLast(request)
                } else {
                    // A launch or freeze that ran later could undo a newer change; the user taps again.
                    Toast.makeText(this, R.string.request_busy, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onRetainNonConfigurationInstance(): Any =
        RetainedRequests(installerRequest, activeRequest, awaitingPermission, queuedRequests.toList())

    override fun onDestroy() {
        installerProgress?.dismiss()
        installerRequest?.let { if (it.activity === this) it.activity = null }
        if (!isChangingConfigurations) {
            // A copy still running finds the callback gone and abandons its session.
            installerRequest?.let { it.complete(if (it.handedOff) ShelterService.RESULT_NOT_CONFIRMED else RESULT_CANCELED) }
            // Answer waiting File Shuttle requests at once instead of leaving them to time out.
            for (request in queuedRequests) {
                if (isFileShuttleAction(request.action)) sendFileShuttle(request, null)
            }
        }
        // The recreated instance owns the retained requests now; a late finish() here must not run one.
        queuedRequests.clear()
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && requestCode == REQUEST_UNINSTALL_PACKAGE
            && !isFinishing && installerRequest?.started == true) {
            appInstallFinished(resultCode)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        awaitingPermission = false
        when (requestCode) {
            REQUEST_PERMISSION_EXTERNAL_STORAGE -> {
                // An interrupted request delivers no results.
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                    doStartFileShuttle()
                } else {
                    refuseFileShuttle()
                }
            }
            // Regardless of the result, continue initialization
            // This is fine because most functionalities will work anyway; it will just be a bit buggy
            // and unreliable.
            REQUEST_PERMISSION_POST_NOTIFICATIONS -> init()
            else -> super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        }
    }

    private fun actionFinalizeProvision() {
        // Only the parent profile receives this signed pre-Oreo completion message.
        if (!isProfileOwner && Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            LocalStorageManager.getInstance().setBoolean(LocalStorageManager.PREF_HAS_SETUP, true)
            LocalStorageManager.getInstance().setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false)
            startActivity(Intent(this, SetupWizardActivity::class.java)
                .setAction(SetupWizardActivity.ACTION_PROFILE_PROVISIONED))
            Toast.makeText(this, getString(R.string.provision_finished), Toast.LENGTH_LONG).show()
        }
        finish()
    }

    private fun actionInstallPackage(request: InstallerRequest) {
        // Android's installer refuses Silo then, and leaves the session and its progress dialog waiting.
        if (getSystemService(UserManager::class.java).hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)) {
            Toast.makeText(this, R.string.install_blocked_unknown_sources, Toast.LENGTH_LONG).show()
            appInstallFinished(RESULT_CANCELED)
            return
        }
        val extras = request.intent
        extras.getStringExtra("copy_of")?.let { original ->
            installThroughSession(request) { session -> writeCopy(applicationContext, original, extras.getStringExtra("package")!!, session) }
            return
        }
        if (extras.getBooleanExtra(EXTRA_FIREWALL_HELPER, false)) {
            installThroughSession(request) { session -> writeFirewallHelper(applicationContext, session) }
            return
        }
        // A cloned app's own APK, or a forwarded APK: a FileProviderProxy Uri for a descriptor the other profile sent.
        // Silo copies either into a PackageInstaller session on every Android version, so the installer never
        // receives a grant to read it.
        @Suppress("DEPRECATION")
        val uri = extras.getStringExtra("apk")?.let { Uri.fromFile(File(it)) }
            ?: extras.getParcelableExtra("direct_install_apk")
        if (uri == null) {
            appInstallFinished(RESULT_CANCELED)
            return
        }
        val uris = listOf(uri) + extras.getStringArrayExtra("split_apks").orEmpty().map { Uri.fromFile(File(it)) }
        val resolver = applicationContext.contentResolver
        installThroughSession(request) { session ->
            writeApks(resolver, uris, session, extras.getBooleanExtra("apk_archive", false)) { request.copySource = it }
        }
    }

    // Runs [write] off the main thread; it returns whether the session has everything.
    private fun installThroughSession(request: InstallerRequest, write: (PackageInstaller.Session) -> Boolean) {
        val pi = packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val session = try {
            request.sessionId = pi.createSession(params)
            pi.openSession(request.sessionId)
        } catch (e: Exception) {
            // For example, no storage for the session, too many open sessions or a restriction on installing apps.
            abandonAndCancel(pi, request)
            return
        }
        showInstallerProgress(pi, request)
        request.createCallback(this)
        writeInBackground(session, write) { written ->
            // True destruction cancels the callback; a configuration relaunch keeps it.
            val callback = request.callback
            val committed = written && callback != null && try {
                session.setStagingProgress(0.1f)
                session.commit(callback.intentSender)
                true
            } catch (e: RuntimeException) {
                false // For example, a cancel abandoned the session already.
            }
            try {
                if (!committed) session.abandon()
            } catch (e: RuntimeException) {
                // A cancel abandoned it already.
            } finally {
                session.close()
            }
            // This runs on the main thread.
            if (committed) request.awaitAnswer(ANSWER_TIMEOUT_MILLIS) else request.end(failure(request))
        }
    }

    private fun showInstallerProgress(pi: PackageInstaller, request: InstallerRequest) {
        if (request.sessionId == -1) return
        val session = pi.getSessionInfo(request.sessionId) ?: return
        // A finished session whose result never arrives must not leave this activity busy.
        val listener = InstallationProgressListener(this, pi, session, { cancelInstall(pi, request) }) {
            request.awaitAnswer(ANSWER_AFTER_SESSION_MILLIS)
        }
        installerProgress = listener
        pi.registerSessionCallback(listener)
    }

    // Android gave no session, or Silo drops the one it gave; the requester hears back once.
    private fun abandonAndCancel(pi: PackageInstaller, request: InstallerRequest, resultCode: Int = failure(request)) {
        if (request.sessionId != -1) {
            try {
                pi.abandonSession(request.sessionId)
            } catch (ignored: RuntimeException) {
            }
        }
        appInstallFinished(resultCode)
    }

    // The user stops waiting. Android's result still wins if it arrived first; a later one is ignored.
    private fun cancelInstall(pi: PackageInstaller, request: InstallerRequest) {
        if (installerRequest !== request) return
        // A copy still running fails at once; its callback then finds the request ended.
        try {
            request.copySource?.close()
        } catch (e: IOException) {
            // Closing is all that matters.
        }
        abandonAndCancel(pi, request, RESULT_CANCELED)
    }

    private fun writeInBackground(session: PackageInstaller.Session, write: (PackageInstaller.Session) -> Boolean,
                                  callback: (written: Boolean) -> Unit) {
        val application = applicationContext
        Thread {
            val written = write(session)
            ContextCompat.getMainExecutor(application).execute { callback(written) }
        }.start()
    }

    @Suppress("DEPRECATION")
    private fun actionUninstallPackage(request: InstallerRequest) {
        val packageName = request.intent.getStringExtra("package")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                packageManager.packageInstaller.uninstall(checkNotNull(packageName),
                    request.createCallback(this).intentSender)
            } else {
                val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.fromParts("package", packageName, null))
                intent.putExtra(Intent.EXTRA_RETURN_RESULT, true)
                startActivityForResult(intent, REQUEST_UNINSTALL_PACKAGE)
            }
        } catch (e: RuntimeException) {
            // For example, no package name, an unknown package or no uninstaller.
            appInstallFinished(RESULT_CANCELED)
            return
        }
        request.awaitAnswer(ANSWER_TIMEOUT_MILLIS)
    }

    private fun appInstallFinished(resultCode: Int) {
        val request = installerRequest ?: return
        installerRequest = null
        request.complete(resultCode)
        finish()
    }

    private fun actionUnfreezeAndLaunch() {
        val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME)
        if (!isProfileOwner) {
            val intent = Intent(UNFREEZE_AND_LAUNCH)
            intent.putExtra(EXTRA_PACKAGE_NAME, packageName)
            intent.putExtra(EXTRA_SHOULD_FREEZE, shouldAutoFreeze(packageName))
            val linked = this.intent.getStringExtra(EXTRA_LINKED_PACKAGES)
            if (!linked.isNullOrEmpty()) {
                // Drop trailing empty entries as Java's String.split did.
                val packages = linked.split(",").dropLastWhile { it.isEmpty() }.toTypedArray()
                intent.putExtra(EXTRA_LINKED_PACKAGES, packages)
                intent.putExtra(EXTRA_LINKED_PACKAGES_SHOULD_FREEZE,
                    BooleanArray(packages.size) { shouldAutoFreeze(packages[it]) })
            }
            forwardToOtherProfile(this, intent)
            return
        }

        if (packageName == null || !isInstalledWorkApp(packageName)) {
            Toast.makeText(this, getString(R.string.launch_app_fail, packageName), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (packageName in WorkFirewall.held(this)) {
            Toast.makeText(this, getString(R.string.firewall_waiting, appLabel(packageName)), Toast.LENGTH_LONG).show()
            finish()
            return
        }
        val packages = intent.getStringArrayExtra(EXTRA_LINKED_PACKAGES)
        val packagesShouldFreeze = intent.getBooleanArrayExtra(EXTRA_LINKED_PACKAGES_SHOULD_FREEZE)
        if (packages != null && (packagesShouldFreeze == null || packagesShouldFreeze.size != packages.size)) {
            finish()
            return
        }
        val linked = packages.orEmpty().filter(::isInstalledWorkApp)
        Utility.unfreeze(this, linked + packageName)
        if (packages != null && packagesShouldFreeze != null) {
            for (i in packages.indices) if (packagesShouldFreeze[i] && packages[i] in linked) registerAppToFreeze(packages[i])
        }
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        if (launchIntent != null) {
            if (intent.getBooleanExtra(EXTRA_SHOULD_FREEZE, false)) registerAppToFreeze(packageName)
            startActivity(launchIntent)
            RefreezeNotificationReceiver.postIfEnabled(this, packageName)
        } else {
            Toast.makeText(this, getString(R.string.launch_app_fail, packageName), Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    private fun shouldAutoFreeze(packageName: String?): Boolean =
        SettingsManager.getInstance().autoFreezeServiceEnabled && packageName != null
            && LocalStorageManager.getInstance().stringListContains(
                LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE, packageName)

    private fun isInstalledWorkApp(packageName: String?): Boolean {
        if (packageName.isNullOrEmpty() || this.packageName == packageName) return false
        return try {
            val app = packageManager.getApplicationInfo(
                packageName, PackageManager.MATCH_UNINSTALLED_PACKAGES) // Includes hidden apps.
            app.flags and ApplicationInfo.FLAG_INSTALLED != 0
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
    }

    private fun registerAppToFreeze(packageName: String) {
        FreezeService.registerAppToFreeze(packageName)
        startService(Intent(this, FreezeService::class.java))
    }

    private fun actionFreezeAllInList() {
        val list = intent.getStringArrayExtra(EXTRA_FREEZE_LIST)
        if (list != null) {
            val admin = ComponentName(this, ShelterDeviceAdminReceiver::class.java)
            var vpn: String? = null
            var kept = 0
            for (pkg in list) {
                if (!isInstalledWorkApp(pkg)) continue
                if (WorkSecurity.hideUnlessAlwaysOnVpn(this, pkg) == null) {
                    vpn = pkg
                    continue
                }
                if (!policyManager.isApplicationHidden(admin, pkg)) kept++
            }
            // Stopping the service drops its queue; a leftover queue would keep the work process alive.
            FreezeService.clearAppsToFreeze()
            stopService(Intent(this, FreezeService::class.java))
            val message = buildList {
                if (vpn == null && kept == 0) add(getString(R.string.freeze_all_success))
                vpn?.let { add(getString(R.string.freeze_all_skipped_vpn, appLabel(it))) }
                if (kept > 0) add(resources.getQuantityString(R.plurals.freeze_all_kept, kept, kept))
            }.joinToString(" ")
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
        finish()
    }

    // A web link the user confirmed in the other profile. Only the address crosses: this profile opens a new VIEW
    // without extras. Work also checks that Personal to Work is still chosen and not restricted.
    private fun actionOpenLink() {
        val link = Utility.webLink(AuthenticationUtility.openLink(intent.getStringExtra(EXTRA_SEALED_LINK)))
        val storage = LocalStorageManager.getInstance()
        val allowed = !storage.isolated && (!isProfileOwner ||
            (storage.getBoolean(LocalStorageManager.PREF_PERSONAL_LINKS_TO_WORK) && !Utility.isShareIntoWorkRestricted(this)))
        if (link != null && allowed) {
            val target = linkTarget(Intent(Intent.ACTION_VIEW, link).addCategory(Intent.CATEGORY_BROWSABLE))
            val message = if (target == null) R.string.open_link_no_app else try {
                startActivity(target.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                0
            } catch (e: ActivityNotFoundException) {
                R.string.open_link_failed // The app went away after Silo chose it.
            } catch (e: SecurityException) {
                R.string.open_link_failed
            }
            if (message != 0) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
        finish()
    }

    // An app in this profile for [view]: the only one or Android's default, else a chooser. Never Android's route to
    // the other profile, Silo's own link screen, or a screen Silo may not start.
    private fun linkTarget(view: Intent): Intent? {
        val (skipped, apps) = packageManager.queryIntentActivities(view, PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo }.partition {
                it.packageName == "android" || it.packageName == packageName || !it.exported
                    || (it.permission != null && checkSelfPermission(it.permission) != PackageManager.PERMISSION_GRANTED)
            }
        if (apps.isEmpty()) return null
        val default = packageManager.resolveActivity(view, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        val app = apps.singleOrNull() ?: apps.firstOrNull { default != null && it.packageName == default.packageName && it.name == default.name }
        if (app != null) return view.setClassName(app.packageName, app.name)
        return Intent.createChooser(view, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS,
            skipped.map { ComponentName(it.packageName, it.name) }.toTypedArray())
    }

    private fun appLabel(packageName: String): CharSequence = Utility.labels(this, listOf(packageName)).single()

    /**
     * The Freeze marked apps tile's entry point. It runs in its own task, so finishing returns to the app the user
     * left instead of bringing Silo forward. Not exported: only Silo can start it.
     */
    class FreezeAllTileActivity : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            if (savedInstanceState == null && !Utility.isWorkProfileOwner(this) && AuthenticationUtility.hasProvisioningKey()) {
                forwardFreezeAllInList(this)
            } else {
                finish()
            }
        }
    }

    class FreezeAllNotificationActivity : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            if (Utility.isWorkProfileOwner(this) && AuthenticationUtility.hasProvisioningKey()) {
                // Mint the short-lived signature when the notification is tapped, not when posted.
                forwardToOtherProfile(this, Intent(PUBLIC_FREEZE_ALL))
            } else {
                finish()
            }
        }
    }

    /** The action of Work's notification after a restart. Personal's Silo, which can set the rules, takes over. */
    class TurnOnFirewallActivity : Activity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            if (Utility.isWorkProfileOwner(this) && AuthenticationUtility.hasProvisioningKey()) {
                forwardToOtherProfile(this, Intent(TURN_ON_FIREWALL))
            } else {
                finish()
            }
        }
    }

    /**
     * Answers START_SERVICE with the work service. Unlike the singleTask DummyActivity, every request gets its own
     * instance and its own activity result, so a busy DummyActivity never drops a reconnect.
     */
    class StartServiceActivity : Activity() {
        private var request: StartServiceRequest? = null

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            (lastNonConfigurationInstance as StartServiceRequest?)?.let { retained ->
                retained.activity = this
                request = retained
                return // Await the outstanding permission result or service connection.
            }
            // A process recreation cannot recover the consumed request.
            if (savedInstanceState != null || !AuthenticationUtility.hasProvisioningKey()) {
                finish()
                return
            }
            val authorized = try {
                START_SERVICE == intent.action && Utility.isWorkProfileOwner(this)
                    && AuthenticationUtility.checkIntent(intent)
                    // File Shuttle accepts its service only from Silo in this exact parent profile.
                    && LocalStorageManager.getInstance().saveParentProfileSerial(
                        intent.getLongExtra(EXTRA_PARENT_PROFILE_SERIAL, -1))
            } catch (e: BadParcelableException) {
                false
            }
            if (!authorized) {
                finish()
                return
            }
            request = StartServiceRequest(intent).also { it.activity = this }
            Utility.enforceWorkProfilePolicies(this)
            // The first work-side screen the user meets; Silo's notifications keep the work process alive.
            if (requestNotificationPermissionOnce(this)) return // Continues in onRequestPermissionsResult.
            startService()
        }

        override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
            // Regardless of the result: the service works without notifications, only less reliably.
            if (requestCode == REQUEST_PERMISSION_POST_NOTIFICATIONS) {
                startService()
            } else {
                super.onRequestPermissionsResult(requestCode, permissions, grantResults)
            }
        }

        private fun startService() {
            val request = request
            val serial = getSystemService(UserManager::class.java).getSerialNumberForUser(Process.myUserHandle())
            if (request == null || serial < 0) {
                finish()
                return
            }
            val bindKey = request.intent.getStringExtra(EXTRA_WORK_BIND_KEY)
            // Foreground, because this activity finishes and can't hold the connection.
            (application as ShelterApplication).bindShelterService(object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    // Reply from the instance that holds the request now, which a rotation may have replaced.
                    val holder = request.activity ?: return
                    holder.request = null
                    val data = Intent(START_SERVICE_RESULT)
                        .putExtra(EXTRA_WORK_BIND_KEY, bindKey)
                        .putExtra(EXTRA_WORK_PROFILE_SERIAL, serial)
                        .putExtra("extra", Bundle().apply { putBinder("service", service) })
                    AuthenticationUtility.signIntent(data)
                    holder.setResult(RESULT_OK, data)
                    holder.finish()
                }

                override fun onServiceDisconnected(name: ComponentName) {
                }
            }, true)
        }

        override fun onRetainNonConfigurationInstance(): Any? = request

        override fun onDestroy() {
            request?.let { if (it.activity === this) it.activity = null }
            super.onDestroy()
        }
    }

    private fun actionStartFileShuttle() {
        if (!SettingsManager.getInstance().crossProfileFileChooserEnabled) {
            refuseFileShuttle()
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            // This requires the permission WRITE_EXTERNAL_STORAGE
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
                doStartFileShuttle()
            } else {
                awaitingPermission = true
                requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    REQUEST_PERMISSION_EXTERNAL_STORAGE)
            }
        } else {
            // The all file access permission should have been granted when enabling File Shuttle
            // since Android R.
            if (Utility.checkAllFileAccessPermission() && Utility.checkSystemAlertPermission(this)) {
                doStartFileShuttle()
            } else {
                refuseFileShuttle()
            }
        }
    }

    // Answer at once so the other profile's Files request fails instead of waiting for its timeout.
    private fun refuseFileShuttle() {
        sendFileShuttle(intent, null)
        finish()
    }

    private fun doStartFileShuttle() {
        (application as ShelterApplication).bindFileShuttleService(object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                sendFileShuttle(intent, IFileShuttleService.Stub.asInterface(service))
                finish()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                // Do Nothing
            }
        })
    }

    private fun sendFileShuttle(request: Intent, shuttle: IFileShuttleService?) {
        val callback = IFileShuttleServiceCallback.Stub.asInterface(
            request.getBundleExtra("extra")?.getBinder("callback") ?: return)
        try {
            callback.callback(shuttle)
        } catch (e: RemoteException) {
            // The requester is gone.
        }
    }

    private fun actionSynchronizePreference(request: Intent) {
        if (isProfileOwner && SettingsManager.getInstance().applySynchronizedPreference(request)) {
            Utility.enforceWorkProfilePolicies(this)
        }
    }

    companion object {
        const val FINALIZE_PROVISION = BuildConfig.APPLICATION_ID + ".action.FINALIZE_PROVISION"
        const val START_SERVICE = BuildConfig.APPLICATION_ID + ".action.START_SERVICE"
        const val START_SERVICE_RESULT = BuildConfig.APPLICATION_ID + ".action.START_SERVICE_RESULT"
        const val TRY_START_SERVICE = BuildConfig.APPLICATION_ID + ".action.TRY_START_SERVICE"
        const val INSTALL_PACKAGE = BuildConfig.APPLICATION_ID + ".action.INSTALL_PACKAGE"
        const val UNINSTALL_PACKAGE = BuildConfig.APPLICATION_ID + ".action.UNINSTALL_PACKAGE"
        const val UNFREEZE_AND_LAUNCH = BuildConfig.APPLICATION_ID + ".action.UNFREEZE_AND_LAUNCH"
        const val PUBLIC_UNFREEZE_AND_LAUNCH = BuildConfig.APPLICATION_ID + ".action.PUBLIC_UNFREEZE_AND_LAUNCH"
        const val PUBLIC_FREEZE_ALL = BuildConfig.APPLICATION_ID + ".action.PUBLIC_FREEZE_ALL"
        const val FREEZE_ALL_IN_LIST = BuildConfig.APPLICATION_ID + ".action.FREEZE_ALL_IN_LIST"

        // If we use the same intent for parent -> profile and profile -> parent, the user will
        // be prompted with the action chooser with only one choice in it when the intent is
        // forwarded by Utility.transferIntentToProfile()
        // This is a bad experience, so we use two to avoid this.
        const val START_FILE_SHUTTLE = BuildConfig.APPLICATION_ID + ".action.START_FILE_SHUTTLE"
        const val START_FILE_SHUTTLE_2 = BuildConfig.APPLICATION_ID + ".action.START_FILE_SHUTTLE_2"
        const val SYNCHRONIZE_PREFERENCE = BuildConfig.APPLICATION_ID + ".action.SYNCHRONIZE_PREFERENCE"
        // Two actions, so the receiving profile never also offers the route back.
        const val OPEN_LINK_IN_WORK = BuildConfig.APPLICATION_ID + ".action.OPEN_LINK_IN_WORK"
        const val OPEN_LINK_IN_PERSONAL = BuildConfig.APPLICATION_ID + ".action.OPEN_LINK_IN_PERSONAL"
        const val TURN_ON_FIREWALL = BuildConfig.APPLICATION_ID + ".action.TURN_ON_FIREWALL"
        internal const val PACKAGEINSTALLER_CALLBACK = BuildConfig.APPLICATION_ID + ".action.PACKAGEINSTALLER_CALLBACK"

        const val EXTRA_PACKAGE_NAME = "packageName"
        const val EXTRA_LINKED_PACKAGES = "linkedPackages"
        const val EXTRA_SHOULD_FREEZE = "shouldFreeze"
        const val EXTRA_LINKED_PACKAGES_SHOULD_FREEZE = "linkedPackagesShouldFreeze"
        const val EXTRA_FREEZE_LIST = "list"
        const val EXTRA_SEALED_LINK = "sealed_link"
        const val EXTRA_BLOCK_NETWORK = "block_network"
        const val EXTRA_FIREWALL_HELPER = "firewall_helper"
        const val EXTRA_WORK_BIND_KEY = "work_bind_key"
        const val EXTRA_WORK_PROFILE_SERIAL = "work_profile_serial"
        const val EXTRA_PARENT_PROFILE_SERIAL = "parent_profile_serial"

        internal const val EXTRA_SAME_PROCESS_REQUEST = BuildConfig.APPLICATION_ID + ".extra.SAME_PROCESS_REQUEST"
        private const val SAME_PROCESS_REQUEST_TTL_MILLIS = 5_000L
        private val sameProcessRequests = HashMap<String, SameProcessRequest>()

        private val MAIN by lazy { Handler(Looper.getMainLooper()) }
        // How long Android may take to answer once it has a request, including the user's confirmation.
        private const val ANSWER_TIMEOUT_MILLIS = 10 * 60_000L
        // How long Android's result may lag behind its report that the install session finished.
        private const val ANSWER_AFTER_SESSION_MILLIS = 10_000L

        // Installer requests in this process that have not answered their requester, and a stop of the service
        // that waits for them. Guarded by this object.
        private var installerRequests = 0
        private var stopAfterInstallers: Runnable? = null

        /**
         * Runs [stop] now, or on the main thread once every install and uninstall in this process has answered its
         * requester. A later stop replaces a waiting one.
         */
        fun runAfterInstallers(stop: Runnable) {
            synchronized(DummyActivity) {
                if (installerRequests > 0) {
                    stopAfterInstallers = stop
                    return
                }
            }
            stop.run()
        }

        // Bounds what a crafted archive can unpack.
        private const val MAX_ARCHIVE_APKS = 200
        private const val MAX_ARCHIVE_BYTES = 4L shl 30

        private const val REQUEST_UNINSTALL_PACKAGE = 1
        private const val REQUEST_PERMISSION_EXTERNAL_STORAGE = 2
        private const val REQUEST_PERMISSION_POST_NOTIFICATIONS = 3

        private var hasRequestedPermission = false

        // Asks for the notification permission once per process, from the work profile only. True if the dialog
        // is showing; the activity then continues in onRequestPermissionsResult.
        private fun requestNotificationPermissionOnce(activity: Activity): Boolean {
            synchronized(DummyActivity) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || hasRequestedPermission) return false
                // Also keeps several activities from waiting on each other's dialog.
                hasRequestedPermission = true
            }
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED) return false
            activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_PERMISSION_POST_NOTIFICATIONS)
            return true
        }

        // Requests that only answer the other profile wait for a busy instance. A launch or freeze is refused
        // instead: run later, it could undo a change the user made meanwhile.
        internal fun queuesWhileBusy(action: String?): Boolean = isFileShuttleAction(action) || FINALIZE_PROVISION == action

        private fun isFileShuttleAction(action: String?): Boolean =
            START_FILE_SHUTTLE == action || START_FILE_SHUTTLE_2 == action

        // The activity proxy may route through the other profile; only send an opaque handle.
        @Synchronized
        fun registerSameProcessRequest(intent: Intent) {
            val action = intent.action
            require(INSTALL_PACKAGE == action || UNINSTALL_PACKAGE == action
                || UNFREEZE_AND_LAUNCH == action || PUBLIC_FREEZE_ALL == action) { "Not a same-process action" }
            val now = SystemClock.elapsedRealtime()
            sameProcessRequests.values.removeIf { it.expiresAt <= now }
            val id = UUID.randomUUID().toString()
            sameProcessRequests[id] = SameProcessRequest(intent, now + SAME_PROCESS_REQUEST_TTL_MILLIS)
            intent.replaceExtras(null as Bundle?)
            intent.putExtra(EXTRA_SAME_PROCESS_REQUEST, id)
        }

        @Synchronized
        internal fun takeSameProcessRequest(intent: Intent): Intent? {
            val id = intent.getStringExtra(EXTRA_SAME_PROCESS_REQUEST) ?: return null
            val request = sameProcessRequests[id] ?: return null
            if (request.expiresAt <= SystemClock.elapsedRealtime()) {
                sameProcessRequests.remove(id)
                return null
            }
            if (request.intent.action != intent.action) return null
            sameProcessRequests.remove(id)
            return request.intent
        }

        // Writes and syncs every APK. False if any of them fails, is empty, or differs from a size its descriptor
        // or its provider reports; the session must then not be committed.
        internal fun writeApks(
            resolver: ContentResolver, uris: List<Uri>, session: PackageInstaller.Session, archive: Boolean = false,
            onSource: (Closeable?) -> Unit = {},
        ): Boolean =
            try {
                uris.all { uri ->
                    checkNotNull(resolver.openAssetFileDescriptor(uri, "r")).also(onSource).use { source ->
                        // The descriptor's length is its file size when undeclared; a forwarded APK's
                        // provider also reports the size the other profile declared for it.
                        val length = source.length
                        val declared = declaredSize(resolver, uri)
                        // A provider's size hint is not a trusted disk allocation request.
                        if (length >= 0 && declared >= 0 && length != declared) return@use false
                        if (archive) {
                            // One that ends early can look complete, only with fewer APKs.
                            val size = maxOf(length, declared)
                            return@use size > 0 && writeArchive(source.createInputStream(), session) == size
                        }
                        source.createInputStream().use { input ->
                            session.openWrite(UUID.randomUUID().toString(), 0, length)
                                .use { output ->
                                    val copied = input.copyTo(output, 65536)
                                    session.fsync(output)
                                    copied > 0 && (length < 0 || copied == length) && (declared < 0 || copied == declared)
                                }
                        }
                    }
                }
            } catch (e: Exception) {
                false
            } finally {
                onSource(null)
            }

        private fun writeCopy(context: Context, original: String, copy: String, session: PackageInstaller.Session): Boolean = try {
            AppCopier.copy(context, original, copy) { writeApks(context.contentResolver, listOf(Uri.fromFile(it)), session) }
        } catch (e: Exception) {
            Log.w("DummyActivity", "Could not copy an app", e)
            false
        }

        // Signed on the phone like a copy, so Silo's own releases don't need another key.
        private fun writeFirewallHelper(context: Context, session: PackageInstaller.Session): Boolean {
            val packed = File(context.cacheDir, "helper.apk")
            val signed = File(context.cacheDir, "helper-signed.apk")
            return try {
                context.assets.open(Firewall.HELPER_ASSET).use { input -> packed.outputStream().use { input.copyTo(it) } }
                AppCopier.sign(packed, signed)
                writeApks(context.contentResolver, listOf(Uri.fromFile(signed)), session)
            } catch (e: Exception) {
                Log.w("DummyActivity", "Could not install the firewall helper", e)
                false
            } finally {
                packed.delete()
                signed.delete()
            }
        }

        // Copies every APK of an archive and returns how many bytes the archive has, or -1 to refuse it. Android commits
        // the APKs only together, as one app with one signature.
        private fun writeArchive(input: InputStream, session: PackageInstaller.Session): Long {
            var size = 0L
            val counted = object : FilterInputStream(input) {
                override fun read(): Int = super.read().also { if (it >= 0) size++ }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    super.read(bytes, offset, length).also { if (it > 0) size += it }
            }
            var apks = 0
            var left = MAX_ARCHIVE_BYTES
            val buffer = ByteArray(65536)
            counted.buffered().use { source ->
                val zip = ZipInputStream(source)
                for (entry in generateSequence { zip.nextEntry }) {
                    if (!isArchivedApk(entry.name)) continue
                    if (++apks > MAX_ARCHIVE_APKS) return -1
                    val before = left
                    session.openWrite(UUID.randomUUID().toString(), 0, -1).use { output ->
                        while (true) {
                            val count = zip.read(buffer)
                            if (count < 0) break
                            left -= count
                            if (left < 0) return -1
                            output.write(buffer, 0, count)
                        }
                        session.fsync(output)
                    }
                    if (left == before) return -1
                }
                // The archive's index follows its last entry.
                while (source.read(buffer) >= 0) Unit
            }
            return if (apks > 0) size else -1
        }

        internal fun isInstallerCallback(intent: Intent, expectedId: Uri?): Boolean =
            expectedId != null && expectedId == intent.data && PACKAGEINSTALLER_CALLBACK == intent.action

        private fun isInstallerAction(action: String?): Boolean =
            INSTALL_PACKAGE == action || UNINSTALL_PACKAGE == action

        private fun isOpenLinkAction(action: String?): Boolean = OPEN_LINK_IN_WORK == action || OPEN_LINK_IN_PERSONAL == action

        private fun isUnfreezeAndLaunchAction(action: String?): Boolean =
            UNFREEZE_AND_LAUNCH == action || PUBLIC_UNFREEZE_AND_LAUNCH == action

        // Sends the current Auto freeze list to the work profile as a signed request.
        private fun forwardFreezeAllInList(activity: Activity) {
            val list = LocalStorageManager.getInstance()
                .getStringList(LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE)
            forwardToOtherProfile(activity, Intent(FREEZE_ALL_IN_LIST).putExtra(EXTRA_FREEZE_LIST, list))
        }

        private fun forwardToOtherProfile(activity: Activity, intent: Intent) {
            try {
                Utility.transferIntentToProfile(activity, intent)
                activity.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(activity, R.string.work_profile_not_found, Toast.LENGTH_SHORT).show()
            } catch (e: IllegalStateException) {
                Toast.makeText(activity, R.string.work_profile_not_found, Toast.LENGTH_SHORT).show()
            }
            activity.finish()
        }
    }
}
