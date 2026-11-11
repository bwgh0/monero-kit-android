package io.horizontalsystems.monerokit

import java.math.BigInteger

/**
 * Test-only: builds Monero addresses from raw keys, = base58(tag | spend | view [| payment ID] | first 4
 * bytes of keccak256 of those). Used for burn addresses in every form and network.
 */
object TestAddresses {

    // Address tags (cryptonote_config.h).
    const val MAINNET = 18
    const val MAINNET_INTEGRATED = 19
    const val MAINNET_SUBADDRESS = 42
    const val TESTNET = 53
    const val TESTNET_INTEGRATED = 54
    const val TESTNET_SUBADDRESS = 63
    const val STAGENET = 24
    const val STAGENET_INTEGRATED = 25
    const val STAGENET_SUBADDRESS = 36

    val ALL_TAGS = listOf(
        MAINNET, MAINNET_INTEGRATED, MAINNET_SUBADDRESS,
        TESTNET, TESTNET_INTEGRATED, TESTNET_SUBADDRESS,
        STAGENET, STAGENET_INTEGRATED, STAGENET_SUBADDRESS,
    )

    fun isIntegrated(tag: Int) = tag == MAINNET_INTEGRATED || tag == TESTNET_INTEGRATED || tag == STAGENET_INTEGRATED

    /** The canonical burn address: mainnet, both keys all zero. */
    const val CANONICAL_BURN =
        "41d7FXjswpK1111111111111111111111111111111111111111111111111111111111111111111111111111112KhNi4"

    /** "abbey" x25 (spend key 0): spend = identity point, view = Hs(0)*G. */
    const val ABBEY =
        "41fJjQDhryD11111111111111111111111111111111112N1GuTZeagfRbbKcALdcZev4QXGGuoLh2x36LhaxLSxCc2YDhi"

    /** A real mainnet address (wallet2 functional tests, the "velvet" seed). */
    const val VELVET =
        "42ey1afDFnn4886T7196doS9GPMzexD9gXpsZJDwVjeRVdFCSoHnv7KPbBeGpzJBzHRCAs9UxqeoyFQMYbqSWYTfJJQAWDm"

    /** The 8 small-order points of ed25519, canonical encodings (hex): order 1, 2, 4, 4, 8, 8, 8, 8. */
    val SMALL_ORDER_KEYS: List<ByteArray> = listOf(
        "0100000000000000000000000000000000000000000000000000000000000000",
        "ecffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff7f",
        "0000000000000000000000000000000000000000000000000000000000000000",
        "0000000000000000000000000000000000000000000000000000000000000080",
        "26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc05",
        "26e8958fc2b227b045c3f489f2ef98f0d5dfac05d3c63339b13802886d53fc85",
        "c7176a703d4dd84fba3c0b760d10670f2a2053fa2c39ccc64ec7fd7792ac037a",
        "c7176a703d4dd84fba3c0b760d10670f2a2053fa2c39ccc64ec7fd7792ac03fa",
    ).map { hex(it) }

    fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    fun address(tag: Int, spend: ByteArray, view: ByteArray, paymentId: ByteArray = ByteArray(8) { 0x5A }): String {
        var data = byteArrayOf(tag.toByte()) + spend + view
        if (isIntegrated(tag)) data += paymentId
        return base58(data + keccak256(data).copyOf(4))
    }

    /** The spend and view keys of [address] (its raw bytes, no checks). */
    fun keysOf(address: String): Pair<ByteArray, ByteArray> {
        val data = MoneroAddress.Base58.decode(address)!!
        return data.copyOfRange(1, 33) to data.copyOfRange(33, 65)
    }

    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val ENCODED_BLOCK_SIZES = intArrayOf(0, 2, 3, 5, 6, 7, 9, 10, 11)
    private val FIFTY_EIGHT: BigInteger = BigInteger.valueOf(58)

