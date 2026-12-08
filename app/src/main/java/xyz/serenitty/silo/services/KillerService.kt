package xyz.serenitty.silo.services

import android.app.Service
import android.content.Intent
import android.os.IBinder
import xyz.serenitty.silo.util.Utility

// KillerService is a dirty fix to the fact that
// Activities cannot receive any event about their
// removal from recent tasks.
// Since we need to kill the process inside work profile
// when the app is closed by any means, we have to ensure
// its being killed in every possible circumstance.
class KillerService : Service() {
    private var serviceMain: IShelterService? = null
    private var serviceWork: IShelterService? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val extras = intent!!.getBundleExtra("extra")!!
        serviceMain = IShelterService.Stub.asInterface(extras.getBinder("main"))
        serviceWork = IShelterService.Stub.asInterface(extras.getBinder("work"))
        return START_REDELIVER_INTENT
    }

    override fun onBind(intent: Intent): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_BACKGROUND) killEverything()
    }

    override fun onDestroy() {
        super.onDestroy()
        killEverything()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        killEverything()
    }

    private fun killEverything() {
        Utility.killShelterServices(serviceMain, serviceWork)
        // Kill this service itself
        stopSelf()
    }
}
