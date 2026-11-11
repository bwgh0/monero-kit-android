package io.horizontalsystems.monerokit

import org.junit.Assert.assertEquals
import org.junit.Test

/** EXTRAS-2 E3b: a rescan showed "0% complete, 141.2K blocks remaining" for a scan of about 30K blocks. */
class SyncProgressTest {
    private val tip = 3_500_000L
    private val restore = tip - 30_000

    @Test
    fun `a rescan counts from the restore height, not from the hash checkpoint`() {
        // wallet2 first fast-forwards hashes: its height sits at a checkpoint 141.2K blocks back.
        val checkpoint = tip - 141_200
        assertEquals(0.0 to 30_000L, SyncProgress.of(tip, walletHeight = checkpoint, firstBlock = checkpoint, restoreHeight = restore))
        // Still below the restore height: nothing scanned yet.
        assertEquals(0.0 to 30_000L, SyncProgress.of(tip, walletHeight = restore - 500, firstBlock = checkpoint, restoreHeight = restore))
        // Half way through the scan.
        val (progress, left) = SyncProgress.of(tip, walletHeight = restore + 15_000, firstBlock = checkpoint, restoreHeight = restore)
        assertEquals(0.5, progress, 1e-9)
        assertEquals(15_000L, left)
        assertEquals(1.0 to 0L, SyncProgress.of(tip, walletHeight = tip, firstBlock = checkpoint, restoreHeight = restore))
    }

    @Test
    fun `a cached wallet counts from where it opened`() {
        val opened = tip - 1_000
        assertEquals(0.0 to 1_000L, SyncProgress.of(tip, walletHeight = opened, firstBlock = opened, restoreHeight = restore))
        val (progress, left) = SyncProgress.of(tip, walletHeight = opened + 250, firstBlock = opened, restoreHeight = restore)
        assertEquals(0.25, progress, 1e-9)
        assertEquals(750L, left)
    }

    @Test
    fun `no restore height or no node height`() {
        assertEquals(0.0 to 10_000L, SyncProgress.of(tip, walletHeight = tip - 10_000, firstBlock = tip - 10_000, restoreHeight = 0))
        // The node's height is not known yet: nothing left to show.
        assertEquals(1.0 to 0L, SyncProgress.of(0, walletHeight = restore, firstBlock = restore, restoreHeight = restore))
    }
}
