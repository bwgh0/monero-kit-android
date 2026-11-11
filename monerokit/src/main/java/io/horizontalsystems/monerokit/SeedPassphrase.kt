package io.horizontalsystems.monerokit

import io.horizontalsystems.monerokit.util.KeyStoreHelper
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.text.Normalizer

/**
 * Seed passphrase derivations, in memory: no wallet and no files, so a
 * passphrase never reaches the disk. Port of iOS MoneroKit `SeedPassphrase`.
 * Each one is the reference tool's own definition:
 *
 * - 25 words: the wallet2 seed offset (`cryptonote::decrypt_key`), as
 *   monero-wallet-cli and Feather restore a seed with an offset:
 *   `sc_reduce32(sc_sub(key, cn_slow_hash(passphrase)))`, the passphrase as
 *   its raw UTF-8 bytes (not normalized).
 * - 16 words: the app's Polyseed port does `polyseed_crypt`; a plain
 *   Polyseed with a passphrase (Feather) is this offset on its keygen key.
 * - 24 words: the BIP39 passphrase in the PBKDF2 salt ("mnemonic" +
 *   NFKD(passphrase)), then the pinned m/44'/128'/0'/0/0 path.
 *
 * The goldens in SeedPassphraseTest (unit) and SeedPassphraseNativeTest
 * (device) pin each one against the iOS kit's goldens (monero-wallet-rpc,
 * the polyseed library, the BIP39 "TREZOR" vector).
 */
object SeedPassphrase {

    /**
     * The longest passphrase, in UTF-8 bytes, as typed or in its NFKD form.
     * One cap for every seed type: the Polyseed library cannot take more
     * (it normalizes into a 360-byte buffer).
     */
    const val BYTE_LIMIT = 256

