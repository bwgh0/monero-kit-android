package io.horizontalsystems.monerokit

import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * B2 (AUDIT-FIXES.md): the kit never makes a wallet from an empty phrase. On iOS an empty BIP39 list became
 * a wallet of PBKDF2(""); here the BIP39 path refuses a list that is not 12, 18 or 24 words before PBKDF2.
 */
class EmptySeedTest {

    @Test
    fun `an empty BIP39 phrase is refused`() {
        assertThrows(IllegalStateException::class.java) { Seed.Bip39(emptyList(), "") }
        assertThrows(IllegalStateException::class.java) { Seed.Bip39(emptyList(), "passphrase") }
        assertNull(CakeWalletStyleConverter.getLegacySeedFromBip39(emptyList(), ""))
        assertNull(CakeWalletStyleConverter.getLegacySeedFromBip39(listOf(""), ""))
        assertNull(CakeWalletStyleConverter.getLegacySeedFromBip39(List(23) { "abandon" }, ""))
    }

    @Test
    fun `an empty legacy phrase is refused`() {
        assertThrows(IllegalStateException::class.java) { Seed.Electrum(emptyList(), "") }
        assertThrows(IllegalStateException::class.java) { Seed.Electrum(List(24) { "abbey" }, "") }
    }
}
