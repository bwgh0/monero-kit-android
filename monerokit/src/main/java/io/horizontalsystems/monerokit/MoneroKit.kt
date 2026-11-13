package io.horizontalsystems.monerokit

import android.content.Context
import io.horizontalsystems.monerokit.KitManager.KitState
import io.horizontalsystems.monerokit.MoneroKit.Companion.MONERO_LEGACY_MNEMONIC_COUNT
import io.horizontalsystems.monerokit.data.NodeInfo
import io.horizontalsystems.monerokit.data.Subaddress
import io.horizontalsystems.monerokit.data.TxData
import io.horizontalsystems.monerokit.data.UserNotes
import io.horizontalsystems.monerokit.model.NetworkType
import io.horizontalsystems.monerokit.model.PendingTransaction
import io.horizontalsystems.monerokit.model.TransactionInfo
import io.horizontalsystems.monerokit.model.Wallet
import io.horizontalsystems.monerokit.model.Wallet.ConnectionStatus.ConnectionStatus_Connected
import io.horizontalsystems.monerokit.model.WalletManager
import io.horizontalsystems.monerokit.util.Helper
import io.horizontalsystems.monerokit.util.NetCipherHelper
import io.horizontalsystems.monerokit.util.RestoreHeight
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.Date
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean


object KitManager {

    enum class KitState {
        Running, Waiting, Obsolete
    }

    private var runningKitId: String? = null
    private var waitingKitId: String? = null

    @Synchronized
    fun checkAndGetInitialState(kitId: String) =
        if (runningKitId != null && runningKitId != kitId) {
            waitingKitId = kitId
            KitState.Waiting
        } else {
            runningKitId = kitId
            KitState.Running
        }

    @Synchronized
    fun checkAndGetState(kitId: String) =
        if (runningKitId != null && runningKitId != kitId) {
            if (waitingKitId != null && waitingKitId == kitId) {
                KitState.Waiting
            } else {
                KitState.Obsolete
            }
        } else {
            runningKitId = kitId
            KitState.Running
        }

    @Synchronized
    fun removeRunning(kitId: String) {
        if (runningKitId == kitId) {
            runningKitId = waitingKitId
            waitingKitId = null
        } else if (waitingKitId == kitId) {
            // stopped before it ever ran: never promote it into the running slot
            waitingKitId = null
        }
    }
}