    /** The group order l = 2^252 + 27742317777372353535851937790883648493. */
    private val L: BigInteger =
        BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))

    /** True when [passphrase] is over [BYTE_LIMIT] bytes, as typed or in its NFKD form. */
    fun isTooLong(passphrase: String): Boolean =
        passphrase.toByteArray(StandardCharsets.UTF_8).size > BYTE_LIMIT ||
            nfkd(passphrase).toByteArray(StandardCharsets.UTF_8).size > BYTE_LIMIT

    /** The NFKD form, as the Polyseed library and BIP39 read a passphrase. */
    fun nfkd(passphrase: String): String = Normalizer.normalize(passphrase, Normalizer.Form.NFKD)

    /**
     * The wallet2 seed offset: `sc_reduce32(sc_sub(spendKey, cn_slow_hash(passphrase)))`,
     * 32 little-endian bytes. [spendKey] is the key as the words encode it
     * (words_to_bytes, or polyseed_keygen), before wallet2 reduces it.
     *
     * Null when [spendKey] is not 32 bytes, when [passphrase] is empty
     * (wallet2 applies no offset for an empty one), or on a native error.
     * Runs CryptoNight (2 MB, tens of milliseconds): call off Main.
     */
    fun seedOffset(spendKey: ByteArray, passphrase: String): ByteArray? =
        seedOffset(spendKey, passphrase) { KeyStoreHelper.slowHash(it, 0) }

    /** [seedOffset] with the hash given ([slowHash] is CryptoNight variant 0 in the app). */
    internal fun seedOffset(spendKey: ByteArray, passphrase: String, slowHash: (ByteArray) -> ByteArray?): ByteArray? {
        if (spendKey.size != 32 || passphrase.isEmpty()) return null
        val bytes = passphrase.toByteArray(StandardCharsets.UTF_8)
        val hash = try {
            slowHash(bytes)
        } finally {
            bytes.fill(0)
        }
        if (hash == null || hash.size != 32) {
            hash?.fill(0)
            return null
        }
        val difference = scSub(spendKey, hash)
        hash.fill(0)
        return reduce32(difference).also { difference.fill(0) }
    }

    /**
     * The 25 English legacy words of a BIP39 phrase with a passphrase: the
     * passphrase goes into the PBKDF2 salt in its NFKD form (BIP39). [mnemonic]
     * is the phrase in the kit's form (NFKD list words). Null when it does not
     * convert. Runs PBKDF2-HMAC-SHA512 (2048 rounds): call off Main.
     */
    fun bip39LegacyWords(mnemonic: List<String>, passphrase: String): List<String>? =
        CakeWalletStyleConverter.getLegacySeedFromBip39(mnemonic, passphrase)

    /**
     * ref10 `sc_sub` (monero src/crypto/crypto-ops.c), limb for limb: (a - b) mod l
     * for any 32-byte a and b. wallet2's `decrypt_key` passes the raw CryptoNight
     * hash, which is mostly >= l, and a key that may be unreduced.
     */
    internal fun scSub(a: ByteArray, b: ByteArray): ByteArray {
        require(a.size == 32 && b.size == 32) { "sc_sub needs 32-byte inputs" }
        val m = 2097151L
        var s0 = (m and load3(a, 0)) - (m and load3(b, 0))
        var s1 = (m and (load4(a, 2) shr 5)) - (m and (load4(b, 2) shr 5))
        var s2 = (m and (load3(a, 5) shr 2)) - (m and (load3(b, 5) shr 2))
        var s3 = (m and (load4(a, 7) shr 7)) - (m and (load4(b, 7) shr 7))
        var s4 = (m and (load4(a, 10) shr 4)) - (m and (load4(b, 10) shr 4))
        var s5 = (m and (load3(a, 13) shr 1)) - (m and (load3(b, 13) shr 1))
        var s6 = (m and (load4(a, 15) shr 6)) - (m and (load4(b, 15) shr 6))
        var s7 = (m and (load3(a, 18) shr 3)) - (m and (load3(b, 18) shr 3))
        var s8 = (m and load3(a, 21)) - (m and load3(b, 21))
        var s9 = (m and (load4(a, 23) shr 5)) - (m and (load4(b, 23) shr 5))
        var s10 = (m and (load3(a, 26) shr 2)) - (m and (load3(b, 26) shr 2))
        var s11 = (load4(a, 28) shr 7) - (load4(b, 28) shr 7)
        var s12 = 0L
        var carry: Long
        val round = 1L shl 20

        carry = (s0 + round) shr 21; s1 += carry; s0 -= carry shl 21
        carry = (s2 + round) shr 21; s3 += carry; s2 -= carry shl 21
        carry = (s4 + round) shr 21; s5 += carry; s4 -= carry shl 21
        carry = (s6 + round) shr 21; s7 += carry; s6 -= carry shl 21
        carry = (s8 + round) shr 21; s9 += carry; s8 -= carry shl 21
        carry = (s10 + round) shr 21; s11 += carry; s10 -= carry shl 21

        carry = (s1 + round) shr 21; s2 += carry; s1 -= carry shl 21
        carry = (s3 + round) shr 21; s4 += carry; s3 -= carry shl 21
        carry = (s5 + round) shr 21; s6 += carry; s5 -= carry shl 21
        carry = (s7 + round) shr 21; s8 += carry; s7 -= carry shl 21
        carry = (s9 + round) shr 21; s10 += carry; s9 -= carry shl 21
        carry = (s11 + round) shr 21; s12 += carry; s11 -= carry shl 21

        s0 += s12 * 666643
        s1 += s12 * 470296
        s2 += s12 * 654183
        s3 -= s12 * 997805
        s4 += s12 * 136657
        s5 -= s12 * 683901
        s12 = 0

        carry = s0 shr 21; s1 += carry; s0 -= carry shl 21
        carry = s1 shr 21; s2 += carry; s1 -= carry shl 21
        carry = s2 shr 21; s3 += carry; s2 -= carry shl 21
        carry = s3 shr 21; s4 += carry; s3 -= carry shl 21
        carry = s4 shr 21; s5 += carry; s4 -= carry shl 21
        carry = s5 shr 21; s6 += carry; s5 -= carry shl 21
        carry = s6 shr 21; s7 += carry; s6 -= carry shl 21
        carry = s7 shr 21; s8 += carry; s7 -= carry shl 21
        carry = s8 shr 21; s9 += carry; s8 -= carry shl 21
        carry = s9 shr 21; s10 += carry; s9 -= carry shl 21
        carry = s10 shr 21; s11 += carry; s10 -= carry shl 21
        carry = s11 shr 21; s12 += carry; s11 -= carry shl 21

        s0 += s12 * 666643
        s1 += s12 * 470296
        s2 += s12 * 654183
        s3 -= s12 * 997805
        s4 += s12 * 136657
        s5 -= s12 * 683901

        carry = s0 shr 21; s1 += carry; s0 -= carry shl 21
        carry = s1 shr 21; s2 += carry; s1 -= carry shl 21
        carry = s2 shr 21; s3 += carry; s2 -= carry shl 21
        carry = s3 shr 21; s4 += carry; s3 -= carry shl 21
        carry = s4 shr 21; s5 += carry; s4 -= carry shl 21
        carry = s5 shr 21; s6 += carry; s5 -= carry shl 21
        carry = s6 shr 21; s7 += carry; s6 -= carry shl 21
        carry = s7 shr 21; s8 += carry; s7 -= carry shl 21
        carry = s8 shr 21; s9 += carry; s8 -= carry shl 21
        carry = s9 shr 21; s10 += carry; s9 -= carry shl 21
        carry = s10 shr 21; s11 += carry; s10 -= carry shl 21

        val s = ByteArray(32)
        s[0] = s0.toByte()
        s[1] = (s0 shr 8).toByte()
        s[2] = ((s0 shr 16) or (s1 shl 5)).toByte()
        s[3] = (s1 shr 3).toByte()
        s[4] = (s1 shr 11).toByte()
        s[5] = ((s1 shr 19) or (s2 shl 2)).toByte()
        s[6] = (s2 shr 6).toByte()
        s[7] = ((s2 shr 14) or (s3 shl 7)).toByte()
        s[8] = (s3 shr 1).toByte()
        s[9] = (s3 shr 9).toByte()
        s[10] = ((s3 shr 17) or (s4 shl 4)).toByte()
        s[11] = (s4 shr 4).toByte()
        s[12] = (s4 shr 12).toByte()
        s[13] = ((s4 shr 20) or (s5 shl 1)).toByte()
        s[14] = (s5 shr 7).toByte()
        s[15] = ((s5 shr 15) or (s6 shl 6)).toByte()
        s[16] = (s6 shr 2).toByte()
        s[17] = (s6 shr 10).toByte()
        s[18] = ((s6 shr 18) or (s7 shl 3)).toByte()
        s[19] = (s7 shr 5).toByte()
        s[20] = (s7 shr 13).toByte()
        s[21] = s8.toByte()
        s[22] = (s8 shr 8).toByte()
        s[23] = ((s8 shr 16) or (s9 shl 5)).toByte()
        s[24] = (s9 shr 3).toByte()
        s[25] = (s9 shr 11).toByte()
        s[26] = ((s9 shr 19) or (s10 shl 2)).toByte()
        s[27] = (s10 shr 6).toByte()
        s[28] = ((s10 shr 14) or (s11 shl 7)).toByte()
        s[29] = (s11 shr 1).toByte()
        s[30] = (s11 shr 9).toByte()
        s[31] = (s11 shr 17).toByte()
        return s
    }

    /** sc_reduce32: a 32-byte little-endian integer mod l, as 32 little-endian bytes. */
    internal fun reduce32(input: ByteArray): ByteArray {
        require(input.size == 32) { "sc_reduce32 needs 32 bytes" }
        val bigEndian = ByteArray(32) { input[31 - it] }
        val reduced = BigInteger(1, bigEndian).mod(L).toByteArray()
        bigEndian.fill(0)
        val out = ByteArray(32)
        for (i in 0 until 32) {
            val src = reduced.size - 1 - i
            out[i] = if (src >= 0) reduced[src] else 0
        }
        reduced.fill(0)
        return out
    }

    private fun load3(p: ByteArray, i: Int): Long =
        (p[i].toLong() and 0xFF) or
            ((p[i + 1].toLong() and 0xFF) shl 8) or
            ((p[i + 2].toLong() and 0xFF) shl 16)

    private fun load4(p: ByteArray, i: Int): Long =
        (p[i].toLong() and 0xFF) or
            ((p[i + 1].toLong() and 0xFF) shl 8) or
            ((p[i + 2].toLong() and 0xFF) shl 16) or
            ((p[i + 3].toLong() and 0xFF) shl 24)
}
