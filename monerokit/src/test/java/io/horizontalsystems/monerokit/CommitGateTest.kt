package io.horizontalsystems.monerokit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// WalletService.stop() during a send: an abort or a cut during wallet2's commit can land after the node took
// the transaction, and the app then reported a send that went out as failed (a retry paid twice). A stop
// waits for a commit in flight, and no commit begins on a closing wallet.
class CommitGateTest {

    private val gate = CommitGate<String>()

    @Test
    fun aStopWithNoCommitInFlightAbortsAtOnce() {
        assertEquals(0L, gate.close("wallet"))
    }

    @Test
    fun aStopDuringACommitWaitsForIt() {
        assertTrue(gate.begin("wallet", 1))
        assertEquals(1L, gate.close("wallet"))
        gate.end("wallet")
        assertEquals("the commit returned", 0L, gate.close("wallet"))
    }

    @Test
    fun aStopReportsHowManyTransactionsTheCommitSends() {
        assertTrue(gate.begin("wallet", 3))
        assertEquals(3L, gate.close("wallet"))
    }

    @Test
    fun noCommitBeginsOnAClosingWallet() {
        gate.close("wallet")
        assertFalse(gate.begin("wallet", 1))
        assertEquals("a refused commit is not in flight", 0L, gate.close("wallet"))
    }

    @Test
    fun anotherWalletCommitsWhileOneCloses() {
        gate.close("old")
        assertTrue(gate.begin("new", 1))
        assertEquals(0L, gate.close("old"))
    }

    @Test
    fun aClosedWalletIsForgotten() {
        gate.close("wallet")
        gate.closed("wallet")
        assertTrue(gate.begin("wallet", 1))
    }

    @Test
    fun walletsAreComparedByIdentity() {
        val gate = CommitGate<StringBuilder>()
        val closing = StringBuilder("w")
        val reopened = StringBuilder("w")
        gate.close(closing)
        assertTrue("an equal but new wallet object commits", gate.begin(reopened, 1))
        assertEquals(0L, gate.close(closing))
    }

    @Test
    fun beginAndCloseNeverBothWin() {
        // Either the commit begins and the stop sees it, or the stop comes first and the commit is refused.
        repeat(2_000) { round ->
            val gate = CommitGate<String>()
            val wallet = "w$round"
            val start = CountDownLatch(1)
            var began = false
            var seen = -1L
            val sender = thread { start.await(); began = gate.begin(wallet, 1) }
            val stopper = thread { start.await(); seen = gate.close(wallet) }
            start.countDown()
            sender.join(TimeUnit.SECONDS.toMillis(5))
            stopper.join(TimeUnit.SECONDS.toMillis(5))
            if (began) assertEquals("round $round: the stop must see the commit", 1L, seen)
            else assertEquals("round $round", 0L, seen)
        }
    }

    @Test
    fun onlyARefusalProvesNothingWentOut() {
        val refused = commitFailure("transaction <ab> was rejected by daemon with status: Failed. Reason: fee too low", 1, 1)
        assertTrue(refused is TransactionRejectedException)
        val busy = commitFailure("daemon is busy. Please try again later.", 1, 1)
        assertFalse(busy is BroadcastOutcomeUnknownException || busy is TransactionRejectedException)
        for (error in listOf(
            "no connection to daemon. Please make sure daemon is running.",
            "Unknown exception: Bad output index in selected transfers: 9",
            "Unhandled exception",
            ""
        )) {
            assertTrue(error, commitFailure(error, 1, 1) is BroadcastOutcomeUnknownException)
        }
    }

    @Test
    fun aSplitTransferThatSentAPartIsUnknownEvenWhenRefused() {
        val e = commitFailure("transaction <cd> was rejected by daemon with status: Failed", 2, 1)
        assertTrue(e is BroadcastOutcomeUnknownException)
        assertTrue(commitFailure("daemon is busy. Please try again later.", 3, 1) is BroadcastOutcomeUnknownException)
    }

    @Test
    fun aSplitTransferThatSentAPartSaysSo() {
        assertTrue(commitFailure("transaction <cd> was rejected by daemon with status: Failed", 3, 2) is PartialBroadcastException)
        assertTrue(commitFailure("daemon is busy. Please try again later.", 2, 1) is PartialBroadcastException)
        assertTrue(failedCommit("daemon is busy. Please try again later.", 2, 1) {} is PartialBroadcastException)
        // No part is known to be out: one transaction, or a split transfer that failed at its first one.
        assertFalse(commitFailure("no connection to daemon.", 1, 1) is PartialBroadcastException)
        assertFalse(commitFailure("no connection to daemon.", 3, 3) is PartialBroadcastException)
        assertFalse(commitFailure("transaction <ab> was rejected by daemon with status: Failed", 3, 3) is PartialBroadcastException)
    }

