package xyz.serenitty.silo.ui

import android.app.Activity
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.services.ShelterService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class InstallReplyTest {
    private class RecordedReply : InstallReply() {
        val results = LinkedBlockingQueue<Int>()

        override fun onResult(result: Int) {
            results.add(result)
        }
    }

    @Test
    fun aResultThatArrivesJustAfterTheDeathNoticeIsTheAnswer() {
        val reply = RecordedReply()
        reply.binderDied()
        reply.callback(Activity.RESULT_OK)
        assertEquals(Activity.RESULT_OK, reply.results.poll(5, TimeUnit.SECONDS))
        assertNull(reply.results.poll(InstallReply.DEATH_GRACE_MILLIS * 2, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aDeathWithNoResultIsNotConfirmed() {
        val reply = RecordedReply()
        reply.binderDied()
        assertEquals(ShelterService.RESULT_NOT_CONFIRMED, reply.results.poll(5, TimeUnit.SECONDS))
    }
}
