package io.horizontalsystems.monerokit

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.horizontalsystems.monerokit.model.WalletManager
import io.horizontalsystems.monerokit.util.Helper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Random
import java.util.UUID

/**
 * Seed passphrase goldens against the real libmonerujo (the bundled wallet2). The
 * expected values are the iOS kit's SeedPassphraseTests goldens (MoneroKit.Swift):
 * monero-wallet-rpc `restore_deterministic_wallet` with `seed_offset`
 * (raw UTF-8 body), a native build of the polyseed library, and the BIP39
 * "TREZOR" vector.
 */
@RunWith(AndroidJUnit4::class)
class SeedPassphraseNativeTest {

    private class OffsetVector(val passphrase: String, val spendKey: String, val effectiveWords: String, val address: String)

    companion object {
        private const val TAG = "SeedPassphraseNative"
        private val PASSWORD = "c3".repeat(32)

        const val LEGACY_WORDS = "sequence atlas unveil summon pebbles tuesday beer rudely snake rockets different fuselage woven tagged bested dented vegan hover rapid fawns obvious muppet randomly seasons randomly"
        const val LEGACY_SPEND_KEY = "b0ef6bd527b9b23b9ceef70dc8b4cd1ee83ca14541964e764ad23f5151204f0f"

        private val LEGACY_PASSWORD = OffsetVector(
            "password",
            "c89db86471d67dd2b4fd50cf6981598a07e3d6bad18672e1d57505bada9dd10a",
            "atom dual oneself aching rigid money dejected scamper navy axle acoustic much waist nobody fossil lectures below womanly aching jerseys cowl magically cuffs double acoustic",
            "421Vsiy2LPfQ6ysDPS3vMyg5HTxDQvYjVKBmG4zVknn11Ah4TRuyqYrHLN1Y4x5ymM3UWzRBXamadcUwwM5ZRLpRR2Xf3US"
        )

        /** NFC, with a character outside the BMP: the offset is the raw UTF-8. */
        private val LEGACY_UNICODE = OffsetVector(
            "Grüße, Zoë 🔑",
            "3e8008308360ec0b3cfe84a28f3a157b757cb2e09d08f502202e6b68bc63bb03",
            "abbey speedy yoga degrees thirsty ungainly also gills wiggle sushi tossed gone fawns calamity adventure exult altitude answers haystack wobbly hoax afield rated return degrees",
            "44brnfse17hd22wHkBmwXh7wBsXwGKV3y4FXgGCPkipADWbjEv4eQMpY3G7gYg7s1H6aAWdbTXJjR1yvUuHbk3uqLyd5rSw"
        )

        /** polyseed ref_en1 keygen key (before wallet2 reduces it). */
        const val POLYSEED_KEYGEN = "21268a76048a3b25a4a9ac179d86b12fab5800b8d858da9facf4b0a778dc2840"

        private val POLYSEED_OFFSET = OffsetVector(
            "password",
            "7258f5eefe7dcfb339e21ef0a265a05ccafe352d6949fe0a38987610025aab0b",
            "gauze problems online extra films zinger onward godfather faulty daytime weird gasp hiker exotic joking vowels rejoices saved input ugly waffle giddy hockey ivory ugly",
            "49W8oi73Wh19bcrmXyunPeK4ynXcFjmsJdtRFBeTmMSwANiL2edNeyFDbe1iY48ZjCFLRRqs4tyb7U4FVKFk3G547D439DG"
        )

        private val BIP39_TREZOR = OffsetVector(
            "TREZOR",
            "f16587f6d1a232ba75f45cef51ccb452d0a883698aa6d17914717e3e518a9b0f",
            "orphans afar wonders suffice hectare because fossil earth copy mohawk hawk pyramid beer piloted aspire yellow adept liar tutor jolted quote irony kiosk meant kiosk",
            "451xHkV2YE6F2bPjYrGXUDDBFPZ4WirAWSkAUp2ATCHA4FjZVQLUEUyctc2JCHMdMeiLpkSFqkmM6HrCpJSLGeC75EVqMiq"
        )

        fun unhex(hex: String) = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val walletIds = mutableListOf<String>()

    @After
    fun deleteWallets() {
        for (id in walletIds) {
            val file = Helper.getWalletFile(context, id)
            listOf("", ".keys", ".address.txt", ".unportable").forEach { File(file.path + it).delete() }
        }
    }

    /** wallet2's own restore (recoveryWallet with the seed offset): primary address and its seed. */
    private fun nativeRestore(words: String, offset: String): Pair<String, String> {
        val file = Helper.getWalletFile(context, "seedpass-${UUID.randomUUID()}".also { walletIds += it })
        val wallet = WalletManager.getInstance().recoveryWallet(file, PASSWORD, words, offset, 1)
        try {
            assertTrue("wallet2 restore: ${wallet.status.errorString}", wallet.status.isOk)
            return wallet.getSubaddress(0, 0) to wallet.getSeed("")
        } finally {
            wallet.close()
        }
    }

    /** The kit's private bytes_to_words for English (reflection, as the app's PaymentLinkV2Test reads it). */
    @Suppress("UNCHECKED_CAST")
    private fun encodeMoneroMnemonic(key: ByteArray): List<String> = CakeWalletStyleConverter::class.java
        .getDeclaredMethod("encodeMoneroMnemonic", ByteArray::class.java)
        .apply { isAccessible = true }
        .invoke(CakeWalletStyleConverter, key) as List<String>

    private fun englishWords(key: ByteArray) = encodeMoneroMnemonic(key).joinToString(" ")

    // MARK: - Goldens

    @Test
    fun legacyOffsetMatchesTheIosGoldens() {
        for (vector in listOf(LEGACY_PASSWORD, LEGACY_UNICODE)) {
            val key = SeedPassphrase.seedOffset(unhex(LEGACY_SPEND_KEY), vector.passphrase)!!
            assertEquals(vector.passphrase, vector.spendKey, hex(key))
            assertEquals(vector.passphrase, vector.effectiveWords, englishWords(key))
            assertEquals(vector.passphrase, vector.address, WalletManager.getAddress(vector.effectiveWords, "", 0, 0))
        }
        // The legacy golden key is the words' own key.
        assertEquals(LEGACY_WORDS, englishWords(unhex(LEGACY_SPEND_KEY)))
    }

    @Test
    fun wallet2SeedOffsetMatchesTheIosGoldens() {
        for ((index, vector) in listOf(LEGACY_PASSWORD, LEGACY_UNICODE).withIndex()) {
            val (address, restoredWords) = nativeRestore(LEGACY_WORDS, vector.passphrase)
            Log.i(TAG, "RESULT wallet2 recoveryWallet offset golden $index: address ${address == vector.address}, words ${restoredWords == vector.effectiveWords}")
            assertEquals(vector.passphrase, vector.address, address)
            assertEquals(vector.passphrase, vector.effectiveWords, restoredWords)
        }
    }

    @Test
    fun effectiveWordsOpenTheGoldenWallets() {
        for (vector in listOf(LEGACY_PASSWORD, LEGACY_UNICODE, POLYSEED_OFFSET, BIP39_TREZOR)) {
            val (address, seed) = nativeRestore(vector.effectiveWords, "")
            assertEquals(vector.effectiveWords, vector.address, address)
            assertEquals(vector.effectiveWords, seed)
            assertEquals(vector.address, WalletManager.getAddress(vector.effectiveWords, "", 0, 0))
        }
    }

    /** Feather: the wallet2 offset on the unreduced polyseed_keygen key. */
    @Test
    fun polyseedOffsetMatchesTheIosGolden() {
        val keygen = unhex(POLYSEED_KEYGEN)
        val key = SeedPassphrase.seedOffset(keygen, POLYSEED_OFFSET.passphrase)!!
        assertEquals(POLYSEED_OFFSET.spendKey, hex(key))
        assertEquals(POLYSEED_OFFSET.effectiveWords, englishWords(key))
        // wallet2 restoring the Electrum words of the keygen key with the offset (the iOS vector's own path).
        val (address, _) = nativeRestore(englishWords(keygen), POLYSEED_OFFSET.passphrase)
        assertEquals(POLYSEED_OFFSET.address, address)
    }

    @Test
    fun bip39PassphraseOpensTheTrezorWallet() {
        val words = SeedPassphrase.bip39LegacyWords(List(23) { "abandon" } + "art", BIP39_TREZOR.passphrase)!!
        assertEquals(BIP39_TREZOR.effectiveWords, words.joinToString(" "))
        assertEquals(BIP39_TREZOR.address, MoneroKit.getAddress(Seed.Bip39(List(23) { "abandon" } + "art", "TREZOR"), 0, 0))
    }

    // MARK: - Random passphrases against native wallet2

    private fun randomPassphrases(random: Random): List<Pair<String, String>> {
        fun ascii(length: Int) = String(CharArray(length) { (0x20 + random.nextInt(0x5F)).toChar() })
        fun from(ranges: List<IntRange>, count: Int): String {
            val sb = StringBuilder()
            repeat(count) {
                val range = ranges[random.nextInt(ranges.size)]
                sb.appendCodePoint(range.first + random.nextInt(range.last - range.first + 1))
            }
            return sb.toString()
        }
        val bmp = listOf(0x00C0..0x00FF, 0x0391..0x03C9, 0x0410..0x044F, 0x05D0..0x05EA, 0x0627..0x064A,
            0x4E00..0x4FFF, 0xAC00..0xAD00, 0x3041..0x3096, 0x0300..0x036F, 0x0020..0x007E)
        val astral = listOf(0x1F300..0x1F5FF, 0x1F900..0x1F9FF, 0x20000..0x2000F, 0x0020..0x007E)
        val out = mutableListOf<Pair<String, String>>()
        // Short and near-empty.
        listOf(" ", "  ", "0", "a", " a", "a ", "\t", "password", "Password", "PASSWORD ").forEach { out += "short" to it }
        // ASCII of random length, and at the cap.
        repeat(12) { out += "ascii" to ascii(1 + random.nextInt(64)) }
        repeat(4) { out += "ascii-long" to ascii(200 + random.nextInt(56)) }
        out += "ascii-256" to ascii(256)
        // BMP letters, CJK, Hangul, combining marks (NFD), Hebrew, Arabic.
        repeat(10) { out += "bmp" to from(bmp, 1 + random.nextInt(40)) }
        out += "nfc" to "Grüße Zoë"
        out += "nfd" to "Grüße Zoë"
        out += "ligature" to "ﬁﬂ Ω"
        out += "bmp-long" to "é".repeat(128)
        // Outside the BMP (4-byte UTF-8).
        repeat(6) { out += "astral" to from(astral, 1 + random.nextInt(20)) }
        out += "astral-golden" to LEGACY_UNICODE.passphrase
        out += "astral-256" to "🔑".repeat(64)
        out += "zwj" to "👩‍💻 ok"
        return out
    }

    /**
     * The coordinator's check: for about 50 passphrases the Kotlin offset gives the same wallet
     * as wallet2's own restore of the original words with that seed offset (the kit's
     * createWalletIfNotExists path). Random unreduced keys, so sc_sub sees keys and hashes >= l.
     */
    @Test
    fun randomPassphrasesMatchNativeWallet2() {
        val random = Random(20261111)
        val cases = randomPassphrases(random)
        val mismatches = mutableListOf<String>()
        cases.forEachIndexed { i, (kind, passphrase) ->
            val key = ByteArray(32).also(random::nextBytes)
            val words = englishWords(key)
            val kotlinKey = SeedPassphrase.seedOffset(key, passphrase)!!
            val kotlinWords = englishWords(kotlinKey)
            val kotlinAddress = WalletManager.getAddress(kotlinWords, "", 0, 0)
            val (nativeAddress, nativeSeed) = nativeRestore(words, passphrase)
            val staticAddress = WalletManager.getAddress(words, passphrase, 0, 0)
            val bytes = passphrase.toByteArray(Charsets.UTF_8).size
            val same = kotlinAddress == nativeAddress && kotlinWords == nativeSeed
            Log.i(TAG, "RESULT case $i $kind bytes=$bytes: kotlin==wallet2 recovery ${same}, static generateAddress(offset)==kotlin ${staticAddress == kotlinAddress}")
            if (!same) mismatches += "case $i $kind ($bytes bytes)"
        }
        Log.i(TAG, "RESULT random passphrases: ${cases.size - mismatches.size} of ${cases.size} match native wallet2; mismatches: $mismatches")
        assertTrue("mismatches: $mismatches", mismatches.isEmpty())
    }
}
