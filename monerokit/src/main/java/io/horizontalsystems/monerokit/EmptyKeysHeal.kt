package io.horizontalsystems.monerokit

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * A wallet whose `.keys` file a power cut left with 0 bytes (PL1). wallet2 cannot read it, so the wallet never
 * opens, and the kit makes a wallet from the seed only when none of its files is there. When every rule of
 * [mayRebuild] holds, the start moves the wallet's files aside ([setAside]) and makes the wallet again from
 * the stored seed at the stored restore height. Nothing is deleted. Anything else keeps the files as they are.
 */
internal object EmptyKeysHeal {

    /** The folder that holds the files of a wallet whose keys file was empty: `<walletId>.empty-keys[-N]`. */
    const val ASIDE_SUFFIX = ".empty-keys"

    private const val MAX_ASIDE_FOLDERS = 100

    /**
     * True only when all of these hold:
     * - [keys] is a file with a size of 0 bytes (a size that cannot be read does not count);
     * - the wallet has no re-key backup (that copy can be the wallet: [hasRekeyBackup] is false);
     * - the kit holds the wallet's seed or watch-only keys ([holdsSeed]);
     * - the caller knows the wallet's primary address ([knownPrimary], checked against its file before), and
     *   the primary address that the stored seed gives ([seedPrimary]) is the same.
     * [seedPrimary] runs only when the other rules hold; a throw or null counts as no address.
     */
    fun mayRebuild(
        keys: File,
        hasRekeyBackup: Boolean,
        holdsSeed: Boolean,
        knownPrimary: String?,
        seedPrimary: () -> String?,
    ): Boolean {
        if (!isEmptyFile(keys)) return false
        if (hasRekeyBackup || !holdsSeed) return false
        if (knownPrimary.isNullOrBlank()) return false
        val derived = runCatching { seedPrimary() }.getOrNull()
        return !derived.isNullOrBlank() && derived == knownPrimary
    }

    /** The kit has the seed words (at least one, none blank), or for a watch-only wallet its address and view key. */
    fun holdsSeed(seed: Seed): Boolean = when (seed) {
        is Seed.WatchOnly -> seed.address.isNotBlank() && seed.viewPrivateKey.isNotBlank()
        is Seed.Electrum -> seed.mnemonic.isNotEmpty() && seed.mnemonic.all { it.isNotBlank() }
        is Seed.Bip39 -> seed.mnemonic.isNotEmpty() && seed.mnemonic.all { it.isNotBlank() }
    }

    private fun isEmptyFile(file: File): Boolean = runCatching {
        val path = file.toPath()
        Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == 0L
    }.getOrDefault(false)

    /** The names of [walletId]'s own files and folders in its folder: `<walletId>` and `<walletId>.*`. */
    private fun ownsName(name: String, walletId: String) = name == walletId || name.startsWith("$walletId.")

    /**
     * Moves every file of [walletId] in [folder] into a new folder `<walletId>.empty-keys[-N]`, the `.keys`
     * file last: a stop in the middle leaves the empty keys file in place, and the next start moves the rest.
     * Folders that an earlier heal set aside stay where they are. Deletes nothing. False when a move failed:
     * then the keys file is still in place and the start goes on as before. [move] is the rename; a test
     * replaces it to make a move fail.
     */
    fun setAside(
        folder: File,
        walletId: String,
        move: (from: File, to: File) -> Boolean = { from, to -> from.renameTo(to) },
    ): Boolean {
        val aside = newAsideFolder(folder, walletId) ?: return false
        val keysName = "$walletId.keys"
        val names = folder.list()?.filter { ownsName(it, walletId) && !isAsideName(it, walletId) } ?: return false
        // The keys file goes last: while it is there, a later start sees the same empty file.
        val ordered = names.filter { it != keysName } + names.filter { it == keysName }
        for (name in ordered) {
            if (!move(File(folder, name), File(aside, name))) return false
        }
        return true
    }

    private fun isAsideName(name: String, walletId: String) = name.startsWith("$walletId$ASIDE_SUFFIX")

    private fun newAsideFolder(folder: File, walletId: String): File? {
        for (n in 1..MAX_ASIDE_FOLDERS) {
            val candidate = File(folder, if (n == 1) "$walletId$ASIDE_SUFFIX" else "$walletId$ASIDE_SUFFIX-$n")
            if (candidate.exists()) continue
            return if (candidate.mkdir()) candidate else null
        }
        return null
    }

    /** The folders that [setAside] made for [walletId] in [folder]. Delete Wallet removes them with the wallet. */
    fun asideFolders(folder: File, walletId: String): List<File> =
        folder.listFiles()?.filter { it.isDirectory && isAsideName(it.name, walletId) } ?: emptyList()
}
