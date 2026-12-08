package xyz.serenitty.silo.ui

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.UserManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import xyz.serenitty.silo.BuildConfig
import xyz.serenitty.silo.R
import xyz.serenitty.silo.receivers.ShelterDeviceAdminReceiver
import xyz.serenitty.silo.ui.theme.SiloTheme
import xyz.serenitty.silo.ui.theme.applyAppearance
import xyz.serenitty.silo.util.AuthenticationUtility
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.Utility

/** The steps of work profile setup, in order. */
enum class SetupStep(@StringRes val title: Int, @StringRes val text: Int) {
    WELCOME(R.string.setup_wizard_welcome, R.string.setup_wizard_welcome_text),
    PERMISSIONS(R.string.setup_wizard_permissions, R.string.setup_wizard_permissions_text),
    COMPATIBILITY(R.string.setup_wizard_compatibility, R.string.setup_wizard_compatibility_text),
    READY(R.string.setup_wizard_ready, R.string.setup_wizard_ready_text),
    PLEASE_WAIT(R.string.setup_wizard_please_wait, R.string.setup_wizard_please_wait_text),

    // Before Android 8, setup finishes from a notification.
    PENDING(
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) R.string.setup_wizard_action_required else R.string.setup_wizard_pending,
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            R.string.setup_wizard_pending_notification_text
        } else {
            R.string.setup_wizard_pending_text
        },
    ),
    FAILED(R.string.setup_wizard_failed, R.string.setup_wizard_failed_text),
}

class SetupWizardActivity : AppCompatActivity() {
    private lateinit var policyManager: DevicePolicyManager
    private lateinit var storage: LocalStorageManager

    var step by mutableStateOf(SetupStep.WELCOME)
        private set

    /** Whether the pending step offers to start over. */
    var canStartOver by mutableStateOf(false)
        private set

    private val provisionProfile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        setupProfileCb(it.resultCode == RESULT_OK)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppearance()
        super.onCreate(savedInstanceState)
        // The "finish provisioning" notification can start a new instance after this one left recents.
        if (ACTION_PROFILE_PROVISIONED == intent.action
            && AuthenticationUtility.hasProvisioningKey() && Utility.hasWorkProfileRoute(this)
        ) {
            startActivity(Intent(this, MainActivity::class.java))
            finish()
            return
        }