    // iOS R-IE8: after a part went out, only a refusal of the next transaction proves that the rest stayed
    // out. A lost reply, no connection, a double spend or any other error leaves the rest unknown.
    @Test
    fun aSplitTransferWhoseRestWasNotRefusedIsUnknown() {
        for (error in listOf(
            "no connection to daemon. Please make sure daemon is running.",
            "transaction <cd> was rejected by daemon with status: Failed. Reason: double spend",
            "Unknown exception: Bad output index in selected transfers: 9",
            "Unhandled exception",
            ""
        )) {
            val e = commitFailure(error, 3, 1)
            assertTrue(error, e is BroadcastOutcomeUnknownException)
            assertFalse(error, e is PartialBroadcastException)
            assertTrue(error, e.message!!.startsWith("Send Transaction failed: "))
        }
    }

    @Test
    fun aRefusalOfTheRestIsPartial() {
        for (error in listOf(
            "transaction <cd> was rejected by daemon with status: Failed. Reason: fee too low",
            "transaction <cd> was rejected by daemon with status: Failed",
            "daemon is busy. Please try again later."
        )) {
            assertTrue(error, commitFailure(error, 2, 1) is PartialBroadcastException)
            assertTrue(error, commitFailure(error, 5, 4) is PartialBroadcastException)
        }
    }

    @Test
    fun aCommitThatSentNoPartKeepsItsKinds() {
        // left == txCount: nothing went out before the failure, so no error is partial.
        for (count in listOf(1L, 3L)) {
            assertTrue(commitFailure("transaction <ab> was rejected by daemon with status: Failed. Reason: fee too low", count, count) is TransactionRejectedException)
            assertTrue(commitFailure("transaction <ab> was rejected by daemon with status: Failed. Reason: double spend", count, count) is TransactionRejectedException)
            val busy = commitFailure("daemon is busy. Please try again later.", count, count)
            assertFalse(busy is BroadcastOutcomeUnknownException || busy is TransactionRejectedException)
            val lost = commitFailure("no connection to daemon. Please make sure daemon is running.", count, count)
            assertTrue(lost is BroadcastOutcomeUnknownException)
            assertFalse(lost is PartialBroadcastException)
        }
    }

    @Test
    fun theRefusalRuleMatchesIos() {
        assertTrue(isRefusal("transaction <ab> was rejected by daemon with status: Failed. Reason: fee too low"))
        assertTrue(isRefusal("daemon is busy. Please try again later."))
        assertFalse(isRefusal("transaction <ab> was rejected by daemon with status: Failed. Reason: double spend"))
        assertFalse(isRefusal("no connection to daemon. Please make sure daemon is running."))
        assertFalse(isRefusal("the daemon is busy"))
        assertFalse(isRefusal(""))
    }

    @Test
    fun aPartialCommitStoresTheWalletBeforeItReports() {
        val events = mutableListOf<String>()
        val e = failedCommit("no connection to daemon. Please make sure daemon is running.", 3, 1) { events += "store" }
        events += "report"
        assertEquals(listOf("store", "report"), events)
        assertTrue(e is BroadcastOutcomeUnknownException)
    }

    @Test
    fun aCommitThatSentNothingStoresNothing() {
        var stores = 0
        val refused = failedCommit("transaction <ab> was rejected by daemon with status: Failed", 2, 2) { stores++ }
        assertTrue(refused is TransactionRejectedException)
        assertTrue(failedCommit("no connection to daemon.", 1, 1) { stores++ } is BroadcastOutcomeUnknownException)
        assertEquals(0, stores)
    }

    @Test
    fun aStoreThatThrowsDoesNotHideThePartialFailure() {
        val e = failedCommit("no connection to daemon.", 2, 1) { throw IllegalStateException("disk") }
        assertTrue(e is BroadcastOutcomeUnknownException)
        assertTrue(e.message!!.startsWith("Send Transaction failed: "))
    }

    @Test
    fun failuresKeepTheirPrefixes() {
        assertTrue(commitFailure("no connection to daemon.", 1, 1).message!!.startsWith("Send Transaction failed: "))
        assertTrue(TransactionNotSentException().message!!.startsWith("Wallet is not connected"))
    }
}
