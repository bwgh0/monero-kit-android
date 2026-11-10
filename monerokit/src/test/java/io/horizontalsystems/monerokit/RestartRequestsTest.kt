package io.horizontalsystems.monerokit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

// Bug 3: a connection recycle restarts the wallet session instead of cutting sockets (a cut inside the TLS
// handshake made wallet2 fall back to plain HTTP for good). Restarts are coalesced: a burst makes one.
class RestartRequestsTest {

    @Test
    fun theFirstRequestStartsARunner() {
        val r = RestartRequests()
        assertTrue(r.request())
        assertTrue(r.next())
        assertFalse("no request since that run", r.next())
    }

    @Test
    fun aBurstMakesOneRun() {
        val r = RestartRequests()
        assertTrue(r.request())
        assertFalse(r.request())
        assertFalse(r.request())
        assertTrue(r.next())
        assertFalse(r.next())
    }

    @Test
    fun aRequestDuringARunMakesOneMoreRun() {
        val r = RestartRequests()
        assertTrue(r.request())
        assertTrue(r.next())
        assertFalse("the runner is active", r.request())
        assertTrue(r.next())
        assertFalse(r.next())
    }

    @Test
    fun aRequestAfterTheRunnerEndedStartsANewOne() {
        val r = RestartRequests()
        r.request(); r.next(); r.next()
        assertTrue(r.request())
    }

    @Test
    fun noRequestIsLostAndOneRunnerAtATime() {
        // Every request is followed by a run that begins after it, and runs never overlap.
        repeat(500) {
            val r = RestartRequests()
            val runs = AtomicInteger()
            val active = AtomicInteger()
            val overlap = AtomicInteger()
            val runners = mutableListOf<Thread>()
            val go = CountDownLatch(1)
            val requesters = (1..4).map {
                thread {
                    go.await()
                    repeat(20) {
                        if (r.request()) synchronized(runners) {
                            runners += thread {
                                while (r.next()) {
                                    // A run: no other run may be in progress.
                                    if (active.incrementAndGet() > 1) overlap.incrementAndGet()
                                    runs.incrementAndGet()
                                    active.decrementAndGet()
                                }
                            }
                        }
                    }
                }
            }
            go.countDown()
            requesters.forEach { it.join() }
            synchronized(runners) { runners.toList() }.forEach { it.join() }
            assertFalse("a request was left without a run", r.next())
            assertTrue(runs.get() >= 1)
            assertEquals(0, overlap.get())
        }
    }
}
