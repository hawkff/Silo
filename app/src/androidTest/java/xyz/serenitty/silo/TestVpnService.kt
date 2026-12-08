package xyz.serenitty.silo

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor

// A VPN that routes all traffic into a tunnel nobody reads, so a connected VPN is visible in Android's state.
class TestVpnService : VpnService() {
    private var tunnel: ParcelFileDescriptor? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (tunnel == null) {
            tunnel = Builder().addAddress("10.111.0.2", 32).addRoute("0.0.0.0", 0).setSession("Silo test VPN").establish()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        tunnel?.close()
        tunnel = null
        super.onDestroy()
    }
}