        policyManager = getSystemService(DevicePolicyManager::class.java)
        storage = LocalStorageManager.getInstance()
        val restored = savedInstanceState?.getString(STATE_STEP)?.let(SetupStep::valueOf)
        step = when {
            isSetupPending() -> SetupStep.PENDING
            restored != null -> restored
            else -> SetupStep.WELCOME
        }
        setContent {
            SiloTheme {
                SetupScreen(step, canStartOver, onBack = ::back, onNext = ::next)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_STEP, step.name)
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing && isSetupPending()) finishSetupIfReady()
        if (step == SetupStep.PENDING) canStartOver = canStartSetupOver()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // DummyActivity reports here once setup before Android 8 is finalized.
        if (ACTION_PROFILE_PROVISIONED == intent.action) finishSetupIfReady()
    }

    private fun showStep(next: SetupStep) {
        step = next
        if (next == SetupStep.PENDING) canStartOver = canStartSetupOver()
    }

    private fun back() {
        when (step) {
            SetupStep.PERMISSIONS -> showStep(SetupStep.WELCOME)
            SetupStep.COMPATIBILITY -> showStep(SetupStep.PERMISSIONS)
            SetupStep.READY -> showStep(SetupStep.COMPATIBILITY)
            SetupStep.PENDING -> startOver()
            else -> Unit
        }
    }

    internal fun next() {
        when (step) {
            SetupStep.WELCOME -> showStep(SetupStep.PERMISSIONS)
            SetupStep.PERMISSIONS -> showStep(SetupStep.COMPATIBILITY)
            SetupStep.COMPATIBILITY -> showStep(SetupStep.READY)
            SetupStep.READY -> {
                showStep(SetupStep.PLEASE_WAIT)
                setupProfile()
            }
            SetupStep.PENDING -> checkAgain()
            SetupStep.FAILED -> finishWithResult(false)
            SetupStep.PLEASE_WAIT -> Unit
        }
    }

    private fun finishWithResult(succeeded: Boolean) {
        setResult(if (succeeded) RESULT_OK else RESULT_CANCELED)
        finish()
    }

    private fun setupProfile() {
        if (isSetupPending()) {
            if (!finishSetupIfReady()) showStep(SetupStep.PENDING)
            return
        }
        if (!policyManager.isProvisioningAllowed(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE)) {
            showStep(SetupStep.FAILED)
            return
        }

        val intent = Intent(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE)
        val handlers = packageManager.queryIntentActivities(intent,
            PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY)
        // Pin the request before adding the secret; the platform forwarding components
        // in the android package are not managed-provisioning handlers.
        if (handlers.size != 1 || "android" == handlers[0].activityInfo.packageName) {
            showStep(SetupStep.FAILED)
            return
        }
        val handler = handlers[0].activityInfo
        intent.setClassName(handler.packageName, handler.name)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // The installed app manages this personal profile without a remote enrollment service.
            intent.putExtra(DevicePolicyManager.EXTRA_PROVISIONING_ALLOW_OFFLINE, true)
        }

        val key = AuthenticationUtility.createProvisioningKey()
        if (key == null) {
            showStep(SetupStep.FAILED)
            return
        }
        val extras = PersistableBundle()
        extras.putString(AuthenticationUtility.EXTRA_PROVISIONING_AUTH_KEY, key)
        intent.putExtra(DevicePolicyManager.EXTRA_PROVISIONING_ADMIN_EXTRAS_BUNDLE, extras)
        intent.putExtra(DevicePolicyManager.EXTRA_PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME,
            ComponentName(this, ShelterDeviceAdminReceiver::class.java))

        // Pending before Android takes over: if Silo's task dies before the result arrives, the next start
        // resumes here instead of offering a setup that Android would refuse.
        storage.setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, true)
        try {
            provisionProfile.launch(intent)
        } catch (e: ActivityNotFoundException) {
            setupNotStarted()
        } catch (e: SecurityException) {
            setupNotStarted()
        }
    }

    private fun setupNotStarted() {
        AuthenticationUtility.clearProvisioningKey()
        storage.setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false)
        showStep(SetupStep.FAILED)
    }

    internal fun setupProfileCb(result: Boolean) {
        if (result && AuthenticationUtility.hasProvisioningKey()) {
            // Android can return success before the cross-profile route is available.
            storage.setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, true)
            if (!finishSetupIfReady()) showStep(SetupStep.PENDING)
        } else {
            if (!result) AuthenticationUtility.clearProvisioningKey()
            storage.setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false)
            showStep(SetupStep.FAILED)
        }
    }

    /** The pending step's Check again. */
    internal fun checkAgain() {
        if (!finishSetupIfReady()) {
            canStartOver = canStartSetupOver()
            Toast.makeText(this, R.string.setup_wizard_pending, Toast.LENGTH_SHORT).show()
        }
    }

    private fun startOver() {
        if (finishSetupIfReady()) return
        if (!canStartSetupOver()) {
            canStartOver = false
            return
        }
        AuthenticationUtility.clearProvisioningKey()
        storage.setBoolean(LocalStorageManager.PREF_HAS_SETUP, false)
        storage.setBoolean(LocalStorageManager.PREF_IS_SETTING_UP, false)
        showStep(SetupStep.WELCOME)
    }

    private fun isSetupPending() = storage.getBoolean(LocalStorageManager.PREF_IS_SETTING_UP)

    // Hands over to MainActivity once Android provisioned a profile for this key. Setup stays pending until the work
    // service answers there with a signed reply from its confirmed endpoint.
    private fun finishSetupIfReady(): Boolean {
        if (!AuthenticationUtility.hasProvisioningKey() || !Utility.hasWorkProfileRoute(this)) return false
        finishWithResult(true)
        return true
    }

    private fun canStartSetupOver(): Boolean {
        // A missing route alone can also mean the profile is still coming up.
        val users = getSystemService(UserManager::class.java)
        return isSetupPending() && !policyManager.isDeviceOwnerApp(packageName)
            && !policyManager.isProfileOwnerApp(packageName)
            && users != null && users.userProfiles.size == 1
            && policyManager.isProvisioningAllowed(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE)
    }

    class SetupWizardContract : ActivityResultContract<Unit, Boolean>() {
        override fun createIntent(context: Context, input: Unit) = Intent(context, SetupWizardActivity::class.java)

        override fun parseResult(resultCode: Int, intent: Intent?) = resultCode == Activity.RESULT_OK
    }

    class ResumeSetupContract : ActivityResultContract<Unit, Boolean>() {
        override fun createIntent(context: Context, input: Unit) =
            Intent(context, SetupWizardActivity::class.java).setAction(ACTION_RESUME_SETUP)

        override fun parseResult(resultCode: Int, intent: Intent?) = resultCode == Activity.RESULT_OK
    }

    companion object {
        // MainActivity resumes here when Android returned success but the profile route is not ready.
        const val ACTION_RESUME_SETUP = BuildConfig.APPLICATION_ID + ".RESUME_SETUP"
        const val ACTION_PROFILE_PROVISIONED = BuildConfig.APPLICATION_ID + ".PROFILE_PROVISIONED"
        private const val STATE_STEP = "setup_step"
    }
}