class MoneroKit(
    private val context: Context,
    private val seed: Seed,
    private val restoreHeight: Long,
    private val walletId: String,
    /**
     * The `.keys` password of this wallet's file: a secret of at least 32 characters that the caller
     * keeps outside the wallet files. A file an older build left (empty password) is re-keyed to it.
     */
    private val walletPassword: String,
    private val walletService: WalletService,
    private val node: String,
    private val trustNode: Boolean,
    private val proxyAddress: String? = null
) : WalletService.Observer {

    init {
        require(walletPassword.length >= WalletFilePassword.MIN_LENGTH) { "The wallet file password is too short" }
    }

    private val kitId = UUID.randomUUID().toString()
    private val accountIndex = 0
    private val startStopMutex = Mutex()
    @Volatile
    private var started = false

    // Set by abandonStart(). A start in progress gives up, and a start that has not begun yet gives up as
    // soon as it begins. Cleared when a start ends without starting, and when stop() is done.
    @Volatile
    private var stopRequested = false

    // Set by release(): the caller has dropped this instance, so it never starts again.
    @Volatile
    private var released = false

    /**
     * False when this kit's connection route is out of date (Use Tor turned on after the kit was made): a
     * start then gives up as for [abandonStart], before it opens the wallet, before setDaemon, and while it
     * contacts the node (polled every 250 ms with the abandon). Read on the start's thread: keep it cheap.
     */
    @Volatile
    var startAllowed: () -> Boolean = { true }

    /**
     * Runs before each try again of a start that failed at its node check, and before a session restart
     * opens the wallet again; never before a first start. The wallet is closed then, so it cuts no wallet
     * connection. On the start's thread, under the start lock: keep it short. A throw is logged and the start
     * goes on. The app closes built-in Tor's onion circuits to the node here (a stuck one gets every retry).
     */
    @Volatile
    var beforeRetry: () -> Unit = {}

    // Session restarts (recycleConnection, an aborted rescue), one at a time.
    private val restarts = RestartRequests()
    private val restartScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // A start or session restart that failed at its node check is tried again with backoff, until a start
    // works, a try fails for another reason, or a stop.
    private val restartRetry = RestartRetry(restartScope) { tries -> retryStart(tries) }

    // The last start failed at its node check (retriesFailedStart): only that failure is tried again.
    @Volatile
    private var startFailedAtNode = false

    // An abandoned start, or one on a stale route: it gives up, keeps syncState at Connecting and reports
    // no error (an error would start a node failover).
    private fun abandoned(): Boolean = stopRequested || !runCatching { startAllowed() }.getOrDefault(false)
    private var savingState = AtomicBoolean(false)
    private var synced = false
    private var lastStoreHeight: Long = 0

    /**
     * How many subaddresses account 0 must have before refresh starts: a value of N means indices 0 until
     * N. start() creates the missing ones right after it opens the wallet file, while nothing scans yet, so
     * a cache rebuilt from the seed gets back the subaddresses the user made. Set it before start().
     */
    @Volatile
    var requiredSubaddressCount: Int = 0

    /**
     * The wallet's primary address as the caller knows it from an earlier open of its wallet file, else null.
     * A start rebuilds a wallet whose keys file a power cut left empty only when the stored seed gives this
     * address ([EmptyKeysHeal]). Null: no rebuild. Set it before start().
     */
    @Volatile
    var knownPrimaryAddress: String? = null

    // A BIP39 seed takes a PBKDF2 run to convert. getInstance() already converts it, so this is at most once.
    private val electrumSeed: Seed.Electrum? by lazy {
        if (seed is Seed.WatchOnly) null else seed.toElectrum()
    }

    private val seedPrimary: String by lazy {
        if (seed is Seed.WatchOnly) seed.address else seedAddress(accountIndex, 0)
    }

    private val _syncStateFlow = MutableStateFlow<SyncState>(SyncState.NotSynced(SyncError.NotStarted))
    val syncStateFlow = _syncStateFlow.asStateFlow()

    private val _balanceFlow = MutableStateFlow(Balance(0, 0))
    val balanceFlow = _balanceFlow.asStateFlow()

    private val _lastBlockUpdatedFlow = MutableSharedFlow<Unit>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val lastBlockUpdatedFlow = _lastBlockUpdatedFlow.asSharedFlow()

    private val _allTransactionsFlow = MutableStateFlow<List<TransactionInfo>>(emptyList())
    val allTransactionsFlow: StateFlow<List<TransactionInfo>> = _allTransactionsFlow

    private var nodeInfo: NodeInfo? = null

    /**
     * The newest subaddress (index 1 or above) that has received nothing, else the primary address. Before
     * the wallet file is open: the primary address derived from the seed. Never creates a subaddress.
     */
    val receiveAddress: String
        get() = walletService.withWallet { wallet -> unusedOrPrimaryAddress(wallet) } ?: seedPrimaryAddress()

    val balance: Balance
        get() = _balanceFlow.value

    /**
     * Bytes wallet2 has read from the node since the open wallet opened; null when no wallet is open. It
     * grows while an answer streams in, also while syncState shows no progress: on a wallet's first
     * refresh wallet2 pulls again up to 1023 blocks it already has, and those report no new block.
     * Each open starts again from 0.
     */
    val bytesReceived: Long?
        get() = walletService.withWallet { it.bytesReceived }

    /** False after a start that failed, was abandoned, or has not run yet. */
    val isStarted: Boolean
        get() = started

    /** True while an open wallet2 wallet is published: from the file open in start() until stop() begins its close. */
    val isWalletOpen: Boolean
        get() = walletService.wallet != null

    /** Last primary read from this kit's wallet file, even if node failure closed it afterward. */
    @Volatile
    var checkedWalletFilePrimaryAddress: String? = null
        private set

    val lastBlockHeight: Long?
        get() = if (walletService.getConnectionStatus() == ConnectionStatus_Connected)
            walletService.getDaemonHeight()
        else
            null

    suspend fun start() {
        startStopMutex.withLock {
            if (started || released) return

            _syncStateFlow.update {
                SyncState.Connecting(true)
            }

            try {
                // Abandoned before it began: open nothing and contact no node. syncState stays Connecting.
                if (abandoned()) return

                var kitState = KitManager.checkAndGetInitialState(kitId)

                while (kitState == KitState.Waiting && !abandoned()) {
                    delay(1000)
                    kitState = KitManager.checkAndGetState(kitId)
                }

                if (kitState == KitState.Running && !abandoned()) {
                    _syncStateFlow.update {
                        SyncState.Connecting(false)
                    }
                    started = startInternal()
                    // The node did not answer the check (a slow first onion circuit): the wallet is closed, and
                    // before this nothing tried again for a node the user picked. Same node and route, as iOS,
                    // whose wallet2 keeps trying.
                    if (!started && startFailedAtNode && !abandoned() && !released) {
                        Timber.w("kit(%s): start failed at the node check, it is tried again", walletId)
                        restartRetry.schedule()
                    }
                }
            } finally {
                // The abandon is used up by this start, so a later start of this kit runs.
                if (!started) stopRequested = false
            }
        }
    }

    suspend fun stop() {
        restartRetry.cancel()
        abandonStart()
        startStopMutex.withLock {
            try {
                if (!started) {
                    KitManager.removeRunning(kitId)
                    return
                }

                stopInternal()
                KitManager.removeRunning(kitId)

                started = false
            } finally {
                stopRequested = false
            }
        }
    }

    /**
     * The caller drops this instance and stops it next: no start() runs on it again. A start that queued
     * behind that stop (an app resume that picked up this kit just before its release) would otherwise
     * reopen the wallet once the stop is done and keep KitManager's running slot, and the next kit would
     * wait for that slot for good.
     */
    fun release() {
        released = true
        restartRetry.cancel()
        abandonStart()
    }

    /**
     * The caller has moved on (another wallet tapped, the node changed, Use Tor turned on) and this kit
     * will be stopped: make its start give up now. A start holds the mutex through wallet2's first
     * contact with the node, a connection check that waits up to 20 s on a node that never answers, so
     * that contact is aborted (wallet2::shutdown()): it fails at once and makes no new connection, so
     * no plain-text retry goes out on the old route. The start then closes that wallet. A start that has
     * not begun yet gives up as soon as it begins, before it opens the wallet.
     */
    fun abandonStart() {
        if (started) return
        stopRequested = true
        if (startStopMutex.isLocked) walletService.abortNodeContact()
    }

    private suspend fun startInternal(): Boolean {
        checkedWalletFilePrimaryAddress = null
        startFailedAtNode = false
        try {
            // A close of this same wallet may still be finishing in the background (WalletService.stop()).
            // A stop() arriving meanwhile must not queue behind that wait: the start gives way to it.
            if (!WalletClosings.awaitSuspending(walletId, REOPEN_WAIT_MS) { abandoned() }) {
                if (!abandoned()) {
                    _syncStateFlow.update { SyncState.NotSynced(SyncError.StartError("Wallet is still closing")) }
                }
                return false
            }

            createWalletIfNotExists()

            walletService.setObserver(this@MoneroKit)
            walletService.onNodeRequestsAborted = { restartSession("a refresh request did not end") }
            val wallet = walletService.openWallet(walletId, walletPassword, WalletFilePassword.LEGACY)
            if (wallet == null) {
                _syncStateFlow.update { SyncState.NotSynced(SyncError.InvalidNode("Invalid wallet")) }
                return false
            }

            // Read local identity before any network operation can fail and close the file.
            checkedWalletFilePrimaryAddress = walletService.withWallet { it.getSubaddress(0, 0) }

            val selectedNode = if (nodeInfo != null) {
                nodeInfo
            } else {
                // Behind a proxy the node name stays unresolved: the proxy resolves it, never the device.
                // A caller that passes a proxy setting decides alone; NetCipher applies only without one.
                // A node that requires verified TLS also keeps its name: wallet2 checks the certificate
                // against the host name it was given, and a resolved address never matches it.
                val remoteDns = proxyAddress?.isNotEmpty() ?: NetCipherHelper.isTor()
                NodeInfo.fromString(node, remoteDns || walletService.requireVerifiedTls)
            }

            if (selectedNode == null) {
                _syncStateFlow.update { SyncState.NotSynced(SyncError.InvalidNode("Invalid node")) }
                walletService.stop()
                return false
            }

            ensureRequiredSubaddresses()

            if (abandoned()) {
                walletService.stop()
                return false
            }

            nodeInfo = selectedNode
            WalletManager.getInstance().setDaemon(selectedNode)

            // An abandon during setDaemon() had no connection to cut: the service learns the node in start().
            if (abandoned()) {
                walletService.stop()
                return false
            }

            val status = walletService.start(wallet, trustNode, restoreHeight) { abandoned() }

            if (status == null || !status.isOk) {
                // an abandoned start failed because its connection was cut, not because of the node
                if (!abandoned()) {
                    startFailedAtNode = retriesFailedStart(status)
                    _syncStateFlow.update { SyncState.NotSynced(SyncError.StartError(status?.toString() ?: "Wallet is NULL")) }
                }
                return false
            }
            return true
        } catch (ex: Exception) {
            if (!abandoned()) {
                _syncStateFlow.update { SyncState.NotSynced(SyncError.StartError(ex.message ?: ex.javaClass.simpleName)) }
            }
            // A wallet left open keeps its keys file locked: the next open of it would fail as "Invalid
            // wallet", which the app treats as a damaged cache and rebuilds from the seed.
            walletService.stop()
            return false
        }
    }

    /**
     * Creates the subaddresses [requiredSubaddressCount] asks for. Runs after the wallet file opens and
     * before refresh starts, so nothing scans while wallet2 adds them. Gives way to a stop between adds.
     */
    private fun ensureRequiredSubaddresses() {
        val required = requiredSubaddressCount
        // wallet2 always has index 0
        if (required <= 1) return
        try {
            val added = walletService.ensureSubaddresses(accountIndex, required) { stopRequested } ?: return
            if (added > 0) Timber.i("kit.start(%s): created %d subaddress(es) to reach %d", walletId, added, required)
        } catch (e: Exception) {
            // Not fatal: refresh still finds payments to them within wallet2's lookahead.
            Timber.w(e, "kit.start(%s): could not create the required subaddresses", walletId)
        }
    }

    private fun stopInternal() {
        // service.stop() stores the cache once the refresh thread is at rest
        try {
            walletService.stop()
        } catch (err: Throwable) {
            Timber.e(err, "kit.stop($walletId) error in service.stop()")
        }
    }

    // Must not take savingState: onRefreshed() spins on it from inside the refresh pass that
    // storeWalletSafely() waits out, so holding it here would deadlock.
    fun saveState() {
        walletService.storeWalletSafely()
    }

    /**
     * Starts the wallet session again so the next RPC dials a fresh connection. Call after a network change
     * or a long stay in the background: a request stuck on a dead connection otherwise stalls sync for up
     * to wallet2's 3.5 min RPC timeout. Returns at once; requests close together make one restart.
     * No socket is cut: a cut inside the TLS handshake makes wallet2 retry in plain text for good.
     */
    fun recycleConnection() {
        if (started) restartSession("connection recycle")
        // A failed restart waits for its next try: the network changed, so try now.
        else restartRetry.nudge()
    }

    /**
     * The node rejects the wallet's login (wallet2 reports that as no connection, the same as a node that
     * does not answer): a start that failed at its node check is not tried again. The next start or session
     * restart that fails at the node check tries again.
     */
    fun cancelStartRetry() {
        restartRetry.cancel()
    }

    /**
     * A clean restart of the wallet session: WalletService.stop() (the requests in flight are aborted, a
     * broadcast in flight is waited for, the cache is stored, the wallet closes), then the same start path
     * as start(). The new wallet2 object connects with TLS autodetect again. syncState keeps its value, and
     * the kit keeps its running slot. Runs after RESTART_SETTLE_MS, so a burst of network changes makes one.
     */
    private fun restartSession(reason: String) {
        Timber.d("kit(%s): session restart requested (%s)", walletId, reason)
        if (!restarts.request()) return
        restartScope.launch {
            while (true) {
                delay(RESTART_SETTLE_MS)
                if (!restarts.next()) break
                try {
                    restartOnce()
                } catch (e: Exception) {
                    Timber.w(e, "kit(%s): session restart failed", walletId)
                }
            }
        }
    }

    private suspend fun restartOnce() {
        startStopMutex.withLock {
            // Stopped, released or abandoned meanwhile: that caller owns the next start.
            if (!started || released || stopRequested) return
            Timber.d("kit(%s): restarting the wallet session", walletId)
            started = false
            try {
                stopInternal()
                if (abandoned()) {
                    // The wallet is closed and does not open again here (a stop, or a route change, follows).
                    _syncStateFlow.update { SyncState.Connecting(false) }
                    return
                }
                started = startAgain()
                Timber.d("kit(%s): session restarted: %b", walletId, started)
                // The wallet is closed now. Before restarts, wallet2 kept retrying the node by itself.
                if (!started && startFailedAtNode && !abandoned() && !released) {
                    Timber.w("kit(%s): session restart failed, it is tried again", walletId)
                    restartRetry.schedule()
                }
            } finally {
                if (!started) stopRequested = false
            }
        }
    }

    /**
     * One retry of a start or session restart that failed at its node check ([RestartRetry]): the same start
     * path as start(). True when no further try is needed: the wallet started, the try failed for a reason
     * other than the node check (a wallet or file error is not tried again), or the kit was started,
     * stopped, released or abandoned meanwhile (that caller owns the next start).
     */
    private suspend fun retryStart(tries: Int): Boolean = startStopMutex.withLock {
        if (started || released) return@withLock true
        // An abandon (the caller moved on, a stop follows) is used up here, as a start would use it.
        if (stopRequested) {
            stopRequested = false
            return@withLock true
        }
        Timber.d("kit(%s): session restart, try %d", walletId, tries + 1)
        try {
            started = startAgain()
            Timber.d("kit(%s): session restarted: %b", walletId, started)
            started || !startFailedAtNode || abandoned() || released
        } finally {
            if (!started) stopRequested = false
        }
    }

    // A start of a retry or a session restart: [beforeRetry] first.
    private suspend fun startAgain(): Boolean = runBeforeStart(
        hook = beforeRetry,
        failed = { Timber.w(it, "kit(%s): the step before the retry failed", walletId) },
    ) { startInternal() }

    /**
     * [priority]: wallet2's fee priority. Default lets wallet2 pick (Low while the pool is quiet).
     * [beforeCommit] gets the signed transaction and its txids before the broadcast, so a caller can
     * save them first; when it throws, nothing is broadcast. Returns the transaction that went out.
     * Throws [TransactionRejectedException] when the node refused it, and [TransactionNotSentException]
     * when the wallet was closing before the broadcast (nothing went out either way). Throws
     * [BroadcastOutcomeUnknownException] when the transaction may have gone out. A stop never aborts a
     * broadcast in flight: it waits for it.
     */
    fun send(
        amount: Long,
        address: String,
        memo: String?,
        sweepAll: Boolean = false,
        priority: PendingTransaction.Priority = PendingTransaction.Priority.Priority_Medium,
        beforeCommit: ((SignedTransaction) -> Unit)? = null
    ): SignedTransaction {
        SendChecks.check(amount, address, sweepAll)
        val txData = buildTxData(amount, address, memo, sweepAll, priority)

        return walletService.send(txData, memo, beforeCommit)
    }

    /**
     * Builds and signs a transfer as [send] would, without broadcasting it: the returned fee is what the
     * transfer pays (wallet2's [estimateFee] counts one input). [sendPrepared] broadcasts this same
     * transaction. A new prepare, a send or the wallet's close drops it. Throws when the build fails.
     */
    fun prepareSend(
        amount: Long,
        address: String,
        memo: String?,
        sweepAll: Boolean = false,
        priority: PendingTransaction.Priority = PendingTransaction.Priority.Priority_Medium
    ): SignedTransaction {
        SendChecks.check(amount, address, sweepAll)
        return walletService.prepare(buildTxData(amount, address, memo, sweepAll, priority))
    }

    /** The transaction [prepareSend] built for [prepared] still waits to go out. */
    fun isPrepared(prepared: SignedTransaction): Boolean = walletService.isPrepared(prepared)

    /**
     * Broadcasts the transaction [prepareSend] built for [prepared], as [send] does. Throws
     * [PreparedTransactionLostException] (nothing went out) when it is gone.
     */
    fun sendPrepared(
        prepared: SignedTransaction,
        memo: String?,
        beforeCommit: ((SignedTransaction) -> Unit)? = null
    ): SignedTransaction = walletService.sendPrepared(prepared, memo, beforeCommit)

    /** The fee of a transfer (or a sweep) at [priority]; estimate it at the priority it will be sent with. */
    fun estimateFee(
        amount: Long,
        address: String,
        memo: String?,
        sweepAll: Boolean = false,
        priority: PendingTransaction.Priority = PendingTransaction.Priority.Priority_Medium
    ): Long {
        SendChecks.checkDestination(address)
        val txData = buildTxData(amount, address, memo, sweepAll, priority)

        return walletService.estimateFee(txData)
    }

    /**
     * Account 0's subaddresses, with list position equal to addressIndex, and what each one received.
     * Before the wallet file is open: the primary address derived from the seed, index 0 only.
     */
    fun getSubaddresses(): List<Subaddress> =
        walletService.withWallet { wallet -> subaddressesOf(wallet) }
            ?: listOf(Subaddress(accountIndex, 0, seedPrimaryAddress(), ""))

    // Indices 0 until numSubaddresses: the ones wallet2 has created. Reads no wallet2 table a scan changes:
    // the count comes from WalletService, the addresses from the keys, and labels are "" (the kit writes no
    // other label).
    private fun subaddressesOf(wallet: Wallet): List<Subaddress> {
        val received = receivedPerIndex(wallet)
        val count = walletService.subaddressCount
        return List(count) { index ->
            Subaddress(accountIndex, index, wallet.getSubaddress(accountIndex, index), "").apply {
                received[index]?.let {
                    amount = it.amount
                    txsCount = it.txsCount
                }
            }
        }
    }

    private fun unusedOrPrimaryAddress(wallet: Wallet): String {
        val received = receivedPerIndex(wallet)
        val count = walletService.subaddressCount
        val unused = (count - 1 downTo 1).firstOrNull { received[it] == null } ?: 0
        return wallet.getSubaddress(accountIndex, unused)
    }

    private class Received(var amount: Long = 0, var txsCount: Long = 0)

    // Incoming totals per address index, from one pass over the history (the history holds account 0 only).
    private fun receivedPerIndex(wallet: Wallet): Map<Int, Received> {
        val totals = HashMap<Int, Received>()
        for (info in wallet.history.all) {
            if (info == null || info.direction != TransactionInfo.Direction.Direction_In) continue
            val total = totals.getOrPut(info.addressIndex) { Received() }
            total.amount += info.amount
            total.txsCount++
        }
        return totals
    }

    /** Local transaction key, if this wallet originally sent the transaction. Call off Main. */
    fun transactionKey(hash: String): String? = walletService.transactionKey(hash)

    /**
     * Creates the next subaddress of account 0 and stores the wallet. Refresh is brought to rest for the
     * add, since wallet2's scan reads the table it changes. Returns the new subaddress (addressIndex is
     * numSubaddresses - 1 after the add), or null when no wallet is open. Blocks: call it off Main.
     */
    fun addSubaddress(label: String = ""): Subaddress? = walletService.addSubaddress(accountIndex, label)

    /** The address of a new subaddress, see [addSubaddress]. */
    fun createSubaddress(): String? = addSubaddress()?.address

    /**
     * One subaddress. From the open wallet, else derived from the seed. A WatchOnly seed has only its
     * primary address (account 0, index 0) before the wallet opens: other indices are null then.
     */
    fun getSubaddress(accountIndex: Int, subaddressIndex: Int): Subaddress? {
        if (accountIndex < 0 || subaddressIndex < 0) return null
        walletService.withWallet { wallet ->
            Subaddress(accountIndex, subaddressIndex, wallet.getSubaddress(accountIndex, subaddressIndex), "")
        }?.let { return it }
        return when {
            seed !is Seed.WatchOnly ->
                Subaddress(accountIndex, subaddressIndex, seedAddress(accountIndex, subaddressIndex), "")
            accountIndex == 0 && subaddressIndex == 0 -> Subaddress(0, 0, seed.address, "")
            else -> null
        }
    }

    /**
     * The primary address derived from the seed with the static derivation (WatchOnly: the address it was
     * made from). Depends on the seed alone, so it is the same before and after the wallet opens.
     */
    fun seedPrimaryAddress(): String = seedPrimary

    /** wallet2's primary address (account 0, index 0) of the open wallet, or null when none is open. */
    fun openWalletPrimaryAddress(): String? = walletService.withWallet { wallet -> wallet.getSubaddress(0, 0) }

    private fun seedAddress(accountIndex: Int, addressIndex: Int): String {
        val electrum = electrumSeed ?: throw IllegalStateException("A WatchOnly seed has no mnemonic")
        return WalletManager.getAddress(electrum.mnemonic.joinToString(" "), electrum.passphrase, accountIndex, addressIndex)
    }

    fun getKeys(): Keys? = walletService.withWallet { wallet ->
        Keys(
            privateSpendKey = wallet.secretSpendKey,
            publicSpendKey = wallet.publicSpendKey,
            privateViewKey = wallet.secretViewKey,
            publicViewKey = wallet.publicViewKey
        )
    }

    private fun buildTxData(
        amount: Long,
        destination: String,
        memo: String?,
        sweepAll: Boolean = false,
        priority: PendingTransaction.Priority = PendingTransaction.Priority.Priority_Medium
    ) = TxData().apply {
        this.amount = if (sweepAll) Wallet.SWEEP_ALL else amount
        this.destination = destination
        mixin = MIXIN
        this.priority = priority
        if (!memo.isNullOrEmpty()) {
            userNotes = UserNotes(memo)
        }
    }

    private suspend fun createWalletIfNotExists() = withContext(Dispatchers.IO) {
        // check if the wallet we want to create already exists
        val walletFolder: File = Helper.getWalletRoot(context)
        if (!walletFolder.isDirectory) {
            Timber.e("Wallet dir " + walletFolder.absolutePath + "is not a directory")
            return@withContext
        }
        val cacheFile = File(walletFolder, walletId)
        val keysFile = File(walletFolder, "$walletId.keys")
        val addressFile = File(walletFolder, "$walletId.address.txt")

        setAsideEmptyKeysFile(walletFolder, cacheFile, keysFile)

        // The backup of a re-key that did not finish is the wallet: openWallet puts it back.
        if (cacheFile.exists() || keysFile.exists() || addressFile.exists() || WalletFileRekey.hasBackup(cacheFile.absolutePath)) {
            Timber.e("Some wallet files already exist for %s", cacheFile.absolutePath)
            return@withContext
        }

        val newWalletFile = File(walletFolder, walletId)
        // An unknown height is -1, which JNI hands wallet2 as 2^64 - 1: a wallet that never scans a block.
        // 0 scans from the start.
        val creationHeight = restoreHeight.coerceAtLeast(0)
        val success = when (seed) {
            is Seed.Bip39,
            is Seed.Electrum -> {
                val electrum = checkNotNull(electrumSeed)
                val offset = electrum.passphrase
                val mnemonic = electrum.mnemonic.joinToString(" ")
                val newWallet = WalletManager.getInstance().recoveryWallet(newWalletFile, walletPassword, mnemonic, offset, creationHeight)
                val success = checkAndCloseWallet(newWallet)

                val walletFile = File(walletFolder, walletId)
                walletFile.delete()

                success
            }

            is Seed.WatchOnly -> {
                val newWallet = WalletManager.getInstance().createWalletWithKeys(
                    /* aFile = */ newWalletFile,
                    /* password = */ walletPassword,
                    /* language = */ "",
                    /* restoreHeight = */ creationHeight,
                    /* addressString = */ seed.address,
                    /* viewKeyString = */ seed.viewPrivateKey,
                    /* spendKeyString = */ ""
                )

                checkAndCloseWallet(newWallet)
            }
        }

        if (success) {
            // wallet2 writes the files with no fsync: a power cut soon after can leave an empty keys file.
            WalletFileRekey.syncNewWallet(newWalletFile.absolutePath)
            Timber.i("Created wallet in %s", newWalletFile.absolutePath)
            return@withContext
        } else {
            Timber.e("Could not create wallet in %s", newWalletFile.absolutePath)
            return@withContext
        }
    }

    /**
     * A keys file that a power cut left with 0 bytes never opens. When [EmptyKeysHeal.mayRebuild] holds, the
     * wallet's files go aside (nothing is deleted) and the create below makes the wallet again from the
     * stored seed. Else the files stay as they are.
     */
    private fun setAsideEmptyKeysFile(walletFolder: File, cacheFile: File, keysFile: File) {
        val rebuild = EmptyKeysHeal.mayRebuild(
            keys = keysFile,
            hasRekeyBackup = WalletFileRekey.hasBackup(cacheFile.absolutePath),
            holdsSeed = holdsSeed(),
            knownPrimary = knownPrimaryAddress,
            seedPrimary = { seedPrimary }
        )
        if (!rebuild) return
        val moved = EmptyKeysHeal.setAside(walletFolder, walletId)
        Timber.w("Empty wallet file after a power cut: files set aside %s, the wallet is made again", moved)
    }

    /** The kit has the seed words, or for a watch-only wallet its address and view key. */
    private fun holdsSeed(): Boolean = when (val held = seed) {
        is Seed.WatchOnly -> held.address.isNotBlank() && held.viewPrivateKey.isNotBlank()
        is Seed.Electrum -> held.mnemonic.all { it.isNotBlank() }
        is Seed.Bip39 -> held.mnemonic.all { it.isNotBlank() }
    }

    // Observer ====================================

    private var firstBlock: Long = 0

    override fun onRefreshed(wallet: Wallet, fullStatus: Wallet.Status, full: Boolean): Boolean {
        Timber.d("onRefreshed() status=%s full=%b", fullStatus, full)

        if (!fullStatus.isOk) {
            _syncStateFlow.update {
                SyncState.NotSynced(IllegalStateException(fullStatus.toString()))
            }
            return false
        }

        val historyAll: List<TransactionInfo?>? = wallet.history.all

        if (historyAll != null) {
            _allTransactionsFlow.update {
                historyAll.mapNotNull { it }
            }
        }

        if (wallet.isSynchronized) {
            while (savingState.getAndSet(true)) {
                Thread.sleep(1000)
            }
            walletService.storeWallet()
            savingState.set(false)
            synced = true
        }

        if (!wallet.isSynchronized) {
            val daemonHeight: Long = walletService.getDaemonHeight()
            val walletHeight = wallet.getBlockChainHeight()

            // Periodically store wallet state during sync (every 2000 blocks)
            if (walletHeight - lastStoreHeight >= 2000) {
                if (!savingState.getAndSet(true)) {
                    walletService.storeWallet()
                    savingState.set(false)
                    lastStoreHeight = walletHeight
                }
            }
            if (firstBlock == 0L) {
                firstBlock = walletHeight
            }
            val (progress, remainingBlocks) = SyncProgress.of(daemonHeight, walletHeight, firstBlock, restoreHeight)

            Timber.i(
                "firstBlock: %d, restoreHeight: %d, daemonHeight: %d, walletHeight: %d, remainingBlocks: %d",
                firstBlock,
                restoreHeight,
                daemonHeight,
                walletHeight,
                remainingBlocks
            )

            _syncStateFlow.update {
                SyncState.Syncing(progress, remainingBlocks)
            }
        } else {
            _syncStateFlow.update {
                SyncState.Synced
            }
        }

        _lastBlockUpdatedFlow.tryEmit(Unit)

        // The callback's own wallet: service.stop() clears walletService.wallet while a pass may
        // still be reporting, which would publish a zero balance for this wallet.
        _balanceFlow.update {
            Balance(wallet.balance, wallet.unlockedBalance)
        }

        return true
    }

    override fun onInitialWalletState(balance: Balance, txs: List<TransactionInfo?>?) {
        _balanceFlow.update {
            balance
        }

        txs?.let {
            _allTransactionsFlow.update {
                txs.mapNotNull { it }
            }
        }
    }

    private fun checkAndCloseWallet(aWallet: Wallet): Boolean {
        val walletStatus = aWallet.status
        if (!walletStatus.isOk) {
            Timber.tag("eee").e(walletStatus.errorString)
            throw IllegalStateException("Wallet recovery error: ${walletStatus.errorString}")
        }
        aWallet.close()
        return walletStatus.isOk
    }

    fun statusInfo(): Map<String, Any> {
        val statusInfo = LinkedHashMap<String, Any>()

        val (walletStatus, walletHeight) = walletService.withWallet { it.status to it.blockChainHeight } ?: (null to 0L)

        statusInfo["Node"] = nodeInfo?.name?.let { "$it (${if (trustNode) "trusted" else "untrusted"})" } ?: "NULL"
        statusInfo["Wallet Status"] = walletStatus ?: "NULL"
        statusInfo["Sync State"] = _syncStateFlow.value.description
        statusInfo["Last Block Height"] = lastBlockHeight ?: 0L
        statusInfo["Wallet Height"] = walletHeight
        statusInfo["Daemon Height"] = walletService.getDaemonHeight()
        statusInfo["Connection Status"] = walletService.getConnectionStatus()
        statusInfo["Kit started"] = started
        statusInfo["Service running"] = WalletService.running

        return statusInfo
    }

    sealed class SyncError : Error() {
        object NotStarted : SyncError() {
            override val message = "Not Started"
        }

        data class InvalidNode(override val message: String) : SyncError()
        data class StartError(override val message: String) : SyncError()
    }

    companion object {
        const val MIXIN: Int = 0
        const val MONERO_LEGACY_MNEMONIC_COUNT = 25

        // wallet2's 3.5 min RPC timeout bounds a close left in the background, plus store/close headroom
        private const val REOPEN_WAIT_MS = 240_000L

        // A session restart waits this long for more requests (a burst of network changes).
        private const val RESTART_SETTLE_MS = 1_000L

        fun getInstance(
            context: Context,
            seed: Seed.Bip39,
            restoreDateOrHeight: String,
            walletId: String,
            walletPassword: String,
            node: String,
            trustNode: Boolean,
            proxyAddress: String? = null,
            requireVerifiedTls: Boolean = false
        ): MoneroKit {
            return getInstance(context, seed.toElectrum(), restoreDateOrHeight, walletId, walletPassword, node, trustNode, proxyAddress, requireVerifiedTls)
        }

        fun getInstance(
            context: Context,
            seed: Seed,
            restoreDateOrHeight: String,
            walletId: String,
            walletPassword: String,
            node: String,
            trustNode: Boolean,
            proxyAddress: String? = null,
            /**
             * The node must answer over TLS with a certificate that verifies (no plain-HTTP fallback), as iOS
             * does for the Monero One nodes. False: wallet2's TLS autodetect.
             */
            requireVerifiedTls: Boolean = false
        ): MoneroKit {
            // The kit uses the Electrum form only: a BIP39 seed is converted (PBKDF2) once, here.
            val kitSeed = if (seed is Seed.Bip39) seed.toElectrum() else seed
            val walletService = WalletService(context, proxyAddress, requireVerifiedTls)
            val restoreHeight = getHeight(restoreDateOrHeight)

            NetCipherHelper.createInstance(context)

            return MoneroKit(context, kitSeed, restoreHeight, walletId, walletPassword, walletService, node, trustNode, proxyAddress)
        }

        /** The `.keys` file of the wallet [walletId] (it holds the private spend key). */
        fun keysFile(context: Context, walletId: String): File = File(Helper.getWalletRoot(context), "$walletId.keys")

        /**
         * True when the `.keys` file of [walletId] opens with the password of older builds (the empty
         * password): a file that start() re-keys to the caller's password. Reads the file; call off Main.
         * False for a file that can be read but does not parse (a keys file that a power cut left with 0
         * bytes). Throws when the file cannot be read: that says nothing about its password.
         */
        fun opensWithLegacyPassword(context: Context, walletId: String): Boolean {
            val keys = keysFile(context, walletId)
            if (!keys.isFile) return false
            return try {
                WalletManager.getInstance().verifyWalletPassword(keys.absolutePath, WalletFilePassword.LEGACY, true)
            } catch (e: RuntimeException) {
                // wallet2 throws on a file that it cannot read or parse.
                if (!WalletFileRekey.canRead(keys.absolutePath)) throw e
                false
            }
        }

        /**
         * Throws unless [address] has no burn key ([BurnAddressException], see [MoneroAddress]) and wallet2
         * accepts it on the wallet's network. wallet2 0.18.5.x also refuses burn keys; the kit does not rely
         * on that.
         */
        fun validateAddress(address: String) {
            SendChecks.checkDestination(address)
            if (!Wallet.isAddressValid(address)) {
                throw IllegalArgumentException("Invalid address")
            }
        }

        /** True when [address] has a burn key (see [MoneroAddress]). Pure: no wallet2. */
        fun isBurnAddress(address: String): Boolean = MoneroAddress.isBurnAddress(address)

        fun validatePrivateViewKey(privateViewKey: String, address: String) {
            val error = Wallet.isPrivateViewKeyValid(privateViewKey, address)
            check(error == null) { error }
        }

        fun validatePrivateSpendKey(privateSpendKey: String, address: String) {
            val error = Wallet.isPrivateSpendKeyValid(privateSpendKey, address)
            check(error == null) { error }
        }

        fun getKeys(seed: Seed): Keys {
            val electrumSeed = seed.toElectrum()
            val mnemonic = electrumSeed.mnemonic.joinToString(" ")
            val passphrase = electrumSeed.passphrase

            val privateSpendKey = WalletManager.getPrivateSpendKey(mnemonic, passphrase)
            val publicSpendKey = WalletManager.getPublicSpendKey(mnemonic, passphrase)
            val privateViewKey = WalletManager.getPrivateViewKey(mnemonic, passphrase)
            val publicViewKey = WalletManager.getPublicViewKey(mnemonic, passphrase)

            return Keys(privateSpendKey, publicSpendKey, privateViewKey, publicViewKey)
        }

        fun getAddress(seed: Seed, accountIndex: Int, addressIndex: Int): String {
            val electrumSeed = seed.toElectrum()
            val mnemonic = electrumSeed.mnemonic.joinToString(" ")
            val passphrase = electrumSeed.passphrase

            return WalletManager.getAddress(mnemonic, passphrase, accountIndex, addressIndex)
        }

        fun restoreHeightForNewWallet(): Long {
            return RestoreHeight.getInstance().getHeightForNewWallet(Date())
        }

        private fun getHeight(input: String): Long {
            val trimmed = input.trim()
            if (trimmed.isEmpty()) return -1

            val walletManager = WalletManager.getInstance()
            val restoreHeight = RestoreHeight.getInstance()

            var height = -1L

            if (walletManager.networkType == NetworkType.NetworkType_Mainnet) {
                // Try parsing as date (yyyy-MM-dd)
                height = runCatching {
                    RestoreHeight.dayFormat("yyyy-MM-dd").parse(trimmed)?.let { restoreHeight.getHeight(it) }
                }.getOrNull() ?: -1

                // Try parsing as date (yyyyMMdd) if previous failed
                if (height < 0 && trimmed.length == 8) {
                    height = runCatching {
                        RestoreHeight.dayFormat("yyyyMMdd").parse(trimmed)?.let { restoreHeight.getHeight(it) }
                    }.getOrNull() ?: -1
                }
            }

            // If still invalid, try numeric height
            if (height < 0) {
                height = trimmed.toLongOrNull() ?: -1
            }

            Timber.d("Using Restore Height = %d", height)
            return height
        }

        fun deleteWallet(context: Context, walletId: String): Boolean {
            // A close still in progress would write the cache back after the delete.
            if (!WalletClosings.await(walletId, REOPEN_WAIT_MS)) {
                Timber.w("deleteWallet: %s is still closing", walletId)
            }
            val walletFile: File = Helper.getWalletFile(context, walletId)

            return deleteWallet(walletFile)
        }

        private fun deleteWallet(walletFile: File): Boolean {
            Timber.d("deleteWallet %s", walletFile.absolutePath)
            val dir = walletFile.getParentFile()
            val name = walletFile.getName()
            var success = true
            val cacheFile = File(dir, name)
            if (cacheFile.exists()) {
                success = cacheFile.delete()
            }
            success = File(dir, "$name.keys").delete() && success
            val addressFile = File(dir, "$name.address.txt")
            if (addressFile.exists()) {
                success = addressFile.delete() && success
            }
            // The copies of a re-key that did not finish hold the keys under the legacy password.
            success = WalletFileRekey.removeBackup(walletFile.absolutePath) && success
            // The files that a start set aside when the keys file was empty.
            for (aside in EmptyKeysHeal.asideFolders(dir, name)) {
                success = aside.deleteRecursively() && success
            }
            Timber.d("deleteWallet is %s", success)
            return success
        }

    }
}

