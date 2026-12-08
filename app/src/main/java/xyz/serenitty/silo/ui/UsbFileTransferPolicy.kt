package xyz.serenitty.silo.ui

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.os.UserManager
import xyz.serenitty.silo.receivers.ShelterDeviceAdminReceiver

internal class UsbFileTransferPolicy(context: Context) {
    private val manager: DevicePolicyManager? = context.getSystemService(DevicePolicyManager::class.java)
    private val admin = ComponentName(context, ShelterDeviceAdminReceiver::class.java)

    var isRestricted: Boolean
        get() {
            val manager = requireDeviceOwner()
            return manager.getUserRestrictions(admin).getBoolean(UserManager.DISALLOW_USB_FILE_TRANSFER)
        }
        set(restricted) {
            if (isRestricted == restricted) return
            val manager = requireDeviceOwner()
            if (restricted) {
                manager.addUserRestriction(admin, UserManager.DISALLOW_USB_FILE_TRANSFER)
            } else {
                manager.clearUserRestriction(admin, UserManager.DISALLOW_USB_FILE_TRANSFER)
            }
        }

    private fun requireDeviceOwner(): DevicePolicyManager {
        if (manager == null || !manager.isDeviceOwnerApp(admin.packageName) || !manager.isAdminActive(admin)) {
            throw SecurityException("Silo's admin must be the device owner")
        }
        return manager
    }
}
