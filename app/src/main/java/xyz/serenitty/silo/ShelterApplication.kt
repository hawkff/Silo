package xyz.serenitty.silo

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import xyz.serenitty.silo.firewall.WorkFirewall
import xyz.serenitty.silo.receivers.RestartFreezeReceiver
import xyz.serenitty.silo.services.FileShuttleService
import xyz.serenitty.silo.services.PermissionWatcher
import xyz.serenitty.silo.services.ShelterService
import xyz.serenitty.silo.ui.LauncherIcon
import xyz.serenitty.silo.util.LocalStorageManager
import xyz.serenitty.silo.util.SettingsManager
import xyz.serenitty.silo.util.Utility
import java.io.File
import kotlin.concurrent.thread

class ShelterApplication : Application() {
    var shelterServiceConnection: ServiceConnection? = null
        private set
    private var fileShuttleServiceConnection: ServiceConnection? = null

    override fun onCreate() {
        super.onCreate()
        // That process runs only its receiver, possibly while Silo's storage is still locked.
        if (File("/proc/self/cmdline").readText().trimEnd('\u0000').endsWith(RestartFreezeReceiver.PROCESS)) return
        LocalStorageManager.initialize(this)
        SettingsManager.initialize(this)
        Utility.watchCrossProfilePickingRestrictions(this)
        LauncherIcon.ensureLauncherEntry(this)
        PermissionWatcher.onProcessStart(this)
        WorkFirewall.watchInstalls(this)
        // Retries a rebuild that failed after an update; off the main thread, it makes many policy calls.
        thread { Utility.reconcileWorkPoliciesAfterUpdate(this) }
    }

    fun bindShelterService(conn: ServiceConnection, foreground: Boolean) {
        unbindShelterService()
        val intent = Intent(applicationContext, ShelterService::class.java)
        intent.putExtra("foreground", foreground)
        bindService(intent, conn, Context.BIND_AUTO_CREATE)
        shelterServiceConnection = conn
    }

    fun bindFileShuttleService(conn: ServiceConnection) {
        unbindFileShuttleService()
        bindService(Intent(applicationContext, FileShuttleService::class.java), conn, Context.BIND_AUTO_CREATE)
        fileShuttleServiceConnection = conn
    }

    fun unbindShelterService() {
        shelterServiceConnection?.let(::unbindQuietly)
        shelterServiceConnection = null
    }

    /** Unbinds [connection] if it is still the current one; false when a newer bind replaced it. */
    fun unbindShelterService(connection: ServiceConnection?): Boolean {
        if (shelterServiceConnection !== connection) return false
        unbindShelterService()
        return true
    }

    fun unbindFileShuttleService() {
        fileShuttleServiceConnection?.let(::unbindQuietly)
        fileShuttleServiceConnection = null
    }

    private fun unbindQuietly(conn: ServiceConnection) {
        try {
            unbindService(conn)
        } catch (e: Exception) {
            // This call fails if the service is already unbound; we are stopping anyway.
        }
    }
}
