package io.horizontalsystems.monerokit

import android.content.Context
import io.horizontalsystems.monerokit.data.Subaddress
import io.horizontalsystems.monerokit.data.TxData
import io.horizontalsystems.monerokit.model.PendingTransaction
import io.horizontalsystems.monerokit.model.TransactionInfo
import io.horizontalsystems.monerokit.model.Wallet
import io.horizontalsystems.monerokit.model.Wallet.Status
import io.horizontalsystems.monerokit.model.WalletListener
import io.horizontalsystems.monerokit.model.WalletManager
import io.horizontalsystems.monerokit.util.Helper
import io.horizontalsystems.monerokit.util.NetCipherHelper
import io.horizontalsystems.monerokit.util.NodeSockets
import io.horizontalsystems.monerokit.util.directPeer
import io.horizontalsystems.monerokit.util.TlsRoots
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.concurrent.write

/**
 * [requireVerifiedTls]: wallet2 reaches the node over TLS only, with a certificate that chains to [TlsRoots]
 * and names the node's host; a handshake that fails, stalls or is closed never falls back to plain HTTP.
 * False keeps wallet2's autodetect (TLS first, any certificate, plain HTTP when TLS fails).
 */
class WalletService(
    private val context: Context,
    private val configuredProxy: String? = null,
    internal val requireVerifiedTls: Boolean = false
) {

    companion object {
        var running: Boolean = false
        private const val STATUS_UPDATE_INTERVAL = 120_000L // 120s

        // stop(): an RPC in flight past this long is presumed stuck (aborted already, else its connection is cut).
        private const val QUIESCE_GRACE_MS = 750L
        // A store, add or key read: a refresh RPC in flight past this long is presumed stuck and aborted. A
        // getblocks answer over Tor can take seconds; the abort costs a session restart.
        internal const val RESCUE_ABORT_MS = 10_000L
        // What stop() still waits after the cut for store + close before handing them to the background.
        private const val CLOSE_GRACE_MS = 2_000L
        // How often a start checks for an abandon that came before its node contact could see it.
        private const val START_ABORT_POLL_MS = 250L

        // How far past the last known account and subaddress a scan finds a payment. wallet2's own value in
        // this build is 20 subaddresses (Monerujo patch 0002; standard wallet2 and iOS have 200). The app
        // lets a user make up to 190 unused addresses in a row, so a restore from the seed needs 200.
        const val LOOKAHEAD_ACCOUNTS = 5
        const val LOOKAHEAD_SUBADDRESSES = 200
    }

    private var observer: Observer? = null
    private var listener: MyWalletListener? = null

    /**
     * Called when a store, add or key read had to abort the node requests of a refresh RPC that did not end
     * (see [atRest]). That wallet makes no request again: the caller restarts the session (MoneroKit does).
     */
    @Volatile
    var onNodeRequestsAborted: (() -> Unit)? = null

    // The peer wallet2 connects to: the node's ip:port (WalletManager.getDaemonAddress(), resolved at the start
    // when a node that requires verified TLS goes to wallet2 by name: directPeer), or the numeric proxy address
    // when a proxy is set. NodeSockets resolves it, so it is never a node name.
    @Volatile
    private var daemonAddress: String? = null
    // The SOCKS proxy wallet2 is initialised with; empty for a direct connection.
    private var activeProxy: String = ""

    // The wallet a start is contacting the node with (its init and connection check), so an abandon can
    // abort that contact (abortNodeContact).
    private val nodeContact = NodeContact<Wallet> { if (abortRequests(it)) Timber.d("start: node contact aborted") }

    // A broadcast in flight, which a stop waits for instead of aborting it (see CommitGate).
    private val commitGate = CommitGate<Wallet>()

    // Set while quiesceRefresh() winds a pass down; its callbacks would report an interrupted pass as synced.
    @Volatile
    private var quiescing = false

    /*
     * Which lock protects what. close() deletes the native wallet, so no JNI call may reach a Wallet once
     * its close begins. wallet2 changes its subaddress tables with no lock of its own.
     *
     * walletLock, read: a getter's whole JNI sequence on the published wallet (withWallet). Held for short
     *   reads only, never across an RPC, a quiesce or a store, so a getter on Main waits a few ms at most.
     *   Getters read no subaddress table (see knownSubaddressCount): the scan grows it outside any lock.
     * walletLock, write: each change to the subaddress tables (one subaddress add), and once by the close
     *   thread as a barrier: getters that read the wallet before it was unpublished finish first.
     * sessionLock: everything that brings refresh to rest or waits on the node: a store, a subaddress add,
     *   a send, a fee estimate, start() up to the start of refresh, and the close. They run one at a time.
     *   The close waits for the one in progress. One that gets the lock after the close finds no wallet.
     * Order: sessionLock first, then walletLock. A walletLock holder never waits for sessionLock, and a
     * reader never takes the write lock.
     * wallet2's refresh thread (newBlock, refreshed, onRefreshed) takes neither lock: a sessionLock holder
     * in quiesceRefresh() waits for its pass to end. The monitor guards publishing the wallet and
     * storeWallet(). Nothing that holds the monitor waits for either lock.
     */
    private val walletLock = ReentrantReadWriteLock()
    private val sessionLock = ReentrantLock()

    // The wallet whose refresh start() started. Only that wallet is brought to rest for a store or an add.
    @Volatile
    private var refreshingWallet: Wallet? = null

    // Account 0's subaddress count, read where nothing else changes wallet2's subaddress tables: at the
    // open, after an add, after a quiesce, and on the refresh thread itself. Getters use it instead of
    // wallet2's table, which a scan resizes when a payment arrives on a later subaddress.
    @Volatile
    private var knownSubaddressCount = 1

    /** Account 0's subaddress count for getters on the published wallet. */
    internal val subaddressCount: Int
        get() = knownSubaddressCount

    private var daemonHeight: Long = 0
    private var lastDaemonStatusUpdate: Long = 0
    private var connectionStatus: Wallet.ConnectionStatus = Wallet.ConnectionStatus.ConnectionStatus_Disconnected

    @Volatile
    var wallet: Wallet? = null
        private set

    interface Observer {
        fun onRefreshed(wallet: Wallet, fullStatus: Status, full: Boolean): Boolean
        fun onInitialWalletState(balance: Balance, txs: List<TransactionInfo?>?)
    }

    fun setObserver(obs: Observer?) {
        observer = obs
        Timber.d("Observer set: %s", observer)
    }

    fun getDaemonHeight(): Long = daemonHeight
    fun getConnectionStatus(): Wallet.ConnectionStatus = connectionStatus

    /**
     * Runs [block] on the published wallet under the read lock; null when no wallet is open. [block] must
     * be short and must not call into sessionLock (a store, an add, a send).
     */
    internal fun <T> withWallet(block: (Wallet) -> T): T? = walletLock.read {
        wallet?.let(block)
    }

    // Runs [block] on the published wallet under sessionLock; null when no wallet is open.
    private inline fun <T> withSession(block: (Wallet) -> T): T? {
        // No wallet: return now instead of waiting behind a close that holds the lock.
        if (wallet == null) return null
        return sessionLock.withLock {
            val wallet = wallet ?: return null
            block(wallet)
        }
    }

    /**
     * Initialises [wallet] for the node set in WalletManager, checks the connection and starts refresh.
     * [restoreHeight] is where a wallet that has not scanned yet starts its scan (see [initWallet]).
     * Returns null, with the wallet closed, when [cancelled] turns true before refresh starts.
     */
    fun start(
        wallet: Wallet,
        trustNode: Boolean,
        restoreHeight: Long? = null,
        cancelled: () -> Boolean = { false }
    ): Status? {
        Timber.d("start()")

        // Known before the wait for sessionLock: stop() falls back to cutting this peer's connections.
        activeProxy = configuredProxy ?: NetCipherHelper.getProxy()
        // Socket cancellation must target the actual peer, without resolving the node outside Tor.
        daemonAddress = activeProxy.ifEmpty { directPeer(WalletManager.getInstance().daemonAddress) }

        // A store or subaddress add in progress ends before refresh starts; later ones bring it to rest.
        val walletStatus = sessionLock.withLock {
            if (cancelled()) return@withLock null
            synchronized(this) {
                running = true
                this.wallet = wallet

                Timber.d("wallet address %s, restore height: %d", wallet.address, wallet.restoreHeight)

                // An abandon aborts this contact (abortNodeContact): the request in flight fails at once,
                // and wallet2 makes no new connection, so no plain-text retry goes out after a move to Tor.
                // The watcher also catches a [cancelled] that no abandonStart() reports.
                val watcher = abortWhenCancelled(cancelled)
                val status = try {
                    contactNode(nodeContact, wallet, cancelled, { initWallet(wallet, trustNode, restoreHeight) }) {
                        wallet.fullStatus
                    }
                } finally {
                    watcher.interrupt()
                }
                if (status == null) Timber.d("start abandoned: node contact skipped or aborted")
                else Timber.tag("eee").e("+++++ initialized wallet status: $status")

                when {
                    // The connection check can outlast an abandon: refresh never starts for this start.
                    status == null || cancelled() -> null
                    status.isOk -> {
                        listener = MyWalletListener().apply { start() }
                        refreshingWallet = wallet
                        status
                    }
                    else -> status
                }
            }
        }

        // Not under sessionLock: the close that stop() starts needs it.
        if (walletStatus == null || !walletStatus.isOk) stop()
        return walletStatus
    }

    // For observer callbacks, which run on wallet2's refresh thread; other callers use storeWalletSafely().
    @Synchronized
    fun storeWallet() {
        val success = wallet?.let { storeCache(it) }
        Timber.d("Wallet stored: $success")
    }

    /** Stores from outside the refresh thread: holds the refresh thread at rest for the write, then resumes it. */
    fun storeWalletSafely(): Boolean = withSession { wallet -> atRest(wallet) { storeCache(wallet) } } ?: false

    /** Read the transaction key while scans and wallet closing are excluded. */
    fun transactionKey(hash: String): String? = withSession { wallet ->
        atRest(wallet) { wallet.getTxKey(hash) }
    }

    /**
     * Adds the next subaddress of [accountIndex] and stores the wallet. Returns it, or null when no wallet
     * is open. wallet2 inserts into the subaddress map that its refresh scan reads, with no lock, so refresh
     * is brought to rest for the add. Can wait QUIESCE_GRACE_MS and a store: keep it off the main thread.
     */
    fun addSubaddress(accountIndex: Int, label: String): Subaddress? = withSession { wallet ->
        atRest(wallet) {
            walletLock.write { addNext(wallet, accountIndex, label) }?.also { storeCache(wallet) }
        }
    }

    /**
     * Adds subaddresses to [accountIndex] until it has [count] of them (indices 0 until count). Stops between
     * two adds when [cancelled] returns true. Stores nothing: it runs before the first scan, when a store
     * must not happen (see [storeCache]), so each start adds them again until the first store after a scan.
     * Returns how many it added, or null when no wallet is open.
     */
    fun ensureSubaddresses(accountIndex: Int, count: Int, cancelled: () -> Boolean): Int? = withSession { wallet ->
        atRest(wallet) {
            var added = 0
            while (!cancelled()) {
                // One add per write hold, so getters get in between the adds.
                val more = walletLock.write {
                    wallet.getNumSubaddresses(accountIndex) < count && addNext(wallet, accountIndex, "") != null
                }
                if (!more) break
                added++
            }
            added
        }
    }

    // Caller holds the write lock.
    private fun addNext(wallet: Wallet, accountIndex: Int, label: String): Subaddress? {
        // wallet2 throws for an account that does not exist, and a C++ exception through JNI aborts.
        if (accountIndex < 0 || accountIndex >= wallet.numAccounts) return null
        val before = wallet.getNumSubaddresses(accountIndex)
        wallet.addSubaddress(accountIndex, label)
        val count = wallet.getNumSubaddresses(accountIndex)
        if (accountIndex == 0) knownSubaddressCount = count
        if (count <= before) {
            Timber.w("addSubaddress: account %d still has %d subaddress(es)", accountIndex, count)
            return null
        }
        val index = count - 1
        return Subaddress(accountIndex, index, wallet.getSubaddress(accountIndex, index), label)
    }

    /**
     * Writes the wallet cache, except before the wallet's first scan. wallet2 opens a cache at height 1 as
     * a brand new wallet and scans it from the chain tip, so a restored wallet would never see its history.
     * Before that scan the cache holds nothing to keep: the keys file has the restore height.
     */
    private fun storeCache(wallet: Wallet): Boolean {
        val height = wallet.blockChainHeight
        if (height <= 1) {
            Timber.d("Wallet store skipped at height %d", height)
            return false
        }
        return wallet.store().also { stored ->
            if (!stored) Timber.w("Wallet store failed: %s", wallet.status.errorString)
        }
    }

    /**
     * Runs [block] with the refresh thread at rest, then resumes it. A wallet whose refresh start() has not
     * started has nothing to bring to rest. Caller holds sessionLock.
     */
    private inline fun <T> atRest(wallet: Wallet, block: () -> T): T {
        if (refreshingWallet !== wallet) return block()
        // No socket cut: a cut inside the TLS handshake makes wallet2 retry in plain text, and it stays plain
        // (bug 3). An RPC that does not end is aborted instead, and the session restarts.
        val aborted = AtomicBoolean(false)
        val rescue = abortRequestsAfter(wallet, RESCUE_ABORT_MS, aborted)
        try {
            try {
                quiesceRefresh(wallet)
            } finally {
                rescue.interrupt()
                rescue.join()
            }
            // The scan may have added subaddresses; at rest, nothing else changes the table.
            knownSubaddressCount = wallet.getNumSubaddresses(0)
            return block()
        } finally {
            quiescing = false
            // Unpublished meanwhile: the wallet is closing, and a resumed pass would make the close wait for
            // its RPC. The close brings it to rest anyway.
            if (this.wallet === wallet) {
                if (aborted.get()) {
                    // Every request of this wallet fails now: no resume. A new session connects again.
                    onNodeRequestsAborted?.invoke()
                } else {
                    wallet.setOffline(false)
                    wallet.startRefresh()
                }
            }
        }
    }

    /**
     * Aborts the node contact of a start in progress (its init and connection check), for an abandoned
     * start. That wallet then never starts refresh: the start closes it. Takes no lock that a start
     * holds, so it returns at once. Returns false when no start is contacting the node.
     */
    fun abortNodeContact(): Boolean = nodeContact.abort()

    /**
     * Aborts [wallet]'s node requests for good (wallet2::shutdown()): the one in flight fails at once,
     * also in its TLS handshake, and no later one connects. A socket cut instead can land in that
     * handshake, and wallet2's TLS autodetect then retries in plain text on a new socket: after a move
     * to Tor, a direct connection. Only for a wallet that is closed next, while it is still open.
     * Returns false when the native call failed.
     */
    private fun abortRequests(wallet: Wallet): Boolean = try {
        wallet.abortDaemonRequests()
        true
    } catch (e: Throwable) {
        Timber.w(e, "abortDaemonRequests failed")
        false
    }

    /**
     * Returns once the wallet is closed, or after at most QUIESCE_GRACE_MS + CLOSE_GRACE_MS: a close still
     * running then finishes in the background, and [WalletClosings] holds back a reopen of the same wallet
     * until it is done. The caller (a wallet switch, a node change) is never held for a stuck RPC. A
     * broadcast in flight is neither aborted nor cut: the close waits for it (see [CommitGate]).
     */
    fun stop() {
        Timber.d("stop() listener: $listener")
        setObserver(null)
        // Unpublish first: getters and late wallet2 callbacks see null instead of a wallet being closed.
        val closing = synchronized(this) {
            val current = this.wallet
            this.wallet = null
            listener = null
            current
        }
        if (closing != null) {
            val name = closing.name
            val daemon = daemonAddress
            // A broadcast in flight is never aborted or cut: the node may already have the transaction, and
            // a failed commit would invite a second send. No commit begins on this wallet from here on.
            val committing = commitGate.close(closing)
            // Only a single-transaction commit: wallet2 sends a split transfer one by one, and offline mode
            // would fail the ones after the first.
            val holdsNewConnections = if (committing == 1L) refuseNewConnections(closing) else null
            // First, before the close waits on the node and before the caller moves on (Use Tor on opens
            // the next wallet on Tor's route): the request in flight fails now, and nothing of this wallet
            // connects again. The close thread has not started, so the native wallet is still open.
            val aborted = committing == 0L && abortRequests(closing)
            if (committing > 0) Timber.d("stop: %s waits for its broadcast to return", name)
            else if (aborted) Timber.d("stop: %s node requests aborted", name)
            val closed = WalletClosings.begin(name)
            thread(name = "wallet-close") {
                try {
                    // A store, add, send or fee estimate in progress ends first.
                    sessionLock.withLock {
                        // Barrier: getters that read the wallet before it was unpublished are done with it.
                        walletLock.write {}
                        try {
                            // The broadcast has returned: now nothing of this wallet reaches the node again.
                            holdsNewConnections?.join()
                            val abortedNow = aborted || committing > 0 && abortRequests(closing)
                            if (committing > 0 && abortedNow) Timber.d("stop: %s broadcast returned, node requests aborted", name)
                            // Aborted: no request waits on the node, so the close needs no rescue cut.
                            closeWallet(closing, daemon.takeUnless { abortedNow })
                        } finally {
                            quiescing = false
                            if (refreshingWallet === closing) refreshingWallet = null
                        }
                    }
                } finally {
                    commitGate.closed(closing)
                    WalletClosings.end(name, closed)
                }
            }
            if (!closed.await(QUIESCE_GRACE_MS, TimeUnit.MILLISECONDS)) {
                if (committing > 0) {
                    // The close waits for the commit, at most wallet2's RPC timeout. A reopen of this wallet
                    // waits for the close (WalletClosings).
                    Timber.w("stop: %s busy after %d ms, a broadcast is in flight, nothing aborted or cut", name, QUIESCE_GRACE_MS)
                } else if (aborted) {
                    // Nothing waits on the node any more: a store or the end of a refresh pass. A cut
                    // would only hit other connects of this process (built-in Tor's relays).
                    Timber.w("stop: %s busy after %d ms, requests aborted, nothing cut", name, QUIESCE_GRACE_MS)
                } else {
                    // An RPC in flight holds wallet2's daemon mutex, so quiesceRefresh() waits for the node
                    // to answer: on a dead connection that is wallet2's 3.5 min timeout.
                    val cut = daemon?.let { cutNodeConnections(it) } ?: 0
                    Timber.w("stop: %s busy after %d ms, cut %d node connection(s)", name, QUIESCE_GRACE_MS, cut)
                }
                if (!closed.await(CLOSE_GRACE_MS, TimeUnit.MILLISECONDS)) {
                    Timber.w("stop: %s still closing, finishing in the background", name)
                }
            }
        }
        running = false
    }

    /**
     * Offline mode for [closing] while its broadcast is in flight: wallet2 makes no new connection (its HTTP
     * client stops connecting at once), and the connection the broadcast uses finishes it (wallet2 waits for
     * the request on its daemon mutex, then disconnects). On a thread, as that wait can last the request.
     */
    private fun refuseNewConnections(closing: Wallet): Thread = thread(name = "wallet-close-offline") {
        try {
            closing.setOffline(true)
        } catch (e: Throwable) {
            Timber.w(e, "stop: offline mode failed")
        }
    }

    private fun closeWallet(closing: Wallet, daemon: String?) {
        try {
            // Not under the monitor: a callback already inside onRefreshed() may still need it for
            // storeWallet(), and quiesceRefresh() waits for that callback's pass to end.
            // stop() cuts the node connection once, but the close can start later: after a store, an add or
            // a send that resumed refresh just before the unpublish, whose new pass has an RPC in flight.
            val rescue = daemon?.let { cutConnectionAfter(it, QUIESCE_GRACE_MS) }
            try {
                quiesceRefresh(closing)
            } finally {
                rescue?.interrupt()
            }
            Timber.d("Storing wallet before close")
            try {
                storeCache(closing)
            } catch (e: Exception) {
                Timber.w(e, "Failed to store wallet before close")
            }
            closing.setListener(null)
            Timber.d("Closing wallet")
            closing.close()
            Timber.d("Wallet closed")
        } catch (e: Throwable) {
            Timber.e(e, "Closing wallet failed")
        }
    }

    // Aborts the start's node contact once [cancelled] turns true (checked every START_ABORT_POLL_MS),
    // until interrupted. The abort is sticky, so once is enough.
    private fun abortWhenCancelled(cancelled: () -> Boolean): Thread = thread(name = "wallet-start-abort") {
        try {
            while (true) {
                Thread.sleep(START_ABORT_POLL_MS)
                // No contact yet: contactNode() aborts it itself when it begins after the abandon.
                if (cancelled() && abortNodeContact()) return@thread
            }
        } catch (_: InterruptedException) {
        }
    }

    /**
     * After [delayMs], aborts [wallet]'s node requests (sticky) and sets [aborted]; until interrupted. Only
     * when the abort call fails, it cuts the node connections instead.
     */
    private fun abortRequestsAfter(wallet: Wallet, delayMs: Long, aborted: AtomicBoolean): Thread = thread(name = "wallet-rescue") {
        try {
            Thread.sleep(delayMs)
        } catch (_: InterruptedException) {
            return@thread
        }
        if (abortRequests(wallet)) {
            aborted.set(true)
            Timber.w("refresh busy after %d ms, node requests aborted: the session restarts", delayMs)
        } else {
            val cut = daemonAddress?.let { cutNodeConnections(it) } ?: 0
            Timber.w("refresh busy after %d ms, the abort failed, cut %d node connection(s)", delayMs, cut)
        }
    }

    private fun cutConnectionAfter(daemon: String, delayMs: Long): Thread = thread(name = "wallet-rescue") {
        try {
            Thread.sleep(delayMs)
        } catch (_: InterruptedException) {
            return@thread
        }
        val cut = cutNodeConnections(daemon)
        Timber.w("refresh busy after %d ms, cut %d node connection(s)", delayMs, cut)
    }

    /**
     * Brings wallet2's refresh thread to rest so the cache can be written. pauseRefresh() alone only keeps
     * new passes from starting: a pass already running keeps appending to the block hash chain, and a
     * store() racing it serializes that deque mid-reallocation (SIGSEGV in wallet2::store on wallet switch).
     * Offline mode fails the running pass's next RPC, interruptRefresh() ends its block loop, and refresh()
     * returns only after that pass has exited, since both take WalletImpl's refresh mutex. Offline, our own
     * refresh() pass skips the network and returns at once.
     */
    private fun quiesceRefresh(wallet: Wallet) {
        val startedAt = System.currentTimeMillis()
        quiescing = true
        wallet.pauseRefresh()
        // wallet2's refresh() re-arms its stop flag when a pass begins, so one interrupt can be lost.
        val done = AtomicBoolean(false)
        val interrupter = thread(name = "wallet-quiesce") {
            while (!done.get()) {
                wallet.interruptRefresh()
                Thread.sleep(50)
            }
        }
        try {
            // waits out an RPC in flight (wallet2's daemon RPC mutex), then drops the connection
            wallet.setOffline(true)
            wallet.refresh()
        } finally {
            done.set(true)
            interrupter.join()
        }
        Timber.d("refresh at rest after %d ms", System.currentTimeMillis() - startedAt)
    }

    /**
     * Opens the wallet file [walletName] and publishes it. [walletPassword] is the `.keys` password. A
     * file that opens only with [legacyPassword] (older builds used the empty password) is re-keyed to
     * [walletPassword] here, before anything else uses the wallet. A failed re-key puts the files back
     * as they were: the wallet opens with [legacyPassword] again, and the next open tries again. Returns
     * null when the file is missing or opens with neither password; nothing is deleted then.
     */
    fun openWallet(walletName: String, walletPassword: String, legacyPassword: String? = null): Wallet? {
        val path = Helper.getWalletFile(context, walletName).absolutePath
        val walletMgr = WalletManager.getInstance()
        Timber.d("WalletManager network=%s", walletMgr.networkType.name)

        val legacy = legacyPassword?.takeIf { it != walletPassword }
        // A re-key that a crash stopped left a copy of the files: settle it before wallet2 opens them.
        WalletFileRekey.recoverInterrupted(walletMgr, path, walletPassword, legacy)

        return if (walletMgr.walletExists(path)) {
            Timber.d("open wallet %s", path)
            var opened = WalletFilePassword.open(walletMgr, path, walletPassword, legacy)
            if (opened != null && opened.withLegacyPassword && legacy != null &&
                !WalletFilePassword.migrate(walletMgr, opened.wallet, path, walletPassword, legacy)
            ) {
                // The failed change may leave an error status on the wallet object: open the file again.
                walletMgr.close(opened.wallet)
                // A copy that the failed change could not put back: settle it before the wallet is in use.
                WalletFileRekey.recoverInterrupted(walletMgr, path, walletPassword, legacy)
                opened = WalletFilePassword.open(walletMgr, path, walletPassword, legacy)
            }
            val wallet = opened?.wallet
            if (wallet == null) {
                null
            } else {
                setLookahead(wallet)
                try {
                    wallet.refreshHistory()
                    observer?.onInitialWalletState(Balance(wallet.balance, wallet.unlockedBalance), wallet.history.all)
                } catch (err: Throwable) {
                    Timber.e(err, "error in openWallet onInitialWalletState")
                    Unit
                }
                knownSubaddressCount = wallet.getNumSubaddresses(0)
                synchronized(this) { this.wallet = wallet }
                wallet
            }
        } else {
            Timber.d("service.openWallet wallet path does not exists %s", path)
            null
        }
    }

    /**
     * Sets the kit's subaddress lookahead on a wallet that just opened: a new one, a restored one or an
     * existing file. wallet2 reads its own value (20) from the `.keys` file at each open, and nothing writes
     * that file after this call, so it runs at every open. wallet2 adds the missing keys to its scan table
     * at once (about 900 on a first open; a stored cache already has them). Nothing scans yet: refresh
     * starts in [start]. A wallet that scanned past a far payment before needs Reset Sync Data to show it.
     */
    private fun setLookahead(wallet: Wallet) {
        try {
            wallet.setSubaddressLookahead(LOOKAHEAD_ACCOUNTS, LOOKAHEAD_SUBADDRESSES)
        } catch (e: Throwable) {
            // The wallet still opens, with wallet2's own lookahead.
            Timber.e(e, "Could not set the subaddress lookahead")
        }
    }

    private fun initWallet(wallet: Wallet, trustNode: Boolean, restoreHeight: Long?) {
        Timber.d(
            "Using daemon %s%s, %s", WalletManager.getInstance().daemonAddress,
            activeProxy.takeIf { it.isNotEmpty() }?.let { " via $it" } ?: "",
            if (requireVerifiedTls) "verified TLS required" else "TLS autodetect"
        )
        // No roots, no connection: without them wallet2 would check against a CA store Android's OpenSSL lacks.
        if (requireVerifiedTls) check(TlsRoots.ensure(context)) { "The TLS roots are not available" }
        check(wallet.init(0, activeProxy, requireVerifiedTls)) { "Wallet connection initialization failed" }
        // A cache stored before its first scan (height 1) opens as a brand new wallet, and init() then moves
        // the scan start to the chain tip: the wallet would never see its history. Put the start back.
        if (restoreHeight != null) {
            val height = wallet.blockChainHeight
            if (height <= 1) {
                val from = restoreHeight.coerceAtLeast(0)
                val initFrom = wallet.restoreHeight
                if (initFrom != from) Timber.w("wallet at height %d: scan from %d, not %d", height, from, initFrom)
                wallet.setRestoreHeight(from)
            }
        }
        wallet.setTrustedDaemon(trustNode)
    }

    private fun updateDaemonState(wallet: Wallet, height: Long) {
        val now = System.currentTimeMillis()
        if (height > 0) {
            daemonHeight = height
            connectionStatus = Wallet.ConnectionStatus.ConnectionStatus_Connected
            lastDaemonStatusUpdate = now
        } else if (now - lastDaemonStatusUpdate > STATUS_UPDATE_INTERVAL) {
            lastDaemonStatusUpdate = now
            daemonHeight = wallet.daemonBlockChainHeight
            connectionStatus = if (daemonHeight > 0)
                Wallet.ConnectionStatus.ConnectionStatus_Connected
            else Wallet.ConnectionStatus.ConnectionStatus_Disconnected
        }
    }

    /** Wallet listener handling blockchain updates. Runs on wallet2's refresh thread: it takes neither lock. */
    private inner class MyWalletListener : WalletListener {
        var updated = true
        private var lastBlockTime = 0L
        private var lastTxCount = 0

        fun start() {
            Timber.d("WalletListener.start()")
            val wallet = wallet ?: throw IllegalStateException("No wallet!")
            wallet.setListener(this)
            wallet.startRefresh()
        }

        override fun moneySpent(txId: String, amount: Long) = Timber.d("moneySpent() $amount @ $txId")
        override fun moneyReceived(txId: String, amount: Long) = Timber.d("moneyReceived() $amount @ $txId")
        override fun unconfirmedMoneyReceived(txId: String, amount: Long) = Timber.d("unconfirmedMoneyReceived() $amount @ $txId")

        override fun newBlock(height: Long) {
            // Each new block changes the height, the confirmations and maybe the unlocked balance, but brings
            // no money event: without this, a synced wallet's refreshed() published nothing and they froze.
            // Set even while quiescing, so the next pass publishes a block that an interrupted one added.
            updated = true
            if (quiescing) return
            val wallet = wallet ?: run {
                Timber.w("newBlock() wallet is NULL")
                return
            }
            // Synced: refreshed() at the end of this pass publishes the block, with its history refreshed.
            if (wallet.isSynchronized) return

            // don't flood with an update for every block ...
            if (lastBlockTime < System.currentTimeMillis() - 2000) {
                lastBlockTime = System.currentTimeMillis()
                // On the thread that grows the subaddress table, so the read cannot race it.
                knownSubaddressCount = wallet.getNumSubaddresses(0)
                Timber.d("newBlock() @ %d with observer %s", height, observer)
                if (observer != null) {
                    var fullRefresh = false
                    updateDaemonState(wallet, 0)
                    // we want to see our transactions as they come in
                    wallet.refreshHistory()
                    val txCount = wallet.getHistory().getCount()
                    if (txCount > lastTxCount) {
                        // update the transaction list only if we have more than before
                        lastTxCount = txCount
                        fullRefresh = true
                    }
                    observer?.onRefreshed(wallet, Status(), fullRefresh)
                }
            }
        }

        override fun updated() {
            Timber.d("updated()")
            updated = true
        }

        override fun refreshed() {
            Timber.d("refreshed() updated= %b", updated)
            if (quiescing) return
            val wallet = wallet ?: run {
                Timber.w("refreshed() wallet is NULL")
                return
            }
            knownSubaddressCount = wallet.getNumSubaddresses(0)

            val walletFullStatus = wallet.fullStatus
            if (!walletFullStatus.isOk) {
                observer?.onRefreshed(wallet, walletFullStatus, false)
                return
            }

            wallet.setSynchronized() // TODO sometimes called even if sync is not complete
            if (updated) {
                updateDaemonState(wallet, wallet.blockChainHeight)
                Timber.d("refreshed() publishes height %d", daemonHeight)
                wallet.refreshHistory()
                // Read once: stop() on another thread sets the observer to null between a test and a call.
                val current = observer
                if (current != null) {
                    updated = !current.onRefreshed(wallet, walletFullStatus, true)
                }
            }
        }
    }

    /**
     * Fee of [txData] at the node's current rates. Throws when no wallet is open, before start() has
     * initialised it for the node, and when the node does not answer.
     */
    fun estimateFee(txData: TxData): Long = withSession { wallet ->
        // Before init wallet2 has no node for its fork rules and fee rate.
        check(refreshingWallet === wallet) { "Wallet is not connected" }
        wallet.estimateTransactionFee(txData)
    } ?: throw IllegalStateException("Wallet is NULL")

    /**
     * Creates and commits one transaction, both on the same wallet. [beforeCommit] gets the signed
     * transaction before its broadcast; when it throws, nothing is broadcast.
     */
    fun send(txData: TxData, notes: String?, beforeCommit: ((SignedTransaction) -> Unit)? = null): SignedTransaction {
        if (wallet == null) throw IllegalStateException("Create Transaction failed: Wallet is NULL")
        return sessionLock.withLock {
            createTransaction(txData)
            sendTransaction(notes, beforeCommit)
        }
    }

    /**
     * Builds and signs a transfer without broadcasting it, so a review shows what it really costs: wallet2's
     * fee estimate counts one input, and a transfer pays for each input it spends. [sendPrepared] broadcasts
     * this same transaction (one build, one fetch of ring members from the node). A new prepare, a send or
     * the wallet's close drops it.
     */
    fun prepare(txData: TxData): SignedTransaction = sessionLock.withLock {
        createTransaction(txData)
        val pending = wallet?.pendingTransaction ?: throw IllegalStateException("Create Transaction failed: Wallet is NULL")
        signedOf(pending)
    }

    /** The transaction [prepare] built for [prepared] still waits to go out. */
    fun isPrepared(prepared: SignedTransaction): Boolean = withSession { wallet ->
        wallet.pendingTransaction?.takeIf { it.status === PendingTransaction.Status.Status_Ok }?.getTxIds() == prepared.txids
    } == true

    /**
     * Broadcasts the transaction [prepare] built for [prepared]. Throws [PreparedTransactionLostException]
     * (nothing is broadcast) when it is gone: the wallet closed, or another build replaced it. [beforeCommit]
     * as for [send].
     */
    fun sendPrepared(prepared: SignedTransaction, notes: String?, beforeCommit: ((SignedTransaction) -> Unit)? = null): SignedTransaction {
        if (wallet == null) throw IllegalStateException("Send Transaction failed: Wallet is NULL")
        return sessionLock.withLock {
            if (!isPrepared(prepared)) throw PreparedTransactionLostException()
            sendTransaction(notes, beforeCommit)
        }
    }

    private fun signedOf(pending: PendingTransaction): SignedTransaction =
        SignedTransaction(txids = pending.getTxIds().ifEmpty { listOf(pending.getFirstTxId()) }, amount = pending.amount, fee = pending.fee)

    fun createTransaction(txData: TxData) {
        // No wallet: fail now instead of waiting behind a close that holds the lock.
        if (wallet == null) throw IllegalStateException("Create Transaction failed: Wallet is NULL")
        sessionLock.withLock {
            val wallet = wallet ?: run {
                throw IllegalStateException("Create Transaction failed: Wallet is NULL")
            }
            // Before init there is no node, and wallet2 would start refresh for a wallet start() has not set up.
            check(refreshingWallet === wallet) { "Wallet is not connected" }
            Timber.d("CREATE TX for wallet: %s", wallet.name)

            wallet.disposePendingTransaction()
            // MoneroKit checks first; this holds for any other caller.
            SendChecks.check(txData.amount, txData.destination, sweepAll = txData.amount == Wallet.SWEEP_ALL)
            txData.createPocketChange(wallet)

            val pendingTransaction = wallet.createTransaction(txData)
            val status = pendingTransaction.status
            if (status !== PendingTransaction.Status.Status_Ok) {
                Timber.e("Create Transaction failed: %s", pendingTransaction.getErrorString())
                throw IllegalStateException("Create Transaction failed: ${pendingTransaction.getErrorString()}")
            }
        }
    }

    /**
     * Commits the pending transaction. [beforeCommit] gets it signed, with its txids, before the
     * broadcast (a caller saves them first); when it throws, the transaction is dropped unsent.
     * Throws [TransactionRejectedException] when the node refused it.
     */
    fun sendTransaction(notes: String?, beforeCommit: ((SignedTransaction) -> Unit)? = null): SignedTransaction {
        if (wallet == null) throw IllegalStateException("Send Transaction failed: Wallet is NULL")
        return sessionLock.withLock {
            val wallet = wallet ?: run {
                throw IllegalStateException("Send Transaction failed: Wallet is NULL")
            }

            Timber.d("SEND TX for wallet: %s", wallet.name)

            val pendingTransaction = wallet.pendingTransaction
            requireNotNull(pendingTransaction) { "PendingTransaction is null" }
            if (pendingTransaction.status !== PendingTransaction.Status.Status_Ok) {
                Timber.e("PendingTransaction is %s", pendingTransaction.status)

                wallet.disposePendingTransaction()
                throw IllegalStateException("Send Transaction failed: ${pendingTransaction.getErrorString()}")
            }
            val txId = pendingTransaction.getFirstTxId()
            val signed = signedOf(pendingTransaction)
            if (beforeCommit != null) {
                try {
                    beforeCommit(signed)
                } catch (e: Exception) {
                    wallet.disposePendingTransaction()
                    throw e
                }
            }
            val txCount = pendingTransaction.txCount
            // A stop that came first: the wallet is closing, so nothing goes out.
            if (!commitGate.begin(wallet, txCount)) {
                Timber.w("SEND TX for wallet: %s refused, the wallet is closing", wallet.name)
                wallet.disposePendingTransaction()
                throw TransactionNotSentException()
            }
            BroadcastsInFlight.begin()
            val success = try {
                pendingTransaction.commit("", true)
            } finally {
                commitGate.end(wallet)
                BroadcastsInFlight.end()
            }

            if (success) {
                // It went out: nothing after this may report the send as failed.
                try {
                    wallet.disposePendingTransaction()
                    if (!notes.isNullOrEmpty()) {
                        wallet.setUserNote(txId, notes)
                    }

                    // commit() restarts refresh, so a pass may already be running
                    val rc = storeWalletSafely()
                    Timber.d("wallet stored: %s with rc=%b", wallet.name, rc)
                } catch (e: Exception) {
                    Timber.w(e, "send: after the broadcast of %s", txId)
                }
                listener?.updated = true
                signed
            } else {
                val error = pendingTransaction.getErrorString()
                val left = pendingTransaction.txCount
                wallet.disposePendingTransaction()
                throw failedCommit(error, txCount, left) {
                    val rc = storeWalletSafely()
                    Timber.d("wallet stored after a partial commit: %s with rc=%b", wallet.name, rc)
                }
            }
        }
    }
}

