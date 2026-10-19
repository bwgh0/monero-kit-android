package io.horizontalsystems.monerokit

import io.horizontalsystems.monerokit.model.NetworkType
import io.horizontalsystems.monerokit.model.Wallet
import java.io.ByteArrayOutputStream
import java.math.BigInteger

/**
 * Why [MoneroKit.signMessage] gave no signature. The kit checks the message first, then that a wallet is
 * open, the wallet type, the address, and last wallet2's result. Each case is an IllegalStateException, as
 * the kit's other errors are.
 */
sealed class SignMessageException(message: String) : IllegalStateException(message) {

    /** The message has a character outside printable ASCII (0x20 to 0x7E, so no NUL), or more than 1024 bytes. */
    class InvalidMessage(reason: String) : SignMessageException("Invalid message: $reason")

    /** No wallet is open. */
    class WalletNotOpen : SignMessageException("No wallet is open")

    /** A hardware wallet (Trezor, Ledger) keeps its spend key on the device. v1 does not sign with it. */
    class HardwareWallet : SignMessageException("A hardware wallet cannot sign messages")

    /** A view-only wallet has no spend key. */
    class ViewOnlyWallet : SignMessageException("A view-only wallet cannot sign messages")

    /**
     * The address is not a subaddress of this wallet. The primary address, an integrated address, an address
     * of another network or of another wallet, and text that is not an address are all refused.
     */
    class NotOwnSubaddress(reason: String) : SignMessageException("Not a subaddress of this wallet: $reason")

    /** wallet2 reported an error and signed nothing. [walletError] is wallet2's text. */
    class WalletError(val walletError: String) : SignMessageException("wallet2 error: $walletError")

    /** wallet2's result does not start with "SigV2". */
    class NotSigV2 : SignMessageException("wallet2 did not return a SigV2 signature")

    /** wallet2's verify does not accept the new signature for the same address. */
    class SelfCheckFailed : SignMessageException("The signature failed its self-check")
}

/**
 * The rules of [MoneroKit.signMessage]. Handles records sign the ASCII text "<tag>:<64 lowercase hex>", so
 * the message is printable ASCII: the JNI bridge then hands wallet2 exactly the bytes of the Java string.
 */
internal object MessageSigning {

    const val MAX_MESSAGE_BYTES = 1024

    private const val SIGNATURE_PREFIX = "SigV2"

    // wallet2's status errors when the address is not one of this wallet's (WalletImpl::signMessage).
    private val NOT_OWN_ADDRESS_ERRORS = setOf("Failed to parse address", "Address doesn't belong to the wallet")

    // A standard address or a subaddress: a 1-byte tag (all 3 networks), 2 public keys, a 4-byte checksum.
    private const val KEY_BYTES = 32
    private const val ADDRESS_BYTES = 1 + 2 * KEY_BYTES + 4

    fun sign(walletService: WalletService, message: String, subaddress: String): String {
        checkMessage(message)
        val signed = try {
            walletService.signMessage(message, subaddress) { wallet -> checkWallet(wallet, subaddress) }
        } catch (e: SignMessageException) {
            throw e
        } catch (e: IllegalStateException) {
            val error = e.message.orEmpty()
            throw if (error in NOT_OWN_ADDRESS_ERRORS) {
                SignMessageException.NotOwnSubaddress(error)
            } else {
                SignMessageException.WalletError(error)
            }
        }
        if (signed == null) throw SignMessageException.WalletNotOpen()
        if (!signed.signature.startsWith(SIGNATURE_PREFIX)) throw SignMessageException.NotSigV2()
        if (!signed.verified) throw SignMessageException.SelfCheckFailed()
        return signed.signature
    }

    fun checkMessage(message: String) {
        val bad = message.indexOfFirst { it !in ' '..'~' }
        if (bad >= 0) {
            val what = if (message[bad] == '\u0000') "a NUL" else "a character outside printable ASCII"
            throw SignMessageException.InvalidMessage("$what at index $bad")
        }
        // Printable ASCII has one byte per character.
        if (message.length > MAX_MESSAGE_BYTES) {
            throw SignMessageException.InvalidMessage("${message.length} bytes, more than $MAX_MESSAGE_BYTES")
        }
    }

    // wallet2 signs with the primary spend key for the primary address, for an integrated address and for any
    // address whose spend key is the primary one, and its verify then accepts the result. So the kit accepts
    // only the subaddress encoding of the wallet's network, with a spend key other than the primary one. wallet2
    // checks the rest: the checksum, the keys, and that the address is this wallet's.
    private fun checkWallet(wallet: Wallet, address: String) {
        if (wallet.deviceType != Wallet.Device.Software) throw SignMessageException.HardwareWallet()
        if (wallet.isWatchOnly) throw SignMessageException.ViewOnlyWallet()
        val decoded = decodeBase58(address)
            ?: throw SignMessageException.NotOwnSubaddress("not a Monero address")
        if (decoded.size != ADDRESS_BYTES || (decoded[0].toInt() and 0xff) != subaddressTag(wallet.networkType)) {
            throw SignMessageException.NotOwnSubaddress("not a subaddress of this network")
        }
        val spendKey = decoded.copyOfRange(1, 1 + KEY_BYTES).toRawHexString()
        if (spendKey.equals(wallet.publicSpendKey, ignoreCase = true)) {
            throw SignMessageException.NotOwnSubaddress("the primary spend key")
        }
    }

    // CRYPTONOTE_PUBLIC_SUBADDRESS_BASE58_PREFIX of each network (src/cryptonote_config.h).
    private fun subaddressTag(networkType: NetworkType?): Int = when (networkType) {
        NetworkType.NetworkType_Mainnet -> 42
        NetworkType.NetworkType_Testnet -> 63
        NetworkType.NetworkType_Stagenet -> 36
        null -> -1
    }

    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val BASE = BigInteger.valueOf(58)
    private const val FULL_BLOCK_CHARS = 11

    // Characters for a block of 0 to 8 bytes. A full block is 8 bytes in 11 characters.
    private val ENCODED_BLOCK_SIZES = intArrayOf(0, 2, 3, 5, 6, 7, 9, 10, 11)

    /**
     * Monero's base58 (src/common/base58.cpp): blocks of 8 bytes in 11 characters each, and a shorter last
     * block. Null when [text] is not valid base58. It does not check an address checksum.
     */
    internal fun decodeBase58(text: String): ByteArray? {
        val out = ByteArrayOutputStream(text.length)
        var start = 0
        while (start < text.length) {
            val chars = minOf(FULL_BLOCK_CHARS, text.length - start)
            val bytes = ENCODED_BLOCK_SIZES.indexOf(chars)
            if (bytes <= 0) return null
            var value = BigInteger.ZERO
            for (i in start until start + chars) {
                val digit = ALPHABET.indexOf(text[i])
                if (digit < 0) return null
                value = value.multiply(BASE).add(BigInteger.valueOf(digit.toLong()))
            }
            if (value.bitLength() > bytes * 8) return null
            // Big-endian, maybe with a leading sign byte: keep the low [bytes] bytes, zero-padded on the left.
            val raw = value.toByteArray()
            for (i in 0 until bytes) {
                val from = raw.size - bytes + i
                out.write(if (from >= 0) raw[from].toInt() else 0)
            }
            start += chars
        }
        return out.toByteArray()
    }
}
