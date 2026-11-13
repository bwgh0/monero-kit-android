package io.horizontalsystems.monerokit

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.horizontalsystems.monerokit.model.WalletManager
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * The copies that guard the re-key of a wallet file ([WalletFilePassword.migrate]). Port of the iOS
 * kit's WalletFileRekey.
 *
 * wallet2's change_password writes `<wallet>.keys` and then the cache file `<wallet>`, each through a
 * `.new` file and a rename. The cache key comes from the password, so a stop between the two writes
 * leaves the keys under the new password and the cache under the old one, and neither password opens
 * the pair. So the two files are copied to the folder `<wallet>.rekey-backup` before the change, and
 * the copy goes only when the new password opens the file and the old one does not. A copy that a
 * crash left is settled before the next open ([recoverInterrupted]): it goes back in place of live
 * files that do not open as a pair, and the re-key runs again.
 */
internal object WalletFileRekey {

    private const val BACKUP_SUFFIX = ".rekey-backup"

    /** What wallet2 says of one password for a `.keys` file. */
    enum class Check {
        OPENS,

        /** The password does not open the file, or the file is readable but corrupt. */
        DOES_NOT_OPEN,

        /** The file is gone or cannot be read. This says nothing about the password: write nothing on it. */
        UNREADABLE,
    }

    /** [path] is the path wallet2 opens: the cache file, with the keys file next to it. */
    private class Files(path: String) {
        val cache = File(path)
        val keys = File("$path.keys")
        val backup = File("$path$BACKUP_SUFFIX")

        /** A backup being copied or removed. It counts only under the name of [backup]. */
        val staged = File("$path$BACKUP_SUFFIX.partial")
    }

    fun checkPassword(manager: WalletManager, keysPath: String, password: String): Check {
        if (!canRead(keysPath)) return Check.UNREADABLE
        // watch_only: a view-only wallet stores no spend key, and the view key alone proves the password.
        // wallet2 throws on a file that it cannot read or parse, such as a keys file that a power cut left
        // with 0 bytes. The read below decides what that throw means.
        val opens = try {
            manager.verifyWalletPassword(keysPath, password, true)
        } catch (e: RuntimeException) {
            Timber.w("wallet2 could not read the keys file for the password check")
            false
        }
        if (opens) return Check.OPENS
        // wallet2 also says no when the file went away meanwhile.
        return if (canRead(keysPath)) Check.DOES_NOT_OPEN else Check.UNREADABLE
    }

    /** True when the whole file at [path] can be read. */
    fun canRead(path: String) = runCatching { File(path).readBytes() }.isSuccess

    /** True when the wallet at [path] has the backup of a re-key that did not finish. */
    fun hasBackup(path: String): Boolean = Files(path).backup.exists()

    /**
     * Copies the keys file and the cache to the backup. False when a backup is already there (it can be
     * the only good copy), when the copy failed, or when the wallet has no cache file: then nothing
     * changed. wallet2 re-keys only a wallet that has its cache file (store_to resolves that path), so
     * a wallet with no cache waits for its first store.
     */
    fun makeBackup(path: String): Boolean {
        val files = Files(path)
        if (files.backup.exists()) return false
        files.staged.deleteRecursively()
        val made = try {
            if (!files.cache.isFile) throw IOException("no cache file yet")
            if (!files.staged.mkdir()) throw IOException("no backup folder")
            copy(files.keys, File(files.staged, files.keys.name))
            copy(files.cache, File(files.staged, files.cache.name))
            files.staged.renameTo(files.backup)
        } catch (e: IOException) {
            Timber.w("The backup copy for the password change failed: %s", e.message)
            false
        }
        if (!made) files.staged.deleteRecursively()
        return made
    }

    /**
     * Waits until the disk holds one file, or for a folder the names in it (a new file or a rename). A test
     * replaces it to see the order of the steps, or to make it fail.
     */
    @Volatile
    internal var syncToDisk: (File) -> Unit = { file ->
        if (file.isDirectory) syncFolder(file) else FileInputStream(file).use { it.fd.sync() }
    }

    /** A FileInputStream does not open a folder: fsync its descriptor through Os. */
    private fun syncFolder(folder: File) {
        val fd = try {
            Os.open(folder.path, OsConstants.O_RDONLY, 0)
        } catch (e: ErrnoException) {
            throw IOException("could not open the folder", e)
        }
        try {
            Os.fsync(fd)
        } catch (e: ErrnoException) {
            throw IOException("could not sync the folder", e)
        } finally {
            runCatching { Os.close(fd) }
        }
    }

    /**
     * Waits until the disk holds the live keys file, the live cache and their names in the folder. wallet2
     * writes both files with no fsync, each through a `.new` file and a rename, and a password check reads
     * the page cache, so a power cut soon after the re-key can leave a pair with missing data. False when
     * the wait failed: then the backup must stay.
     */
    fun syncLiveFiles(path: String): Boolean {
        val files = Files(path)
        return try {
            syncToDisk(files.keys)
            syncToDisk(files.cache)
            syncToDisk(folderOf(files.cache))
            true
        } catch (e: IOException) {
            Timber.w("Could not wait for the disk after the password change: %s", e.message)
            false
        }
    }

