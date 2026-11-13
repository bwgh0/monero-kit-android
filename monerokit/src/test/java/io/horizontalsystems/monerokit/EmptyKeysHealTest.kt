package io.horizontalsystems.monerokit

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * PL1: a power cut soon after a create left the wallet's `.keys` file with 0 bytes, and the wallet never
 * opened again. The start makes it again from the stored seed only when every rule holds; else nothing
 * changes. Addresses here are placeholders, not real wallet addresses.
 */
class EmptyKeysHealTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val id = "0123456789abcdef0123456789abcdef"
    private val otherId = "fedcba9876543210fedcba9876543210"
    private val known = "4KnownPrimaryAddressPlaceholder"
    private lateinit var folder: File
    private lateinit var keys: File

    @Before
    fun setUp() {
        folder = temp.newFolder("wallets")
        keys = File(folder, "$id.keys")
    }

    private fun emptyKeysWallet() {
        keys.writeBytes(ByteArray(0))
        File(folder, id).writeBytes(ByteArray(64) { 7 })
        File(folder, "$id.address.txt").writeText("cached")
    }

    private fun mayRebuild(
        hasRekeyBackup: Boolean = false,
        holdsSeed: Boolean = true,
        knownPrimary: String? = known,
        seedPrimary: () -> String? = { known },
    ) = EmptyKeysHeal.mayRebuild(keys, hasRekeyBackup, holdsSeed, knownPrimary, seedPrimary)

    // The rule

    @Test
    fun `an empty keys file with every rule true is made again`() {
        emptyKeysWallet()
        assertTrue(mayRebuild())
    }

    @Test
    fun `a keys file with data is never made again`() {
        emptyKeysWallet()
        keys.writeBytes(ByteArray(1))
        assertFalse(mayRebuild())
        keys.writeBytes(ByteArray(1500) { 3 })
        assertFalse(mayRebuild())
    }

    @Test
    fun `no keys file is not an empty keys file`() {
        assertFalse(mayRebuild())
    }

    @Test
    fun `a folder or a link in place of the keys file is not made again`() {
        keys.mkdir()
        assertFalse(mayRebuild())
        keys.delete()
        val target = File(folder, "elsewhere").apply { writeBytes(ByteArray(0)) }
        Files.createSymbolicLink(keys.toPath(), target.toPath())
        assertFalse(mayRebuild())
    }

    @Test
    fun `a re-key backup stops the rebuild`() {
        emptyKeysWallet()
        assertFalse(mayRebuild(hasRekeyBackup = true))
    }

    @Test
    fun `no seed in the kit stops the rebuild`() {
        emptyKeysWallet()
        assertFalse(mayRebuild(holdsSeed = false))
    }

    @Test
    fun `no known primary address stops the rebuild`() {
        emptyKeysWallet()
        assertFalse(mayRebuild(knownPrimary = null))
        assertFalse(mayRebuild(knownPrimary = ""))
        assertFalse(mayRebuild(knownPrimary = "  "))
    }

    @Test
    fun `a seed that gives another primary address stops the rebuild`() {
        emptyKeysWallet()
        assertFalse(mayRebuild(seedPrimary = { "4AnotherPrimaryAddressPlaceholder" }))
        assertFalse(mayRebuild(seedPrimary = { null }))
        assertFalse(mayRebuild(seedPrimary = { "" }))
    }

    @Test
    fun `a seed address that cannot be derived stops the rebuild`() {
        emptyKeysWallet()
        assertFalse(mayRebuild(seedPrimary = { throw IllegalStateException("no derivation") }))
    }

    @Test
    fun `the seed address is derived only for an empty keys file`() {
        var derived = 0
        keys.writeBytes(ByteArray(1500) { 3 })
        mayRebuild(seedPrimary = { derived++; known })
        keys.writeBytes(ByteArray(0))
        mayRebuild(hasRekeyBackup = true, seedPrimary = { derived++; known })
        mayRebuild(knownPrimary = null, seedPrimary = { derived++; known })
        assertEquals(0, derived)
    }

    // Setting the files aside

    @Test
    fun `every file of the wallet goes aside and nothing is deleted`() {
        emptyKeysWallet()
        val cacheBytes = File(folder, id).readBytes()
        File(folder, "$id.unportable").writeText("u")
        File(folder, "$id.keys.new").writeBytes(ByteArray(0))
        File(folder, otherId).writeText("other cache")
        File(folder, "$otherId.keys").writeText("other keys")

        assertTrue(EmptyKeysHeal.setAside(folder, id))

        val aside = File(folder, "$id${EmptyKeysHeal.ASIDE_SUFFIX}")
        assertEquals(
            setOf(id, "$id.keys", "$id.address.txt", "$id.unportable", "$id.keys.new"),
            aside.list()!!.toSet()
        )
        assertArrayEquals(cacheBytes, File(aside, id).readBytes())
        assertEquals(0L, File(aside, "$id.keys").length())
        // The create then finds none of the wallet's files and makes the wallet from the seed.
        assertFalse(File(folder, id).exists())
        assertFalse(keys.exists())
        assertFalse(File(folder, "$id.address.txt").exists())
        // Another wallet's files stay.
        assertEquals("other cache", File(folder, otherId).readText())
        assertEquals("other keys", File(folder, "$otherId.keys").readText())
    }

    @Test
    fun `a second heal keeps the first aside folder and makes a new one`() {
        emptyKeysWallet()
        assertTrue(EmptyKeysHeal.setAside(folder, id))
        emptyKeysWallet()

        assertTrue(EmptyKeysHeal.setAside(folder, id))

        val first = File(folder, "$id${EmptyKeysHeal.ASIDE_SUFFIX}")
        val second = File(folder, "$id${EmptyKeysHeal.ASIDE_SUFFIX}-2")
        assertEquals(setOf(id, "$id.keys", "$id.address.txt"), first.list()!!.toSet())
        assertEquals(setOf(id, "$id.keys", "$id.address.txt"), second.list()!!.toSet())
        assertEquals(setOf(first, second), EmptyKeysHeal.asideFolders(folder, id).toSet())
    }

    @Test
    fun `a move that fails partway keeps the keys file in place and the next start moves the rest`() {
        emptyKeysWallet()
        File(folder, "$id.unportable").writeText("u")
        val names = setOf(id, "$id.keys", "$id.address.txt", "$id.unportable")
        var moves = 0

        assertFalse(EmptyKeysHeal.setAside(folder, id) { from, to -> ++moves != 2 && from.renameTo(to) })

        val first = File(folder, "$id${EmptyKeysHeal.ASIDE_SUFFIX}")
        assertEquals("one file moved before the failed move", 1, first.list()!!.size)
        assertTrue("the keys file moves last", keys.isFile)
        assertEquals(0L, keys.length())
        // Nothing is deleted: each file is in the folder or in the aside folder.
        assertEquals(names, first.list()!!.toSet() + folder.list()!!.filter { it in names })

        // A later start sees the same empty keys file and moves the rest to a new folder.
        assertTrue(EmptyKeysHeal.setAside(folder, id))
        val second = File(folder, "$id${EmptyKeysHeal.ASIDE_SUFFIX}-2")
        assertEquals(names, first.list()!!.toSet() + second.list()!!.toSet())
        assertTrue("$id.keys" in second.list()!!)
        assertTrue(folder.list()!!.none { it in names })
    }

    @Test
    fun `a failed move of the keys file leaves it in place`() {
        emptyKeysWallet()

        assertFalse(EmptyKeysHeal.setAside(folder, id) { from, to -> from.name != "$id.keys" && from.renameTo(to) })

        assertTrue(keys.isFile)
        assertEquals(setOf(id, "$id.address.txt"), File(folder, "$id${EmptyKeysHeal.ASIDE_SUFFIX}").list()!!.toSet())
    }

    @Test
    fun `no move runs when every aside folder name is taken`() {
        emptyKeysWallet()
        File(folder, "$id${EmptyKeysHeal.ASIDE_SUFFIX}").mkdir()
        for (n in 2..100) File(folder, "$id${EmptyKeysHeal.ASIDE_SUFFIX}-$n").mkdir()

        assertFalse(EmptyKeysHeal.setAside(folder, id) { _, _ -> throw AssertionError("a file moved") })

        assertTrue(keys.isFile)
        assertTrue(File(folder, id).isFile)
        assertFalse(File(folder, "$id${EmptyKeysHeal.ASIDE_SUFFIX}-101").exists())
    }

    // The seed in the kit

    @Test
    fun `the kit holds a seed only with every word and no blank one`() {
        assertTrue(EmptyKeysHeal.holdsSeed(Seed.Electrum(List(25) { "word" }, "")))
        assertFalse(EmptyKeysHeal.holdsSeed(Seed.Electrum(List(25) { if (it == 3) " " else "word" }, "")))
        assertTrue(EmptyKeysHeal.holdsSeed(Seed.Bip39(List(12) { "word" }, "")))
        assertFalse(EmptyKeysHeal.holdsSeed(Seed.Bip39(List(12) { "" }, "")))
        assertTrue(EmptyKeysHeal.holdsSeed(Seed.WatchOnly("4AddressPlaceholder", "viewKeyPlaceholder")))
        assertFalse(EmptyKeysHeal.holdsSeed(Seed.WatchOnly("", "viewKeyPlaceholder")))
        assertFalse(EmptyKeysHeal.holdsSeed(Seed.WatchOnly("4AddressPlaceholder", " ")))
    }

    @Test
    fun `an empty word list is no seed`() {
        // Seed checks the word count when it is made. A list emptied after that has no words.
        val words = MutableList(25) { "word" }
        val seed = Seed.Electrum(words, "")
        words.clear()

        assertFalse(EmptyKeysHeal.holdsSeed(seed))
    }

    @Test
    fun `the aside folders of one wallet are found for its delete only`() {
        emptyKeysWallet()
        assertTrue(EmptyKeysHeal.setAside(folder, id))
        File(folder, otherId).writeText("other cache")

        assertEquals(listOf(File(folder, "$id${EmptyKeysHeal.ASIDE_SUFFIX}")), EmptyKeysHeal.asideFolders(folder, id))
        assertTrue(EmptyKeysHeal.asideFolders(folder, otherId).isEmpty())
    }
}
