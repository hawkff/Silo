package xyz.serenitty.silo.util

import android.app.Activity
import android.content.pm.PackageInstaller
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ProgressBar
import androidx.appcompat.app.AlertDialog
import xyz.serenitty.silo.R

class InstallationProgressListener(
    activity: Activity,
    private val pi: PackageInstaller,
    session: PackageInstaller.SessionInfo,
    onCancel: () -> Unit,
    private val onSessionFinished: () -> Unit,
) : PackageInstaller.SessionCallback() {
    private val sessionId = session.sessionId
    private val progress: ProgressBar
    private val dialog: AlertDialog

    init {
        val layout = LayoutInflater.from(activity)
            .inflate(R.layout.progress_dialog, activity.window.decorView as ViewGroup, false) as ViewGroup
        progress = layout.findViewById(R.id.progress)
        onProgressChanged(sessionId, session.progress)

        dialog = AlertDialog.Builder(activity)
            .setCancelable(false)
            .setTitle(R.string.app_installing)
            .setView(layout)
            // Android's installer can close without answering, for example after its unknown sources detour.
            .setNegativeButton(R.string.cancel) { _, _ -> onCancel() }
            .create()
        dialog.show()
    }

    override fun onCreated(sessionId: Int) {}

    override fun onBadgingChanged(sessionId: Int) {}

    override fun onActiveChanged(sessionId: Int, active: Boolean) {}

    override fun onProgressChanged(sessionId: Int, progress: Float) {
        if (sessionId == this.sessionId) this.progress.progress = (progress * 100).toInt()
    }

    override fun onFinished(sessionId: Int, success: Boolean) {
        if (sessionId != this.sessionId) return
        dismiss()
        onSessionFinished()
    }

    fun dismiss() {
        pi.unregisterSessionCallback(this)
        dialog.dismiss()
    }
}
