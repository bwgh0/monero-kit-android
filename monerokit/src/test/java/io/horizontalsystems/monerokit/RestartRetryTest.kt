package io.horizontalsystems.monerokit

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

// A session restart whose start failed (node slower than the 15 s check) left the wallet closed: "Not connected"
// until a resume or a network change. The kit now retries it with backoff.
class RestartRetryTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val times = Collections.synchronizedList(mutableListOf<Long>())
    private val t0 = System.nanoTime()
    private fun now() = (System.nanoTime() - t0) / 1_000_000

    @After fun tearDown() = scope.cancel()

    private fun retry(steps: List<Long>, answers: (Int) -> Boolean) =
        RestartRetry(scope, steps) { tries -> times += now(); answers(tries) }

    private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) = runBlocking {
        withTimeout(timeoutMs) { while (!condition()) delay(5) }
    }

    @Test fun retriesWithGrowingWaitsUntilAStartWorks() {
        val r = retry(listOf(40L, 80L, 160L)) { tries -> tries == 4 }
        r.schedule()
        waitUntil { !r.pending }
        assertEquals(4, times.size)
        val gaps = times.zipWithNext { a, b -> b - a }
        assertTrue("first wait ${times[0]}", times[0] >= 40)
        assertTrue("waits grow: $gaps", gaps[0] >= 80 && gaps[1] >= 160 && gaps[2] >= 160)
    }

    @Test fun theLastWaitRepeats() {
        val r = retry(listOf(10L, 30L)) { tries -> tries == 5 }
        r.schedule()
        waitUntil { !r.pending }
        val gaps = times.zipWithNext { a, b -> b - a }
        assertEquals(5, times.size)
        assertTrue("$gaps", gaps.all { it >= 30 })
    }

    @Test fun cancelEndsTheRetries() {
        val r = retry(listOf(50L)) { false }
        r.schedule()
        waitUntil { times.size >= 2 }
        r.cancel()
        assertFalse(r.pending)
        val count = times.size
        runBlocking { delay(200) }
        assertEquals("no try after the cancel", count, times.size)
    }

    @Test fun cancelDuringAWaitMakesNoTry() {
        val r = retry(listOf(300L)) { false }
        r.schedule()
        runBlocking { delay(50) }
        r.cancel()
        runBlocking { delay(400) }
        assertEquals(0, times.size)
    }

    @Test fun aNudgeTriesAtOnceAndStartsTheWaitsOver() {
        val r = retry(listOf(100L, 10_000L)) { false }
        r.schedule()
        waitUntil { times.size == 1 }
        // Now in the 10 s wait: a network change tries at once.
        runBlocking { delay(20) }
        r.nudge()
        waitUntil(2_000) { times.size == 2 }
        // The waits start over: the next try comes after the first wait, not after 10 s.
        waitUntil(2_000) { times.size == 3 }
        assertTrue("${times[2] - times[1]}", times[2] - times[1] in 100..2_000)
        r.cancel()
    }

    @Test fun aNudgeWithNoRetryPendingDoesNothing() {
        val r = retry(listOf(10L)) { true }
        r.nudge()
        runBlocking { delay(100) }
        assertEquals(0, times.size)
        assertFalse(r.pending)
    }

    @Test fun aThrowingTryCountsAsFailed() {
        val r = RestartRetry(scope, listOf(10L)) { tries ->
            times += now()
            if (tries < 3) throw IllegalStateException("node gone") else true
        }
        r.schedule()
        waitUntil { !r.pending }
        assertEquals(3, times.size)
    }

    @Test fun aFailureReportedDuringASuccessfulTryIsRetried() {
        val gate = CompletableDeferred<Unit>()
        lateinit var r: RestartRetry
        r = RestartRetry(scope, listOf(10L)) { tries ->
            times += now()
            if (tries == 1) {
                // A newer restart failed while this try ran (it started, then that session failed again).
                r.schedule()
                gate.complete(Unit)
                true
            } else true
        }
        r.schedule()
        waitUntil { gate.isCompleted && !r.pending }
        assertEquals(2, times.size)
    }

    @Test fun aSecondScheduleKeepsOneRunner() {
        val running = Collections.synchronizedList(mutableListOf<Int>())
        var active = 0
        var maxActive = 0
        val r = RestartRetry(scope, listOf(20L)) { tries ->
            synchronized(running) { active++; maxActive = maxOf(maxActive, active) }
            delay(30)
            synchronized(running) { active-- }
            running += tries
            tries >= 3
        }
        r.schedule(); r.schedule(); r.schedule()
        waitUntil { !r.pending }
        assertEquals(1, maxActive)
        assertEquals(listOf(1, 2, 3), running.toList())
    }
}
