package xyz.serenitty.silo.ui

import android.os.RemoteException
import androidx.test.runner.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.serenitty.silo.services.IGetAppsCallback
import xyz.serenitty.silo.services.IShelterService
import xyz.serenitty.silo.ui.AppListState.RefreshRequest
import xyz.serenitty.silo.ui.AppListState.RefreshResult
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy

@RunWith(AndroidJUnit4::class)
class AppListRefreshRequestTest {
    @Test
    fun submissionFailureCompletesWithoutWaitingForTheDeadline() {
        val service = fakeService { _, method, _ ->
            assertEquals("getApps", method.name)
            throw RemoteException()
        }
        val results = ArrayList<RefreshResult?>()
        request(service, DEADLINE).start { results.add(it) }
        assertEquals(1, results.size)
        assertNull(results[0])
    }

    @Test
    fun delayedCallbackAfterTimeoutCannotBecomeCurrent() {
        val connection = PendingConnection()
        val request = request(connection.service, DEADLINE)
        var result: RefreshResult? = null
        request.start { result = it }

        assertNull(result)
        assertTrue(request.isCurrent(request, DEADLINE - 1))
        assertFalse(request.isCurrent(request, DEADLINE))
        connection.reply()
        assertNotNull(result)
        assertFalse(request.isCurrent(request, DEADLINE + 1))
        assertFalse(request.isCurrent(null, DEADLINE + 1))
    }

    @Test
    fun newerMutationsRequireReplacementOfThePendingSnapshot() {
        val connection = PendingConnection()
        val request = request(connection.service, DEADLINE)
        var result: RefreshResult? = null
        request.start { result = it }

        assertFalse(request.needsRefresh(connection.service, false))
        assertTrue(request.needsRefresh(connection.service, true))
        request.invalidate()
        request.invalidate()
        connection.reply()
        assertNotNull(result)
        assertTrue(request.needsRefresh(connection.service, false))
        assertFalse(request.isCurrent(request, DEADLINE - 1))

        val replacement = request(connection.service, DEADLINE)
        assertFalse(replacement.needsRefresh(connection.service, false))
        assertTrue(replacement.isCurrent(replacement, DEADLINE - 1))
    }

    @Test
    fun retryOnNewConnectionReturnsAppsAndBothPoliciesWhileFirstCallbackIsPending() {
        val first = PendingConnection()
        val expired = request(first.service, DEADLINE)
        var firstResult: RefreshResult? = null
        expired.start { firstResult = it }
        assertFalse(expired.isCurrent(expired, DEADLINE))

        val second = PendingConnection()
        val retry = request(second.service, DEADLINE + 100)
        var retryResult: RefreshResult? = null
        retry.start { retryResult = it }
        second.reply()

        assertNull(firstResult)
        assertTrue(expired.needsRefresh(second.service, false))
        assertFalse(expired.isCurrent(retry, DEADLINE + 1))
        assertTrue(retry.isCurrent(retry, DEADLINE + 1))
        val result = retryResult
        assertNotNull(result)
        assertTrue(result!!.apps.isEmpty())
        assertEquals(listOf("example.widget"), result.widgets)
        assertEquals(listOf("example.package"), result.packages)
    }

    private class PendingConnection {
        private var callback: IGetAppsCallback? = null
        val service = fakeService { _, method, args ->
            assertEquals("getApps", method.name)
            callback = args[0] as IGetAppsCallback
            null
        }

        fun reply() {
            assertNotNull(callback)
            callback!!.callback(emptyList(), listOf("example.widget"), listOf("example.package"))
        }
    }

    private companion object {
        const val DEADLINE = 100L

        fun request(service: IShelterService, deadline: Long) = RefreshRequest(service, false, true, deadline)

        fun fakeService(handler: InvocationHandler): IShelterService =
            Proxy.newProxyInstance(IShelterService::class.java.classLoader, arrayOf(IShelterService::class.java), handler)
                as IShelterService
    }
}
