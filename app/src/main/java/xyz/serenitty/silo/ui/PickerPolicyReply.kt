package xyz.serenitty.silo.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import xyz.serenitty.silo.services.IShelterService
import java.util.function.IntConsumer

// Owned by one Settings view. Don't keep it alive if the work process stops replying.
internal class PickerPolicyReply(timeoutMs: Long, private var listener: IntConsumer?) : ResultReceiver(MAIN) {
    private val deadline = SystemClock.elapsedRealtime() + timeoutMs
    private val timeout = Runnable { unconfirmed() }

    init {
        MAIN.postDelayed(timeout, timeoutMs)
    }

    override fun onReceiveResult(state: Int, unused: Bundle?) {
        val listener = this.listener ?: return
        cancel()
        listener.accept(if (SystemClock.elapsedRealtime() < deadline) state
            else IShelterService.CROSS_PROFILE_PICKING_UNKNOWN)
    }

    fun unconfirmed() {
        onReceiveResult(IShelterService.CROSS_PROFILE_PICKING_UNKNOWN, null)
    }

    fun cancel() {
        MAIN.removeCallbacks(timeout)
        listener = null
    }

    private companion object {
        val MAIN = Handler(Looper.getMainLooper())
    }
}