/**
 * Runs [init], then [contactNode] (the connection check), unless [cancelled] turned true during [init]: the
 * check of an abandoned start would dial the node it was given, which after a switch to Tor is a direct
 * connection. Returns null when it skips the check.
 */
internal fun <T : Any> initThenContactNode(cancelled: () -> Boolean, init: () -> Unit, contactNode: () -> T): T? {
    init()
    if (cancelled()) return null
    return contactNode()
}

/**
 * The wallet a start is contacting the node with, so an abandon on another thread can abort that contact.
 * [abort] runs at most once per contact. A contact that was aborted reports it at [end], and the start
 * then gives up: an aborted wallet never reaches the node again, so it must not start refresh.
 */
internal class NodeContact<W : Any>(private val abort: (W) -> Unit) {
    private var wallet: W? = null
    private var aborted = false

    @Synchronized
    fun begin(wallet: W) {
        this.wallet = wallet
        aborted = false
    }

    /** Aborts the contact in progress. Returns false when there is none. */
    @Synchronized
    fun abort(): Boolean {
        val wallet = wallet ?: return false
        if (!aborted) {
            aborted = true
            abort(wallet)
        }
        return true
    }

    /** Ends the contact. Returns true when it was aborted. */
    @Synchronized
    fun end(): Boolean {
        wallet = null
        return aborted
    }
}

