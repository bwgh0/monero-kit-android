package io.horizontalsystems.monerokit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

// WalletService.start: an abandoned start skips its connection check, so it never dials the node it was given
// (after a switch to Tor that node is a direct route).
class InitThenContactNodeTest {

    @Test
    fun checksTheNodeAfterInit() {
        val calls = mutableListOf<String>()
        val result = initThenContactNode({ false }, { calls += "init" }) { calls += "check"; "status" }
        assertEquals("status", result)
        assertEquals(listOf("init", "check"), calls)
    }

    @Test
    fun abandonDuringInitSkipsTheCheck() {
        var abandoned = false
        var checked = false
        val result = initThenContactNode({ abandoned }, { abandoned = true }) { checked = true; "status" }
        assertNull(result)
        assertFalse("an abandoned start contacted the node", checked)
    }

    @Test
    fun abandonBeforeInitSkipsTheCheck() {
        var checked = false
        val result = initThenContactNode({ true }, {}) { checked = true; "status" }
        assertNull(result)
        assertFalse(checked)
    }

    @Test
    fun cancelledIsReadAfterInit() {
        var initDone = false
        initThenContactNode({ assertTrue("cancelled() read before init ended", initDone); false }, { initDone = true }) { "status" }
    }

    @Test
    fun failedInitSkipsTheCheck() {
        var checked = false
        try {
            initThenContactNode({ false }, { throw IllegalStateException("Wallet connection initialization failed") }) {
                checked = true
                "status"
            }
            fail("init failure was swallowed")
        } catch (e: IllegalStateException) {
            assertEquals("Wallet connection initialization failed", e.message)
        }
        assertFalse(checked)
    }
}
