@file:Suppress("DEPRECATION")

package xyz.serenitty.silo.ui

import android.app.Instrumentation
import androidx.test.InstrumentationRegistry
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.services.IShelterService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class PickerPolicyReplyTest {
    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation()

    @Test
    fun missingReplyTimesOutAndLateResultDoesNotConfirmTheSetting() {
        val states = mutableListOf<Int>()
        val timeout = CountDownLatch(1)
        lateinit var pending: PickerPolicyReply
        instrumentation.runOnMainSync {
            pending = PickerPolicyReply(10) { state ->
                states.add(state)
                timeout.countDown()
            }
        }
        assertTrue(timeout.await(3, TimeUnit.SECONDS))
        pending.send(IShelterService.CROSS_PROFILE_PICKING_ENABLED, null)
        instrumentation.waitForIdleSync()
        assertEquals(listOf(IShelterService.CROSS_PROFILE_PICKING_UNKNOWN), states)
    }

    @Test
    fun recreatedViewAcceptsOnlyItsOwnReply() {
        val states = mutableListOf<Int>()
        instrumentation.runOnMainSync {
            val old = PickerPolicyReply(5000) { states.add(it) }
            old.cancel()
            val current = PickerPolicyReply(5000) { states.add(it) }
            old.send(IShelterService.CROSS_PROFILE_PICKING_ENABLED, null)
            current.send(0, null)
        }
        instrumentation.waitForIdleSync()
        assertEquals(listOf(0), states)
    }
}