/**
 * [initThenContactNode] for [wallet] as a [contact] that an abandon can abort. Returns null when the start
 * was abandoned: [cancelled] turned true, or the contact was aborted. An error after an abort is the
 * abort's doing, not the node's: it gives null too.
 */
internal fun <W : Any, T : Any> contactNode(
    contact: NodeContact<W>,
    wallet: W,
    cancelled: () -> Boolean,
    init: () -> Unit,
    check: () -> T
): T? {
    contact.begin(wallet)
    var aborted = false
    val outcome = try {
        // An abandon that came before begin() found no contact to abort: it sees this one now.
        if (cancelled()) contact.abort()
        runCatching { initThenContactNode(cancelled, init, check) }
    } finally {
        aborted = contact.end()
    }
    val error = outcome.exceptionOrNull()
    if (error != null && (error !is Exception || !aborted)) throw error
    return if (aborted) null else outcome.getOrNull()
}

/**
 * The broadcasts (wallet2 commits) in flight in this process, in every wallet. A cut of the node connection
 * during a commit can hide a send the node took, so the app's built-in Tor keeps its network on until they
 * end when Tor is turned off (iOS SendsInFlight).
 */
object BroadcastsInFlight {
    private val inFlight = MutableStateFlow(0)
    val count: StateFlow<Int> = inFlight.asStateFlow()

