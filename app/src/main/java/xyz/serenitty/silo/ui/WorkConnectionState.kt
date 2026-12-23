package xyz.serenitty.silo.ui

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.CrossProfileApps
import android.content.pm.LauncherApps
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.DeadObjectException
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.os.UserHandle
import android.os.UserManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.os.BundleCompat
import androidx.lifecycle.Lifecycle
import xyz.serenitty.silo.R
import xyz.serenitty.silo.backup.AutomaticBackups
import xyz.serenitty.silo.ShelterApplication
import xyz.serenitty.silo.firewall.Firewall
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.services.IStartActivityProxy
import xyz.serenitty.silo.services.KillerService
import xyz.serenitty.silo.services.ShelterService
import xyz.serenitty.silo.util.AuthenticationUtility
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.UriForwardProxy
import xyz.serenitty.silo.util.Utility
import xyz.serenitty.silo.util.isApkArchive
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

fun isServiceAlive(service: IShelterService?): Boolean = service != null && service.asBinder().isBinderAlive

/**
 * MainActivity's connections to Silo's service in the personal profile and in the paired work
 * profile. The activity forwards its lifecycle callbacks; [onChanged] runs after every change
 * the app lists need to see.
 */
class WorkConnectionState(
    private val activity: ComponentActivity,
    savedInstanceState: Bundle?,
    retained: RetainedWorkConnection?,
    private val onMainServiceConnected: () -> Unit,
    private val onChanged: () -> Unit,
) {
    private val storage = LocalStorageManager.getInstance()

    @Volatile
    var mainService: IShelterService? = null
        private set

    @Volatile
    var workService: IShelterService? = null
        private set
    private var candidate: IShelterService? = retained?.candidate
    private var workDeath: IBinder.DeathRecipient? = null
    private var attempt: Attempt? = null
    private var attemptTimeout: Runnable? = null
    private var bindKey: String? = savedInstanceState?.getString(STATE_WORK_BIND_KEY)
    private var bindDeadline = 0L
    private var bindLauncher: ActivityResultLauncher<Intent>? = null
    private val bindTimeout = Runnable {
        clearWorkBind()
        onChanged()
    }
    // Look for the work service the next time this activity is in front.
    private var startOnLaunch = RetainedWorkConnection.shouldStartOnLaunch(retained, bindKey != null)
    private var canLaunchWork = false
    private var mainServiceSeen = false
    private var pendingApk: Uri? =
        savedInstanceState?.let { BundleCompat.getParcelable(it, STATE_PENDING_APK, Uri::class.java) }
    private var pendingBlocked = savedInstanceState?.getBoolean(STATE_PENDING_BLOCKED) == true

    /** Whether the last discovery found the work profile paused. */
    var isWorkPaused = false
        private set
    private var watchingProfile = false
    private var lastWorkDeath = 0L
    private val profileAvailable = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // The user turned work apps back on while Silo is in front.
            if (isServiceAlive(workService)) return
            startOnLaunch = true
            startWorkServiceOnLaunch()
        }
    }

    val isClosed: Boolean get() = activity.isFinishing || activity.isDestroyed

    val isInFront: Boolean get() = !isClosed && activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    val isWorkServiceConnecting: Boolean get() = attempt != null || bindKey != null

    init {
        if (bindKey != null) registerWorkBindResult()
    }

    fun service(work: Boolean): IShelterService? = if (work) workService else mainService

    /** Setup just finished: start the work service once the activity is in front. */
    fun startWorkOnNextLaunch() {
        startOnLaunch = true
    }

    fun bind() {
        // The service in the personal profile doesn't need to be foreground
        // because this activity holds a ServiceConnection to it.
        (activity.application as ShelterApplication).bindShelterService(object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (isClosed) return
                val service = IShelterService.Stub.asInterface(binder)
                mainService = service
                // This is a local Binder; its setter only assigns the callback.
                try {
                    service.setStartActivityProxy(newStartActivityProxy(service, false))
                } catch (e: RemoteException) {
                    mainService = null
                }
                if (!mainServiceSeen) {
                    mainServiceSeen = true
                    onMainServiceConnected()
                }
                if (!isServiceAlive(workService) && isServiceAlive(candidate)) {
                    connectWorkService(false)
                } else {
                    startWorkServiceOnLaunch()
                }
                onChanged()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                mainService = null
                onChanged()
            }
        }, false)
    }

    private fun startWorkServiceOnLaunch() {
        if (startOnLaunch && canLaunchWork) connectWorkService(true)
    }

    fun retryWorkService() = connectWorkService(false)

    private fun connectWorkService(initialLaunch: Boolean) {
        if (isClosed || isServiceAlive(workService) || isWorkServiceConnecting || !isServiceAlive(mainService)) return
        val reuse = candidate?.takeIf(::isServiceAlive)
        if (reuse == null && !canLaunchWork) return
        startOnLaunch = false
        // A dead service is dropped here, so a failed attempt is not repeated on every resume.
        dropWorkService()
        val connection = Attempt(this, reuse, initialLaunch)
        attempt = connection
        val timeout = Runnable { finishWorkConnection(connection, null, proxyReady = false, profileMissing = false, paused = false) }
        attemptTimeout = timeout
        MAIN.postDelayed(timeout, WORK_CONNECTION_TIMEOUT_MS)
        try {
            WORK_CONNECTION.execute(connection)
        } catch (e: RejectedExecutionException) {
            finishWorkConnection(connection, null, proxyReady = false, profileMissing = false, paused = false)
            return
        }
        // The work list shows that it is loading.
        onChanged()
    }

    private fun finishWorkConnection(
        connection: Attempt, launch: Intent?, proxyReady: Boolean, profileMissing: Boolean, paused: Boolean,
    ) {
        // A late result, after a timeout or teardown, finds no attempt and adopts nothing.
        if (connection !== attempt) return
        clearWorkConnection()
        val inTime = SystemClock.elapsedRealtime() < connection.deadline && isServiceAlive(mainService)
        val adopt = !isClosed && inTime && proxyReady && isServiceAlive(connection.candidate)
        // A candidate not adopted now is never reused or sent shutdown calls; Retry discovers again.
        if (connection.candidate != null && !adopt && candidate === connection.candidate) candidate = null
        isWorkPaused = inTime && paused
        if (isClosed) return
        if (inTime) {
            if (adopt) {
                val service = connection.candidate!!
                workService = service
                candidate = null
                if (!watchWorkService(service)) {
                    // It died after the liveness check; nothing would report that death later.
                    onWorkServiceDied(service)
                    return
                }
                startKiller()
                installPendingApk()
            } else if (canLaunchWork && launch != null) {
                bindKey = connection.bindKey
                registerWorkBindResult()
                armWorkBindTimeout()
                try {
                    bindLauncher?.launch(launch)
                } catch (e: ActivityNotFoundException) {
                    clearWorkBind()
                } catch (e: SecurityException) {
                    clearWorkBind()
                }
            } else if (launch != null && connection.initialLaunch) {
                // Initial discovery completed while another activity was on top.
                startOnLaunch = true
            } else if (profileMissing && canLaunchWork) {
                storage.setBoolean(LocalStorageManager.PREF_HAS_SETUP, false)
                storage.remove(LocalStorageManager.PREF_WORK_PROFILE_SERIAL)
                Toast.makeText(activity, R.string.work_profile_not_found, Toast.LENGTH_LONG).show()
                activity.finish()
                return
            }
        }
        // Work apps were turned back on while this attempt still saw them paused: look once more.
        startWorkServiceOnLaunch()
        onChanged()
    }

    /** Reports the work service's death on the main thread, so its actions turn off right away. False if it is dead. */
    private fun watchWorkService(service: IShelterService): Boolean {
        val owner = WeakReference(this)
        val recipient = IBinder.DeathRecipient { MAIN.post { owner.get()?.onWorkServiceDied(service) } }
        return try {
            service.asBinder().linkToDeath(recipient, 0)
            workDeath = recipient
            true
        } catch (e: RemoteException) {
            false
        }
    }

    /**
     * The work process exits on its own a while after Silo leaves the screen. Discovery starts again now
     * if this activity is in front, otherwise when it next is.
     */
    internal fun onWorkServiceDied(service: IShelterService) {
        if (workService !== service || isClosed) return
        dropWorkService()
        startOnLaunch = true
        val now = SystemClock.elapsedRealtime()
        // A service that dies again soon after waits for Retry or the next resume, so discovery cannot loop.
        if (now - lastWorkDeath >= WORK_RESTART_BACKOFF_MS) startWorkServiceOnLaunch()
        lastWorkDeath = now
        onChanged()
    }

    private fun dropWorkService() {
        if (workService == null) return
        unwatchWorkService()
        workService = null
    }

    private fun unwatchWorkService() {
        val recipient = workDeath ?: return
        workDeath = null
        try {
            workService?.asBinder()?.unlinkToDeath(recipient, 0)
        } catch (ignored: NoSuchElementException) {
        }
    }

    private fun clearWorkConnection() {
        attemptTimeout?.let { MAIN.removeCallbacks(it) }
        attemptTimeout = null
        attempt?.let { WORK_CONNECTION.remove(it) }
        attempt = null
    }

    private fun registerWorkBindResult() {
        val key = bindKey ?: return
        val launcher = activity.activityResultRegistry.register(key, ActivityResultContracts.StartActivityForResult()) {
            bindWorkServiceCb(key, it)
        }
        // Registering a restored request can deliver its result immediately.
        if (key != bindKey) {
            launcher.unregister()
            return
        }
        bindLauncher = launcher
    }

    private fun armWorkBindTimeout() {
        if (bindKey == null || bindDeadline != 0L) return
        bindDeadline = SystemClock.elapsedRealtime() + WORK_BIND_TIMEOUT_MS
        MAIN.postDelayed(bindTimeout, WORK_BIND_TIMEOUT_MS)
    }

    private fun disarmWorkBindTimeout() {
        MAIN.removeCallbacks(bindTimeout)
        bindDeadline = 0
    }

    private fun clearWorkBind() {
        disarmWorkBindTimeout()
        bindKey = null
        // Let ActivityResultRegistry finish dispatch before unregistering a completed request.
        bindLauncher?.let { MAIN.post(it::unregister) }
        bindLauncher = null
    }

    private fun bindWorkServiceCb(key: String, result: ActivityResult) {
        if (key != bindKey) return
        val inTime = bindDeadline == 0L || SystemClock.elapsedRealtime() < bindDeadline
        clearWorkBind()
        if (isClosed) return
        val data = result.data
        if (inTime && result.resultCode == Activity.RESULT_OK && data != null
            && DummyActivity.START_SERVICE_RESULT == data.action
            && key == data.getStringExtra(DummyActivity.EXTRA_WORK_BIND_KEY)
            && AuthenticationUtility.checkIntent(data)
        ) {
            val serial = data.getLongExtra(DummyActivity.EXTRA_WORK_PROFILE_SERIAL, -1)
            val pairedSerial = storage.getLong(LocalStorageManager.PREF_WORK_PROFILE_SERIAL, -1)
            val service = data.getBundleExtra("extra")?.getBinder("service")?.let(IShelterService.Stub::asInterface)
            if (serial >= 0 && (pairedSerial < 0 || pairedSerial == serial) && isServiceAlive(service)) {
                storage.setLong(LocalStorageManager.PREF_WORK_PROFILE_SERIAL, serial)
                candidate = service
                connectWorkService(false)
            }
        }
        onChanged()
    }

    private fun startKiller() {
        // The sticky KillerService stops both services when the task is removed from recents;
        // no lifecycle callback runs then.
        val extras = Bundle().apply {
            putBinder("main", mainService!!.asBinder())
            putBinder("work", workService!!.asBinder())
        }
        activity.startService(Intent(activity, KillerService::class.java).putExtra("extra", extras))
    }

    /** With [blockNetwork], the app stays frozen until the firewall blocks it. */
    fun installApk(uri: Uri, blockNetwork: Boolean = false) {
        // The picker can return before the new activity attaches to the retained Binder.
        pendingApk = uri
        pendingBlocked = blockNetwork
        installPendingApk()
        if (pendingApk != null && !isServiceAlive(workService)) {
            // The work process may have exited while the picker was open.
            if (!isWorkServiceConnecting) startOnLaunch = true
            showApkWaiting()
        }
    }

    private fun showApkWaiting() =
        Toast.makeText(activity, R.string.install_app_to_profile_waiting, Toast.LENGTH_LONG).show()

    private fun installPendingApk() {
        val uri = pendingApk ?: return
        val service = workService
        if (!canLaunchWork || service == null || !isServiceAlive(service)) return
        pendingApk = null
        val blocked = pendingBlocked
        val context = activity.applicationContext
        // Opened off the main thread, since a provider may be slow.
        Thread {
            val failure = sendApk(context, service, uri, blocked)
            if (failure != null) ContextCompat.getMainExecutor(context).execute {
                Toast.makeText(context, failure, Toast.LENGTH_LONG).show()
                if (failure == R.string.install_app_to_profile_unconfirmed) onWorkServiceDied(service)
            }
        }.start()
    }

    fun onPostResume() {
        canLaunchWork = true
        // Look again if the work service died unnoticed or the profile was paused.
        if (isWorkPaused || (workService != null && !isServiceAlive(workService))) startOnLaunch = true
        if (!watchingProfile) {
            ContextCompat.registerReceiver(activity, profileAvailable,
                IntentFilter(Intent.ACTION_MANAGED_PROFILE_AVAILABLE), ContextCompat.RECEIVER_NOT_EXPORTED)
            watchingProfile = true
        }
        armWorkBindTimeout()
        startWorkServiceOnLaunch()
        installPendingApk()
    }

    fun onPause() {
        canLaunchWork = false
        stopWatchingProfile()
        // The work activity may be waiting for Android's notification permission dialog.
        disarmWorkBindTimeout()
    }

    private fun stopWatchingProfile() {
        if (!watchingProfile) return
        activity.unregisterReceiver(profileAvailable)
        watchingProfile = false
    }

    fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_WORK_BIND_KEY, bindKey)
        outState.putParcelable(STATE_PENDING_APK, pendingApk)
        outState.putBoolean(STATE_PENDING_BLOCKED, pendingBlocked)
    }

    fun retain(): RetainedWorkConnection {
        val discovering = attempt?.let { it.initialLaunch && it.candidate == null } ?: false
        val died = workService != null && !isServiceAlive(workService)
        // A paused profile is checked again, since its availability broadcast can arrive while recreated in the background.
        return RetainedWorkConnection(if (isServiceAlive(workService)) workService else candidate,
            startOnLaunch || discovering || died || isWorkPaused)
    }

    fun onDestroy(changingConfigurations: Boolean) {
        stopWatchingProfile()
        clearWorkConnection()
        clearWorkBind()
        unwatchWorkService()
        if (changingConfigurations) return
        // Only an adopted endpoint proved it is the paired work service; a candidate gets no shutdown call.
        candidate = null
        // If the activity is stopped first, stop the KillerService to avoid a double stop.
        activity.stopService(Intent(activity, KillerService::class.java))
        Utility.killShelterServices(mainService, workService)
    }

    private fun newStartActivityProxy(service: IShelterService, work: Boolean, onConfirmed: () -> Unit = {}): StartActivityProxy {
        val owner = WeakReference(this)
        val peer = if (work) Utility.pairedProfile(activity) else Process.myUserHandle()
        return StartActivityProxy({ Utility.isSiloUid(it, peer) }, onConfirmed) { intent ->
            val current = owner.get()
            // Failing loudly lets the service release what it prepared for this launch.
            check(current != null && !current.activity.isDestroyed && current.service(work) === service) {
                "No activity can start this request"
            }
            if (work) {
                // Resolve using only the action, not the installer's URI and extras.
                val dummyIntent = Intent(intent.action)
                Utility.transferIntentToProfileUnsigned(current.activity, dummyIntent)
                intent.component = dummyIntent.component
            }
            try {
                current.activity.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                throw IllegalStateException("Cannot start the request", e)
            }
        }
    }

    /**
     * Starts activities for one service. [isPeer] identifies that service's UID; it must call
     * [confirmEndpoint] before the client adopts the service, and only it may start activities.
     * [onConfirmed] runs once, on the first confirmation.
     */
    internal class StartActivityProxy(
        private val isPeer: (callingUid: Int) -> Boolean,
        private val onConfirmed: () -> Unit = {},
        private val start: (Intent) -> Unit,
    ) : IStartActivityProxy.Stub() {
        private val confirmation = AtomicBoolean()

        val confirmed: Boolean get() = confirmation.get()

        override fun confirmEndpoint() {
            checkPeer()
            if (confirmation.compareAndSet(false, true)) onConfirmed()
        }

        override fun startActivity(intent: Intent) {
            checkPeer()
            check(confirmed) { "The endpoint is not confirmed" }
            start(intent)
        }

        private fun checkPeer() {
            if (!isPeer(Binder.getCallingUid())) throw SecurityException("Caller is not the paired Silo service")
        }
    }

    class RetainedWorkConnection(val candidate: IShelterService?, val startPending: Boolean) {
        companion object {
            // After process death there is no retained service, even when the UI state was saved.
            fun shouldStartOnLaunch(retained: RetainedWorkConnection?, bindPending: Boolean): Boolean =
                !bindPending && (retained == null || retained.startPending
                    || (retained.candidate != null && !isServiceAlive(retained.candidate)))
        }
    }

    enum class WorkProfileState {
        ACTIVE, QUIET, UNKNOWN, REMOVED;

        companion object {
            fun resolve(
                pairedSerial: Long,
                pairedProfile: UserHandle?,
                packageProfiles: List<UserHandle>,
                onlyPersonalProfile: Boolean,
                isQuiet: (UserHandle) -> Boolean,
            ): WorkProfileState {
                if (pairedSerial >= 0) {
                    if (pairedProfile == null) return REMOVED
                    return if (isQuiet(pairedProfile)) QUIET else ACTIVE
                }
                if (packageProfiles.isEmpty() && onlyPersonalProfile) return REMOVED
                if (packageProfiles.size != 1) return UNKNOWN
                return if (isQuiet(packageProfiles[0])) QUIET else ACTIVE
            }
        }
    }

    /** One attempt to adopt [candidate] or to find the work profile and launch its service. */
    private class Attempt(owner: WorkConnectionState, val candidate: IShelterService?, val initialLaunch: Boolean) : Runnable {
        val deadline = SystemClock.elapsedRealtime() + WORK_CONNECTION_TIMEOUT_MS
        val bindKey: String? = if (candidate == null) "work_bind:" + UUID.randomUUID() else null
        private val context: Context = owner.activity.applicationContext
        private val owner = WeakReference(owner)
        private val proxy = candidate?.let {
            owner.newStartActivityProxy(it, true) { postResult(null, proxyReady = true, profileMissing = false, paused = false) }
        }

        override fun run() {
            if (SystemClock.elapsedRealtime() >= deadline) {
                postResult(null, proxyReady = false, profileMissing = false, paused = false)
                return
            }
            var launch: Intent? = null
            var profileMissing = false
            var paused = false
            try {
                if (candidate != null) {
                    // One-way. Only the paired work service can confirm from its own UID; the proxy then
                    // posts the result. A Binder that never confirms is rejected by the attempt's timeout.
                    candidate.setStartActivityProxy(proxy)
                    return
                } else {
                    val users = context.getSystemService(UserManager::class.java)
                    val serial = LocalStorageManager.getInstance().getLong(LocalStorageManager.PREF_WORK_PROFILE_SERIAL, -1)
                    val targets = if (serial < 0) packageProfiles(users) else emptyList()
                    val personalOnly = serial < 0 && targets.isEmpty() && users.userProfiles == listOf(Process.myUserHandle())
                    val profile = WorkProfileState.resolve(
                        serial, if (serial >= 0) users.getUserForSerialNumber(serial) else null, targets, personalOnly,
                        users::isQuietModeEnabled,
                    )
                    paused = profile == WorkProfileState.QUIET
                    profileMissing = profile == WorkProfileState.REMOVED
                        && context.getSystemService(DevicePolicyManager::class.java)
                        .isProvisioningAllowed(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE)
                        && !Utility.hasWorkProfileRoute(context)
                    if (profile == WorkProfileState.ACTIVE) {
                        val intent = Intent(DummyActivity.START_SERVICE)
                            .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                            .putExtra(DummyActivity.EXTRA_WORK_BIND_KEY, bindKey)
                            .putExtra(DummyActivity.EXTRA_PARENT_PROFILE_SERIAL,
                                users.getSerialNumberForUser(Process.myUserHandle()))
                        Utility.transferIntentToProfile(context, intent)
                        launch = intent
                    }
                }
            } catch (ignored: Exception) {
                // No launch or service adoption. The work list offers Retry.
            }
            postResult(launch, proxyReady = false, profileMissing = profileMissing, paused = paused)
        }

        private fun packageProfiles(users: UserManager): List<UserHandle> {
            // Enabled profiles can still be quiet; check quiet mode on the selected target separately.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return context.getSystemService(CrossProfileApps::class.java).targetUserProfiles
            }
            val apps = context.getSystemService(LauncherApps::class.java)
            val self = Process.myUserHandle()
            return users.userProfiles.filter { it != self && apps.isPackageEnabled(context.packageName, it) }
        }

        private fun postResult(launch: Intent?, proxyReady: Boolean, profileMissing: Boolean, paused: Boolean) {
            MAIN.post { owner.get()?.finishWorkConnection(this, launch, proxyReady, profileMissing, paused) }
        }
    }

    private companion object {
        const val STATE_WORK_BIND_KEY = "work_bind_key"
        const val STATE_PENDING_APK = "pending_apk"
        const val STATE_PENDING_BLOCKED = "pending_blocked"
        const val WORK_CONNECTION_TIMEOUT_MS = 5_000L
        const val WORK_BIND_TIMEOUT_MS = 15_000L
        const val WORK_RESTART_BACKOFF_MS = 10_000L
        val MAIN = Handler(Looper.getMainLooper())
        val WORK_CONNECTION = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(1))

        // Null once sent, otherwise the message to show.
        private fun sendApk(context: Context, service: IShelterService, uri: Uri, blockNetwork: Boolean): Int? {
            val apk = try {
                val archive = context.contentResolver.openInputStream(uri)!!.use(::isApkArchive)
                    ?: return R.string.install_not_an_apk
                UriForwardProxy(context, uri, archive).also {
                    // Work refuses an archive it can't check for missing APKs.
                    if (archive && it.size < 0) {
                        it.close()
                        return R.string.install_archive_unknown_size
                    }
                }
            } catch (e: Exception) {
                return R.string.install_app_to_profile_failed
            }
            var sent = false
            return try {
                val callback = newApkInstallCallback(context, service)
                service.installApk(apk, callback, blockNetwork)
                sent = true
                callback.watch(service.asBinder())
                null
            } catch (e: DeadObjectException) {
                // The work process may have started the installer before it died, so the APK is not sent again.
                R.string.install_app_to_profile_unconfirmed
            } catch (e: Exception) {
                // Not retried: the work profile may have received it. The user can pick the file again.
                R.string.install_app_to_profile_failed
            } finally {
                // The call owns the descriptor once it returns; a remote call took it even if it failed.
                if (!sent) apk.close()
            }
        }

        fun newApkInstallCallback(context: Context, workService: IShelterService) = object : InstallReply() {
            override fun onResult(result: Int) {
                val message = when (result) {
                    Activity.RESULT_OK -> R.string.install_app_to_profile_success
                    ShelterService.RESULT_NOT_CONFIRMED -> R.string.install_result_unconfirmed
                    else -> return
                }
                ContextCompat.getMainExecutor(context).execute {
                    // Not confirmed may still mean installed.
                    AutomaticBackups.get(context).onSettingsChanged(workService)
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                    if (result == Activity.RESULT_OK) Firewall.afterInstall(context, workService)
                }
            }
        }
    }
}
