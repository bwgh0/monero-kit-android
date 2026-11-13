package io.horizontalsystems.monerokit

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.horizontalsystems.hdwalletkit.Mnemonic
import io.horizontalsystems.monerokit.data.NodeInfo
import io.horizontalsystems.monerokit.model.WalletManager
import io.horizontalsystems.monerokit.util.Helper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import timber.log.Timber
import java.util.UUID

/**
 * How far past the last used subaddress a scan finds a payment. The Android wallet2 build has a lookahead
 * of 20 subaddresses (5 accounts), and the app lets a user make 190 unused addresses in a row, as iOS does
 * with wallet2's 200. So a restore from the seed missed a payment to a far subaddress: the wallet showed
 * less money than it holds. The kit now sets 200 on every open.
 *
 * These tests need the local regtest chain (`mo regtest`, no real funds): -e regtestHost <host that reaches
 * its ports 18081, 18083 and 18095>. They skip without it.
 */
@RunWith(AndroidJUnit4::class)
class SubaddressLookaheadTest {

    companion object {
        private const val TAG = "LookaheadTest"
        private val PASSWORD = "e5".repeat(32)
        private const val LEGACY = ""
        private const val CLOSE_WAIT_MS = 30_000L
        private const val SYNC_WAIT_MS = 120_000L

        // Past the old lookahead of 20, inside the app's limit of 190 unused addresses in a row.
        private const val FAR_INDEX = 150
        private const val OPEN_SAMPLES = 15

        @BeforeClass
        @JvmStatic
        fun plantLogs() {
            if (Timber.treeCount == 0) Timber.plant(Timber.DebugTree())
        }
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val kits = mutableListOf<MoneroKit>()
    private val services = mutableListOf<WalletService>()
    private val walletIds = mutableListOf<String>()

    @After
    fun tearDown() {
        runBlocking { kits.forEach { it.stop() } }
        services.forEach { it.stop() }
        walletIds.forEach { MoneroKit.deleteWallet(context, it) }
    }

    /**
     * One phone makes subaddresses 1 to 150 and is paid on 150, with 1 to 149 never used. A second phone
     * restores the same seed. It made no address, so only wallet2's lookahead can find the payment.
     */
    @Test
    fun aRestoreFromTheSeedFindsAPaymentToAFarSubaddress() {
        val regtest = Regtest.require()
        val seed = newSeed()
        val tip = regtest.height()
        val amount = 700_000_000_000L

        val maker = newKit(newWalletId(), seed, tip).apply { requiredSubaddressCount = FAR_INDEX + 1 }
        start(maker)
        val far = maker.getSubaddresses()[FAR_INDEX]
        assertEquals(MoneroKit.getAddress(seed, 0, FAR_INDEX), far.address)
        val hash = regtest.fund(far.address, amount)
        regtest.mine(2)
        assertEquals("the wallet that made the address", amount, awaitBalance(maker, amount))
        assertEquals("only subaddress $FAR_INDEX is used", listOf(FAR_INDEX), maker.getSubaddresses().filter { it.txsCount > 0 }.map { it.addressIndex })
        stop(maker)

        val restored = newKit(newWalletId(), seed, tip)
        start(restored)
        assertEquals("the restored wallet misses the payment to subaddress $FAR_INDEX", amount, awaitBalance(restored, amount))
        val received = restored.allTransactionsFlow.value.single { it.hash == hash }
        assertEquals(amount, received.amount)
        assertEquals(FAR_INDEX, received.addressIndex)
    }

    /**
     * The `.keys` file keeps wallet2's own lookahead, so the kit's value must be back after each open. The
     * first payment moves the scan table to 150 + 200. After a close and reopen, a payment to 340 is inside
     * that table with any lookahead. The next one, to 500, is inside only when the lookahead is 200 again.
     */
    @Test
    fun theLookaheadIsBackAfterACloseAndReopen() {
        val regtest = Regtest.require()
        val seed = newSeed()
        val tip = regtest.height()
        val walletId = newWalletId()
        val first = 700_000_000_000L
        val second = 200_000_000_000L
        val third = 50_000_000_000L

        regtest.fund(MoneroKit.getAddress(seed, 0, FAR_INDEX), first)
        regtest.mine(2)
        val restored = newKit(walletId, seed, tip)
        start(restored)
        assertEquals("the first open", first, awaitBalance(restored, first))
        stop(restored)

        val reopened = newKit(walletId, seed, tip)
        start(reopened)
        assertEquals("the stored balance", first, awaitBalance(reopened, first))
        regtest.fund(MoneroKit.getAddress(seed, 0, 340), second)
        regtest.mine(2)
        assertEquals("a payment to subaddress 340", first + second, awaitBalance(reopened, first + second))
        regtest.fund(MoneroKit.getAddress(seed, 0, 500), third)
        regtest.mine(2)
        assertEquals("a payment to subaddress 500 after the reopen", first + second + third, awaitBalance(reopened, first + second + third))
    }

    /**
     * A wallet file as an older build left it: the empty password, wallet2's own lookahead, scanned and
     * stored. A payment to subaddress 150 comes in while the app is closed. The first open of this build
     * must find it, with no Reset Sync Data.
     */
    @Test
    fun aWalletFileOfAnOlderBuildFindsAFarPaymentAtItsFirstOpen() {
        val regtest = Regtest.require()
        val seed = newSeed()
        val tip = regtest.height()
        val walletId = newWalletId()
        val before = 300_000_000_000L
        val far = 700_000_000_000L

        regtest.fund(MoneroKit.getAddress(seed, 0, 0), before)
        regtest.mine(2)
        WalletManager.getInstance().setDaemon(NodeInfo.fromString(Regtest.WALLET_NODE))
        val old = WalletManager.getInstance()
            .recoveryWallet(Helper.getWalletFile(context, walletId), LEGACY, seed.mnemonic.joinToString(" "), seed.passphrase, tip)
        try {
            assertTrue(old.status.errorString, old.status.isOk)
            assertTrue(old.init(0, ""))
            val deadline = System.currentTimeMillis() + SYNC_WAIT_MS
            while (old.balance < before && System.currentTimeMillis() < deadline) {
                old.refresh()
                Thread.sleep(250)
            }
            assertEquals("the older build's own scan", before, old.balance)
            assertTrue(old.store())
        } finally {
            old.close()
        }

        regtest.fund(MoneroKit.getAddress(seed, 0, FAR_INDEX), far)
        regtest.mine(2)

        val kit = newKit(walletId, seed, tip)
        start(kit)
        assertEquals("the first open misses the payment to subaddress $FAR_INDEX", before + far, awaitBalance(kit, before + far))
        assertTrue("the file was not re-keyed", WalletManager.getInstance().verifyWalletPassword(MoneroKit.keysFile(context, walletId).absolutePath, PASSWORD, true))
    }

    /**
     * Not a pass or fail check: logs how long the wallet file takes to open (logcat tag LookaheadTest). A
     * first open after a restore has no cache, so wallet2 makes the whole scan table then. A later open
     * reads the table from the cache.
     */
    @Test
    fun openTimes() {
        val firstOpens = List(OPEN_SAMPLES) {
            val walletId = newWalletId()
            createWalletFiles(newSeed(), walletId, MoneroKit.restoreHeightForNewWallet())
            openMs(walletId)
        }
        Log.i(TAG, "OPEN_TIME first open after a restore, ms: ${firstOpens.sorted()} median ${median(firstOpens)}")

        // The call alone: on wallet2's own table (it adds the keys), and again (nothing to add).
        val callWalletId = newWalletId()
        createWalletFiles(newSeed(), callWalletId, MoneroKit.restoreHeightForNewWallet())
        val wallet = WalletManager.getInstance().openWallet(Helper.getWalletFile(context, callWalletId).absolutePath, PASSWORD)
        try {
            assertTrue(wallet.status.errorString, wallet.status.isOk)
            val calls = List(2) {
                val startedAt = System.nanoTime()
                wallet.setSubaddressLookahead(WalletService.LOOKAHEAD_ACCOUNTS, WalletService.LOOKAHEAD_SUBADDRESSES)
                (System.nanoTime() - startedAt) / 1_000
            }
            Log.i(TAG, "OPEN_TIME the lookahead call alone, microseconds: first ${calls[0]}, again ${calls[1]}")
        } finally {
            wallet.close()
        }

        val regtest = Regtest.require()
        val seed = newSeed()
        val walletId = newWalletId()
        val kit = newKit(walletId, seed, regtest.height() - 5)
        start(kit)
        stop(kit)
        // The first of these opens the cache that the kit stored; the others the cache as it is from then on.
        val nextOpen = openMs(walletId)
        val laterOpens = List(OPEN_SAMPLES) { openMs(walletId) }
        Log.i(TAG, "OPEN_TIME later opens of a stored wallet, ms: first $nextOpen, then ${laterOpens.sorted()} median ${median(laterOpens)}")
    }

    // --- Helpers ----------------------------------------------------------------------------------------

    private fun median(values: List<Long>): Long = values.sorted()[values.size / 2]

    private fun openMs(walletId: String): Long {
        val service = WalletService(context).also { services += it }
        val startedAt = System.nanoTime()
        val wallet = service.openWallet(walletId, PASSWORD)
        val ms = (System.nanoTime() - startedAt) / 1_000_000
        assertNotNull("the wallet did not open", wallet)
        service.stop()
        assertTrue("the wallet did not close", WalletClosings.await(walletId, CLOSE_WAIT_MS))
        return ms
    }

    private fun start(kit: MoneroKit) {
        runBlocking { kit.start() }
        assertTrue("the kit did not start: ${kit.syncStateFlow.value}", kit.isStarted)
        val deadline = System.currentTimeMillis() + SYNC_WAIT_MS
        while (kit.syncStateFlow.value !is SyncState.Synced && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("not synced: ${kit.syncStateFlow.value}", kit.syncStateFlow.value is SyncState.Synced)
    }

    private fun stop(kit: MoneroKit) {
        runBlocking { kit.stop() }
        kits -= kit
    }

    /** Waits until the wallet shows [expected] in total, at most 40 s, and returns what it shows then. */
    private fun awaitBalance(kit: MoneroKit, expected: Long): Long {
        val deadline = System.currentTimeMillis() + 40_000
        while (kit.balance.all != expected && System.currentTimeMillis() < deadline) Thread.sleep(50)
        return kit.balance.all
    }

    private fun newWalletId(): String = "lookahead-${UUID.randomUUID()}".also { walletIds += it }

    private fun newSeed(): Seed.Electrum =
        Seed.Bip39(Mnemonic().generate(Mnemonic.EntropyStrength.VeryHigh), "").toElectrum()

    private fun newKit(walletId: String, seed: Seed, height: Long): MoneroKit =
        MoneroKit.getInstance(context, seed, height.toString(), walletId, PASSWORD, Regtest.WALLET_NODE, false).also { kits += it }

    // As MoneroKit.createWalletIfNotExists does: keys file only, the first open makes a fresh cache.
    private fun createWalletFiles(seed: Seed.Electrum, walletId: String, height: Long) {
        val file = Helper.getWalletFile(context, walletId)
        val wallet = WalletManager.getInstance().recoveryWallet(file, PASSWORD, seed.mnemonic.joinToString(" "), seed.passphrase, height)
        assertTrue(wallet.status.errorString, wallet.status.isOk)
        wallet.close()
        file.delete()
    }
}
