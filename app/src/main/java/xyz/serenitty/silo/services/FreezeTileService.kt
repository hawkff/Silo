package xyz.serenitty.silo.services

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import xyz.serenitty.silo.ui.DummyActivity
import xyz.serenitty.silo.util.AuthenticationUtility
import xyz.serenitty.silo.util.Utility

/**
 * The Freeze marked apps tile. It sends the same signed request as the Freeze marked apps button and shortcut.
 * Android shows tiles only from the profile in use, so only the personal profile's Silo provides it.
 */
class FreezeTileService : TileService() {
    override fun onStartListening() {
        val tile = qsTile ?: return
        tile.state = if (AuthenticationUtility.hasProvisioningKey() && Utility.hasWorkProfileRoute(this)) {
            Tile.STATE_INACTIVE
        } else {
            Tile.STATE_UNAVAILABLE
        }
        tile.updateTile()
    }

    override fun onClick() {
        if (isLocked) unlockAndRun(::freezeAll) else freezeAll()
    }

    // The Intent overload runs only before Android 14, where it is still supported.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun freezeAll() {
        val request = Intent(this, DummyActivity.FreezeAllTileActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, request, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(request)
        }
    }
}