fun ByteArray?.toRawHexString(): String {
    return this?.joinToString(separator = "") {
        it.toInt().and(0xff).toString(16).padStart(2, '0')
    } ?: ""
}

fun ByteArray?.toHexString(): String {
    val rawHex = this?.toRawHexString() ?: return ""
    return "0x$rawHex"
}

data class Balance(
    val all: Long,
    val unlocked: Long
)

data class Keys(
    val privateSpendKey: String,
    val publicSpendKey: String,
    val privateViewKey: String,
    val publicViewKey: String
)

sealed class Seed {
    data class Electrum(val mnemonic: List<String>, val passphrase: String) : Seed() {
        init {
            check(mnemonic.size == MONERO_LEGACY_MNEMONIC_COUNT) { "Illegal Electrum Seed" }
        }
    }

    data class Bip39(val mnemonic: List<String>, val passphrase: String) : Seed() {
        init {
            check(mnemonic.size in listOf(12, 18, 24)) { "Illegal Bip39 Seed" }
        }
    }

    data class WatchOnly(val address: String, val viewPrivateKey: String) : Seed()
}

fun Seed.toElectrum() = when (this) {
    is Seed.Bip39 -> {
        val moneroMnemonic = CakeWalletStyleConverter.getLegacySeedFromBip39(mnemonic, passphrase)
            ?: throw IllegalArgumentException("BIP39 mnemonic can't be converted to Monero Legacy Mnemonic")
        Seed.Electrum(moneroMnemonic, "")
    }

    is Seed.WatchOnly -> {
        throw IllegalArgumentException("WatchOnly can't be converted to Monero Legacy Mnemonic")
    }

    is Seed.Electrum -> this
}

/**
 * Coalesces session restarts: one runner at a time, and the requests that come while it waits or runs make
 * one more run. [request] says whether the caller starts the runner; the runner calls [next] before each run.
 */
internal class RestartRequests {
    private var running = false
    private var pending = false

    /** A restart is wanted. True: no runner is active, the caller starts one. */
    @Synchronized
    fun request(): Boolean {
        pending = true
        if (running) return false
        running = true
        return true
    }

    /** The runner's next step. True: run once more. False: no request since the last run, the runner ends. */
    @Synchronized
    fun next(): Boolean {
        if (pending) {
            pending = false
            return true
        }
        running = false
        return false
    }
}
