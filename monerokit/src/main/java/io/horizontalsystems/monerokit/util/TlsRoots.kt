package io.horizontalsystems.monerokit.util

import android.content.Context
import android.system.Os
import timber.log.Timber
import java.io.File

/**
 * The CA roots wallet2 checks a node's certificate against when the node requires verified TLS (monero
 * patch 0010 reads the file named in [ENV]). The asset is a byte copy of the iOS kit's tls-roots.pem:
 * ISRG Root X1 and X2, the Let's Encrypt roots of the Monero One nodes. The app's OpenSSL has no CA store
 * of its own, so a verified connection without this file fails closed: it never falls back to plain HTTP.
 */
internal object TlsRoots {
    const val ENV = "MONERO_TLS_CA_FILE"
    private const val ASSET = "tls-roots.pem"

    @Volatile
    private var path: String? = null

    /**
     * Writes the roots to app storage and points [ENV] at them, once per process. True when wallet2 can read
     * them. Call before the first verified init, off the main thread. The environment is set once only:
     * setenv() is not safe while other threads read the environment.
     */
    @Synchronized
    fun ensure(context: Context): Boolean {
        path?.let { return true }
        return try {
            val bytes = context.assets.open(ASSET).use { it.readBytes() }
            val file = File(context.noBackupFilesDir, ASSET)
            if (!file.isFile || !file.readBytes().contentEquals(bytes)) {
                val temp = File(file.parentFile, "$ASSET.tmp")
                temp.writeBytes(bytes)
                check(temp.renameTo(file)) { "could not move the CA roots into place" }
            }
            Os.setenv(ENV, file.absolutePath, true)
            path = file.absolutePath
            true
        } catch (e: Exception) {
            Timber.e(e, "TLS roots: not available, a node that requires verified TLS will not connect")
            false
        }
    }
}
