package io.horizontalsystems.monerokit

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The fallback socket cut never runs while a broadcast is in flight in any wallet: the cut is process-wide
 * by host and port, so it could hit another wallet's commit after the node took it.
 */
class BroadcastCutTest {

    @After
    fun noBroadcastLeft() {
        while (BroadcastsInFlight.count.value > 0) BroadcastsInFlight.end()
    }

    @Test
    fun `with no broadcast in flight the cut runs`() {
        var cuts = 0
        assertEquals(2, cutNodeConnections("node.example:18089") { cuts++; 2 })
        assertEquals(1, cuts)
    }

    @Test
    fun `a broadcast in flight in any wallet skips the cut`() {
        var cuts = 0
        BroadcastsInFlight.begin()
        assertEquals(0, cutNodeConnections("node.example:18089") { cuts++; 2 })
        assertEquals("nothing was cut", 0, cuts)
        // Two wallets: one broadcast ends, the other is still out.
        BroadcastsInFlight.begin()
        BroadcastsInFlight.end()
        assertEquals(0, cutNodeConnections("node.example:18089") { cuts++; 2 })
        assertEquals(0, cuts)
        BroadcastsInFlight.end()
        assertEquals(2, cutNodeConnections("node.example:18089") { cuts++; 2 })
        assertEquals(1, cuts)
    }

    @Test
    fun `a broadcast does not begin while a cut runs`() {
        val cutRunning = CountDownLatch(1)
        val finishCut = CountDownLatch(1)
        val cutter = thread {
            cutNodeConnections("node.example:18089") {
                cutRunning.countDown()
                finishCut.await(5, TimeUnit.SECONDS)
                1
            }
        }
        assertTrue(cutRunning.await(5, TimeUnit.SECONDS))
        val began = CountDownLatch(1)
        val sender = thread {
            BroadcastsInFlight.begin()
            began.countDown()
        }
        assertFalse("the commit waits for the cut", began.await(200, TimeUnit.MILLISECONDS))
        finishCut.countDown()
        assertTrue(began.await(5, TimeUnit.SECONDS))
        cutter.join()
        sender.join()
        assertEquals(1, BroadcastsInFlight.count.value)
    }
}
