package xyz.serenitty.silo.ui

import android.content.Intent
import android.os.Process
import android.os.UserHandle
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.services.IStartActivityProxy
import xyz.serenitty.silo.util.Utility

@RunWith(AndroidJUnit4::class)
class StartActivityProxyTest {
    // Stands in for a Binder that claims to be the work service but runs in this process.
    private fun competingHandler(proxy: IStartActivityProxy) {
        try {
            proxy.confirmEndpoint()
            fail("A caller outside the paired profile confirmed the endpoint")
        } catch (expected: SecurityException) {
        }
    }

    @Test
    fun competingHandlerCannotConfirmOrStartActivities() {
        val started = mutableListOf<Intent>()
        // Silo's UID in a profile this process is not running in.
        val workProfile = UserHandle.getUserHandleForUid(Process.myUid() + 10 * PER_USER_RANGE)
        val proxy = WorkConnectionState.StartActivityProxy({ Utility.isSiloUid(it, workProfile) }) { started += it }

        competingHandler(proxy)
        assertFalse(proxy.confirmed)
        try {
            proxy.startActivity(Intent("test.ACTION"))
            fail("A caller outside the paired profile started an activity")
        } catch (expected: SecurityException) {
        }
        assertTrue(started.isEmpty())
    }

    @Test
    fun pairedServiceConfirmsOnceBeforeStartingActivities() {
        val started = mutableListOf<Intent>()
        var confirmations = 0
        val proxy = WorkConnectionState.StartActivityProxy({ Utility.isSiloUid(it, Process.myUserHandle()) },
            { confirmations++ }) { started += it }

        try {
            proxy.startActivity(Intent("test.EARLY"))
            fail("An unconfirmed endpoint started an activity")
        } catch (expected: IllegalStateException) {
        }
        assertTrue(started.isEmpty())
        proxy.confirmEndpoint()
        proxy.confirmEndpoint()
        assertTrue(proxy.confirmed)
        assertEquals(1, confirmations)
        proxy.startActivity(Intent("test.ACTION"))
        assertEquals(listOf("test.ACTION"), started.map { it.action })
    }

    private companion object {
        const val PER_USER_RANGE = 100_000
    }
}
