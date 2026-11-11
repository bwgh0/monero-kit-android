package io.horizontalsystems.monerokit

/** The address of a send is a burn address (see [MoneroAddress]): money sent there is lost. */
class BurnAddressException : IllegalArgumentException("This is a burn address. Nobody can spend money sent to it.")

/**
 * The kit's own checks before wallet2 builds a transfer, so no caller can skip them. Pure (no wallet2):
 * wallet2's address check runs in [MoneroKit.validateAddress].
 */
internal object SendChecks {

    // Wallet.SWEEP_ALL. As an amount, wallet2's Java side reads it as "send all".
    private const val SWEEP_ALL = Long.MAX_VALUE

    /** Throws when [address] does not decode, or has a burn key. */
    fun checkDestination(address: String) {
        val decoded = MoneroAddress.decode(address) ?: throw IllegalArgumentException("Invalid address")
        if (decoded.hasBurnKey) throw BurnAddressException()
    }

    /**
     * Throws unless [amount] is a real amount: 0 (or less) never means "send all", and neither does the
     * sweep marker. Only [sweepAll] sends all.
     */
    fun checkAmount(amount: Long, sweepAll: Boolean) {
        if (sweepAll) return
        if (amount <= 0L || amount >= SWEEP_ALL) throw IllegalArgumentException("Invalid amount")
    }

    fun check(amount: Long, address: String, sweepAll: Boolean) {
        checkDestination(address)
        checkAmount(amount, sweepAll)
    }
}
