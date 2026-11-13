package io.horizontalsystems.monerokit

import io.horizontalsystems.monerokit.model.Wallet
import io.horizontalsystems.monerokit.model.WalletManager
import timber.log.Timber

/**
 * The password of a wallet2 file. The `.keys` file holds the private spend key. Builds before this one
 * encrypted it with the empty password ([LEGACY]), so anyone with the app's files could read the spend
 * key. The caller now passes its own secret, and a file that opens only with the legacy password is
 * re-keyed to that secret when it opens.
 */
internal object WalletFilePassword {

    /** The password that every wallet file had before the caller passed one. */
    const val LEGACY = ""

    /** A caller's password has at least this many characters (32 random bytes as hex are 64). */
    const val MIN_LENGTH = 32

    class Opened(val wallet: Wallet, val withLegacyPassword: Boolean)

    /**
     * Opens the wallet file at [path] with [password], or else with [legacy]. Returns null when neither
     * opens it. A try with the wrong password stops in wallet2's load_keys, before the cache loads, and
     * its close does not store, so a failed try writes nothing.
     */
    fun open(manager: WalletManager, path: String, password: String, legacy: String?): Opened? {
        for ((candidate, isLegacy) in candidates(manager, "$path.keys", password, legacy)) {
            val wallet = manager.openWallet(path, candidate)
            if (wallet.status.isOk) {
                Timber.i("Wallet opened with the %s password", if (isLegacy) "legacy" else "wallet")
                return Opened(wallet, isLegacy)
            }
            Timber.d("wallet status is %s", wallet.status)
            manager.close(wallet)
        }
        return null
    }

    /**
     * The passwords to try, in order. The one that verifyWalletPassword accepts comes alone. When neither
     * passes the check, both come, the wallet password first, and the real open decides.
     */
    private fun candidates(manager: WalletManager, keysPath: String, password: String, legacy: String?): List<Pair<String, Boolean>> {
        val all = listOfNotNull(password to false, legacy?.takeIf { it != password }?.let { it to true })
        if (all.size == 1) return all
        // watch_only: a view-only wallet stores no spend key, and the view key alone proves the password.
        return all.firstOrNull { manager.verifyWalletPassword(keysPath, it.first, true) }?.let { listOf(it) } ?: all
    }

    /**
     * Re-encrypts the files of [wallet], which opened with [legacy], under [password]. wallet2's
     * change_password writes the keys file and then the cache, each through a `.new` file and a rename.
     * The cache key comes from the password, so the two files open only as a pair: both old or both new.
     * A stop between the two writes leaves a pair that no password opens. So both files are copied first
     * ([WalletFileRekey]), and the copy goes back when the change did not finish. The cache keeps its
     * content, so the per-transaction keys in it stay readable. The caller must hold [password] somewhere
     * safe before this runs.
     *
     * Returns true when only [password] opens the file now. The backup can stay after a true (the wait for
     * the disk failed), and the next open removes it or puts it back. On false the files are as they were, or the
     * files and the copy stay for the next open, and the wallet object can hold the new password in
     * memory: close it (without a store) and open the file again. The legacy password still opens a file
     * whose re-key failed, and the next open tries again.
     */
    fun migrate(manager: WalletManager, wallet: Wallet, path: String, password: String, legacy: String): Boolean {
        if (!WalletFileRekey.makeBackup(path)) {
            Timber.w("Wallet password migration not started: no backup copy; the legacy password still opens it, the next open tries again")
            return false
        }
        val changed = wallet.setPassword(password)
        val status = wallet.status
        val keysPath = "$path.keys"
        val newCheck = WalletFileRekey.checkPassword(manager, keysPath, password)
        val legacyCheck = WalletFileRekey.checkPassword(manager, keysPath, legacy)
        if (changed && status.isOk && newCheck == WalletFileRekey.Check.OPENS && legacyCheck == WalletFileRekey.Check.DOES_NOT_OPEN) {
            // The checks above read the page cache. The backup goes only when the disk holds the new pair.
            if (WalletFileRekey.syncLiveFiles(path)) {
                WalletFileRekey.removeBackup(path)
            } else {
                Timber.w("Wallet password migration: the new files are not on the disk for sure; the backup stays for the next open")
            }
            Timber.i("Wallet password migration done")
            return true
        }
        if (newCheck == WalletFileRekey.Check.UNREADABLE || legacyCheck == WalletFileRekey.Check.UNREADABLE) {
            // No answer from the files: write nothing more. The backup stays and the next open decides with it.
            Timber.w("Wallet password migration not checked: the files could not be read back (%s); leaving the backup", status.errorString)
            return false
        }
        val restored = WalletFileRekey.restoreBackup(path)
        Timber.w("Wallet password migration failed (%s; new password opens: %s, legacy opens: %s); the backup is back in place: %s",
            status.errorString, newCheck == WalletFileRekey.Check.OPENS, legacyCheck == WalletFileRekey.Check.OPENS, restored)
        return false
    }
}
