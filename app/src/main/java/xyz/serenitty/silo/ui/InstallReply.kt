package xyz.serenitty.silo.ui

import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import xyz.serenitty.silo.services.IAppInstallCallback
import xyz.serenitty.silo.services.ShelterService
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Hears once about an install or uninstall: its result, or [ShelterService.RESULT_NOT_CONFIRMED] when the process
 * running it dies first. Android may still finish it then, so the request is never sent again.
 */
internal abstract class InstallReply : IAppInstallCallback.Stub(), IBinder.DeathRecipient {
    private val answered = AtomicBoolean()

    @Volatile
    private var target: IBinder? = null

    /** Call once the request was sent to [service]. */
    fun watch(service: IBinder) {
        try {
            service.linkToDeath(this, 0)
        } catch (e: RemoteException) {
            binderDied()
            return
        }
        target = service
        if (answered.get()) unwatch()
    }

    final override fun callback(result: Int) {
        if (!answered.compareAndSet(false, true)) return
        unwatch()
        onResult(result)
    }

    // A one-way result sent right before the service's process ends is queued ahead of its death notice, but runs
    // on another Binder thread, and both arrive together when this process was frozen meanwhile. shortcut: a result
    // that runs more than DEATH_GRACE_MILLIS after the notice reads as not confirmed, which the next work connection
    // settles from the package state; upgrade if that is ever seen.
    override fun binderDied() {
        MAIN.postDelayed({ callback(ShelterService.RESULT_NOT_CONFIRMED) }, DEATH_GRACE_MILLIS)
    }

    /** Stops watching the service, for a caller that stopped waiting. */
    fun unwatch() {
        try {
            target?.unlinkToDeath(this, 0)
        } catch (ignored: NoSuchElementException) {
        }
    }

    /** Runs once, on a Binder thread or the main thread. */
    protected abstract fun onResult(result: Int)

    companion object {
        internal const val DEATH_GRACE_MILLIS = 1_000L
        private val MAIN = Handler(Looper.getMainLooper())
    }
}
