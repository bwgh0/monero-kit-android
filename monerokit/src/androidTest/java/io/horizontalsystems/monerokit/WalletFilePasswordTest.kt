package io.horizontalsystems.monerokit

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.horizontalsystems.hdwalletkit.Mnemonic
import io.horizontalsystems.monerokit.data.NodeInfo
import io.horizontalsystems.monerokit.data.TxData
import io.horizontalsystems.monerokit.model.PendingTransaction
import io.horizontalsystems.monerokit.model.WalletManager
import io.horizontalsystems.monerokit.util.Helper
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import timber.log.Timber
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * The `.keys` password of a wallet2 file. Builds before this one used the empty password, so the spend key
 * was readable from the app's files. Now the caller passes a secret, and a file from an older build is
 * re-keyed to it when it opens.
 *
 * Every wallet here is a real wallet2 file with no node, except the tx-key test, which needs the local
 * regtest chain (`mo regtest`: monerod on 18081, the faucet wallet on 18083, the proxy for mainnet wallets
 * on 18095). It runs only when the regtestHost instrumentation argument names the host that reaches them
 * (the emulator's alias for the Mac), and skips without it.
 */
@RunWith(AndroidJUnit4::class)
class WalletFilePasswordTest {

    companion object {
        private val PASSWORD = "a1".repeat(32)
        private val OTHER_PASSWORD = "b2".repeat(32)
        private const val LEGACY = ""
        private const val DEAD_NODE = "localhost:18081"
        private const val CLOSE_WAIT_MS = 30_000L

        @BeforeClass
        @JvmStatic
        fun plantLogs() {
            if (Timber.treeCount == 0) Timber.plant(Timber.DebugTree())
        }
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val restoreHeight = MoneroKit.restoreHeightForNewWallet()
    private val dirs = mutableListOf<File>()
    private val services = mutableListOf<WalletService>()

    @After
    fun tearDown() {
        services.forEach { it.stop() }
        dirs.forEach { it.setWritable(true); it.deleteRecursively() }
    }

    // --- Helpers ----------------------------------------------------------------------------------------

    /** A wallet name in its own folder under the wallet root, so a test can make that folder read-only. */
    private fun newWalletId(): String {
        val folder = "pwtest-${UUID.randomUUID()}"
        dirs += File(Helper.getWalletRoot(context), folder).apply { mkdirs() }
        return "$folder/wallet"
    }

    // WalletService.stop() registers a close under the wallet's file name.
    private fun closeName(walletId: String) = File(walletId).name

    private fun path(walletId: String) = Helper.getWalletFile(context, walletId).absolutePath

    private fun keys(walletId: String) = File("${path(walletId)}.keys")

    private fun opens(walletId: String, password: String) =
        WalletManager.getInstance().verifyWalletPassword(keys(walletId).absolutePath, password, true)

    private fun newSeed(): Seed.Electrum =
        Seed.Bip39(Mnemonic().generate(Mnemonic.EntropyStrength.VeryHigh), "").toElectrum()

    /** What an older build left on disk: keys and cache, both written with the empty password. */
    private fun makeLegacyWallet(seed: Seed.Electrum, walletId: String, height: Long = restoreHeight): String {
        val wallet = WalletManager.getInstance()
            .recoveryWallet(File(path(walletId)), LEGACY, seed.mnemonic.joinToString(" "), seed.passphrase, height)
        assertTrue(wallet.status.errorString, wallet.status.isOk)
        val address = wallet.address
        assertTrue(wallet.store())
        wallet.close()
        assertTrue("the legacy file does not open with the empty password", opens(walletId, LEGACY))
        return address
    }

    /** Opens the file the way MoneroKit.start() does and returns its primary address, then closes it. */
    private fun openAndClose(walletId: String, password: String, legacy: String? = LEGACY): String? {
        val service = WalletService(context).also { services += it }
        val wallet = service.openWallet(walletId, password, legacy) ?: return null
        val address = wallet.getSubaddress(0, 0)
        service.stop()
        assertTrue("the wallet did not close", WalletClosings.await(closeName(walletId), CLOSE_WAIT_MS))
        return address
    }

    // --- New wallets ------------------------------------------------------------------------------------

    @Test
    fun freshWalletUsesTheGivenPassword() {
        val walletId = newWalletId()
        val kit = MoneroKit(context, newSeed(), restoreHeight, walletId, PASSWORD, WalletService(context), DEAD_NODE, false)
        runBlocking { kit.start(); kit.stop() }
        assertTrue("start did not create the wallet", keys(walletId).exists())
        assertTrue("a new wallet does not open with the given password", opens(walletId, PASSWORD))
        assertFalse("a new wallet opens with the empty password", opens(walletId, LEGACY))
    }

    @Test
    fun kitRefusesAShortPassword() {
        try {
            MoneroKit(context, newSeed(), restoreHeight, newWalletId(), "short", WalletService(context), DEAD_NODE, false)
            fail("a short password was accepted")
        } catch (_: IllegalArgumentException) {
        }
        try {
            MoneroKit(context, newSeed(), restoreHeight, newWalletId(), LEGACY, WalletService(context), DEAD_NODE, false)
            fail("the empty password was accepted")
        } catch (_: IllegalArgumentException) {
        }
    }

    // --- Migration --------------------------------------------------------------------------------------

    @Test
    fun legacyWalletMigratesAndOpensAtTheNextLaunch() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId)
        assertTrue(MoneroKit.opensWithLegacyPassword(context, walletId))

        // First launch of the new build: opens with the empty password and re-keys.
        assertEquals(address, openAndClose(walletId, PASSWORD))
        assertTrue("the file was not re-keyed", opens(walletId, PASSWORD))
        assertFalse("the empty password still opens the file", opens(walletId, LEGACY))
        assertFalse(MoneroKit.opensWithLegacyPassword(context, walletId))

        // Second launch: opens with the password, and the legacy password is not needed any more.
        assertEquals(address, openAndClose(walletId, PASSWORD))
        assertEquals(address, openAndClose(walletId, PASSWORD, legacy = null))
        assertFalse("wallet2 left a temp keys file", File("${keys(walletId)}.new").exists())
    }

    @Test
    fun kitStartMigratesALegacyWallet() {
        val walletId = newWalletId()
        val seed = newSeed()
        val address = makeLegacyWallet(seed, walletId)
        val kit = MoneroKit(context, seed, restoreHeight, walletId, PASSWORD, WalletService(context), DEAD_NODE, false)
        runBlocking { kit.start() }
        // The dead node fails the start, after the file opened.
        assertEquals(address, kit.checkedWalletFilePrimaryAddress)
        runBlocking { kit.stop() }
        assertTrue(WalletClosings.await(closeName(walletId), CLOSE_WAIT_MS))
        assertTrue(opens(walletId, PASSWORD))
        assertFalse(opens(walletId, LEGACY))
    }

    @Test
    fun failedRekeyLeavesTheLegacyWalletOpenable() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId)
        val keysBefore = keys(walletId).readBytes()

        // wallet2 writes `<keys>.new` next to the file: a read-only folder makes the re-key fail, as a full
        // disk would.
        val folder = keys(walletId).parentFile!!
        assertTrue(folder.setWritable(false))
        try {
            assertEquals("the wallet did not open after a failed re-key", address, openAndClose(walletId, PASSWORD))
        } finally {
            folder.setWritable(true)
        }
        assertArrayEquals("a failed re-key changed the keys file", keysBefore, keys(walletId).readBytes())
        assertTrue("the empty password no longer opens the file", opens(walletId, LEGACY))
        assertFalse(opens(walletId, PASSWORD))

        // The next open tries again and succeeds.
        assertEquals(address, openAndClose(walletId, PASSWORD))
        assertTrue(opens(walletId, PASSWORD))
        assertFalse(opens(walletId, LEGACY))
    }

    @Test
    fun eachWalletOfAMultiWalletInstallMigratesOnItsOwn() {
        val first = newWalletId()
        val second = newWalletId()
        val firstAddress = makeLegacyWallet(newSeed(), first)
        val secondAddress = makeLegacyWallet(newSeed(), second)

        // Only the wallet that opens is re-keyed.
        assertEquals(firstAddress, openAndClose(first, PASSWORD))
        assertTrue(opens(first, PASSWORD))
        assertTrue("the other wallet changed", opens(second, LEGACY))
        assertFalse(opens(second, PASSWORD))

        // The second wallet gets its own password.
        assertEquals(secondAddress, openAndClose(second, OTHER_PASSWORD))
        assertTrue(opens(second, OTHER_PASSWORD))
        assertFalse(opens(second, PASSWORD))
        assertFalse(opens(second, LEGACY))
        assertTrue(opens(first, PASSWORD))
        assertFalse(opens(first, OTHER_PASSWORD))

        assertEquals(firstAddress, openAndClose(first, PASSWORD, legacy = null))
        assertEquals(secondAddress, openAndClose(second, OTHER_PASSWORD, legacy = null))
    }

    @Test
    fun viewOnlyWalletMigrates() {
        val walletId = newWalletId()
        val seed = newSeed()
        val keys = MoneroKit.getKeys(seed)
        val address = MoneroKit.getAddress(seed, 0, 0)
        val wallet = WalletManager.getInstance().createWalletWithKeys(
            File(path(walletId)), LEGACY, "", restoreHeight, address, keys.privateViewKey, ""
        )
        assertTrue(wallet.status.errorString, wallet.status.isOk)
        assertTrue(wallet.isWatchOnly)
        wallet.close()
        assertTrue(opens(walletId, LEGACY))

        assertEquals(address, openAndClose(walletId, PASSWORD))
        assertTrue(opens(walletId, PASSWORD))
        assertFalse(opens(walletId, LEGACY))
    }

    @Test
    fun walletThatOpensWithNeitherPasswordIsKept() {
        val walletId = newWalletId()
        makeLegacyWallet(newSeed(), walletId)
        assertEquals(openAndClose(walletId, PASSWORD), openAndClose(walletId, PASSWORD))
        val before = keys(walletId).readBytes()

        // Neither the wrong password nor the empty one opens it: nothing opens, nothing changes.
        assertNull(openAndClose(walletId, OTHER_PASSWORD))
        assertArrayEquals(before, keys(walletId).readBytes())
        assertTrue("the cache was deleted", File(path(walletId)).exists())
        assertTrue(opens(walletId, PASSWORD))
    }

    // --- Tx keys (regtest) ------------------------------------------------------------------------------

    /**
     * The cache is the only holder of the per-transaction keys (a rescan cannot rebuild them): they must
     * survive the re-key. Sends from a legacy wallet on the local regtest chain, migrates, reads the key.
     */
    @Test
    fun txKeysSurviveTheMigration() {
        val regtest = Regtest.require()
        val walletId = newWalletId()
        val seed = newSeed()
        val tip = regtest.height()
        makeLegacyWallet(seed, walletId, height = tip)

        WalletManager.getInstance().setDaemon(NodeInfo.fromString(Regtest.WALLET_NODE))
        val wallet = WalletManager.getInstance().openWallet(path(walletId), LEGACY)
        val txId: String
        val txKey: String
        try {
            assertTrue(wallet.status.errorString, wallet.status.isOk)
            assertTrue(wallet.init(0, ""))
            wallet.setTrustedDaemon(true)
            regtest.fund(wallet.address, 2_000_000_000_000)
            regtest.mine(11)
            val deadline = System.currentTimeMillis() + 120_000
            while (wallet.unlockedBalance < 1_000_000_000_000 && System.currentTimeMillis() < deadline) {
                wallet.refresh()
                Thread.sleep(500)
            }
            assertTrue("the funding never unlocked (balance ${wallet.unlockedBalance})", wallet.unlockedBalance >= 1_000_000_000_000)

            val txData = TxData().apply {
                setDestination(regtest.faucetAddress)
                setAmount(100_000_000_000L)
                mixin = MoneroKit.MIXIN
                priority = PendingTransaction.Priority.Priority_Default
            }
            val pending = wallet.createTransaction(txData)
            assertEquals(pending.errorString, PendingTransaction.Status.Status_Ok, pending.status)
            // The pending transaction holds its id until the commit.
            txId = pending.firstTxId
            assertTrue(pending.errorString, pending.commit("", true))
            txKey = wallet.getTxKey(txId)
            assertTrue("no tx key before the migration", txKey.length == 64)
            wallet.disposePendingTransaction()
            assertTrue(wallet.store())
        } finally {
            wallet.close()
        }
        regtest.mine(1)
        assertTrue(opens(walletId, LEGACY))

        // The new build opens it, re-keys it, and the tx key is still there.
        val service = WalletService(context).also { services += it }
        val migrated = opened(service.openWallet(walletId, PASSWORD, LEGACY))
        assertEquals("the tx key changed in the migration", txKey, migrated.getTxKey(txId))
        service.stop()
        assertTrue(WalletClosings.await(closeName(walletId), CLOSE_WAIT_MS))
        assertTrue(opens(walletId, PASSWORD))
        assertFalse(opens(walletId, LEGACY))

        // Next launch: the password alone opens it, and the key is the same.
        val again = WalletService(context).also { services += it }
        val reopened = opened(again.openWallet(walletId, PASSWORD, null))
        assertEquals("the tx key is gone after a reopen", txKey, reopened.getTxKey(txId))
    }

    private fun <T> opened(value: T?): T {
        org.junit.Assert.assertNotNull("the wallet did not open", value)
        return value!!
    }

    /** The local regtest chain of `mo regtest`. No real funds. */
    private class Regtest(val faucetAddress: String) {
        companion object {
            private val HOST: String by lazy { InstrumentationRegistry.getArguments().getString("regtestHost").orEmpty() }
            val WALLET_NODE get() = "$HOST:18095"

            fun require(): Regtest {
                assumeTrue("needs -e regtestHost <host> (mo regtest status)", HOST.isNotEmpty())
                val address = runCatching {
                    rpc("http://$HOST:18081/json_rpc", "get_info", JSONObject())
                    rpc("http://$HOST:18095/json_rpc", "get_info", JSONObject())
                    rpc("http://$HOST:18083/json_rpc", "get_address", JSONObject()).getString("address")
                }.getOrNull()
                assumeTrue("the regtest chain is not running (mo regtest status)", address != null)
                return Regtest(address!!)
            }

            fun rpc(url: String, method: String, params: JSONObject): JSONObject {
                val connection = URL(url).openConnection() as HttpURLConnection
                connection.connectTimeout = 3_000
                connection.readTimeout = 120_000
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                val body = JSONObject().put("jsonrpc", "2.0").put("id", "0").put("method", method).put("params", params)
                connection.outputStream.use { it.write(body.toString().toByteArray()) }
                val response = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                response.optJSONObject("error")?.let { throw IllegalStateException("$method: $it") }
                return response.getJSONObject("result")
            }
        }

        fun height(): Long = rpc("http://$HOST:18081/json_rpc", "get_info", JSONObject()).getLong("height")

        fun fund(address: String, atomic: Long) {
            val destination = JSONObject().put("amount", atomic).put("address", address)
            rpc("http://$HOST:18083/json_rpc", "transfer", JSONObject().put("destinations", JSONArray().put(destination)).put("priority", 0))
        }

        fun mine(blocks: Int) {
            rpc("http://$HOST:18081/json_rpc", "generateblocks", JSONObject().put("amount_of_blocks", blocks).put("wallet_address", faucetAddress))
        }
    }
}
