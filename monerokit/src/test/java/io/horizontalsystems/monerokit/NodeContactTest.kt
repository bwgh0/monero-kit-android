package io.horizontalsystems.monerokit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// WalletService.start: an abandon aborts the start's node contact (wallet2::shutdown()) instead of cutting its
// socket, whose TLS handshake then retried in plain text, direct, after a move to Tor. An aborted wallet never
// reaches the node again, so the start must give up and close it.
class NodeContactTest {

    private val aborts = mutableListOf<String>()
    private val contact = NodeContact<String> { aborts += it }

    @Test
    fun abortOutsideAContactDoesNothing() {
        assertFalse(contact.abort())
        contact.begin("wallet")
        assertFalse(contact.end())
        assertFalse("the contact was over", contact.abort())
        assertTrue(aborts.isEmpty())
    }

    @Test
    fun abortDuringAContactAbortsThatWalletOnce() {
        contact.begin("wallet")
        assertTrue(contact.abort())
        assertTrue(contact.abort())
        assertEquals(listOf("wallet"), aborts)
        assertTrue(contact.end())
    }

    @Test
    fun aNewContactStartsUnaborted() {
        contact.begin("old")
        contact.abort()
        contact.end()
        contact.begin("new")
        assertFalse(contact.end())
        assertEquals(listOf("old"), aborts)
    }

    @Test
    fun contactNodeReturnsTheCheckWhenNothingAborts() {
        val calls = mutableListOf<String>()
        val result = contactNode(contact, "wallet", { false }, { calls += "init" }) { calls += "check"; "status" }
        assertEquals("status", result)
        assertEquals(listOf("init", "check"), calls)
        assertTrue(aborts.isEmpty())
        assertFalse("the contact must end", contact.abort())
    }

    @Test
    fun abortDuringTheCheckGivesNull() {
        // The check is wallet2's connection check; the abort makes it fail at once, as if the node had no answer.
        val result = contactNode(contact, "wallet", { false }, {}) {
            assertTrue(contact.abort())
            "ConnectionStatus_Disconnected"
        }
        assertNull("an aborted wallet must not start refresh", result)
        assertEquals(listOf("wallet"), aborts)
    }

    @Test
    fun abandonBeforeTheContactBeganIsAbortedByTheContact() {
        // abandonStart() came first and found no contact to abort.
        var checked = false
        val result = contactNode(contact, "wallet", { true }, {}) { checked = true; "status" }
        assertNull(result)
        assertFalse("an abandoned start contacted the node", checked)
        assertEquals(listOf("wallet"), aborts)
    }

    @Test
    fun errorAfterAnAbortGivesNull() {
        val result = contactNode(contact, "wallet", { false }, {
            contact.abort()
            throw IllegalStateException("Wallet connection initialization failed")
        }) { "status" }
        assertNull(result)
    }

    @Test
    fun errorWithoutAnAbortIsThrown() {
        try {
            contactNode(contact, "wallet", { false }, { throw IllegalStateException("Wallet connection initialization failed") }) {
                "status"
            }
            fail("init failure was swallowed")
        } catch (e: IllegalStateException) {
            assertEquals("Wallet connection initialization failed", e.message)
        }
        assertFalse("the contact must end", contact.abort())
    }

    @Test
    fun abortFromAnotherThreadReachesTheContactInProgress() {
        val inCheck = CountDownLatch(1)
        val aborted = CountDownLatch(1)
        val abandon = thread {
            inCheck.await(5, TimeUnit.SECONDS)
            contact.abort()
            aborted.countDown()
        }
        val result = contactNode(contact, "wallet", { false }, {}) {
            inCheck.countDown()
            assertTrue(aborted.await(5, TimeUnit.SECONDS))
            "status"
        }
        abandon.join()
        assertNull(result)
        assertEquals(listOf("wallet"), aborts)
    }
}
