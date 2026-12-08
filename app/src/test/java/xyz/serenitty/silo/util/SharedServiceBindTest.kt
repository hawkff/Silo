package xyz.serenitty.silo.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SharedServiceBindTest {
    @Test
    fun concurrentColdRequestsShareOneBindAndAllGetTheService() {
        val starts = AtomicInteger()
        val deliver = AtomicReference<(Any?) -> Unit>()
        val bind = SharedServiceBind<Any>(15_000) {
            starts.incrementAndGet()
            deliver.set(it)
        }
        val results = Array(2) { AtomicReference<Any?>() }
        val callers = Array(2) { i -> Thread { results[i].set(bind.bind()) } }
        for (caller in callers) {
            caller.start()
            awaitWaiting(caller)
        }

        val service = Any()
        deliver.get()(service)
        for (caller in callers) caller.join(5_000)

        assertFalse(callers.any { it.isAlive })
        assertEquals(1, starts.get())
        for (result in results) assertSame(service, result.get())
        assertSame(service, bind.service)
    }

    @Test
    fun missingCallbackTimesOutAndTheNextRequestBindsAgain() {
        val starts = AtomicInteger()
        val bind = SharedServiceBind<Any>(50) { starts.incrementAndGet() }
        assertNull(bind.bind())
        assertNull(bind.bind())
        assertEquals(2, starts.get())
    }

    @Test
    fun requestThatReadNullBeforeABindCompletedGetsThePublishedServiceWithoutASecondLaunch() {
        val starts = AtomicInteger()
        val service = Any()
        val bind = SharedServiceBind<Any>(15_000) {
            starts.incrementAndGet()
            it(service)
        }
        assertSame(service, bind.bind())
        // A second request that saw no service before the first bind completed.
        assertSame(service, bind.bind())
        assertEquals(1, starts.get())
    }

    @Test
    fun staleReferenceRefreshLaunchesExactlyOneNewBind() {
        val starts = AtomicInteger()
        val services = ArrayDeque(listOf(Any(), Any()))
        val bind = SharedServiceBind<Any>(15_000) {
            starts.incrementAndGet()
            it(services.removeFirst())
        }
        val dead = bind.bind()!!
        val fresh = bind.bind(stale = dead)
        assertNotSame(dead, fresh)
        assertSame(fresh, bind.service)
        // Another request whose ping on the same dead service failed reuses the refreshed one.
        assertSame(fresh, bind.bind(stale = dead))
        assertEquals(2, starts.get())
    }

    private fun awaitWaiting(thread: Thread) {
        val deadline = System.currentTimeMillis() + 5_000
        while (thread.state != Thread.State.TIMED_WAITING) {
            check(System.currentTimeMillis() < deadline) { "Caller never reached the bind wait" }
            Thread.sleep(5)
        }
    }

    @Test
    fun aCallbackAfterTheTimeoutIsIgnored() {
        val deliver = AtomicReference<(Any?) -> Unit>()
        val bind = SharedServiceBind<Any>(50) { deliver.set(it) }
        assertNull(bind.bind())
        deliver.get()(Any())
        assertNull(bind.service)
    }

    @Test
    fun onlyTheFirstCallbackOfABindCounts() {
        val first = Any()
        val bind = SharedServiceBind<Any>(15_000) {
            it(first)
            it(Any())
        }
        assertSame(first, bind.bind())
        assertSame(first, bind.service)
    }
}
