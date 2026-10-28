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
     * Re-encrypts the `.keys` file of [wallet], which opened with [legacy], under [password]. wallet2's
     * change_password writes the new file to `<keys>.new` and renames it over the old one, so the file on
     * disk is always the old one or the new one. The cache file has its own key (from the view key), so
     * the per-transaction keys in it stay readable. The caller must hold [password] somewhere safe before
     * this runs.
     *
     * Returns true when only [password] opens the file now. On false the wallet object may hold an error
     * status: close it (without a store) and open the file again. The legacy password still opens a file
     * whose re-key failed, and the next open tries again.
     */
    fun migrate(manager: WalletManager, wallet: Wallet, path: String, password: String, legacy: String): Boolean {
        val changed = wallet.setPassword(password)
        val status = wallet.status
        if (!changed || !status.isOk) {
            Timber.w("Wallet password migration failed (%s); the legacy password still opens it, the next open tries again", status.errorString)
            return false
        }
        val keysPath = "$path.keys"
        val newOpens = manager.verifyWalletPassword(keysPath, password, true)
        val legacyOpens = manager.verifyWalletPassword(keysPath, legacy, true)
        Timber.i("Wallet password migration done (new password opens: %s, legacy opens: %s)", newOpens, legacyOpens)
        return newOpens && !legacyOpens
    }
}
