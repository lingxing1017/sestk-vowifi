package com.furwolf.openvowifi.ims

/** Times are monotonic milliseconds; a failed refresh never extends the previous grant. */
internal class ImsRegistrationLease(startedAtMs: Long, expiresSec: Int) {
    private val validityMs = expiresSec * 1_000L
    val expiresAtMs = startedAtMs + validityMs
    val firstRefreshAtMs = startedAtMs + validityMs / 2
    private var retryDelayMs = 1_000L

    init { require(expiresSec > 0) }

    fun nextRetryAtMs(failedAtMs: Long): Long {
        val nextAtMs = minOf(expiresAtMs, failedAtMs + retryDelayMs)
        retryDelayMs = minOf(30_000L, retryDelayMs * 2)
        return nextAtMs
    }
}
