package xyz.serenitty.silo.util

import android.app.Activity
import android.content.pm.PackageInstaller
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
    private val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal)
    private val dialog: AlertDialog

    init {
        val margin = (20 * activity.resources.displayMetrics.density).toInt()
        progress.setPadding(margin, margin / 2, margin, 0)
        onProgressChanged(sessionId, session.progress)

        dialog = AlertDialog.Builder(activity)
            .setCancelable(false)
            .setTitle(R.string.app_installing)
            .setView(progress)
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
