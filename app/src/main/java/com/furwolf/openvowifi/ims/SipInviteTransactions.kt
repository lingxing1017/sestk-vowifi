package com.furwolf.openvowifi.ims

internal const val SIP_T1_MS = 500L
internal const val SIP_T2_MS = 4_000L
internal const val SIP_INVITE_WAIT_MS = 64 * SIP_T1_MS

internal data class SipInviteKey(val callId: String, val cseq: Int)

/** Seconds-long retention after an INVITE leaves the UI; all access is under callLock. */
internal class RecentSipInvites<T>(private val capacity: Int = 32) {
    private data class Entry<T>(val value: T, val expiresAtMs: Long)
    private val entries = LinkedHashMap<SipInviteKey, Entry<T>>()

    operator fun get(key: SipInviteKey, nowMs: Long): T? {
        val entry = entries[key] ?: return null
        if (nowMs < entry.expiresAtMs) return entry.value
        entries.remove(key)
        return null
    }

    fun remember(key: SipInviteKey, value: T, nowMs: Long) {
        entries.entries.removeAll { it.value.expiresAtMs <= nowMs }
        entries.remove(key)
        entries[key] = Entry(value, nowMs + SIP_INVITE_WAIT_MS)
        if (entries.size > capacity) entries.remove(entries.keys.first())
    }

    fun clear() = entries.clear()
}

/** RFC 3261 §13.3.1.4: retransmit a 2xx end-to-end, even on a reliable first hop. */
internal class SipInviteAckWindow(
    private val key: SipInviteKey,
    private val remoteTag: String,
    private val localTag: String,
    startedAtMs: Long
) {
    enum class Event { WAIT, RETRANSMIT, EXPIRED, ACKNOWLEDGED }

    private val deadlineMs = startedAtMs + SIP_INVITE_WAIT_MS
    private var intervalMs = SIP_T1_MS
    private var nextAtMs = startedAtMs + intervalMs
    private var acknowledged = false

    val nextWakeMs: Long get() = minOf(deadlineMs, nextAtMs)

    fun acknowledge(key: SipInviteKey, fromTag: String, toTag: String): Boolean {
        if (acknowledged || this.key != key || remoteTag != fromTag || localTag != toTag) return false
        acknowledged = true
        return true
    }

    fun onTimer(nowMs: Long): Event {
        if (acknowledged) return Event.ACKNOWLEDGED
        if (nowMs >= deadlineMs) return Event.EXPIRED
        if (nowMs < nextAtMs) return Event.WAIT
        intervalMs = minOf(intervalMs * 2, SIP_T2_MS)
        nextAtMs = nowMs + intervalMs
        return Event.RETRANSMIT
    }
}

/** The UI may leave an outgoing call before its INVITE transaction ends. */
internal class OutgoingSipInvite {
    enum class Provisional { CONTINUE, SEND_CANCEL, IGNORE }
    enum class Final { CONNECT, ACK_SUCCESS, ACK_AND_BYE, ACK_FAILURE, ACK_AND_END }

    var hasFinal: Boolean = false
        private set
    private var sawProvisional = false
    private var askedToCancel = false
    private var sentCancel = false
    private var selectedTag: String? = null

    fun requestCancel(): Boolean {
        askedToCancel = true
        return takeCancel()
    }

    fun onProvisional(): Provisional {
        if (hasFinal) return Provisional.IGNORE
        sawProvisional = true
        if (!askedToCancel) return Provisional.CONTINUE
        return if (takeCancel()) Provisional.SEND_CANCEL else Provisional.IGNORE
    }

    private fun takeCancel(): Boolean {
        if (hasFinal || !sawProvisional || sentCancel) return false
        sentCancel = true
        return true
    }

    fun onFinal(statusCode: Int, remoteTag: String): Final {
        val first = !hasFinal
        hasFinal = true
        if (statusCode in 200..299) {
            if (first && !askedToCancel) {
                selectedTag = remoteTag
                return Final.CONNECT
            }
            return if (selectedTag == remoteTag) Final.ACK_SUCCESS else Final.ACK_AND_BYE
        }
        return if (first && !askedToCancel) Final.ACK_AND_END else Final.ACK_FAILURE
    }
}
