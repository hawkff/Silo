package xyz.serenitty.silo.ui

import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.RemoteException
import android.util.Log
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.os.BundleCompat
import xyz.serenitty.silo.R
import xyz.serenitty.silo.backup.AutomaticBackups
import xyz.serenitty.silo.firewall.Firewall
import xyz.serenitty.silo.ui.theme.applyAppearance
import xyz.serenitty.silo.util.AuthenticationUtility
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.SettingsManager
import xyz.serenitty.silo.util.Utility
import kotlin.concurrent.thread

/** What MainActivity does when it starts, from Silo's setup state. */
internal enum class StartAction {
    CONNECT,

    // Android provisioned a profile for this key, perhaps while Silo's task was gone. The work service's signed
    // reply from its confirmed endpoint finishes setup (MainActivity.onAppServiceChanged).
    CONFIRM_SETUP,

    // Setup hasn't started, or Android finished provisioning but the work profile isn't reachable yet.
    SETUP,
}

internal fun startAction(hasSetup: Boolean, settingUp: Boolean, provisioned: () -> Boolean): StartAction = when {
    hasSetup && !settingUp -> StartAction.CONNECT
    provisioned() -> StartAction.CONFIRM_SETUP
    else -> StartAction.SETUP
}

class MainActivity : AppCompatActivity() {
    private val setup = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        setupWizardCb(it.resultCode == RESULT_OK)
    }
    private val selectApk = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        if (Firewall.isSetUp(this)) shell.apkChoice = uri else connection?.installApk(uri)
    }
    private val settings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        // Settings lost the work service. Open it again once this activity has reconnected.
        if (it.resultCode == SettingsActivity.RESULT_WORK_DISCONNECTED) {
            reopenSettings = !isServiceAlive(connection?.workService)
        }
        // An imported backup can list apps that aren't blocked yet.
        firewallOffered = false
        checkFirewall()
    }

    private lateinit var storage: LocalStorageManager
    private var connection: WorkConnectionState? = null

    // The setup wizard was started and its result has not arrived; a recreated activity waits for it.
    private var setupPending = false
    private var reopenSettings = false
    private var turnOnFirewall = false
    private var firewallOffered = false
    val shell = MainShellState()
    lateinit var personalApps: AppListState
        private set
    lateinit var workApps: AppListState
        private set

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppearance()
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION")
        val retained = lastCustomNonConfigurationInstance as WorkConnectionState.RetainedWorkConnection?
        val policyManager = getSystemService(DevicePolicyManager::class.java)
        if (policyManager.isDeviceOwnerApp(packageName)) {
            startActivity(Intent(this, DeviceOwnerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            finish()
            return
        }
        if (policyManager.isProfileOwnerApp(packageName)) {
            // This activity never runs inside Silo's own work profile.
            Log.d("MainActivity", "started in user profile. stopping.")
            finish()
            return
        }

        storage = LocalStorageManager.getInstance()
        setupPending = savedInstanceState?.getBoolean(STATE_SETUP_PENDING) == true
        shell.apkChoice = savedInstanceState?.let { BundleCompat.getParcelable(it, STATE_APK_CHOICE, Uri::class.java) }
        // A recreated activity keeps the intent, but the tap counts once.
        turnOnFirewall = savedInstanceState?.getBoolean(STATE_TURN_ON_FIREWALL) ?: intent.getBooleanExtra(EXTRA_TURN_ON_FIREWALL, false)
        shell.firewallOff = savedInstanceState?.getBoolean(STATE_FIREWALL_OFF) == true
        firewallOffered = savedInstanceState?.getBoolean(STATE_FIREWALL_OFFERED) == true
        val connection = WorkConnectionState(this, savedInstanceState, retained, ::showLists, ::onAppServiceChanged)
        this.connection = connection
        personalApps = AppListState(this, connection, shell, work = false)
        workApps = AppListState(this, connection, shell, work = true)
        setMainShellContent(this)
        init()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!intent.getBooleanExtra(EXTRA_TURN_ON_FIREWALL, false)) return
        turnOnFirewall = true
        checkFirewall()
    }

    // Turns the firewall on if the user tapped its notification, or offers it if a restart turned it off.
    private fun checkFirewall() {
        val work = shell.workService
        if (!Firewall.supported || work == null) return
        if (turnOnFirewall) {
            turnOnFirewall = false
            turnOnFirewall()
            return
        }
        if (firewallOffered) return
        val app = applicationContext
        thread {
            val off = try {
                Firewall.isOff(work, app)
            } catch (e: Exception) {
                false
            }
            if (off) runOnUiThread {
                if (firewallOffered || isDestroyed) return@runOnUiThread
                firewallOffered = true
                shell.firewallOff = true
            }
        }
    }

    fun turnOnFirewall() {
        shell.firewallOff = false
        firewallOffered = true
        val work = shell.workService
        if (work == null) {
            Toast.makeText(this, R.string.profile_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, R.string.firewall_changing, Toast.LENGTH_SHORT).show()
        Firewall.inBackground(this, work, null) { Firewall.turnOn(it, work) }
    }

    /** Sends the chosen APK to Work. */
    fun installChosenApk(allowNetwork: Boolean) {
        shell.apkChoice?.let { connection?.installApk(it, blockNetwork = !allowNetwork) }
        shell.apkChoice = null
    }

    private fun init() {
        if (setupPending) return
        val start = startAction(storage.getBoolean(LocalStorageManager.PREF_HAS_SETUP),
            storage.getBoolean(LocalStorageManager.PREF_IS_SETTING_UP)) {
            AuthenticationUtility.hasProvisioningKey() && Utility.hasWorkProfileRoute(this)
        }
        when (start) {
            StartAction.CONNECT -> connect()
            StartAction.CONFIRM_SETUP -> {
                connection?.startWorkOnNextLaunch()
                connect()
            }
            StartAction.SETUP -> {
                setupPending = true
                setup.launch(Intent(this, SetupWizardActivity::class.java))
            }
        }
    }

    private fun connect() {
        SettingsManager.getInstance().applyAll()
        connection?.bind()
    }

    private fun setupWizardCb(succeeded: Boolean) {
        setupPending = false
        if (succeeded) {
            connection?.startWorkOnNextLaunch()
            init()
        } else {
            finish()
        }
    }

    private fun showLists() {
        shell.workTab = storage.getBoolean(LocalStorageManager.PREF_LAST_TAB_WORK)
        shell.listReady = true
    }

    private fun onAppServiceChanged() {
        val connection = connection ?: return
        // Only an adopted work service answered with a signed reply and confirmed its endpoint.
        if (connection.workService != null && (storage.getBoolean(LocalStorageManager.PREF_IS_SETTING_UP)
                || !storage.getBoolean(LocalStorageManager.PREF_HAS_SETUP))) {
            storage.setBoolean(LocalStorageManager.PREF_HAS_SETUP, true)
            storage.setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false)
        }
        shell.hasSetup = !isFinishing && storage.getBoolean(LocalStorageManager.PREF_HAS_SETUP)
        shell.workAvailable = isServiceAlive(connection.workService)
        shell.workService = connection.workService?.takeIf { shell.workAvailable }
        // Only an adopted work service is confirmed; a change or an unconfirmed restore left from before is settled
        // through it.
        connection.workService?.takeIf { shell.workAvailable }?.let {
            AutomaticBackups.get(this).onWorkConnected(it)
            BackupState.restoreUnconfirmedRefreeze(it)
        }
        requestPermissionWatcherCheck()
        checkFirewall()
        personalApps.onAppServiceChanged()
        workApps.onAppServiceChanged()
        if (reopenSettings && shell.workAvailable) {
            reopenSettings = false
            openSettings()
        }
    }

    fun onTabSettled(work: Boolean) {
        shell.workTab = work
        storage.setBoolean(LocalStorageManager.PREF_LAST_TAB_WORK, work)
    }

    override fun onPostResume() {
        super.onPostResume()
        connection?.onPostResume()
        requestPermissionWatcherCheck()
    }

    // Grants made while Silo was away are reported when the user comes back, if Work is running.
    private fun requestPermissionWatcherCheck() {
        try {
            shell.workService?.requestPermissionWatcherCheck()
        } catch (ignored: RemoteException) {
        }
    }

    override fun onPause() {
        connection?.onPause()
        super.onPause()
    }

    override fun onStop() {
        // Settings opens again only while the user stays here.
        reopenSettings = false
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_SETUP_PENDING, setupPending)
        outState.putParcelable(STATE_APK_CHOICE, shell.apkChoice)
        outState.putBoolean(STATE_TURN_ON_FIREWALL, turnOnFirewall)
        outState.putBoolean(STATE_FIREWALL_OFF, shell.firewallOff)
        outState.putBoolean(STATE_FIREWALL_OFFERED, firewallOffered)
        connection?.onSaveInstanceState(outState)
    }

    @Deprecated("Retains the work service Binder across configuration changes.")
    override fun onRetainCustomNonConfigurationInstance(): Any? = connection?.retain()

    override fun onDestroy() {
        connection?.onDestroy(isChangingConfigurations)
        super.onDestroy()
    }

    fun freezeAll() {
        val intent = Intent(this, DummyActivity::class.java).setAction(DummyActivity.PUBLIC_FREEZE_ALL)
        DummyActivity.registerSameProcessRequest(intent)
        startActivity(intent)
    }

    fun unfreezeAllWorkApps() {
        val work = connection?.workService?.takeIf { isServiceAlive(it) }
        if (work == null) {
            Toast.makeText(this, R.string.profile_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        val app = applicationContext
        thread {
            val result = try {
                work.unfreezeAllApps()
            } catch (e: Exception) {
                null
            }
            ContextCompat.getMainExecutor(app).execute {
                val message = when {
                    // The reply was lost; Work may have unfrozen some apps before that.
                    result == null -> app.getString(R.string.unfreeze_all_unconfirmed)
                    result[0] == 0 && result[1] == 0 -> app.getString(R.string.unfreeze_all_none)
                    result[1] == 0 -> app.resources.getQuantityString(R.plurals.unfreeze_all_done, result[0], result[0])
                    else -> app.resources.getQuantityString(R.plurals.unfreeze_all_refused, result[1], result[0], result[1])
                }
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
                AppListState.refreshActive()
            }
        }
    }

    fun openSettings() {
        val work = connection?.workService
        if (work == null || !isServiceAlive(work)) return
        val extras = Bundle().apply { putBinder(SettingsActivity.EXTRA_PROFILE_SERVICE, work.asBinder()) }
        settings.launch(Intent(this, SettingsActivity::class.java).putExtra(SettingsActivity.EXTRA_EXTRAS, extras))
    }

    fun createFreezeAllShortcut() {
        val launchIntent = Intent(DummyActivity.PUBLIC_FREEZE_ALL)
            .setComponent(ComponentName(this, DummyActivity::class.java))
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        Utility.createLauncherShortcut(this, launchIntent, Icon.createWithResource(this, R.mipmap.ic_freeze),
            "shelter-freeze-all", getString(R.string.freeze_all))
    }

    fun installApkToWork() {
        if (isServiceAlive(connection?.workService)) selectApk.launch(APK_TYPES)
    }

    fun setShowAll(showAll: Boolean) {
        shell.showAll = showAll
        AppListState.refreshActive()
    }

    fun openDocumentsUi() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(null, "vnd.android.document/root"))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.documents_ui_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    fun resolveWorkAppsIntent(): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).resolveActivity(packageManager)
            ?: return null
        // Only hand off to the current Home app, not another handler for the action.
        val intent = Intent(Intent.ACTION_SHOW_WORK_APPS)
            .setPackage(home.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return if (intent.resolveActivity(packageManager) != null) intent else null
    }

    fun showWorkApps(workAppsIntent: Intent): Boolean = try {
        startActivity(workAppsIntent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    }

    companion object {
        const val EXTRA_TURN_ON_FIREWALL = "turn_on_firewall"
        private const val STATE_SETUP_PENDING = "setup_pending"
        private const val STATE_APK_CHOICE = "apk_choice"
        private const val STATE_TURN_ON_FIREWALL = "turn_on_firewall"
        private const val STATE_FIREWALL_OFF = "firewall_off"
        private const val STATE_FIREWALL_OFFERED = "firewall_offered"
        // An APK, or an archive of split APKs; most file managers have no type of their own for those.
        private val APK_TYPES = arrayOf("application/vnd.android.package-archive", "application/zip", "application/octet-stream",
            "application/vnd.apkm", "application/xapk-package-archive")
    }
}
