package io.horizontalsystems.monerokit.model

import io.horizontalsystems.monerokit.retriesFailedStart
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// A start that failed is tried again only when its node did not answer the connection check (a slow first
// onion circuit, QA 2026-11-10). A wallet error, a node of another version or an abandoned start is not.
class RetriesFailedStartTest {

    private fun status(enum: Wallet.StatusEnum, connection: Wallet.ConnectionStatus?) =
        Wallet.Status(enum.ordinal, "").apply { setConnectionStatus(connection) }

    @Test
    fun aNodeThatDidNotAnswerIsTriedAgain() {
        assertTrue(retriesFailedStart(status(Wallet.StatusEnum.Status_Ok, Wallet.ConnectionStatus.ConnectionStatus_Disconnected)))
    }

    @Test
    fun aWalletErrorIsNotTriedAgain() {
        for (enum in listOf(Wallet.StatusEnum.Status_Error, Wallet.StatusEnum.Status_Critical)) {
            assertFalse(retriesFailedStart(status(enum, Wallet.ConnectionStatus.ConnectionStatus_Disconnected)))
            assertFalse(retriesFailedStart(status(enum, null)))
        }
    }

    @Test
    fun aNodeOfAnotherVersionIsNotTriedAgain() {
        assertFalse(retriesFailedStart(status(Wallet.StatusEnum.Status_Ok, Wallet.ConnectionStatus.ConnectionStatus_WrongVersion)))
    }

    @Test
    fun anAbandonedStartOrNoWalletIsNotTriedAgain() {
        assertFalse(retriesFailedStart(null))
    }

    @Test
    fun aStartThatWorkedNeedsNoTry() {
        assertFalse(retriesFailedStart(status(Wallet.StatusEnum.Status_Ok, Wallet.ConnectionStatus.ConnectionStatus_Connected)))
        assertFalse(retriesFailedStart(status(Wallet.StatusEnum.Status_Ok, null)))
    }
}
