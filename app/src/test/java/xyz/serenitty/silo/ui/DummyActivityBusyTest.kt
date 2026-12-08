package xyz.serenitty.silo.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DummyActivityBusyTest {
    @Test
    fun onlyRequestsThatChangeNothingWaitForABusyInstance() {
        for (action in listOf(DummyActivity.START_FILE_SHUTTLE, DummyActivity.START_FILE_SHUTTLE_2,
                DummyActivity.FINALIZE_PROVISION)) {
            assertTrue(action, DummyActivity.queuesWhileBusy(action))
        }
        // A late launch or freeze could undo what the user did meanwhile.
        for (action in listOf(DummyActivity.UNFREEZE_AND_LAUNCH, DummyActivity.PUBLIC_UNFREEZE_AND_LAUNCH,
                DummyActivity.FREEZE_ALL_IN_LIST, DummyActivity.PUBLIC_FREEZE_ALL, DummyActivity.INSTALL_PACKAGE,
                DummyActivity.UNINSTALL_PACKAGE, DummyActivity.START_SERVICE, null)) {
            assertFalse("$action", DummyActivity.queuesWhileBusy(action))
        }
    }
}
