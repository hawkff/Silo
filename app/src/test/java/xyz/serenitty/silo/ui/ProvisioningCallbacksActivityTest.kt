package xyz.serenitty.silo.ui

import android.app.admin.DevicePolicyManager.PROVISIONING_MODE_FULLY_MANAGED_DEVICE
import android.app.admin.DevicePolicyManager.PROVISIONING_MODE_MANAGED_PROFILE
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProvisioningCallbacksActivityTest {
    @Test
    fun acceptsFullyManagedOnlyWhenAndroidOffersIt() {
        assertTrue(ProvisioningCallbacksActivity.allowsFullyManagedMode(
            listOf(PROVISIONING_MODE_FULLY_MANAGED_DEVICE)))
        assertTrue(ProvisioningCallbacksActivity.allowsFullyManagedMode(
            listOf(PROVISIONING_MODE_MANAGED_PROFILE, PROVISIONING_MODE_FULLY_MANAGED_DEVICE)))
        assertFalse(ProvisioningCallbacksActivity.allowsFullyManagedMode(
            listOf(PROVISIONING_MODE_MANAGED_PROFILE)))
        assertFalse(ProvisioningCallbacksActivity.allowsFullyManagedMode(emptyList()))
        assertFalse(ProvisioningCallbacksActivity.allowsFullyManagedMode(null))
    }
}
