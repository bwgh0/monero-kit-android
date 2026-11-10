package io.horizontalsystems.monerokit

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.horizontalsystems.hdwalletkit.Mnemonic
import io.horizontalsystems.monerokit.model.WalletManager
import io.horizontalsystems.monerokit.util.Helper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import timber.log.Timber
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Teardown aborts wallet2's node requests (Wallet.abortDaemonRequests, wallet2::shutdown()) instead of cutting
 * the node socket. A cut that lands in wallet2's TLS handshake makes its autodetect retry in plain text on a
 * new socket; after a move to Tor that retry is a direct connection to the node. Each test holds wallet2 in a
 * request (the node side never answers it), tears the wallet down, and counts the connections the node sees:
 * none after the teardown began.
 *
 * The stop and balance tests need a started wallet, so they run against the local regtest chain (`mo regtest`):
 * -e regtestHost <host that reaches its ports 18081, 18083 and 18095>. The others need no node.
 */
@RunWith(AndroidJUnit4::class)
class NodeAbortTest {

    companion object {
        private val PASSWORD = "c3".repeat(32)
        private const val CLOSE_WAIT_MS = 30_000L
        private const val QUIET_MS = 3_000L

        @BeforeClass
        @JvmStatic
        fun plantLogs() {
            if (Timber.treeCount == 0) Timber.plant(Timber.DebugTree())
        }
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val restoreHeight = MoneroKit.restoreHeightForNewWallet()
    private val kits = mutableListOf<MoneroKit>()
    private val walletIds = mutableListOf<String>()

    @After
    fun tearDown() {
        runBlocking { kits.forEach { it.stop() } }
        walletIds.forEach { MoneroKit.deleteWallet(context, it) }
    }

    @Test
    fun abandonDuringTheTlsHandshakeMakesNoSecondConnection() {
        RecordingNode(target = null).use { node ->
            val walletId = newWalletId()
            val kit = newKit(walletId, node.address)
            val starter = thread(name = "starter") { runBlocking { kit.start() } }

            // The start's first node contact: wallet2 sent its TLS ClientHello and waits for the answer.
            assertTrue("no TLS handshake reached the node", node.awaitHandshakes(1, 20_000))

            val abandonedAt = System.currentTimeMillis()
            kit.abandonStart()
            starter.join(10_000)
            assertFalse("start still running", starter.isAlive)
            assertTrue("start ended after ${System.currentTimeMillis() - abandonedAt} ms", System.currentTimeMillis() - abandonedAt < 5_000)
            assertFalse(kit.isStarted)

            runBlocking { kit.stop() }
            assertTrue(WalletClosings.await(walletId, CLOSE_WAIT_MS))
            Thread.sleep(QUIET_MS)
            assertEquals("connections: ${node.connections}", listOf("tls"), node.connections)
        }
    }

    @Test
    fun abortedWalletStillStoresAndCloses() {
        val walletId = newWalletId()
        createWalletFiles(walletId)
        val service = WalletService(context)
        val wallet = service.openWallet(walletId, PASSWORD)
        assertNotNull(wallet)
        wallet!!.addSubaddress(0, "kept")
        val address = wallet.getSubaddress(0, 1)

        wallet.abortDaemonRequests()
        wallet.abortDaemonRequests()
        wallet.setRestoreHeight(restoreHeight - 10)
        assertTrue(wallet.store())
        service.stop()
        assertTrue(WalletClosings.await(walletId, CLOSE_WAIT_MS))

        val reopened = WalletManager.getInstance().openWallet(Helper.getWalletFile(context, walletId).absolutePath, PASSWORD)
        try {
            assertTrue(reopened.status.errorString, reopened.status.isOk)
            assertEquals(address, reopened.getSubaddress(0, 1))
            assertEquals("kept", reopened.getSubaddressLabel(0, 1))
        } finally {
            reopened.close()
        }
    }

    // regtest's app port is plain HTTP: wallet2's autodetect falls back to plain text there and stays on it, so
    // the request held here is a plain one. The TLS handshake case is the abandon test above.
    @Test
    fun stopWithARequestInFlightMakesNoNewConnection() {
        val host = InstrumentationRegistry.getArguments().getString("regtestHost").orEmpty()
        assumeTrue("needs -e regtestHost <host> (mo regtest status)", host.isNotEmpty())
        RecordingNode(target = InetSocketAddress(host, 18095)).use { node ->
            val walletId = newWalletId()
            val kit = newKit(walletId, node.address)
            runBlocking { kit.start() }
            assertTrue("the kit did not start on regtest: ${kit.syncStateFlow.value}", kit.isStarted)

            // From now on the node answers no new connection: the next request waits for its answer.
            node.holdNew = true
            val before = node.connections.size
            kit.recycleConnection()
            assertTrue("refresh made no new connection", node.awaitConnections(before + 1, 40_000))
            val seen = node.connections.size

            val stopAt = System.currentTimeMillis()
            runBlocking { kit.stop() }
            val stopMs = System.currentTimeMillis() - stopAt
            assertTrue(WalletClosings.await(walletId, CLOSE_WAIT_MS))
            Thread.sleep(QUIET_MS)
            assertEquals("connections after the stop: ${node.connections}", seen, node.connections.size)
            assertTrue("stop took $stopMs ms", stopMs < 3_000)
        }
    }

    /**
     * A funded regtest wallet keeps its balance and history across aborts: a stop in the middle of its first sync
     * (on a slow node), then an abandoned start, each followed by a resync of the same wallet file.
     */
    @Test
    fun abortsKeepTheBalanceAndHistoryOfAFundedWallet() {
        val regtest = Regtest.require()
        val node = InetSocketAddress(Regtest.WALLET_NODE.substringBeforeLast(':'), 18095)
        val seed = newSeed()
        val walletId = newWalletId()
        val funds = listOf(1_500_000_000_000L, 700_000_000_000L)

        RecordingNode(target = node, slowMs = 100).use { slow ->
            val kit = newKit(walletId, slow.address, seed, "1")
            val hashes = funds.map { regtest.fund(kit.receiveAddress, it) }
            regtest.mine(12)

            runBlocking { kit.start() }
            assertTrue("the kit did not start: ${kit.syncStateFlow.value}", kit.isStarted)
            assertTrue(
                "no sync in progress to stop (raise slowMs): ${kit.syncStateFlow.value}",
                awaitState(kit, 60_000) { it is SyncState.Syncing && (it.progress ?: 1.0) < 0.9 }
            )
            val seen = slow.connections.size
            val stopAt = System.currentTimeMillis()
            runBlocking { kit.stop() }
            val stopMs = System.currentTimeMillis() - stopAt
            assertTrue(WalletClosings.await(walletId, CLOSE_WAIT_MS))
            Thread.sleep(QUIET_MS)
            assertEquals("connections after the stop: ${slow.connections}", seen, slow.connections.size)
            assertTrue("stop took $stopMs ms", stopMs < 3_000)

            val synced = syncedState(walletId, seed)
            assertEquals(Balance(funds.sum(), funds.sum()), synced.first)
            assertEquals(hashes.sorted(), synced.second.map { it.substringBefore(' ') })
            funds.zip(hashes).forEach { (amount, hash) ->
                assertTrue("history: ${synced.second}", synced.second.any { it.startsWith("$hash IN $amount ") })
            }

            RecordingNode(target = null).use { silent ->
                val abandoned = newKit(walletId, silent.address, seed, "1")
                val starter = thread(name = "starter") { runBlocking { abandoned.start() } }
                assertTrue("no TLS handshake reached the node", silent.awaitHandshakes(1, 20_000))
                abandoned.abandonStart()
                starter.join(10_000)
                assertFalse(abandoned.isStarted)
                runBlocking { abandoned.stop() }
                assertTrue(WalletClosings.await(walletId, CLOSE_WAIT_MS))
            }
            assertEquals("after an abandoned start", synced, syncedState(walletId, seed))
        }
    }

    /** Starts [walletId] on the regtest node, waits for Synced, and returns its balance and history; stops it. */
    private fun syncedState(walletId: String, seed: Seed): Pair<Balance, List<String>> {
        val kit = newKit(walletId, Regtest.WALLET_NODE, seed, "1")
        runBlocking { kit.start() }
        assertTrue("not synced: ${kit.syncStateFlow.value}", awaitState(kit, 120_000) { it is SyncState.Synced })
        // Balance and history are published with the last refresh pass; give them a moment.
        val deadline = System.currentTimeMillis() + 5_000
        while (kit.allTransactionsFlow.value.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(50)
        val state = kit.balance to kit.allTransactionsFlow.value
            .map { "${it.hash} ${it.direction.name.removePrefix("Direction_").uppercase()} ${it.amount} ${it.blockheight}" }.sorted()
        runBlocking { kit.stop() }
        assertTrue(WalletClosings.await(walletId, CLOSE_WAIT_MS))
        return state
    }

    private fun awaitState(kit: MoneroKit, timeoutMs: Long, done: (SyncState) -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (done(kit.syncStateFlow.value)) return true
            Thread.sleep(20)
        }
        return false
    }

    private fun newWalletId(): String = "abort-${UUID.randomUUID()}".also { walletIds += it }

    private fun newSeed(): Seed.Electrum =
        Seed.Bip39(Mnemonic().generate(Mnemonic.EntropyStrength.VeryHigh), "").toElectrum()

    private fun newKit(walletId: String, node: String, seed: Seed = newSeed(), height: String = restoreHeight.toString()): MoneroKit =
        MoneroKit.getInstance(context, seed, height, walletId, PASSWORD, node, false).also { kits += it }

    // As MoneroKit.createWalletIfNotExists does: keys file only, the first open writes a fresh cache.
    private fun createWalletFiles(walletId: String) {
        val file = Helper.getWalletFile(context, walletId)
        val seed = newSeed()
        val wallet = WalletManager.getInstance()
            .recoveryWallet(file, PASSWORD, seed.mnemonic.joinToString(" "), seed.passphrase, restoreHeight)
        assertTrue(wallet.status.errorString, wallet.status.isOk)
        wallet.close()
        file.delete()
    }
}

/**
 * A node on a local port that records each connection by its first byte: "tls" (a TLS record, 0x16) or
 * "plain". With no [target] it never answers. With a [target] it relays to it, except connections that come
 * while [holdNew] is set: those get no answer. [slowMs]: a pause before each 4 KB the node sends back, for a
 * slow sync. Binds every local address: "localhost" may resolve to either loopback family.
 */
private class RecordingNode(private val target: InetSocketAddress?, private val slowMs: Long = 0) : AutoCloseable {
    private val server = ServerSocket(0)
    private val sockets = CopyOnWriteArrayList<Socket>()
    val connections = CopyOnWriteArrayList<String>()

