package io.horizontalsystems.monerokit

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.horizontalsystems.hdwalletkit.Mnemonic
import io.horizontalsystems.monerokit.model.WalletManager
import io.horizontalsystems.monerokit.util.Helper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.math.BigInteger
import java.util.UUID

/**
 * MoneroKit.signMessage against a real wallet2, offline. Each test makes throwaway wallets from fresh random
 * seeds in this test's own files folder and deletes them after. Nothing connects to a node.
 */
@RunWith(AndroidJUnit4::class)
class MessageSigningTest {

    companion object {
        private const val TAG = "MessageSigningTest"
        private const val DEAD_NODE = "localhost:18081"

        // A handles message: "<tag>:<hex of a 32-byte SHA-256>". This hash is SHA-256("abc").
        private const val MESSAGE = "oah/genesis/v1:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

        // Subaddress (0,1) of a throwaway stagenet wallet. Never send funds to it.
        private const val STAGENET_SUBADDRESS =
            "78gp4oustTsEEArRTQmHsa1o9rtzt7aKwhchC6nfDiXhf34gq3eefHZWV5BSWS9EsU5XgPVwUs32bBy4MnDCy4mbBj2gqaj"

        private const val PAYMENT_ID = "0123456789abcdef"
        private const val BASE58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val restoreHeight = MoneroKit.restoreHeightForNewWallet()
    private val services = mutableListOf<WalletService>()
    private val walletIds = mutableListOf<String>()

    @After
    fun tearDown() {
        services.forEach { it.stop() }
        walletIds.forEach { walletId ->
            MoneroKit.deleteWallet(context, walletId)
            assertFalse(File(Helper.getWalletRoot(context), "$walletId.keys").exists())
        }
    }

    @Test
    fun subaddressSignatureIsSigV2AndPassesTheSelfCheck() {
        val seed = newSeed()
        val (kit, _) = openWallet(seed)
        val subaddress = kit.addSubaddress()
        assertNotNull(subaddress)
        assertEquals(1, subaddress!!.addressIndex)

        val signature = kit.signMessage(MESSAGE, subaddress.address)
        // "SigV2", then the base58 of the 64-byte signature: 8 full blocks of 11 characters.
        assertTrue(signature, signature.startsWith("SigV2"))
        assertEquals(5 + 88, signature.length)
        // The triple for the monero-wallet-cli cross-check on the host.
        Log.i(TAG, "interop message=$MESSAGE subaddress=${subaddress.address} signature=$signature")

        // wallet2 takes a new random nonce for each signature, and each one passes the self-check.
        assertNotEquals(signature, kit.signMessage(MESSAGE, subaddress.address))

        // wallet2 also knows the subaddresses in its lookahead, before the kit creates them.
        assertTrue(kit.signMessage(MESSAGE, MoneroKit.getAddress(seed, 0, 7)).startsWith("SigV2"))
    }

    @Test
    fun messageOutsidePrintableAsciiOrOver1024BytesRefuses() {
        val (kit, _) = openWallet(newSeed())
        val subaddress = kit.addSubaddress()!!.address
        val refused = listOf(
            "héllo",
            "a\u0000b",
            "tab\there",
            "line\n",
            "\u007f",
            "😀",
            "a".repeat(1025),
        )
        refused.forEach { message ->
            val error = runCatching { kit.signMessage(message, subaddress) }.exceptionOrNull()
            assertTrue("${message.take(16)}: got $error", error is SignMessageException.InvalidMessage)
        }
        // The edges sign: 1024 bytes, each printable character, and the empty message.
        listOf("a".repeat(1024), (' '..'~').joinToString(""), "").forEach { message ->
            assertTrue(kit.signMessage(message, subaddress).startsWith("SigV2"))
        }
    }

    @Test
    fun viewOnlyWalletRefuses() {
        val seed = newSeed()
        val keys = MoneroKit.getKeys(seed)
        val primary = MoneroKit.getAddress(seed, 0, 0)
        val walletId = newWalletId()
        val created = WalletManager.getInstance().createWalletWithKeys(
            Helper.getWalletFile(context, walletId), "", "", restoreHeight, primary, keys.privateViewKey, ""
        )
        assertTrue(created.status.errorString, created.status.isOk)
        created.close()
        val service = WalletService(context).also { services += it }
        val wallet = service.openWallet(walletId, "")
        assertNotNull(wallet)
        assertTrue(wallet!!.isWatchOnly)
        val kit = MoneroKit(
            context, Seed.WatchOnly(primary, keys.privateViewKey), restoreHeight, walletId, service, DEAD_NODE, false
        )

        // A view-only wallet derives its subaddresses, but it has no spend key to sign with.
        val subaddress = MoneroKit.getAddress(seed, 0, 1)
        assertEquals(subaddress, kit.getSubaddress(0, 1)?.address)
        val error = runCatching { kit.signMessage(MESSAGE, subaddress) }.exceptionOrNull()
        assertTrue("got $error", error is SignMessageException.ViewOnlyWallet)

        // Why the kit refuses first: past the kit's checks, wallet2 signs with no error and only the
        // self-check catches the bad signature.
        val unchecked = service.signMessage(MESSAGE, subaddress) {}
        assertNotNull(unchecked)
        assertTrue(unchecked!!.signature.startsWith("SigV2"))
        assertFalse(unchecked.verified)
    }

    @Test
    fun addressThatIsNotASubaddressOfThisWalletRefuses() {
        val (kit, service) = openWallet(newSeed())
        val own = kit.addSubaddress()!!.address
        val primary = kit.seedPrimaryAddress()
        val cases = linkedMapOf(
            "another wallet's subaddress" to MoneroKit.getAddress(newSeed(), 0, 1),
            "the primary address" to primary,
            "an integrated address" to service.wallet!!.getIntegratedAddress(PAYMENT_ID),
            "a stagenet subaddress" to STAGENET_SUBADDRESS,
            "a bad checksum" to own.dropLast(1) + (if (own.last() == '1') '2' else '1'),
            "not an address" to "hello",
            "nothing" to "",
        )
        cases.forEach { (case, address) ->
            val error = runCatching { kit.signMessage(MESSAGE, address) }.exceptionOrNull()
            assertTrue("$case: got $error", error is SignMessageException.NotOwnSubaddress)
        }

        // wallet2 would sign this one with the primary spend key. The kit refuses it before wallet2 sees it
        // (the checksum is the primary address's, so wallet2 would refuse it for that).
        val error = runCatching { kit.signMessage(MESSAGE, withTag(primary, 42)) }.exceptionOrNull()
        assertTrue("got $error", error is SignMessageException.NotOwnSubaddress)
        assertTrue(error?.message, error?.message.orEmpty().endsWith("the primary spend key"))
    }

    @Test
    fun olderWallet2ErrorDoesNotBlockTheNextSign() {
        val (kit, service) = openWallet(newSeed())
        val own = kit.addSubaddress()!!.address
        val foreign = MoneroKit.getAddress(newSeed(), 0, 1)

        // wallet2 keeps the error status of a failed sign (and of a failed refresh): signMessage clears nothing.
        repeat(2) {
            val error = runCatching { kit.signMessage(MESSAGE, foreign) }.exceptionOrNull()
            assertTrue("got $error", error is SignMessageException.NotOwnSubaddress)
        }
        assertFalse(service.wallet!!.status.isOk)
        assertTrue(kit.signMessage(MESSAGE, own).startsWith("SigV2"))
        assertFalse(service.wallet!!.status.isOk)
    }

    @Test
    fun noOpenWalletRefusesAfterTheMessageCheck() {
        val seed = newSeed()
        val kit = MoneroKit(context, seed, restoreHeight, newWalletId(), WalletService(context), DEAD_NODE, false)
        val subaddress = MoneroKit.getAddress(seed, 0, 1)
        val error = runCatching { kit.signMessage(MESSAGE, subaddress) }.exceptionOrNull()
        assertTrue("got $error", error is SignMessageException.WalletNotOpen)
        val invalid = runCatching { kit.signMessage("café", subaddress) }.exceptionOrNull()
        assertTrue("got $invalid", invalid is SignMessageException.InvalidMessage)
    }

    @Test
    fun base58DecodeMatchesWallet2() {
        val (kit, service) = openWallet(newSeed())
        val wallet = service.wallet!!
        val primary = kit.seedPrimaryAddress()
        val decoded = MessageSigning.decodeBase58(primary)!!
        assertEquals(69, decoded.size)
        assertEquals(18, decoded[0].toInt())
        assertEquals(wallet.publicSpendKey, decoded.copyOfRange(1, 33).toRawHexString())
        assertEquals(wallet.publicViewKey, decoded.copyOfRange(33, 65).toRawHexString())
        assertEquals(primary, encodeBase58(decoded))

        val subaddress = MessageSigning.decodeBase58(kit.addSubaddress()!!.address)!!
        assertEquals(69, subaddress.size)
        assertEquals(42, subaddress[0].toInt())
        val integrated = MessageSigning.decodeBase58(wallet.getIntegratedAddress(PAYMENT_ID))!!
        assertEquals(77, integrated.size)
        assertEquals(19, integrated[0].toInt())

        assertNull(MessageSigning.decodeBase58("0OIl"))
        assertNull(MessageSigning.decodeBase58("1"))
        assertNull(MessageSigning.decodeBase58("zzzzzzzzzzz"))
    }

    private fun newSeed(): Seed.Electrum =
        Seed.Bip39(Mnemonic().generate(Mnemonic.EntropyStrength.VeryHigh), "").toElectrum()

    private fun newWalletId(): String = "test-${UUID.randomUUID()}".also { walletIds += it }

    // The kit and its service, with the wallet file open and no node. As MoneroKit.createWalletIfNotExists
    // does: keys file only, and the first open writes a fresh cache.
    private fun openWallet(seed: Seed.Electrum): Pair<MoneroKit, WalletService> {
        val walletId = newWalletId()
        val file = Helper.getWalletFile(context, walletId)
        val created = WalletManager.getInstance()
            .recoveryWallet(file, "", seed.mnemonic.joinToString(" "), seed.passphrase, restoreHeight)
        assertTrue(created.status.errorString, created.status.isOk)
        created.close()
        file.delete()
        val service = WalletService(context).also { services += it }
        assertNotNull(service.openWallet(walletId, ""))
        return MoneroKit(context, seed, restoreHeight, walletId, service, DEAD_NODE, false) to service
    }

    // The bytes of [address] under another tag. The checksum stays the old one.
    private fun withTag(address: String, tag: Int): String {
        val bytes = MessageSigning.decodeBase58(address)!!
        bytes[0] = tag.toByte()
        return encodeBase58(bytes)
    }

    // Monero's base58: blocks of 8 bytes in 11 characters each, and a shorter last block.
    private fun encodeBase58(bytes: ByteArray): String {
        val blockChars = intArrayOf(0, 2, 3, 5, 6, 7, 9, 10, 11)
        val out = StringBuilder()
        bytes.toList().chunked(8).forEach { block ->
            var value = BigInteger(1, block.toByteArray())
            val chars = CharArray(blockChars[block.size]) { '1' }
            var i = chars.size - 1
            while (value.signum() > 0) {
                val (quotient, remainder) = value.divideAndRemainder(BigInteger.valueOf(58))
                chars[i--] = BASE58[remainder.toInt()]
                value = quotient
            }
            out.append(chars)
        }
        return out.toString()
    }
}
