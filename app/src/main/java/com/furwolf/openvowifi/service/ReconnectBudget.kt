package com.furwolf.openvowifi.service

/** Owned by the service's main thread. A brief period online does not refill the budget. */
internal class ReconnectBudget {
    data class Retry(val delayMs: Long, val number: Int, val limit: Int)

    private val delaysMs = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L)
    private var used = 0
    private var onlineSinceMs: Long? = null

    val hasRetried: Boolean get() = used > 0

    fun reset() {
        used = 0
        onlineSinceMs = null
    }

    fun connected(nowMs: Long) {
        onlineSinceMs = nowMs
    }

    fun disconnected(nowMs: Long): Retry? {
        if (onlineSinceMs?.let { nowMs - it >= 60_000L } == true) used = 0
        onlineSinceMs = null
        val delay = delaysMs.getOrNull(used) ?: return null
        used++
        return Retry(delay, used, delaysMs.size)
    }
}
