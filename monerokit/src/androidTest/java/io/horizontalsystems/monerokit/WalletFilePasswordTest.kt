package io.horizontalsystems.monerokit

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.horizontalsystems.hdwalletkit.Mnemonic
import io.horizontalsystems.monerokit.data.NodeInfo
import io.horizontalsystems.monerokit.data.TxData
import io.horizontalsystems.monerokit.model.PendingTransaction
import io.horizontalsystems.monerokit.model.WalletManager
import io.horizontalsystems.monerokit.util.Helper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import timber.log.Timber
import java.io.File
import java.util.UUID

/**
 * The `.keys` password of a wallet2 file. Builds before this one used the empty password, so the spend key
 * was readable from the app's files. Now the caller passes a secret, and a file from an older build is
 * re-keyed to it when it opens.
 *
 * Every wallet here is a real wallet2 file with no node, except the tx-key test, which needs the local
 * regtest chain (`mo regtest`: monerod on 18081, the faucet wallet on 18083, the proxy for mainnet wallets
 * on 18095). It runs only when the regtestHost instrumentation argument names the host that reaches them
 * (the emulator's alias for the Mac), and skips without it.
 */
@RunWith(AndroidJUnit4::class)
class WalletFilePasswordTest {

    companion object {
        private val PASSWORD = "a1".repeat(32)
        private val OTHER_PASSWORD = "b2".repeat(32)
        private const val LEGACY = ""
        private const val DEAD_NODE = "localhost:18081"
        private const val CLOSE_WAIT_MS = 30_000L
        // Only the cache holds a subaddress label: a cache that wallet2 makes again from the keys has none.
        private const val LABEL = "kept in the cache"

        @BeforeClass
        @JvmStatic
        fun plantLogs() {
            if (Timber.treeCount == 0) Timber.plant(Timber.DebugTree())
        }
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val restoreHeight = MoneroKit.restoreHeightForNewWallet()
    private val dirs = mutableListOf<File>()
    private val services = mutableListOf<WalletService>()
    private val realSync = WalletFileRekey.syncToDisk

    @After
    fun tearDown() {
        WalletFileRekey.syncToDisk = realSync
        services.forEach { it.stop() }
        dirs.forEach { it.setWritable(true); it.deleteRecursively() }
    }

    // --- Helpers ----------------------------------------------------------------------------------------

    /** A wallet name in its own folder under the wallet root, so a test can make that folder read-only. */
    private fun newWalletId(): String {
        val folder = "pwtest-${UUID.randomUUID()}"
        dirs += File(Helper.getWalletRoot(context), folder).apply { mkdirs() }
        return "$folder/wallet"
    }

    // WalletService.stop() registers a close under the wallet's file name.
    private fun closeName(walletId: String) = File(walletId).name

    private fun path(walletId: String) = Helper.getWalletFile(context, walletId).absolutePath

    private fun keys(walletId: String) = File("${path(walletId)}.keys")

    private fun opens(walletId: String, password: String) =
        WalletManager.getInstance().verifyWalletPassword(keys(walletId).absolutePath, password, true)

    private fun newSeed(): Seed.Electrum =
        Seed.Bip39(Mnemonic().generate(Mnemonic.EntropyStrength.VeryHigh), "").toElectrum()

    /** What an older build left on disk: keys and cache, both written with the empty password. */
    private fun makeLegacyWallet(seed: Seed.Electrum, walletId: String, height: Long = restoreHeight, label: String? = null): String {
        val wallet = WalletManager.getInstance()
            .recoveryWallet(File(path(walletId)), LEGACY, seed.mnemonic.joinToString(" "), seed.passphrase, height)
        assertTrue(wallet.status.errorString, wallet.status.isOk)
        val address = wallet.address
        label?.let { wallet.addSubaddress(0, it) }
        assertTrue(wallet.store())
        wallet.close()
        assertTrue("the legacy file does not open with the empty password", opens(walletId, LEGACY))
        return address
    }

    /** Opens the file the way MoneroKit.start() does and returns its primary address, then closes it. */
    private fun openAndClose(walletId: String, password: String, legacy: String? = LEGACY): String? {
        val service = WalletService(context).also { services += it }
        val wallet = service.openWallet(walletId, password, legacy) ?: return null
        val address = wallet.getSubaddress(0, 0)
        service.stop()
        assertTrue("the wallet did not close", WalletClosings.await(closeName(walletId), CLOSE_WAIT_MS))
        return address
    }

    // --- New wallets ------------------------------------------------------------------------------------

    @Test
    fun freshWalletUsesTheGivenPassword() {
        val walletId = newWalletId()
        val kit = MoneroKit(context, newSeed(), restoreHeight, walletId, PASSWORD, WalletService(context), DEAD_NODE, false)
        runBlocking { kit.start(); kit.stop() }
        assertTrue("start did not create the wallet", keys(walletId).exists())
        assertTrue("a new wallet does not open with the given password", opens(walletId, PASSWORD))
        assertFalse("a new wallet opens with the empty password", opens(walletId, LEGACY))
    }

    @Test
    fun kitRefusesAShortPassword() {
        try {
            MoneroKit(context, newSeed(), restoreHeight, newWalletId(), "short", WalletService(context), DEAD_NODE, false)
            fail("a short password was accepted")
        } catch (_: IllegalArgumentException) {
        }
        try {
            MoneroKit(context, newSeed(), restoreHeight, newWalletId(), LEGACY, WalletService(context), DEAD_NODE, false)
            fail("the empty password was accepted")
        } catch (_: IllegalArgumentException) {
        }
    }

    // --- Migration --------------------------------------------------------------------------------------

    @Test
    fun legacyWalletMigratesAndOpensAtTheNextLaunch() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId)
        assertTrue(MoneroKit.opensWithLegacyPassword(context, walletId))

