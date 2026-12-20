package xyz.serenitty.silo.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import dev.chrisbanes.haze.rememberHazeState
import xyz.serenitty.silo.R
import xyz.serenitty.silo.ui.theme.SiloTheme
import xyz.serenitty.silo.ui.theme.applyAppearance
import xyz.serenitty.silo.util.AuthenticationUtility
import xyz.serenitty.silo.util.Utility

/**
 * Shows a web link and where it goes before it opens in the other profile. On confirmation the other profile's Silo
 * gets only the address, sealed and signed. Enabled in Personal while "Personal links can open in Work" is on, and in
 * Work while "Work links open in Personal" is on.
 */
class CrossProfileLinkActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        applyAppearance()
        super.onCreate(savedInstanceState)
        val link = Utility.webLink(intent.dataString)
        if (link == null || !AuthenticationUtility.hasProvisioningKey() || !Utility.isLinkActivityEnabled(this)) {
            finish()
            return
        }
        val toWork = !Utility.isWorkProfileOwner(this)
        setContent {
            SiloTheme {
                SiloDialog(
                    rememberHazeState(),
                    title = stringResource(
                        if (toWork) R.string.open_link_in_work_title else R.string.open_link_in_personal_title, link.host!!),
                    text = AnnotatedString(stringResource(
                        if (toWork) R.string.open_link_in_work_text else R.string.open_link_in_personal_text, link.toString())),
                    dismissLabel = stringResource(R.string.cancel),
                    onDismiss = ::finish,
                    confirmLabel = stringResource(
                        if (toWork) R.string.open_link_in_work_confirm else R.string.open_link_in_personal_confirm),
                    onConfirm = { open(link, toWork) },
                )
            }
        }
    }

    private fun open(link: Uri, toWork: Boolean) {
        if (!Utility.isLinkActivityEnabled(this)) {
            finish()
            return
        }
        val request = Intent(if (toWork) DummyActivity.OPEN_LINK_IN_WORK else DummyActivity.OPEN_LINK_IN_PERSONAL)
            .putExtra(DummyActivity.EXTRA_SEALED_LINK, AuthenticationUtility.sealLink(link.toString()))
        try {
            Utility.transferIntentToProfile(this, request)
            startActivity(request)
        } catch (e: IllegalStateException) {
            unreachable(toWork)
        } catch (e: ActivityNotFoundException) {
            unreachable(toWork)
        }
        finish()
    }

    private fun unreachable(toWork: Boolean) = Toast.makeText(this,
        if (toWork) R.string.open_link_work_unreachable else R.string.open_link_personal_unreachable, Toast.LENGTH_LONG).show()
}
