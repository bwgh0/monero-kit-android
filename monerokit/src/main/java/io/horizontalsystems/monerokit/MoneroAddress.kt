package io.horizontalsystems.monerokit

import java.math.BigInteger

/**
 * The two public keys of a Monero address, read from its base58 text. Pure Kotlin (no wallet2): wallet2's
 * address check (checksum and network) stays the authority on whether an address is well formed.
 *
 * wallet2 accepts an address whose spend or view key is a small-order point: the all-zero key (the
 * well-known burn address 41d7FX...2KhNi4), the identity (the key of private key 0, the "abbey" seed) and
 * the other points of order 2, 4 or 8. Money sent there is lost, or anyone can spend it. [isBurnAddress]
 * finds them in every form (standard, integrated, subaddress) on every network.
 */
object MoneroAddress {

    enum class Network { MAINNET, TESTNET, STAGENET }

    enum class Kind { STANDARD, INTEGRATED, SUBADDRESS }

    class Decoded(val network: Network, val kind: Kind, val spendKey: ByteArray, val viewKey: ByteArray) {
        /** True when the spend key or the view key is a small-order point (see [MoneroAddress]). */
        val hasBurnKey: Boolean get() = isSmallOrder(spendKey) || isSmallOrder(viewKey)
    }

    // Address tags (cryptonote_config.h). Each is below 0x80, so its varint is one byte.
    private val TAGS: Map<Int, Pair<Network, Kind>> = mapOf(
        18 to (Network.MAINNET to Kind.STANDARD),
        19 to (Network.MAINNET to Kind.INTEGRATED),
        42 to (Network.MAINNET to Kind.SUBADDRESS),
        53 to (Network.TESTNET to Kind.STANDARD),
        54 to (Network.TESTNET to Kind.INTEGRATED),
        63 to (Network.TESTNET to Kind.SUBADDRESS),
        24 to (Network.STAGENET to Kind.STANDARD),
        25 to (Network.STAGENET to Kind.INTEGRATED),
        36 to (Network.STAGENET to Kind.SUBADDRESS),
    )

    private const val KEY_SIZE = 32
    private const val PAYMENT_ID_SIZE = 8
    private const val CHECKSUM_SIZE = 4

    /** The tag, the two keys (an integrated address also has its payment ID), then the checksum. */
    fun decode(address: String): Decoded? {
        val data = Base58.decode(address) ?: return null
        if (data.isEmpty()) return null
        val (network, kind) = TAGS[data[0].toInt() and 0xFF] ?: return null
        val size = 1 + 2 * KEY_SIZE + (if (kind == Kind.INTEGRATED) PAYMENT_ID_SIZE else 0) + CHECKSUM_SIZE
        if (data.size != size) return null
        return Decoded(
            network,
            kind,
            spendKey = data.copyOfRange(1, 1 + KEY_SIZE),
            viewKey = data.copyOfRange(1 + KEY_SIZE, 1 + 2 * KEY_SIZE)
        )
    }

    /** True when [address] decodes and one of its keys is a small-order point: money sent there is lost. */
    fun isBurnAddress(address: String): Boolean = decode(address)?.hasBurnKey == true

    /**
     * True when a send may go to [address] as far as its keys go: it decodes, and neither key is a
     * small-order point. False for text that does not decode, so a send fails closed.
     */
    fun hasSpendableKeys(address: String): Boolean = decode(address)?.hasBurnKey == false

    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))

    // The y of the points of order 8: (0x26e8958f...05, little-endian) and p minus it.
    private val Y_ORDER_8 = BigInteger("2707385501144840649318225287225658788936804267575313519463743609750303402022")

    /**
     * The y coordinates of the 8 small-order points of ed25519: 1 (the identity), p - 1 (order 2),
     * 0 (order 4, also the all-zero key) and the two of order 8. The sign bit of x is ignored, and y is
     * taken mod p, so every encoding of these points matches (also ones wallet2 would refuse).
     */
    private val SMALL_ORDER_Y: Set<BigInteger> = setOf(
        BigInteger.ZERO,
        BigInteger.ONE,
        P.subtract(BigInteger.ONE),
        Y_ORDER_8,
        P.subtract(Y_ORDER_8),
    )

    internal fun isSmallOrder(key: ByteArray): Boolean {
        if (key.size != KEY_SIZE) return true
        val littleEndian = key.copyOf()
        littleEndian[KEY_SIZE - 1] = (littleEndian[KEY_SIZE - 1].toInt() and 0x7F).toByte()
        val y = BigInteger(1, littleEndian.reversedArray()).mod(P)
        return y in SMALL_ORDER_Y
    }

    /** Monero base58: 8-byte blocks, each written as 11 characters (a shorter last block in fewer). */
    internal object Base58 {
        private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        private const val FULL_BLOCK_SIZE = 8
        private const val FULL_ENCODED_BLOCK_SIZE = 11

        // Characters for a block of 0..8 bytes.
        private val ENCODED_BLOCK_SIZES = intArrayOf(0, 2, 3, 5, 6, 7, 9, 10, 11)
        private val FIFTY_EIGHT: BigInteger = BigInteger.valueOf(58)

        fun decode(text: String): ByteArray? {
            val fullBlocks = text.length / FULL_ENCODED_BLOCK_SIZE
            val lastEncoded = text.length % FULL_ENCODED_BLOCK_SIZE
            val lastSize = ENCODED_BLOCK_SIZES.indexOf(lastEncoded)
            if (lastSize < 0) return null
            val out = ByteArray(fullBlocks * FULL_BLOCK_SIZE + lastSize)
            for (block in 0..fullBlocks) {
                val size = if (block < fullBlocks) FULL_BLOCK_SIZE else lastSize
                if (size == 0) continue
                val start = block * FULL_ENCODED_BLOCK_SIZE
                val chars = text.substring(start, start + ENCODED_BLOCK_SIZES[size])
                val bytes = decodeBlock(chars, size) ?: return null
                bytes.copyInto(out, block * FULL_BLOCK_SIZE)
            }
            return out
        }

        private fun decodeBlock(chars: String, size: Int): ByteArray? {
            var value = BigInteger.ZERO
            for (c in chars) {
                val digit = ALPHABET.indexOf(c)
                if (digit < 0) return null
                value = value.multiply(FIFTY_EIGHT).add(BigInteger.valueOf(digit.toLong()))
            }
            // wallet2 refuses a block whose value does not fit its bytes.
            if (value.bitLength() > size * 8) return null
            val bigEndian = value.toByteArray()
            val out = ByteArray(size)
            for (i in bigEndian.indices) {
                val position = size - (bigEndian.size - i)
                if (position >= 0) out[position] = bigEndian[i]
            }
            return out
        }
    }
}
