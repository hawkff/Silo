package xyz.serenitty.silo.ui

import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.appcompat.app.AppCompatActivity
import xyz.serenitty.silo.BuildConfig
import xyz.serenitty.silo.receivers.ShelterDeviceAdminReceiver
import xyz.serenitty.silo.util.AuthenticationUtility
import xyz.serenitty.silo.util.Utility

class FinalizeActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finishProvisioning(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        finishProvisioning(intent)
    }

    private fun finishProvisioning(intent: Intent) {
        val succeeded = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            ACTION_RESUME_PROFILE_PROVISIONING == intent.action && resumeWorkProfileProvisioning()
        } else {
            DevicePolicyManager.ACTION_PROVISIONING_SUCCESSFUL == intent.action && finalizeWorkProfile(this, intent)
        }
        setResult(if (succeeded) RESULT_OK else RESULT_CANCELED)
        finish()
    }

    private fun resumeWorkProfileProvisioning(): Boolean {
        try {
            // The notification can only resume; the protected broadcast must have seeded the key.
            if (!Utility.isWorkProfileOwner(this) || !AuthenticationUtility.hasProvisioningKey()) {
                return false
            }
            Utility.enforceWorkProfilePolicies(this)
            val completion = Intent(DummyActivity.FINALIZE_PROVISION)
            Utility.transferIntentToProfile(this, completion)
            startActivity(completion)
        } catch (e: RuntimeException) {
            if (e !is ActivityNotFoundException && e !is IllegalStateException && e !is SecurityException) throw e
            Log.w("FinalizeActivity", "Could not notify the parent profile of provisioning")
            return false
        }
        ShelterDeviceAdminReceiver.cancelProvisioningNotification(this)
        return true
    }

    companion object {
        const val ACTION_RESUME_PROFILE_PROVISIONING = BuildConfig.APPLICATION_ID + ".action.RESUME_PROFILE_PROVISIONING"

        // Call only from a system-permission-protected activity after checking its action.
        @JvmStatic
        fun finalizeWorkProfile(context: Context, provisioningIntent: Intent): Boolean {
            if (!AuthenticationUtility.acceptWorkProfileProvisioningKey(context, provisioningIntent)) return false
            Utility.enforceWorkProfilePolicies(context)
            return true
        }
    }
}
