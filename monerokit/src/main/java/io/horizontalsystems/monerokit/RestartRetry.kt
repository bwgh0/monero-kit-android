package io.horizontalsystems.monerokit

import io.horizontalsystems.monerokit.model.Wallet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Tries again a start or a session restart that failed at its node check (a node that answered after the
 * connection check, a slow first onion circuit, a network that was down): [retriesFailedStart]. Before
 * session restarts, a recycle kept the wallet open and wallet2's refresh loop retried by itself; a failed
 * start or restart left the wallet closed until the app came back from the background or the network
 * changed, and for a node the user picked (no failover) nothing else tried again. [attempt] runs after each wait of [stepsMs] (the last one repeats) until it returns
 * true: the wallet started, or the try found that nothing is to be retried. [nudge] (the network changed)
 * tries at once and starts the waits over. [cancel] (stop, release) ends it. One runner at a time.
 */
internal class RestartRetry(
    private val scope: CoroutineScope,
    private val stepsMs: List<Long> = STEPS_MS,
    private val attempt: suspend (tries: Int) -> Boolean,
) {
    private val nudges = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null
    private var wanted = false
    // Counts schedule() calls, so a failure reported while a try ran is not lost when that try succeeds.
    private var epoch = 0

    /** A retry is waiting or running. */
    val pending: Boolean
        @Synchronized get() = wanted

    /** A restart failed: retry it. A runner that is active already keeps its waits. */
    @Synchronized
    fun schedule() {
        wanted = true
        epoch++
        if (job != null) return
        while (nudges.tryReceive().isSuccess) Unit
        job = scope.launch { run() }
    }

    /** The network changed: a waiting retry tries now. */
    fun nudge() {
        if (pending) nudges.trySend(Unit)
    }

    /** The caller stopped or dropped the kit: no more tries. A try in progress ends by its own checks. */
    fun cancel() {
        synchronized(this) { wanted = false }
        nudges.trySend(Unit)
    }

    private suspend fun run() {
        var step = 0
        var tries = 0
        while (true) {
            val nudged = withTimeoutOrNull(stepsMs[step]) { nudges.receive() } != null
            val seen = synchronized(this) {
                if (!wanted) {
                    job = null
                    return
                }
                epoch
            }
            step = if (nudged) 0 else minOf(step + 1, stepsMs.lastIndex)
            tries++
            val done = try {
                attempt(tries)
            } catch (e: CancellationException) {
                synchronized(this) { job = null }
                throw e
            } catch (e: Exception) {
                false
            }
            if (done) synchronized(this) {
                if (epoch == seen) {
                    wanted = false
                    job = null
                    return
                }
                // A newer restart failed while this try ran: retry that one, from the first wait.
                step = 0
            }
        }
    }

    companion object {
        /** 5 s, 10 s, 20 s, 40 s, then every 60 s. Each try can take up to the 15 s connection check. */
        val STEPS_MS = listOf(5_000L, 10_000L, 20_000L, 40_000L, 60_000L)
    }
}

/**
 * True when a start that ended with [status] is tried again: the wallet opened and is fine, and the node did
 * not answer the connection check (wallet2: no connection). A node of another version, a wallet error, or no
 * status (an abandoned start, no wallet) is not tried again.
 */
internal fun retriesFailedStart(status: Wallet.Status?): Boolean =
    status != null && status.status == Wallet.StatusEnum.Status_Ok &&
        status.connectionStatus == Wallet.ConnectionStatus.ConnectionStatus_Disconnected

/**
 * Runs [hook], then [start]: the step before a retry or a session restart (MoneroKit.beforeRetry), then the
 * start. A throw from [hook] goes to [failed], and the start still runs.
 */
internal inline fun <T> runBeforeStart(hook: () -> Unit, failed: (Exception) -> Unit, start: () -> T): T {
    try {
        hook()
    } catch (e: Exception) {
        failed(e)
    }
    return start()
}
