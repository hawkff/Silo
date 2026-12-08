package xyz.serenitty.silo.ui

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import xyz.serenitty.silo.receivers.ShelterDeviceAdminReceiver

class ProvisioningCallbacksActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val action = intent.action
        if (DevicePolicyManager.ACTION_GET_PROVISIONING_MODE == action) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && allowsFullyManagedMode(
                    intent.getIntegerArrayListExtra(DevicePolicyManager.EXTRA_PROVISIONING_ALLOWED_PROVISIONING_MODES))) {
                setResult(RESULT_OK, Intent().putExtra(DevicePolicyManager.EXTRA_PROVISIONING_MODE,
                    DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE))
            }
        } else {
            val manager = getSystemService(DevicePolicyManager::class.java)
            val admin = ComponentName(this, ShelterDeviceAdminReceiver::class.java)
            if (manager != null && manager.isAdminActive(admin)) {
                val deviceOwner = manager.isDeviceOwnerApp(packageName)
                val profileOwner = !deviceOwner && manager.isProfileOwnerApp(packageName)
                if (DevicePolicyManager.ACTION_PROVISIONING_SUCCESSFUL == action
                    || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                        && DevicePolicyManager.ACTION_ADMIN_POLICY_COMPLIANCE == action)) {
                    if (deviceOwner || (profileOwner && finalizeWorkProfileForCompliance())) {
                        setResult(RESULT_OK)
                    }
                }
            }
        }
        finish()
    }

    private fun finalizeWorkProfileForCompliance(): Boolean {
        // Android can deliver compliance instead of PROVISIONING_SUCCESSFUL. Finish the same setup before returning.
        return try {
            FinalizeActivity.finalizeWorkProfile(this, intent)
        } catch (e: RuntimeException) {
            Log.e("ProvisioningCallbacks", "Work profile finalization failed", e)
            false
        }
    }

    companion object {
        @JvmStatic
        internal fun allowsFullyManagedMode(allowedModes: List<Int>?): Boolean =
            allowedModes != null && DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE in allowedModes
    }
}