    /**
     * Waits until the disk holds a wallet that wallet2 just made at [path]: its keys file, its cache when
     * there is one, and their names in the folder. wallet2 writes them with no fsync, and a power cut soon
     * after a create can leave a keys file with no data, which no password opens. False when the wait
     * failed; the wallet is still made.
     */
    fun syncNewWallet(path: String): Boolean {
        val files = Files(path)
        return try {
            syncToDisk(files.keys)
            if (files.cache.isFile) syncToDisk(files.cache)
            syncToDisk(folderOf(files.cache))
            true
        } catch (e: IOException) {
            Timber.w("Could not wait for the disk after the wallet was made: %s", e.message)
            false
        }
    }

    private fun folderOf(file: File): File = file.absoluteFile.parentFile ?: File(".")

    /** Removes the backup. True when nothing of it is left. */
    fun removeBackup(path: String): Boolean {
        val files = Files(path)
        files.staged.deleteRecursively()
        // One rename takes the backup out of use: a kill in the middle of the delete leaves no half backup.
        if (files.backup.exists() && !files.backup.renameTo(files.staged)) files.backup.deleteRecursively()
        files.staged.deleteRecursively()
        return !files.backup.exists() && !files.staged.exists()
    }

    /**
     * Puts the files of the backup in place of the live ones. Each file goes back through a copy (made in
     * the backup folder, so it goes with the backup) and a rename, so a kill here leaves the whole backup
     * for the next try. The backup goes only when every file is back.
     */
    fun restoreBackup(path: String): Boolean {
        val files = Files(path)
        val savedKeys = File(files.backup, files.keys.name)
        val savedCache = File(files.backup, files.cache.name)
        // Not a backup this code made: leave everything as it is.
        if (!savedKeys.isFile || !savedCache.isFile) return false
        val restored = put(savedKeys, files.keys) && put(savedCache, files.cache)
        if (restored) removeBackup(path)
        return restored
    }

    private fun put(saved: File, live: File): Boolean {
        val temp = File(saved.parentFile, "${saved.name}.restore")
        val done = try {
            copy(saved, temp)
            temp.renameTo(live)
        } catch (e: IOException) {
            Timber.w("Could not put a file of the password-change backup back: %s", e.message)
            false
        }
        if (!done) temp.delete()
        return done
    }

    /** Writes [from] to [to] and waits for the disk: the copy must be whole before wallet2 writes the files. */
    private fun copy(from: File, to: File) {
        FileOutputStream(to).use { output ->
            from.inputStream().use { it.copyTo(output) }
            output.fd.sync()
        }
    }

    /**
     * Settles a re-key that a crash stopped, which left a backup. When the live files open as a pair,
     * with [password] (wallet2 wrote both) or with [legacy] (wallet2 wrote none), they are the wallet
     * and the backup goes. When they do not open, the backup goes back in place of them. The open that
     * follows re-keys a legacy pair again. Call before wallet2 opens these files.
     */
    fun recoverInterrupted(manager: WalletManager, path: String, password: String, legacy: String?) {
        val files = Files(path)
        // A copy that never finished (the re-key never started), or a backup on its way out.
        files.staged.deleteRecursively()
        if (!files.backup.exists()) return

        when (liveFilesOpen(manager, files, listOfNotNull(password, legacy))) {
            Check.OPENS -> {
                Timber.i("An interrupted password change left files that open: removing its backup")
                removeBackup(path)
            }
            Check.DOES_NOT_OPEN -> {
                val restored = restoreBackup(path)
                Timber.w("An interrupted password change left files that do not open: its backup is back in place: %s", restored)
            }
            // No answer from the live files: the next open tries again.
            Check.UNREADABLE -> Timber.w("An interrupted password change left a backup, and the live files could not be read: leaving both")
        }
    }

    /** [Check.OPENS] when the live keys file and the live cache open as a pair with one of [passwords]. */
    private fun liveFilesOpen(manager: WalletManager, files: Files, passwords: List<String>): Check {
        // No live keys file: the backup is the wallet.
        if (!files.keys.exists()) return Check.DOES_NOT_OPEN
        for (candidate in passwords) {
            when (checkPassword(manager, files.keys.path, candidate)) {
                Check.UNREADABLE -> return Check.UNREADABLE
                Check.DOES_NOT_OPEN -> continue
                Check.OPENS -> {
                    // The cache must open with the keys file: only a full open reads both. wallet2 makes
                    // an empty cache for a wallet that has none, so the file must be there.
                    if (!files.cache.isFile) return Check.DOES_NOT_OPEN
                    val wallet = manager.openWallet(files.cache.path, candidate)
                    val opened = wallet.status.isOk
                    // This close does not store.
                    manager.close(wallet)
                    return if (opened) Check.OPENS else Check.DOES_NOT_OPEN
                }
            }
        }
        return Check.DOES_NOT_OPEN
    }
}
