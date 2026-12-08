package xyz.serenitty.silo.ui

import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import kotlinx.serialization.Serializable
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.theme.SiloTheme
import xyz.serenitty.silo.ui.theme.applyAppearance

@Serializable
private data object SettingsRoute

@Serializable
private data object BackupsRoute

@Serializable
private data object SecurityRoute

class SettingsActivity : AppCompatActivity() {
    private var workBinder: IBinder? = null
    private var workAlive by mutableStateOf(true)

    // Backups stays open without the work service, so a file picker's result still arrives.
    private var backupsShown = false
    private val workDeath = IBinder.DeathRecipient { runOnUiThread(::onWorkDisconnected) }

    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppearance()
        super.onCreate(savedInstanceState)
        // A Binder does not survive process death, and the work process can exit while Android's settings are open.
        val binder = intent.getBundleExtra(EXTRA_EXTRAS)?.getBinder(EXTRA_PROFILE_SERVICE)
        if (binder == null) {
            onWorkDisconnected()
            return
        }
        // A recreated Backups screen stays without the work service, so a file picker's result still arrives.
        backupsShown = savedInstanceState?.getBoolean(STATE_BACKUPS_SHOWN) == true
        try {
            binder.linkToDeath(workDeath, 0)
        } catch (e: RemoteException) {
            onWorkDisconnected()
            if (isFinishing) return
        }
        workBinder = binder
        val workService = IShelterService.Stub.asInterface(binder)
        setContent {
            SiloTheme {
                val navController = rememberNavController()
                NavHost(navController, startDestination = SettingsRoute) {
                    composable<SettingsRoute> {
                        SettingsScreen(workService, onBack = ::finish, onDisconnected = ::onWorkDisconnected,
                            onOpenBackups = { navController.navigate(BackupsRoute) },
                            onOpenSecurity = { navController.navigate(SecurityRoute) })
                    }
                    composable<SecurityRoute> {
                        SecurityScreen(workService, onBack = { navController.popBackStack() }, onDisconnected = ::onWorkDisconnected)
                    }
                    composable<BackupsRoute> {
                        DisposableEffect(Unit) {
                            backupsShown = true
                            onDispose {
                                backupsShown = false
                                if (!workAlive && !isChangingConfigurations) onWorkDisconnected()
                            }
                        }
                        BackupScreen(workService, workAlive, onBack = { navController.popBackStack() })
                    }
                }
            }
        }
    }

    // MainActivity finds the work service again and reopens this screen with it.
    private fun onWorkDisconnected() {
        workAlive = false
        if (isFinishing || backupsShown) return
        setResult(RESULT_WORK_DISCONNECTED)
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_BACKUPS_SHOWN, backupsShown)
    }

    override fun onDestroy() {
        try {
            workBinder?.unlinkToDeath(workDeath, 0)
        } catch (ignored: NoSuchElementException) {
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_EXTRAS = "extras"
        const val EXTRA_PROFILE_SERVICE = "profile_service"
        const val RESULT_WORK_DISCONNECTED = RESULT_FIRST_USER
        private const val STATE_BACKUPS_SHOWN = "backups_shown"
    }
}