    // A broadcast does not begin while [whenNoneInFlight] runs its block.
    private val lock = Any()

    internal fun begin() = synchronized(lock) { inFlight.update { it + 1 } }
    internal fun end() = inFlight.update { (it - 1).coerceAtLeast(0) }

    /** Runs [block] only while no broadcast is in flight, and none begins until it returns. Null when skipped. */
    internal fun <T> whenNoneInFlight(block: () -> T): T? = synchronized(lock) {
        if (inFlight.value > 0) null else block()
    }
}

/**
 * The fallback cut of the node connections, for a close or a refresh that a dead connection holds
 * (NodeSockets.abort). The cut is process-wide by host and port, so it would also hit a broadcast of
 * another wallet: its commit could then fail after the node took it (the send shows as unknown), and a
 * split send could go out in part. While any broadcast is in flight nothing is cut, as the app's connection
 * recovery does (ConnectStall); the stuck request ends at wallet2's RPC timeout. Returns the number of cuts.
 */
internal fun cutNodeConnections(daemon: String, cut: (String) -> Int = { NodeSockets.abort(it, connecting = true) }): Int =
    BroadcastsInFlight.whenNoneInFlight { cut(daemon) } ?: run {
        Timber.w("node connections not cut: a broadcast is in flight")
        0
    }

