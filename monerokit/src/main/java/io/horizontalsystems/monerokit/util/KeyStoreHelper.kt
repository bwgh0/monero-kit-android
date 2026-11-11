package io.horizontalsystems.monerokit.util

/**
 * The binding of libmonerujo's `Java_io_horizontalsystems_monerokit_util_KeyStoreHelper_slowHash`
 * (monerujo.cpp). The JNI name fixes this class name and package.
 */
internal object KeyStoreHelper {

    init {
        System.loadLibrary("monerujo")
    }

    /**
     * CryptoNight of [data]. [brokenVariant] 0 is `cn_slow_hash(data, size, hash, variant 0,
     * prehashed 0, height 0)`, the hash wallet2's `cryptonote::decrypt_key` applies to a seed
     * offset. Returns 32 bytes, or null on a native error.
     */
    @JvmStatic
    external fun slowHash(data: ByteArray, brokenVariant: Int): ByteArray?
}
