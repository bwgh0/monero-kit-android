package io.horizontalsystems.monerokit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

// N8: a stuck onion circuit got every retry. The app closes it in the step before each retry and session
// restart: that step must run before the start, and a failure of it must not stop the start.
class RunBeforeStartTest {
    @Test fun theStepRunsBeforeTheStart() {
        val order = mutableListOf<String>()
        val started = runBeforeStart(hook = { order += "close" }, failed = { order += "failed" }) {
            order += "start"
            true
        }
        assertTrue(started)
        assertEquals(listOf("close", "start"), order)
    }

    @Test fun aFailedStepIsReportedAndTheStartStillRuns() {
        val order = mutableListOf<String>()
        val started = runBeforeStart(
            hook = { throw IOException("Tor has no control connection") },
            failed = { order += "failed: ${it.message}" },
        ) {
            order += "start"
            false
        }
        assertFalse(started)
        assertEquals(listOf("failed: Tor has no control connection", "start"), order)
    }
}
