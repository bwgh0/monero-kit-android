package io.horizontalsystems.monerokit

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.horizontalsystems.hdwalletkit.Mnemonic
import io.horizontalsystems.monerokit.data.TxData
import io.horizontalsystems.monerokit.model.NetworkType
import io.horizontalsystems.monerokit.model.PendingTransaction
import io.horizontalsystems.monerokit.model.Wallet
import io.horizontalsystems.monerokit.model.WalletManager
import io.horizontalsystems.monerokit.util.Helper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * Burn addresses on the real wallet2: its own address check, and on the local regtest chain (`mo regtest`,
 * -e regtestHost <host>) its transfer build. wallet2 0.18.5.x refuses all of them (B1 Log, AUDIT-FIXES.md);
 * the kit refuses them itself all the same, before wallet2 is asked: [MoneroKit.validateAddress],
 * [MoneroKit.prepareSend], [MoneroKit.send] and [MoneroKit.estimateFee]. The tests log wallet2's answers
 * under the tag BurnAddressTest and assert only the kit's (a later wallet2 may answer differently).
 */
@RunWith(AndroidJUnit4::class)
class BurnAddressTest {

    companion object {
        private const val TAG = "BurnAddressTest"
        private val PASSWORD = "b1".repeat(32)
        private const val CLOSE_WAIT_MS = 30_000L
        private const val ONE_XMR = 1_000_000_000_000L
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val kits = mutableListOf<MoneroKit>()
    private val walletIds = mutableListOf<String>()

    @After
    fun tearDown() {
        runBlocking { kits.forEach { it.stop() } }
        walletIds.forEach { MoneroKit.deleteWallet(context, it) }
    }

    private fun burnAddresses(): Map<String, String> {
        val zero = ByteArray(32)
        val identity = TestAddresses.SMALL_ORDER_KEYS[0]
        val (realSpend, realView) = TestAddresses.keysOf(TestAddresses.VELVET)
        val out = linkedMapOf<String, String>()
        for (tag in TestAddresses.ALL_TAGS) {
            out["tag $tag zero keys"] = TestAddresses.address(tag, zero, zero)
            out["tag $tag identity spend"] = TestAddresses.address(tag, identity, realView)
            out["tag $tag zero view"] = TestAddresses.address(tag, realSpend, zero)
        }
        TestAddresses.SMALL_ORDER_KEYS.forEachIndexed { i, key ->
            out["mainnet small-order spend $i"] = TestAddresses.address(TestAddresses.MAINNET, key, realView)
            out["mainnet small-order view $i"] = TestAddresses.address(TestAddresses.MAINNET, realSpend, key)
        }
        return out
    }

    private fun networkOf(tag: Int): NetworkType = when (tag) {
        TestAddresses.TESTNET, TestAddresses.TESTNET_INTEGRATED, TestAddresses.TESTNET_SUBADDRESS -> NetworkType.NetworkType_Testnet
        TestAddresses.STAGENET, TestAddresses.STAGENET_INTEGRATED, TestAddresses.STAGENET_SUBADDRESS -> NetworkType.NetworkType_Stagenet
        else -> NetworkType.NetworkType_Mainnet
    }

    @Test
    fun theKitRefusesBurnAddressesWhateverWallet2Says() {
        val burn = TestAddresses.address(TestAddresses.MAINNET, ByteArray(32), ByteArray(32))
        assertEquals(TestAddresses.CANONICAL_BURN, burn)

        // The "abbey" seed's address as wallet2 itself derives it.
        val file = Helper.getWalletFile(context, "burn-abbey-${UUID.randomUUID()}".also { walletIds += it })
        val abbeyWallet = WalletManager.getInstance().recoveryWallet(file, PASSWORD, List(25) { "abbey" }.joinToString(" "), "", 1)
        val abbey = try {
            Log.i(TAG, "wallet2 recoveryWallet(abbey x25): status ok=${abbeyWallet.status.isOk} ${abbeyWallet.status.errorString}")
            abbeyWallet.getSubaddress(0, 0)
        } finally {
            abbeyWallet.close()
        }
        assertEquals(TestAddresses.ABBEY, abbey)

        val mainnet = NetworkType.NetworkType_Mainnet.value
        val burnValid = Wallet.isAddressValid(burn, mainnet)
        val abbeyValid = Wallet.isAddressValid(abbey, mainnet)
        Log.i(TAG, "RESULT wallet2 isAddressValid: canonical burn=$burnValid abbey=$abbeyValid")

        val accepted = burnAddresses().map { (label, address) ->
            val tag = MoneroAddress.Base58.decode(address)!![0].toInt()
            val valid = Wallet.isAddressValid(address, networkOf(tag).value)
            Log.i(TAG, "RESULT wallet2 isAddressValid $label: $valid")
            assertTrue("decoder misses $label", MoneroAddress.isBurnAddress(address))
            valid
        }
        Log.i(TAG, "RESULT wallet2 accepts ${accepted.count { it }} of ${accepted.size} burn addresses")

        // The control: wallet2 accepts the same forms built from real keys, so its answers above are about the keys.
        val (realSpend, realView) = TestAddresses.keysOf(TestAddresses.VELVET)
        for (tag in TestAddresses.ALL_TAGS) {
            val address = TestAddresses.address(tag, realSpend, realView)
            assertTrue("wallet2 refuses real keys, tag $tag", Wallet.isAddressValid(address, networkOf(tag).value))
            assertFalse(MoneroAddress.isBurnAddress(address))
        }
        Log.i(TAG, "RESULT wallet2 isAddressValid real keys: all ${TestAddresses.ALL_TAGS.size} forms true")

        assertThrows(BurnAddressException::class.java) { MoneroKit.validateAddress(burn) }
        assertThrows(BurnAddressException::class.java) { MoneroKit.validateAddress(abbey) }
        burnAddresses().forEach { (label, address) ->
            assertThrows(label, BurnAddressException::class.java) { MoneroKit.validateAddress(address) }
        }
        // Real addresses still pass.
        MoneroKit.validateAddress(TestAddresses.VELVET)
        assertFalse(MoneroKit.isBurnAddress(TestAddresses.VELVET))
    }

    /**
     * The kit refuses a transfer to a burn address on every entry, and 0 never means "send all". Then wallet2
     * on its own, past the kit: its build to the burn address, the abbey address and amount 0 (logged; a build
     * that succeeds broadcasts on regtest only, no real funds).
     */
    @Test
    fun regtestBuildToBurnAddress() {
        val regtest = Regtest.require()
        val walletId = "burn-${UUID.randomUUID()}".also { walletIds += it }
        val seed = Seed.Bip39(Mnemonic().generate(Mnemonic.EntropyStrength.VeryHigh), "").toElectrum()
        val kit = MoneroKit.getInstance(context, seed, "1", walletId, PASSWORD, Regtest.WALLET_NODE, false).also { kits += it }
        regtest.fund(kit.receiveAddress, 3 * ONE_XMR)
        regtest.mine(12)
        runBlocking { kit.start() }
        assertTrue("the kit did not start on regtest: ${kit.syncStateFlow.value}", kit.isStarted)
        val deadline = System.currentTimeMillis() + 180_000
        while ((kit.syncStateFlow.value !is SyncState.Synced || kit.balance.unlocked < ONE_XMR) && System.currentTimeMillis() < deadline) {
            Thread.sleep(200)
        }
        assertTrue("not synced and funded: ${kit.syncStateFlow.value} ${kit.balance}", kit.balance.unlocked >= ONE_XMR)

        val burn = TestAddresses.CANONICAL_BURN
        val abbey = TestAddresses.ABBEY
        val own = kit.receiveAddress
        val amount = ONE_XMR / 10

        // The kit's entries.
        for (address in listOf(burn, abbey)) {
            assertThrows(BurnAddressException::class.java) { kit.prepareSend(amount, address, null) }
            assertThrows(BurnAddressException::class.java) { kit.prepareSend(0, address, null, sweepAll = true) }
            assertThrows(BurnAddressException::class.java) { kit.send(amount, address, null) }
            assertThrows(BurnAddressException::class.java) { kit.estimateFee(amount, address, null) }
        }
        // 0 is never "send all", nor is the sweep marker as an amount.
        assertThrows(IllegalArgumentException::class.java) { kit.prepareSend(0, own, null) }
        assertThrows(IllegalArgumentException::class.java) { kit.send(0, own, null) }
        assertThrows(IllegalArgumentException::class.java) { kit.prepareSend(-1, own, null) }
        assertThrows(IllegalArgumentException::class.java) { kit.prepareSend(Long.MAX_VALUE, own, null) }
        // A normal transfer to a real address still builds.
        val normal = kit.prepareSend(amount, own, null)
        assertEquals(amount, normal.amount)
        assertTrue(normal.fee > 0)

        // wallet2 on its own, past the kit's checks.
        val service = MoneroKit::class.java.getDeclaredField("walletService").apply { isAccessible = true }.get(kit) as WalletService
        fun rawBuild(label: String, destination: String, atomic: Long, commit: Boolean = false): Boolean = service.withWallet { wallet ->
            val txData = TxData().apply {
                this.destination = destination
                this.amount = atomic
                mixin = MoneroKit.MIXIN
                priority = PendingTransaction.Priority.Priority_Default
            }
            wallet.disposePendingTransaction()
            val pending = wallet.createTransaction(txData)
            val ok = pending.status === PendingTransaction.Status.Status_Ok
            var committed: Boolean? = null
            if (ok && commit) committed = pending.commit("", true)
            Log.i(TAG, "RESULT wallet2 createTransaction $label: ok=$ok error='${pending.errorString}' amount=${pending.amount} fee=${pending.fee} committed=$committed")
            wallet.disposePendingTransaction()
            ok
        }!!

        val zeroBuilt = rawBuild("amount 0 to own address", own, 0)
        val abbeyBuilt = rawBuild("abbey address", abbey, amount)
        // Regtest only: no real funds. Shows that the node takes it too.
        val burnBuilt = rawBuild("canonical burn address (broadcast on regtest)", burn, amount, commit = true)
        Log.i(TAG, "RESULT regtest: burn built=$burnBuilt abbey built=$abbeyBuilt amount-0 built=$zeroBuilt")

        runBlocking { kit.stop() }
        assertTrue(WalletClosings.await(walletId, CLOSE_WAIT_MS))
    }
}
