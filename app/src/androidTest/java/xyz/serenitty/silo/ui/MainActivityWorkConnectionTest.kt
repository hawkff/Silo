package xyz.serenitty.silo.ui

import android.os.Binder
import android.os.UserHandle
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.WorkConnectionState.RetainedWorkConnection
import xyz.serenitty.silo.ui.WorkConnectionState.WorkProfileState

@RunWith(AndroidJUnit4::class)
class MainActivityWorkConnectionTest {
    private val work = UserHandle.getUserHandleForUid(1_010_000)
    private val unrelated = UserHandle.getUserHandleForUid(1_110_000)

    @Test
    fun onlyThePairedProfilesQuietModeControlsConnection() {
        assertEquals(WorkProfileState.ACTIVE, WorkProfileState.resolve(10, work, listOf(work, unrelated), false) { it == unrelated })
        assertEquals(WorkProfileState.QUIET, WorkProfileState.resolve(10, work, listOf(work, unrelated), false) { it == work })
    }

    @Test
    fun firstConnectionUsesOnlyAnUnambiguousPackageTarget() {
        assertEquals(WorkProfileState.ACTIVE, WorkProfileState.resolve(-1, null, listOf(work), false) { it == unrelated })
        assertEquals(WorkProfileState.QUIET, WorkProfileState.resolve(-1, null, listOf(work), false) { it == work })
        assertEquals(WorkProfileState.UNKNOWN, WorkProfileState.resolve(-1, null, listOf(work, unrelated), false) { it == unrelated })
    }

    @Test
    fun legacyRemovalRequiresAnEmptyTargetListAndOnlyThePersonalProfile() {
        assertEquals(WorkProfileState.REMOVED, WorkProfileState.resolve(10, null, listOf(unrelated), false) { it == unrelated })
        assertEquals(WorkProfileState.UNKNOWN, WorkProfileState.resolve(-1, null, emptyList(), false) { it == unrelated })
        assertEquals(WorkProfileState.REMOVED, WorkProfileState.resolve(-1, null, emptyList(), true) { it == unrelated })
    }

    @Test
    fun rotationBeforeFirstBindKeepsTheInitialStartWithoutRepeatingAConsumedAttempt() {
        val beforeFirstBind = RetainedWorkConnection(null, true)
        val afterAttempt = RetainedWorkConnection(null, false)
        assertTrue(RetainedWorkConnection.shouldStartOnLaunch(beforeFirstBind, false))
        assertFalse(RetainedWorkConnection.shouldStartOnLaunch(afterAttempt, false))
    }

    @Test
    fun processRestorationWithoutARetainedConnectionStartsOnceUnlessABindIsPending() {
        assertTrue(RetainedWorkConnection.shouldStartOnLaunch(null, false))
        assertFalse(RetainedWorkConnection.shouldStartOnLaunch(null, true))
    }

    @Test
    fun rotationReusesTheRetainedServiceWithoutLaunchingOverItsInstaller() {
        // Android 7's Binder.queryLocalInterface throws on a Binder without a descriptor.
        val service = IShelterService.Stub.asInterface(Binder().apply { attachInterface(null, "") })
        val retained = RetainedWorkConnection(service, false)
        assertSame(service, retained.candidate)
        assertFalse(RetainedWorkConnection.shouldStartOnLaunch(retained, false))
    }
}