    /** Monero base58: 8-byte blocks, each a fixed number of characters. */
    fun base58(data: ByteArray): String {
        val out = StringBuilder()
        for (start in data.indices step 8) {
            val block = data.copyOfRange(start, minOf(start + 8, data.size))
            val chars = CharArray(ENCODED_BLOCK_SIZES[block.size]) { ALPHABET[0] }
            var num = BigInteger(1, block)
            var i = chars.size - 1
            while (num.signum() > 0) {
                val (quotient, remainder) = num.divideAndRemainder(FIFTY_EIGHT)
                chars[i--] = ALPHABET[remainder.toInt()]
                num = quotient
            }
            out.append(chars)
        }
        return out.toString()
    }

    private val ROUND_CONSTANTS: LongArray = listOf(
        0x0000000000000001uL, 0x0000000000008082uL, 0x800000000000808AuL, 0x8000000080008000uL,
        0x000000000000808BuL, 0x0000000080000001uL, 0x8000000080008081uL, 0x8000000000008009uL,
        0x000000000000008AuL, 0x0000000000000088uL, 0x0000000080008009uL, 0x000000008000000AuL,
        0x000000008000808BuL, 0x800000000000008BuL, 0x8000000000008089uL, 0x8000000000008003uL,
        0x8000000000008002uL, 0x8000000000000080uL, 0x000000000000800AuL, 0x800000008000000AuL,
        0x8000000080008081uL, 0x8000000000008080uL, 0x0000000080000001uL, 0x8000000080008008uL,
    ).map { it.toLong() }.toLongArray()

    private val ROTATIONS = intArrayOf(
        0, 1, 62, 28, 27,
        36, 44, 6, 55, 20,
        3, 10, 43, 25, 39,
        41, 45, 15, 21, 8,
        18, 2, 61, 56, 14,
    )

    /** Keccak-256 as Monero uses it (cn_fast_hash): the original padding (0x01), not SHA3. */
    fun keccak256(input: ByteArray): ByteArray {
        val rate = 136
        val padded = ByteArray((input.size / rate + 1) * rate)
        input.copyInto(padded)
        padded[input.size] = (padded[input.size].toInt() xor 0x01).toByte()
        padded[padded.size - 1] = (padded[padded.size - 1].toInt() xor 0x80).toByte()
        val state = LongArray(25)
        for (offset in padded.indices step rate) {
            for (lane in 0 until rate / 8) state[lane] = state[lane] xor readLane(padded, offset + lane * 8)
            keccakF(state)
        }
        return ByteArray(32) { (state[it / 8] ushr (8 * (it % 8))).toByte() }
    }

    private fun readLane(bytes: ByteArray, offset: Int): Long {
        var lane = 0L
        for (i in 7 downTo 0) lane = (lane shl 8) or (bytes[offset + i].toLong() and 0xFF)
        return lane
    }

    private fun keccakF(a: LongArray) {
        val c = LongArray(5)
        val b = LongArray(25)
        for (round in 0 until 24) {
            for (x in 0 until 5) c[x] = a[x] xor a[x + 5] xor a[x + 10] xor a[x + 15] xor a[x + 20]
            for (x in 0 until 5) {
                val d = c[(x + 4) % 5] xor java.lang.Long.rotateLeft(c[(x + 1) % 5], 1)
                for (y in 0 until 5) a[x + 5 * y] = a[x + 5 * y] xor d
            }
            for (x in 0 until 5) for (y in 0 until 5) {
                b[y + 5 * ((2 * x + 3 * y) % 5)] = java.lang.Long.rotateLeft(a[x + 5 * y], ROTATIONS[x + 5 * y])
            }
            for (x in 0 until 5) for (y in 0 until 5) {
                a[x + 5 * y] = b[x + 5 * y] xor (b[(x + 1) % 5 + 5 * y].inv() and b[(x + 2) % 5 + 5 * y])
            }
            a[0] = a[0] xor ROUND_CONSTANTS[round]
        }
    }
}
