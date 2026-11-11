package io.horizontalsystems.monerokit

/** The address of a send is a burn address (see [MoneroAddress]): money sent there is lost. */
class BurnAddressException : IllegalArgumentException("This is a burn address. Nobody can spend money sent to it.")

/**
 * The kit's own checks before wallet2 builds a transfer, so no caller can skip them. Pure (no wallet2):
 * wallet2's address check runs in [MoneroKit.validateAddress].
 */
internal object SendChecks {

    /** Throws when [address] does not decode, or has a burn key. */
    fun checkDestination(address: String) {
        val decoded = MoneroAddress.decode(address) ?: throw IllegalArgumentException("Invalid address")
        if (decoded.hasBurnKey) throw BurnAddressException()
    }
}
