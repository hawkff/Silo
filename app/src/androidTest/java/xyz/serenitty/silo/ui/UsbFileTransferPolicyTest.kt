@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.ui

import android.app.admin.DevicePolicyManager
import android.content.Context
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UsbFileTransferPolicyTest {
    @Test(expected = SecurityException::class)
    fun nonOwnerCannotReadAdminPolicy() {
        nonOwnerPolicy().isRestricted
    }

    @Test(expected = SecurityException::class)
    fun nonOwnerCannotRestrictUsbFileTransfer() {
        nonOwnerPolicy().isRestricted = true
    }

    @Test(expected = SecurityException::class)
    fun nonOwnerCannotClearUsbFileTransferRestriction() {
        nonOwnerPolicy().isRestricted = false
    }

    private fun nonOwnerPolicy(): UsbFileTransferPolicy {
        val context: Context = InstrumentationRegistry.getTargetContext()
        val manager = context.getSystemService(DevicePolicyManager::class.java)
        assumeFalse(manager != null && manager.isDeviceOwnerApp(context.packageName))
        return UsbFileTransferPolicy(context)
    }
}