@Composable
private fun SetupScreen(step: SetupStep, canStartOver: Boolean, onBack: () -> Unit, onNext: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val hasPreviousStep = step == SetupStep.PERMISSIONS || step == SetupStep.COMPATIBILITY || step == SetupStep.READY
    // System back goes to the previous step. Elsewhere it leaves setup as before; it never starts over.
    BackHandler(hasPreviousStep, onBack)
    Scaffold(
        contentWindowInsets = WindowInsets(0),
        bottomBar = {
            val showBack = hasPreviousStep || (step == SetupStep.PENDING && canStartOver)
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showBack) {
                    TextButton(onClick = onBack) {
                        Text(stringResource(if (step == SetupStep.PENDING) R.string.setup_wizard_start_over else R.string.back))
                    }
                }
                Spacer(Modifier.weight(1f))
                if (step != SetupStep.PLEASE_WAIT) {
                    Button(onClick = onNext) {
                        Text(stringResource(when (step) {
                            SetupStep.PENDING -> R.string.setup_wizard_check_again
                            SetupStep.FAILED -> R.string.close
                            else -> R.string.next
                        }))
                    }
                }
            }
        },
    ) { padding ->
        AnimatedContent(
            step,
            Modifier.fillMaxSize().padding(padding),
            transitionSpec = {
                val direction = if (targetState.ordinal > initialState.ordinal) 1 else -1
                slideInHorizontally { it * direction } togetherWith slideOutHorizontally { -it * direction }
            },
            label = "setup step",
        ) { shown ->
            val title = stringResource(shown.title)
            // TalkBack announces each new step.
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).semantics { paneTitle = title }) {
                Text(
                    title,
                    style = MaterialTheme.typography.headlineMedium,
                    color = colors.onPrimaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.primaryContainer)
                        .statusBarsPadding()
                        .padding(start = 24.dp, end = 24.dp, top = 48.dp, bottom = 24.dp)
                        .semantics { heading() },
                )
                if (shown == SetupStep.PLEASE_WAIT) LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(
                    textResource(shown.text),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onBackground,
                    modifier = Modifier.padding(24.dp),
                )
            }
        }
    }
}
