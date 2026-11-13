package io.horizontalsystems.monerokit

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.SyncFailedException

/**
 * PL1: a power cut about a minute after a wallet create left its `.keys` file with 0 bytes, and the wallet
 * never opened again. wallet2 writes the new files with no fsync, so the kit waits for the disk itself.
 */
class WalletFileSyncTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val realSync = WalletFileRekey.syncToDisk
    private val synced = mutableListOf<File>()

    @After
    fun tearDown() {
        WalletFileRekey.syncToDisk = realSync
    }

    private fun recordSyncs() {
        WalletFileRekey.syncToDisk = { file -> synced += file }
    }

    private fun wallet(withCache: Boolean): File {
        val folder = temp.newFolder("wallets")
        val cache = File(folder, "0123456789abcdef0123456789abcdef")
        File(folder, "${cache.name}.keys").writeBytes(ByteArray(16) { 1 })
        if (withCache) cache.writeBytes(ByteArray(32) { 2 })
        return cache
    }

    @Test
    fun `a new seed wallet waits for its keys file and then the folder`() {
        val cache = wallet(withCache = false)
        recordSyncs()

        assertTrue(WalletFileRekey.syncNewWallet(cache.absolutePath))

        assertEquals(listOf(File("${cache.absolutePath}.keys"), cache.absoluteFile.parentFile), synced)
    }

    @Test
    fun `a new wallet with a cache waits for the keys file, the cache and then the folder`() {
        val cache = wallet(withCache = true)
        recordSyncs()

        assertTrue(WalletFileRekey.syncNewWallet(cache.absolutePath))

        assertEquals(listOf(File("${cache.absolutePath}.keys"), cache, cache.absoluteFile.parentFile), synced)
    }

    @Test
    fun `a failed wait after a create is reported and does not throw`() {
        val cache = wallet(withCache = false)
        WalletFileRekey.syncToDisk = { throw SyncFailedException("no sync in this test") }

        assertFalse(WalletFileRekey.syncNewWallet(cache.absolutePath))
    }

    @Test
    fun `a password change waits for the keys file, the cache and then the folder`() {
        val cache = wallet(withCache = true)
        recordSyncs()

        assertTrue(WalletFileRekey.syncLiveFiles(cache.absolutePath))

        assertEquals(listOf(File("${cache.absolutePath}.keys"), cache, cache.absoluteFile.parentFile), synced)
    }

    @Test
    fun `a failed wait for the folder after a password change keeps the backup`() {
        val cache = wallet(withCache = true)
        WalletFileRekey.syncToDisk = { file -> if (file.isDirectory) throw SyncFailedException("no folder sync") }

        assertFalse(WalletFileRekey.syncLiveFiles(cache.absolutePath))
    }

    @Test
    fun `the real wait syncs a file`() {
        val cache = wallet(withCache = true)

        realSync(cache)
        realSync(File("${cache.absolutePath}.keys"))
    }
}
