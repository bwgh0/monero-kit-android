package io.horizontalsystems.monerokit

import io.horizontalsystems.hdwalletkit.Mnemonic
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.util.Random

/**
 * Seed passphrase math that runs without the native library. The CryptoNight
 * half of the 25-word offset needs libmonerujo: SeedPassphraseNativeTest
 * (device) pins it against the iOS goldens and native wallet2.
 *
 * Vectors: the iOS kit's SeedPassphraseTests (MoneroKit.Swift).
 */
class SeedPassphraseTest {

    private val l: BigInteger =
        BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))

    private fun le(bytes: ByteArray): BigInteger = BigInteger(1, bytes.reversedArray())

    private fun leBytes(value: BigInteger): ByteArray {
        val out = ByteArray(32)
        var v = value
        for (i in 0 until 32) {
            out[i] = v.and(BigInteger.valueOf(0xFF)).toByte()
            v = v.shiftRight(8)
        }
        return out
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun unhex(hex: String) = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    /** The kit's private bytes_to_words for English (reflection, as the app's PaymentLinkV2Test reads it). */
    @Suppress("UNCHECKED_CAST")
    private fun encodeMoneroMnemonic(key: ByteArray): List<String> = CakeWalletStyleConverter::class.java
        .getDeclaredMethod("encodeMoneroMnemonic", ByteArray::class.java)
        .apply { isAccessible = true }
        .invoke(CakeWalletStyleConverter, key) as List<String>

    // MARK: - sc_sub

    /** ref10 sc_sub is (a - b) mod l, canonical, for any 32-byte inputs: unreduced keys and hashes >= l. */
    @Test
    fun `scSub equals a minus b mod l for random unreduced inputs`() {
        val random = Random(20261111)
        repeat(20_000) {
            val a = ByteArray(32).also(random::nextBytes)
            val b = ByteArray(32).also(random::nextBytes)
            val expected = le(a).subtract(le(b)).mod(l)
            val actual = SeedPassphrase.scSub(a, b)
            assertEquals("a=${hex(a)} b=${hex(b)}", expected, le(actual))
            assertTrue(le(actual) < l)
        }
    }

    @Test
    fun `scSub edge inputs`() {
        val max = ByteArray(32) { 0xFF.toByte() }
        val zero = ByteArray(32)
        val lBytes = leBytes(l)
        val lMinus1 = leBytes(l.subtract(BigInteger.ONE))
        val pow252 = leBytes(BigInteger.ONE.shiftLeft(252))
        val pow252Minus1 = leBytes(BigInteger.ONE.shiftLeft(252).subtract(BigInteger.ONE))
        val one = leBytes(BigInteger.ONE)
        val inputs = listOf(max, zero, lBytes, lMinus1, pow252, pow252Minus1, one,
            leBytes(l.shiftLeft(1)), leBytes(l.multiply(BigInteger.valueOf(15))),
            leBytes(l.multiply(BigInteger.valueOf(15)).add(BigInteger.ONE)),
            leBytes(l.multiply(BigInteger.valueOf(15)).subtract(BigInteger.ONE)))
        for (a in inputs) for (b in inputs) {
            assertEquals("a=${hex(a)} b=${hex(b)}", le(a).subtract(le(b)).mod(l), le(SeedPassphrase.scSub(a, b)))
        }
    }

    // MARK: - Seed offset (hash given)

    @Test
    fun `seedOffset is the key minus the hash, reduced, and refuses bad input`() {
        val key = ByteArray(32) { (it * 7 + 3).toByte() }
        val hash = ByteArray(32) { (0xF0 - it).toByte() }
        var hashed: ByteArray? = null
        val out = SeedPassphrase.seedOffset(key, "password") { hashed = it.copyOf(); hash.copyOf() }
        assertArrayEquals("password".toByteArray(Charsets.UTF_8), hashed)
        assertEquals(le(key).subtract(le(hash)).mod(l), le(out!!))

        // wallet2 applies no offset for an empty passphrase; the kit refuses to compute one.
        assertNull(SeedPassphrase.seedOffset(key, "") { error("no hash for an empty passphrase") })
        assertNull(SeedPassphrase.seedOffset(ByteArray(31), "x") { hash })
        assertNull(SeedPassphrase.seedOffset(key, "x") { null })
        assertNull(SeedPassphrase.seedOffset(key, "x") { ByteArray(31) })
    }

    @Test
    fun `seedOffset hashes the raw UTF-8 bytes, not normalized`() {
        var nfc: ByteArray? = null
        var nfd: ByteArray? = null
        val key = ByteArray(32)
        SeedPassphrase.seedOffset(key, "ü") { nfc = it.copyOf(); ByteArray(32) }
        SeedPassphrase.seedOffset(key, "ü") { nfd = it.copyOf(); ByteArray(32) }
        assertArrayEquals(byteArrayOf(0xC3.toByte(), 0xBC.toByte()), nfc)
        assertArrayEquals(byteArrayOf(0x75, 0xCC.toByte(), 0x88.toByte()), nfd)
        // A character outside the BMP is its 4-byte UTF-8 form.
        var key4: ByteArray? = null
        SeedPassphrase.seedOffset(key, "🔑") { key4 = it.copyOf(); ByteArray(32) }
        assertArrayEquals(byteArrayOf(0xF0.toByte(), 0x9F.toByte(), 0x94.toByte(), 0x91.toByte()), key4)
    }

    // MARK: - 24 words: BIP39

    private val bip39Words = List(23) { "abandon" } + "art"

    @Test
    fun `BIP39 TREZOR matches the official vector and the iOS effective words`() {
        assertEquals(
            "bda85446c68413707090a52022edd26a1c9462295029f2e60cd7c4f2bbd3097170af7a4d73245cafa9c3cca8d561a7c3de6f5d4a10be8ed2a5e608d68f92fcc8",
            hex(Mnemonic().toSeed(bip39Words, "TREZOR"))
        )
        val words = SeedPassphrase.bip39LegacyWords(bip39Words, "TREZOR")
        assertEquals(
            "orphans afar wonders suffice hectare because fossil earth copy mohawk hawk pyramid beer piloted aspire yellow adept liar tutor jolted quote irony kiosk meant kiosk",
            words?.joinToString(" ")
        )
        // The effective words encode the iOS golden spend key (hex of the 32 bytes in order).
        val key = unhex("f16587f6d1a232ba75f45cef51ccb452d0a883698aa6d17914717e3e518a9b0f")
        assertEquals(words, encodeMoneroMnemonic(key))
    }

    @Test
    fun `BIP39 passphrase is read in its NFKD form, and no passphrase is unchanged`() {
        val nfc = SeedPassphrase.bip39LegacyWords(bip39Words, "Grüße ﬁ")
        val nfd = SeedPassphrase.bip39LegacyWords(bip39Words, "Grüße ﬁ")
        val nfkd = SeedPassphrase.bip39LegacyWords(bip39Words, "Grüße fi")
        assertEquals(nfc, nfd)
        assertEquals(nfc, nfkd)
        val none = CakeWalletStyleConverter.getLegacySeedFromBip39(bip39Words, "")
        assertNotEquals(none, nfc)
        // The no-passphrase wallet of this phrase keeps its pinned spend key (4fe2e8fa...).
        assertEquals(none, CakeWalletStyleConverter.getLegacySeedFromBip39(bip39Words))
        assertEquals(none, Seed.Bip39(bip39Words, "").toElectrum().mnemonic)
    }

    // MARK: - Cap

    @Test
    fun `the cap is 256 bytes as typed and in NFKD`() {
        assertFalse(SeedPassphrase.isTooLong("a".repeat(256)))
        assertTrue(SeedPassphrase.isTooLong("a".repeat(257)))
        // 128 "é" are 256 bytes typed (NFC) but 384 in NFKD.
        assertTrue(SeedPassphrase.isTooLong("é".repeat(128)))
        assertFalse(SeedPassphrase.isTooLong("é".repeat(85)))
        // 64 keys (4 bytes each) are 256 bytes.
        assertFalse(SeedPassphrase.isTooLong("🔑".repeat(64)))
        assertTrue(SeedPassphrase.isTooLong("🔑".repeat(64) + "a"))
    }
}
