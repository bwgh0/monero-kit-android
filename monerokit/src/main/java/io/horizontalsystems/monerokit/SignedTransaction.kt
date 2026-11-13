package io.horizontalsystems.monerokit

import timber.log.Timber

/**
 * A transfer wallet2 has signed and not broadcast yet. [txids] are final from here on: a broadcast
 * that times out (wallet2 throws before it lists the transaction) or a later seed restore (the
 * history comes back without destinations) still finds the transaction by them.
 * [amount]: what the destinations receive; [fee]: the network fee. Atomic units.
 */
data class SignedTransaction(val txids: List<String>, val amount: Long, val fee: Long)

/**
 * The node refused the broadcast ("was rejected by daemon"): nothing went out. Every other
 * broadcast failure (a timeout, a lost connection) may have reached the network.
 */
class TransactionRejectedException(message: String) : IllegalStateException(message)

/**
 * The transaction a review built ([MoneroKit.prepareSend]) is gone: the wallet closed, or another build
 * replaced it. Nothing went out; build it again. The message starts as a failed build's does.
 */
class PreparedTransactionLostException : IllegalStateException("Create Transaction failed: the transaction to send is gone; build it again")

/**
 * The broadcast failed, and the transaction may still be on the network: the node took it and its answer
 * was lost (a timeout, a lost connection), or wallet2 sent part of a split transfer ([PartialBroadcastException]). Do not offer the same
 * send again until the wallet shows whether it went out. The message starts with "Send Transaction failed".
 */
open class BroadcastOutcomeUnknownException(message: String) : IllegalStateException(message)

/**
 * A split transfer failed after the node took a part of it, and the node refused the rest ([isRefusal]):
 * that part is on the network for sure, and the rest is not. When the rest failed any other way (no answer,
 * a lost reply, a double spend), the rest may be out too, and the commit throws a plain
 * [BroadcastOutcomeUnknownException]. A caller that treats it as its parent stays right.
 */
class PartialBroadcastException(message: String) : BroadcastOutcomeUnknownException(message)

/**
 * The wallet was closing (a stop, a node or route change) before the broadcast began: the signed transaction
 * was dropped, and nothing went out. The message starts as other pre-broadcast failures do.
 */
class TransactionNotSentException : IllegalStateException("Wallet is not connected: it closed before the broadcast. Nothing was sent.")

/**
 * The error a failed commit of [txCount] transaction(s) throws, from wallet2's [error]; [left] of them were
 * not sent (wallet2 sends a split transfer one by one and stops at the first failure). Only an answer of the
 * node that refuses the first transaction proves that nothing went out.
 */
internal fun commitFailure(error: String, txCount: Long, left: Long): IllegalStateException {
    val message = "Send Transaction failed: $error"
    return when {
        // A part of a split transfer went out before the failure. Only a refusal of the next transaction
        // proves that the rest stayed out; after a lost reply the rest may be out too (iOS R-IE8).
        left < txCount && isRefusal(error) -> PartialBroadcastException(message)
        left < txCount -> BroadcastOutcomeUnknownException(message)
        // wallet2 (PendingTransactionImpl::commit): "transaction <id> was rejected by daemon with status: ...".
        "was rejected by daemon" in error -> TransactionRejectedException(message)
        // The node answered BUSY (it is not synced) and did not take the transaction.
        error.startsWith("daemon is busy") -> IllegalStateException(message)
        // No answer ("no connection to daemon": also a timeout or a cut after the request went out), or an
        // error after the node took it.
        else -> BroadcastOutcomeUnknownException(message)
    }
}

/**
 * True when wallet2's commit [error] is the node's refusal of the transaction: "was rejected by daemon"
 * (except a double spend, which an earlier try whose reply was lost can cause) or "daemon is busy".
 * The same rule as iOS.
 */
internal fun isRefusal(error: String): Boolean =
    ("was rejected by daemon" in error && "double spend" !in error) || error.startsWith("daemon is busy")

/**
 * The error of a failed commit ([commitFailure]). When a part of a split transfer went out ([left] is below
 * [txCount]), [store] writes the wallet first: until a store, wallet2 holds the tx keys and the spent outputs
 * of that part in memory only (iOS IG3). A store that throws never hides the failure of the commit.
 */
internal fun failedCommit(error: String, txCount: Long, left: Long, store: () -> Unit): IllegalStateException {
    if (left < txCount) {
        try {
            store()
        } catch (e: Exception) {
            Timber.w(e, "send: the store after a partial commit failed")
        }
    }
    return commitFailure(error, txCount, left)
}
