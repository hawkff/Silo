package xyz.serenitty.silo.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class MainActivityStartTest {
    private val provisioned = { true }
    private val notProvisioned = { false }

    @Test
    fun setupFinishesOnlyThroughTheWorkServiceOnceAndroidProvisionedAProfile() {
        assertEquals(StartAction.CONNECT, startAction(hasSetup = true, settingUp = false) { error("not asked") })
        // Android's result was lost, or an older build left both flags off: the handshake decides.
        assertEquals(StartAction.CONFIRM_SETUP, startAction(hasSetup = false, settingUp = true, provisioned))
        assertEquals(StartAction.CONFIRM_SETUP, startAction(hasSetup = false, settingUp = false, provisioned))
        assertEquals(StartAction.RESUME_SETUP, startAction(hasSetup = false, settingUp = true, notProvisioned))
        assertEquals(StartAction.START_SETUP, startAction(hasSetup = false, settingUp = false, notProvisioned))
    }
}