    @Volatile
    var holdNew = false

    val handshakes: Int get() = connections.count { it == "tls" }

    private val acceptor = thread(name = "recording-node") {
        try {
            while (true) {
                val client = server.accept()
                sockets += client
                val hold = target == null || holdNew
                thread(name = "recording-node-conn") { serve(client, hold) }
            }
        } catch (_: Exception) {
            // closed
        }
    }

    val address = "localhost:${server.localPort}"

    private fun serve(client: Socket, hold: Boolean) {
        try {
            val input = client.getInputStream()
            val first = input.read()
            if (first < 0) return
            synchronized(connections) { connections += if (first == 0x16) "tls" else "plain" }
            if (hold || target == null) {
                // Read and drop, never answer, until the client goes away.
                val buffer = ByteArray(4096)
                while (input.read(buffer) >= 0) Unit
                return
            }
            val upstream = Socket()
            upstream.connect(target, 5_000)
            sockets += upstream
            upstream.getOutputStream().write(first)
            thread(name = "recording-node-up") { pump(input, upstream.getOutputStream()) }
            pump(upstream.getInputStream(), client.getOutputStream(), slowMs)
        } catch (_: Exception) {
            // either side closed
        } finally {
            runCatching { client.close() }
        }
    }

    private fun pump(from: InputStream, to: OutputStream, pauseMs: Long = 0) {
        try {
            val buffer = ByteArray(if (pauseMs > 0) 4 * 1024 else 16 * 1024)
            while (true) {
                val n = from.read(buffer)
                if (n < 0) break
                if (pauseMs > 0) Thread.sleep(pauseMs)
                to.write(buffer, 0, n)
                to.flush()
            }
        } catch (_: Exception) {
        } finally {
            runCatching { to.close() }
        }
    }

    fun awaitHandshakes(count: Int, timeoutMs: Long): Boolean = awaitUntil(timeoutMs) { handshakes >= count }

    fun awaitConnections(count: Int, timeoutMs: Long): Boolean = awaitUntil(timeoutMs) { connections.size >= count }

    private fun awaitUntil(timeoutMs: Long, done: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (done()) return true
            Thread.sleep(20)
        }
        return false
    }

    override fun close() {
        server.close()
        sockets.forEach { runCatching { it.close() } }
        acceptor.join(1_000)
    }
}