        // First launch of the new build: opens with the empty password and re-keys.
        assertEquals(address, openAndClose(walletId, PASSWORD))
        assertTrue("the file was not re-keyed", opens(walletId, PASSWORD))
        assertFalse("the empty password still opens the file", opens(walletId, LEGACY))
        assertFalse(MoneroKit.opensWithLegacyPassword(context, walletId))

        // Second launch: opens with the password, and the legacy password is not needed any more.
        assertEquals(address, openAndClose(walletId, PASSWORD))
        assertEquals(address, openAndClose(walletId, PASSWORD, legacy = null))
        assertFalse("wallet2 left a temp keys file", File("${keys(walletId)}.new").exists())
    }

    @Test
    fun kitStartMigratesALegacyWallet() {
        val walletId = newWalletId()
        val seed = newSeed()
        val address = makeLegacyWallet(seed, walletId)
        val kit = MoneroKit(context, seed, restoreHeight, walletId, PASSWORD, WalletService(context), DEAD_NODE, false)
        runBlocking { kit.start() }
        // The dead node fails the start, after the file opened.
        assertEquals(address, kit.checkedWalletFilePrimaryAddress)
        runBlocking { kit.stop() }
        assertTrue(WalletClosings.await(closeName(walletId), CLOSE_WAIT_MS))
        assertTrue(opens(walletId, PASSWORD))
        assertFalse(opens(walletId, LEGACY))
    }

    @Test
    fun failedRekeyLeavesTheLegacyWalletOpenable() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId)
        val keysBefore = keys(walletId).readBytes()

        // wallet2 writes `<keys>.new` next to the file: a read-only folder makes the re-key fail, as a full
        // disk would.
        val folder = keys(walletId).parentFile!!
        assertTrue(folder.setWritable(false))
        try {
            assertEquals("the wallet did not open after a failed re-key", address, openAndClose(walletId, PASSWORD))
        } finally {
            folder.setWritable(true)
        }
        assertArrayEquals("a failed re-key changed the keys file", keysBefore, keys(walletId).readBytes())
        assertTrue("the empty password no longer opens the file", opens(walletId, LEGACY))
        assertFalse(opens(walletId, PASSWORD))

        // The next open tries again and succeeds.
        assertEquals(address, openAndClose(walletId, PASSWORD))
        assertTrue(opens(walletId, PASSWORD))
        assertFalse(opens(walletId, LEGACY))
    }

    @Test
    fun eachWalletOfAMultiWalletInstallMigratesOnItsOwn() {
        val first = newWalletId()
        val second = newWalletId()
        val firstAddress = makeLegacyWallet(newSeed(), first)
        val secondAddress = makeLegacyWallet(newSeed(), second)

        // Only the wallet that opens is re-keyed.
        assertEquals(firstAddress, openAndClose(first, PASSWORD))
        assertTrue(opens(first, PASSWORD))
        assertTrue("the other wallet changed", opens(second, LEGACY))
        assertFalse(opens(second, PASSWORD))

        // The second wallet gets its own password.
        assertEquals(secondAddress, openAndClose(second, OTHER_PASSWORD))
        assertTrue(opens(second, OTHER_PASSWORD))
        assertFalse(opens(second, PASSWORD))
        assertFalse(opens(second, LEGACY))
        assertTrue(opens(first, PASSWORD))
        assertFalse(opens(first, OTHER_PASSWORD))

        assertEquals(firstAddress, openAndClose(first, PASSWORD, legacy = null))
        assertEquals(secondAddress, openAndClose(second, OTHER_PASSWORD, legacy = null))
    }

    @Test
    fun viewOnlyWalletMigrates() {
        val walletId = newWalletId()
        val seed = newSeed()
        val keys = MoneroKit.getKeys(seed)
        val address = MoneroKit.getAddress(seed, 0, 0)
        val wallet = WalletManager.getInstance().createWalletWithKeys(
            File(path(walletId)), LEGACY, "", restoreHeight, address, keys.privateViewKey, ""
        )
        assertTrue(wallet.status.errorString, wallet.status.isOk)
        assertTrue(wallet.isWatchOnly)
        wallet.close()
        assertTrue(opens(walletId, LEGACY))

        assertEquals(address, openAndClose(walletId, PASSWORD))
        assertTrue(opens(walletId, PASSWORD))
        assertFalse(opens(walletId, LEGACY))
    }

    @Test
    fun walletThatOpensWithNeitherPasswordIsKept() {
        val walletId = newWalletId()
        makeLegacyWallet(newSeed(), walletId)
        assertEquals(openAndClose(walletId, PASSWORD), openAndClose(walletId, PASSWORD))
        val before = keys(walletId).readBytes()

        // Neither the wrong password nor the empty one opens it: nothing opens, nothing changes.
        assertNull(openAndClose(walletId, OTHER_PASSWORD))
        assertArrayEquals(before, keys(walletId).readBytes())
        assertTrue("the cache was deleted", File(path(walletId)).exists())
        assertTrue(opens(walletId, PASSWORD))
    }

    // --- Re-key backup ----------------------------------------------------------------------------------
    //
    // wallet2 writes the keys file and then the cache, and the cache key comes from the password. A re-key
    // that stops between the two writes leaves a pair that no password opens. The kit copies both files
    // to `<wallet>.rekey-backup` first, and puts them back when the pair does not open.

    private fun cache(walletId: String) = File(path(walletId))

    private fun backup(walletId: String) = File("${path(walletId)}.rekey-backup")

    private fun stagedBackup(walletId: String) = File("${path(walletId)}.rekey-backup.partial")

    private fun assertNoBackup(walletId: String) {
        val left = keys(walletId).parentFile!!.list().orEmpty().filter { it.contains("rekey") }
        assertTrue("the re-key left $left", left.isEmpty())
    }

    /** Opens the file the way MoneroKit.start() does, reads the primary address and the [LABEL], closes it. */
    private fun openAndRead(walletId: String): Pair<String, String>? {
        val service = WalletService(context).also { services += it }
        val wallet = service.openWallet(walletId, PASSWORD, LEGACY) ?: return null
        val read = wallet.getSubaddress(0, 0) to wallet.getSubaddressLabel(0, 1)
        service.stop()
        assertTrue("the wallet did not close", WalletClosings.await(closeName(walletId), CLOSE_WAIT_MS))
        return read
    }

    /** The files of one wallet before a re-key and after it: the parts of what a kill leaves on disk. */
    private class RekeySteps(val legacyKeys: ByteArray, val legacyCache: ByteArray, val newKeys: ByteArray, val newCache: ByteArray)

    /** Re-keys the legacy wallet [walletId] with wallet2 alone and returns its files of both sides. */
    private fun rekeySteps(walletId: String): RekeySteps {
        val legacyKeys = keys(walletId).readBytes()
        val legacyCache = cache(walletId).readBytes()
        val wallet = WalletManager.getInstance().openWallet(path(walletId), LEGACY)
        assertTrue(wallet.status.errorString, wallet.status.isOk)
        assertTrue(wallet.status.errorString, wallet.setPassword(PASSWORD))
        wallet.close()
        return RekeySteps(legacyKeys, legacyCache, keys(walletId).readBytes(), cache(walletId).readBytes())
    }

    /** What a kill leaves: [liveKeys] and [liveCache] in place, and the legacy pair in [backupFolder]. */
    private fun leave(walletId: String, steps: RekeySteps, liveKeys: ByteArray, liveCache: ByteArray, backupFolder: File?) {
        keys(walletId).writeBytes(liveKeys)
        cache(walletId).writeBytes(liveCache)
        backupFolder?.let {
            assertTrue(it.mkdir())
            File(it, keys(walletId).name).writeBytes(steps.legacyKeys)
            File(it, cache(walletId).name).writeBytes(steps.legacyCache)
        }
    }

    /** The next launch opens the wallet with its old cache, re-keyed, and nothing of the re-key is left. */
    private fun assertOpensRekeyed(walletId: String, address: String) {
        assertEquals("the wallet did not open with its old cache", address to LABEL, openAndRead(walletId))
        assertTrue("the file was not re-keyed", opens(walletId, PASSWORD))
        assertFalse("the empty password still opens the file", opens(walletId, LEGACY))
        assertNoBackup(walletId)
        assertEquals("the wallet did not open at the launch after", address to LABEL, openAndRead(walletId))
    }

    @Test
    fun aRekeyThatFailsAfterTheKeysWriteGoesBackToTheOldFiles() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId, label = LABEL)
        val keysBefore = keys(walletId).readBytes()

        // wallet2 writes the cache through `<wallet>.new`. A folder of that name stops the cache write after
        // the keys write, as a full disk would.
        val obstacle = File("${path(walletId)}.new")
        assertTrue(obstacle.mkdir())
        try {
            assertEquals("the wallet did not open after a re-key that stopped half way", address to LABEL, openAndRead(walletId))
        } finally {
            obstacle.delete()
        }
        assertArrayEquals("the keys file is not the one from before the re-key", keysBefore, keys(walletId).readBytes())
        assertTrue("the empty password no longer opens the file", opens(walletId, LEGACY))
        assertFalse(opens(walletId, PASSWORD))
        assertNoBackup(walletId)

        // The next open tries again and succeeds.
        assertOpensRekeyed(walletId, address)
    }

    @Test
    fun aKillDuringTheBackupCopyLeavesAWalletThatOpens() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId, label = LABEL)
        val steps = rekeySteps(walletId)
        leave(walletId, steps, steps.legacyKeys, steps.legacyCache, backupFolder = null)
        // Half a copy: the keys file is cut and the cache is not there yet.
        assertTrue(stagedBackup(walletId).mkdir())
        File(stagedBackup(walletId), keys(walletId).name).writeBytes(steps.legacyKeys.copyOf(64))

        assertOpensRekeyed(walletId, address)
    }

    @Test
    fun aKillAfterTheBackupCopyLeavesAWalletThatOpens() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId, label = LABEL)
        val steps = rekeySteps(walletId)
        leave(walletId, steps, steps.legacyKeys, steps.legacyCache, backup(walletId))

        assertOpensRekeyed(walletId, address)
    }

    @Test
    fun aKillAfterTheKeysWriteOpensWithTheOldCache() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId, label = LABEL)
        val steps = rekeySteps(walletId)
        // New keys and the old cache: neither password opens this pair. wallet2 was writing the new cache.
        leave(walletId, steps, steps.newKeys, steps.legacyCache, backup(walletId))
        val halfWritten = File("${path(walletId)}.new").apply { writeBytes(steps.newCache.copyOf(64)) }

        assertOpensRekeyed(walletId, address)
        assertFalse("wallet2 left its temp cache file", halfWritten.exists())
    }

    /**
     * A backup that outlived its re-key (the delete failed) must never replace a wallet that opens: the
     * wallet's cache is newer than the copy.
     */
    @Test
    fun anOldBackupNeverReplacesAWalletThatOpens() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId)
        val steps = rekeySteps(walletId)
        leave(walletId, steps, steps.legacyKeys, steps.legacyCache, backup(walletId))
        // The wallet goes on after the copy was made: only the live cache has the label.
        val wallet = WalletManager.getInstance().openWallet(path(walletId), LEGACY)
        assertTrue(wallet.status.errorString, wallet.status.isOk)
        wallet.addSubaddress(0, LABEL)
        assertTrue(wallet.store())
        wallet.close()

        assertOpensRekeyed(walletId, address)
    }

    @Test
    fun aKillBeforeTheCleanupKeepsTheRekeyedFiles() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId, label = LABEL)
        val steps = rekeySteps(walletId)
        leave(walletId, steps, steps.newKeys, steps.newCache, backup(walletId))

        assertOpensRekeyed(walletId, address)
        assertArrayEquals("a finished re-key ran again", steps.newKeys, keys(walletId).readBytes())
    }

    /**
     * A power cut after the re-key left the new keys file with 0 bytes. wallet2 throws on a keys file that it
     * cannot parse, and that throw must not stop the backup from going back: the backup is the wallet.
     */
    @Test
    fun anEmptyKeysFileAfterTheRekeyGoesBackToTheBackup() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId, label = LABEL)
        val steps = rekeySteps(walletId)
        leave(walletId, steps, ByteArray(0), steps.newCache, backup(walletId))

        assertOpensRekeyed(walletId, address)
    }

    @Test
    fun theRecoveryPutsTheBackupBackInPlaceOfAnEmptyKeysFile() {
        val walletId = newWalletId()
        makeLegacyWallet(newSeed(), walletId)
        val legacyKeys = keys(walletId).readBytes()
        assertTrue(WalletFileRekey.makeBackup(path(walletId)))
        keys(walletId).writeBytes(ByteArray(0))

        WalletFileRekey.recoverInterrupted(WalletManager.getInstance(), path(walletId), PASSWORD, LEGACY)

        assertArrayEquals("the keys file is not the one of the backup", legacyKeys, keys(walletId).readBytes())
        assertTrue("the restored file does not open with the empty password", opens(walletId, LEGACY))
        assertNoBackup(walletId)
    }

    /** A keys file that wallet2 cannot parse does not open with the legacy password: no throw. */
    @Test
    fun anEmptyKeysFileDoesNotOpenWithTheLegacyPassword() {
        val walletId = newWalletId()
        keys(walletId).writeBytes(ByteArray(0))

        assertFalse(MoneroKit.opensWithLegacyPassword(context, walletId))
    }

    /** A keys file that cannot be read says nothing about its password: the check throws as before. */
    @Test
    fun aKeysFileThatCannotBeReadGivesNoLegacyAnswer() {
        val walletId = newWalletId()
        keys(walletId).writeBytes(ByteArray(0))
        assertTrue(keys(walletId).setReadable(false, false))
        try {
            MoneroKit.opensWithLegacyPassword(context, walletId)
            fail("an unreadable keys file gave an answer")
        } catch (expected: RuntimeException) {
        }
    }

    // wallet2 writes the new files with no fsync. A power cut soon after the re-key can leave them with
    // missing data, so the backup goes only after the disk holds both.

    @Test
    fun theDiskHoldsTheNewFilesBeforeTheBackupGoes() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId, label = LABEL)
        val legacyKeys = keys(walletId).readBytes()

        // Each wait for the disk: the file, if the backup was whole then, and if the file was the new one.
        val waits = mutableListOf<Triple<File, Boolean, Boolean>>()
        WalletFileRekey.syncToDisk = { file ->
            val backupIsWhole = File(backup(walletId), keys(walletId).name).readBytes().contentEquals(legacyKeys) &&
                File(backup(walletId), cache(walletId).name).isFile
            waits += Triple(file, backupIsWhole, opens(walletId, PASSWORD) && !opens(walletId, LEGACY))
            realSync(file)
        }

        assertEquals(address to LABEL, openAndRead(walletId))
        assertEquals(
            "the kit did not wait for the keys file, the cache and the folder",
            setOf(keys(walletId), cache(walletId), cache(walletId).absoluteFile.parentFile),
            waits.map { it.first }.toSet()
        )
        assertTrue("the backup went before the disk held the new files", waits.all { it.second })
        assertTrue("the kit waited for the disk before the re-key", waits.all { it.third })
        assertNoBackup(walletId)
    }

    @Test
    fun aFailedWaitForTheDiskKeepsTheBackupAndTheWalletOpens() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId, label = LABEL)
        val legacyKeys = keys(walletId).readBytes()
        val legacyCache = cache(walletId).readBytes()

        WalletFileRekey.syncToDisk = { throw java.io.SyncFailedException("no sync in this test") }
        assertEquals("the wallet did not open after a failed wait for the disk", address to LABEL, openAndRead(walletId))
        assertTrue("the file was not re-keyed", opens(walletId, PASSWORD))
        assertFalse("the empty password still opens the file", opens(walletId, LEGACY))
        assertArrayEquals("the backup does not hold the old keys file", legacyKeys, File(backup(walletId), keys(walletId).name).readBytes())
        assertArrayEquals("the backup does not hold the old cache", legacyCache, File(backup(walletId), cache(walletId).name).readBytes())

        // The next open finds files that open, removes the backup and keeps the re-keyed files.
        WalletFileRekey.syncToDisk = realSync
        val newKeys = keys(walletId).readBytes()
        assertOpensRekeyed(walletId, address)
        assertArrayEquals("a finished re-key ran again", newKeys, keys(walletId).readBytes())
    }

    @Test
    fun aKillDuringTheRestoreLeavesAWalletThatOpens() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId, label = LABEL)
        val steps = rekeySteps(walletId)
        // The keys file is back, the cache is not: half a copy of it lies in the backup folder.
        leave(walletId, steps, steps.legacyKeys, steps.newCache, backup(walletId))
        File(backup(walletId), "${cache(walletId).name}.restore").writeBytes(steps.legacyCache.copyOf(64))

        assertOpensRekeyed(walletId, address)
    }

    @Test
    fun aLegacyWalletWithNoCacheFileWaitsForItsFirstStore() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId)
        assertTrue(cache(walletId).delete())
        val keysBefore = keys(walletId).readBytes()

        // wallet2 re-keys only a wallet that has its cache file, so the re-key does not start.
        assertEquals(address, openAndClose(walletId, PASSWORD))
        assertArrayEquals("the keys file changed", keysBefore, keys(walletId).readBytes())
        assertTrue("the empty password no longer opens the file", opens(walletId, LEGACY))
        assertNoBackup(walletId)

        // A store writes the cache, and the next open re-keys.
        val wallet = WalletManager.getInstance().openWallet(path(walletId), LEGACY)
        assertTrue(wallet.status.errorString, wallet.status.isOk)
        assertTrue(wallet.store())
        wallet.close()
        assertEquals(address, openAndClose(walletId, PASSWORD))
        assertTrue(opens(walletId, PASSWORD))
        assertFalse(opens(walletId, LEGACY))
        assertNoBackup(walletId)
    }

    @Test
    fun aBackupWithNoLiveFilesIsTheWallet() {
        val walletId = newWalletId()
        val seed = newSeed()
        val address = makeLegacyWallet(seed, walletId, label = LABEL)
        val steps = rekeySteps(walletId)
        leave(walletId, steps, steps.legacyKeys, steps.legacyCache, backup(walletId))
        assertTrue(keys(walletId).delete())
        assertTrue(cache(walletId).delete())

        // start() must not make a new wallet over the backup: the backup holds the cache.
        val kit = MoneroKit(context, seed, restoreHeight, walletId, PASSWORD, WalletService(context), DEAD_NODE, false)
        runBlocking { kit.start(); kit.stop() }
        assertTrue(WalletClosings.await(closeName(walletId), CLOSE_WAIT_MS))
        assertOpensRekeyed(walletId, address)
    }

    @Test
    fun aMigratedWalletIsUntouched() {
        val walletId = newWalletId()
        val address = makeLegacyWallet(newSeed(), walletId, label = LABEL)
        assertOpensRekeyed(walletId, address)
        val keysBefore = keys(walletId).readBytes()
        val modified = keys(walletId).lastModified()

        assertEquals(address to LABEL, openAndRead(walletId))
        assertArrayEquals("an open changed the keys file of a migrated wallet", keysBefore, keys(walletId).readBytes())
        assertEquals("an open wrote the keys file of a migrated wallet again", modified, keys(walletId).lastModified())
        assertNoBackup(walletId)
    }

    @Test
    fun deleteWalletRemovesTheBackup() {
        val walletId = newWalletId()
        makeLegacyWallet(newSeed(), walletId, label = LABEL)
        val steps = rekeySteps(walletId)
        // The copies hold the spend key under the empty password.
        leave(walletId, steps, steps.newKeys, steps.legacyCache, backup(walletId))
        assertTrue(stagedBackup(walletId).mkdir())
        File(stagedBackup(walletId), keys(walletId).name).writeBytes(steps.legacyKeys)

        assertTrue(MoneroKit.deleteWallet(context, walletId))
        assertFalse(keys(walletId).exists())
        assertFalse(cache(walletId).exists())
        assertNoBackup(walletId)
    }

    /**
     * The folders that a start set aside for an empty keys file hold the wallet's address, and maybe an old
     * cache: they go with the wallet. Another wallet's files stay, also one whose name starts with this one.
     */
    @Test
    fun deleteWalletRemovesEveryEmptyKeysAsideFolderAndNothingElse() {
        val walletId = newWalletId()
        val folder = keys(walletId).parentFile!!
        val name = cache(walletId).name
        keys(walletId).writeBytes(ByteArray(0))
        cache(walletId).writeBytes(ByteArray(64) { 7 })
        for (aside in listOf("$name.empty-keys", "$name.empty-keys-2")) {
            File(folder, aside).apply { assertTrue(mkdir()) }.let {
                File(it, "$name.keys").writeBytes(ByteArray(0))
                File(it, "$name.address.txt").writeText("placeholder")
            }
        }
        val others = listOf("${name}2", "${name}2.keys", "other.keys")
        others.forEach { File(folder, it).writeText("another wallet") }
        File(folder, "${name}2.empty-keys").apply { assertTrue(mkdir()) }
            .let { File(it, "${name}2.keys").writeBytes(ByteArray(0)) }

        assertTrue(MoneroKit.deleteWallet(context, walletId))

        assertEquals(
            "the delete left files of this wallet or took files of another",
            (others + "${name}2.empty-keys").toSet(),
            folder.list().orEmpty().toSet()
        )
        assertTrue(File(folder, "${name}2.empty-keys/${name}2.keys").exists())
    }

    /**
     * The old cache holds the balance: after a kill between the keys write and the cache write, the
     * wallet shows it at once, with no node and no rescan. Needs the local regtest chain.
     */
    @Test
    fun aKillAfterTheKeysWriteKeepsTheBalanceWithNoRescan() {
        val regtest = Regtest.require()
        val walletId = newWalletId()
        makeLegacyWallet(newSeed(), walletId, height = regtest.height())
        val amount = 700_000_000_000L

        WalletManager.getInstance().setDaemon(NodeInfo.fromString(Regtest.WALLET_NODE))
        val wallet = WalletManager.getInstance().openWallet(path(walletId), LEGACY)
        val height: Long
        try {
            assertTrue(wallet.status.errorString, wallet.status.isOk)
            assertTrue(wallet.init(0, ""))
            wallet.setTrustedDaemon(true)
            regtest.fund(wallet.address, amount)
            regtest.mine(1)
            val deadline = System.currentTimeMillis() + 120_000
            while (wallet.balance < amount && System.currentTimeMillis() < deadline) {
                wallet.refresh()
                Thread.sleep(500)
            }
            assertEquals("the funding never arrived", amount, wallet.balance)
            height = wallet.blockChainHeight
            assertTrue(wallet.store())
        } finally {
            wallet.close()
        }
        val steps = rekeySteps(walletId)
        leave(walletId, steps, steps.newKeys, steps.legacyCache, backup(walletId))

        // openWallet reads the files only: the balance and the height come from the cache.
        val service = WalletService(context).also { services += it }
        val recovered = opened(service.openWallet(walletId, PASSWORD, LEGACY))
        assertEquals("the balance of the old cache is gone", amount, recovered.balance)
        assertEquals("the wallet scans again", height, recovered.blockChainHeight)
        service.stop()
        assertTrue(WalletClosings.await(closeName(walletId), CLOSE_WAIT_MS))
        assertTrue(opens(walletId, PASSWORD))
        assertFalse(opens(walletId, LEGACY))
        assertNoBackup(walletId)
    }

    // --- Tx keys (regtest) ------------------------------------------------------------------------------

    /**
     * The cache is the only holder of the per-transaction keys (a rescan cannot rebuild them): they must
     * survive the re-key. Sends from a legacy wallet on the local regtest chain, migrates, reads the key.
     */
    @Test
    fun txKeysSurviveTheMigration() {
        val regtest = Regtest.require()
        val walletId = newWalletId()
        val seed = newSeed()
        val tip = regtest.height()
        makeLegacyWallet(seed, walletId, height = tip)

        WalletManager.getInstance().setDaemon(NodeInfo.fromString(Regtest.WALLET_NODE))
        val wallet = WalletManager.getInstance().openWallet(path(walletId), LEGACY)
        val txId: String
        val txKey: String
        try {
            assertTrue(wallet.status.errorString, wallet.status.isOk)
            assertTrue(wallet.init(0, ""))
            wallet.setTrustedDaemon(true)
            regtest.fund(wallet.address, 2_000_000_000_000)
            regtest.mine(11)
            val deadline = System.currentTimeMillis() + 120_000
            while (wallet.unlockedBalance < 1_000_000_000_000 && System.currentTimeMillis() < deadline) {
                wallet.refresh()
                Thread.sleep(500)
            }
            assertTrue("the funding never unlocked (balance ${wallet.unlockedBalance})", wallet.unlockedBalance >= 1_000_000_000_000)

            val txData = TxData().apply {
                setDestination(regtest.faucetAddress)
                setAmount(100_000_000_000L)
                mixin = MoneroKit.MIXIN
                priority = PendingTransaction.Priority.Priority_Default
            }
            val pending = wallet.createTransaction(txData)
            assertEquals(pending.errorString, PendingTransaction.Status.Status_Ok, pending.status)
            // The pending transaction holds its id until the commit.
            txId = pending.firstTxId
            assertTrue(pending.errorString, pending.commit("", true))
            txKey = wallet.getTxKey(txId)
            assertTrue("no tx key before the migration", txKey.length == 64)
            wallet.disposePendingTransaction()
            assertTrue(wallet.store())
        } finally {
            wallet.close()
        }
        regtest.mine(1)
        assertTrue(opens(walletId, LEGACY))

        // The new build opens it, re-keys it, and the tx key is still there.
        val service = WalletService(context).also { services += it }
        val migrated = opened(service.openWallet(walletId, PASSWORD, LEGACY))
        assertEquals("the tx key changed in the migration", txKey, migrated.getTxKey(txId))
        service.stop()
        assertTrue(WalletClosings.await(closeName(walletId), CLOSE_WAIT_MS))
        assertTrue(opens(walletId, PASSWORD))
        assertFalse(opens(walletId, LEGACY))

        // Next launch: the password alone opens it, and the key is the same.
        val again = WalletService(context).also { services += it }
        val reopened = opened(again.openWallet(walletId, PASSWORD, null))
        assertEquals("the tx key is gone after a reopen", txKey, reopened.getTxKey(txId))
    }

    private fun <T> opened(value: T?): T {
        org.junit.Assert.assertNotNull("the wallet did not open", value)
        return value!!
    }
}