/**
 * Keeps a stop from aborting or cutting a broadcast in flight. An abort or a cut during wallet2's commit can
 * land after the node took the transaction: commit() then says "no connection to daemon" for a transaction
 * that went out, and a retry pays twice. A send calls [begin] right before the commit and [end] after it;
 * stop() calls [close]. A stop that finds a commit in flight waits for it, and a commit that would begin on
 * a closing wallet is refused (nothing goes out). Wallets are compared by identity.
 */
internal class CommitGate<W : Any> {
    private var committing: W? = null
    private var committingTxCount = 0L
    private val closing = ArrayList<W>()

    /** A send is about to commit [txCount] transaction(s) of [wallet]. False when [wallet] is closing: do not commit. */
    @Synchronized
    fun begin(wallet: W, txCount: Long): Boolean {
        if (closing.any { it === wallet }) return false
        committing = wallet
        committingTxCount = txCount
        return true
    }

    /** The commit that [begin] let through has returned. */
    @Synchronized
    fun end(wallet: W) {
        if (committing === wallet) {
            committing = null
            committingTxCount = 0
        }
    }

    /**
     * [wallet] is closing: no commit begins on it from now on. Returns how many transactions its commit in
     * flight broadcasts, 0 when none is in flight.
     */
    @Synchronized
    fun close(wallet: W): Long {
        if (closing.none { it === wallet }) closing += wallet
        return if (committing === wallet) committingTxCount.coerceAtLeast(1) else 0
    }

    /** [wallet] is closed: forget it. */
    @Synchronized
    fun closed(wallet: W) {
        closing.removeAll { it === wallet }
    }
}
