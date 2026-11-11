package io.horizontalsystems.monerokit

/**
 * The Syncing state's progress and blocks left. wallet2 scans from the restore height only: below it, a new
 * or rescanned wallet just fast-forwards block hashes (from its built-in checkpoints), and its height climbs
 * from far below the restore height. Those blocks count as neither done nor left, so a rescan from about 30K
 * blocks back shows about 30K left from the start, not the distance from the checkpoint.
 */
internal object SyncProgress {
    /**
     * [firstBlock]: the wallet height at this kit's first report (a cached wallet starts near the tip).
     * [restoreHeight]: the height the scan starts at (0 or less: not known). Returns the progress (0 to 1)
     * and the blocks left.
     */
    fun of(daemonHeight: Long, walletHeight: Long, firstBlock: Long, restoreHeight: Long): Pair<Double, Long> {
        val start = maxOf(firstBlock, restoreHeight)
        val remaining = (daemonHeight - maxOf(walletHeight, start)).coerceAtLeast(0)
        val total = daemonHeight - start
        val progress = if (total > 0) 1 - remaining.toDouble() / total else 1.0
        return progress to remaining
    }
}
