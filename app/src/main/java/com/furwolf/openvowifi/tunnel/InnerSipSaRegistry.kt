package com.furwolf.openvowifi.tunnel

import com.furwolf.openvowifi.tunnel.EspTunnel.InnerSipIpsecSa
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/** One sending generation, with a short receive-only grace period for replaced SAs. */
internal class InnerSipSaRegistry(
    private val graceMs: Long = 15_000,
    private val maxRetired: Int = 2,
    private val nowMs: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) }
) {
    data class Outbound(val sa: InnerSipIpsecSa, val spi: Long, val sequence: Int)

    private class Generation(val sa: InnerSipIpsecSa, val c: ReplayWindow, val s: ReplayWindow) {
        fun inbound(spi: Int): ReplayWindow? = when (spi) {
            sa.clientSpiC.toInt() -> c
            sa.clientSpiS.toInt() -> s
            else -> null
        }
    }

    private data class Retired(val generation: Generation, val retiredAt: Long)

    // RFC 4303-style 64-packet window; only updated after successful integrity/decryption.
    private class ReplayWindow {
        private var highest = 0L
        private var seen = 0L

        fun accept(seq: Long): Boolean {
            if (seq == 0L) return false
            if (seq > highest) {
                val advance = seq - highest
                seen = if (advance >= 64) 1L else (seen shl advance.toInt()) or 1L
                highest = seq
                return true
            }
            val distance = highest - seq
            if (distance >= 64) return false
            val mask = 1L shl distance.toInt()
            if ((seen and mask) != 0L) return false
            seen = seen or mask
            return true
        }
    }

    private var active: Generation? = null
    private val retired = ArrayDeque<Retired>()
    private var closed = false

    @Synchronized
    fun current(): InnerSipIpsecSa? = active?.sa

    @Synchronized
    fun install(sa: InnerSipIpsecSa?) {
        if (closed) return
        val previous = active
        if (sa == null) {
            active = null
            retired.clear()
            return
        }
        if (previous?.sa === sa) return
        val now = nowMs()
        expireAt(now)
        val matchingCrypto = generations().filter { sameCrypto(it.sa, sa) }
        fun inboundWindow(spi: Long): ReplayWindow =
            matchingCrypto.firstNotNullOfOrNull { it.inbound(spi.toInt()) } ?: ReplayWindow()

        // When both keys and a directional SPI are unchanged, those packets cannot represent two
        // distinguishable wire SAs. Carry the counters/windows over instead of allowing replays.
        val c = inboundWindow(sa.clientSpiC)
        val s = if (sa.clientSpiC.toInt() == sa.clientSpiS.toInt()) c else inboundWindow(sa.clientSpiS)
        fun inheritOutbound(spi: Long, counter: java.util.concurrent.atomic.AtomicInteger) {
            val previousSeq = matchingCrypto.maxOfOrNull { sequenceFor(it.sa, spi) } ?: 0L
            if (previousSeq > unsigned(counter.get())) counter.set(previousSeq.toInt())
        }
        inheritOutbound(sa.serverSpiC, sa.outSeqPortC)
        inheritOutbound(sa.serverSpiS, sa.outSeqPortS)

        retired.removeAll { it.generation.sa === sa }
        if (previous != null) retired.addLast(Retired(previous, now))
        while (retired.size > maxRetired) retired.removeFirst()
        active = Generation(sa, c, s)
    }

    @Synchronized
    fun nextOutbound(dstPort: Int, srcPort: Int? = null): Outbound? {
        val sa = active?.sa ?: return null
        val toServerS = when {
            srcPort == sa.clientPortS -> false
            srcPort == sa.clientPortC -> true
            else -> dstPort == sa.serverPortS
        }
        val spi = if (toServerS) sa.serverSpiS else sa.serverSpiC
        val sequence = sequenceFor(sa, spi) + 1L
        check(sequence <= 0xffff_ffffL) { "内层 SIP ESP 序列号已耗尽，需要更新 SA" }
        if (sa.serverSpiS.toInt() == spi.toInt()) sa.outSeqPortS.set(sequence.toInt())
        if (sa.serverSpiC.toInt() == spi.toInt()) sa.outSeqPortC.set(sequence.toInt())
        return Outbound(sa, spi, sequence.toInt())
    }

    @Synchronized
    fun describeInboundSpi(spi: Int): String {
        expireAt(nowMs())
        val current = active?.sa
        if (current != null) {
            if (spi == current.clientSpiC.toInt() && spi == current.clientSpiS.toInt()) return "spi-c/s"
            if (spi == current.clientSpiC.toInt()) return "spi-c"
            if (spi == current.clientSpiS.toInt()) return "spi-s"
        }
        if (retired.any { it.generation.inbound(spi) != null }) return "retired"
        return "unknown"
    }

    /** decode returns null unless this SPI candidate authenticated and decoded the packet. */
    @Synchronized
    fun <T : Any> receive(spi: Int, sequence: Int, decode: (InnerSipIpsecSa) -> T?): T? {
        if (sequence == 0) return null
        expireAt(nowMs())
        var matchedWindow: ReplayWindow? = null
        var matchedValue: T? = null
        for (generation in generations()) {
            val window = generation.inbound(spi) ?: continue
            if (window === matchedWindow) continue
            val decoded = decode(generation.sa) ?: continue
            if (matchedWindow != null) return null // ambiguous; attribute to neither generation
            matchedWindow = window
            matchedValue = decoded
        }
        return if (matchedWindow?.accept(unsigned(sequence)) == true) matchedValue else null
    }

    @Synchronized
    fun expire() = expireAt(nowMs())

    @Synchronized
    fun close() {
        closed = true
        active = null
        retired.clear()
    }

    private fun expireAt(now: Long) {
        while (retired.isNotEmpty() && now - retired.first.retiredAt >= graceMs) retired.removeFirst()
    }

    private fun generations(): List<Generation> = listOfNotNull(active) + retired.map { it.generation }

    private fun sameCrypto(a: InnerSipIpsecSa, b: InnerSipIpsecSa): Boolean =
        a.alg.equals(b.alg, ignoreCase = true) && a.ealg.equals(b.ealg, ignoreCase = true) &&
            a.ik.contentEquals(b.ik) && (a.ealg.equals("null", ignoreCase = true) || a.ck.contentEquals(b.ck))

    private fun sequenceFor(sa: InnerSipIpsecSa, spi: Long): Long = maxOf(
        if (sa.serverSpiC.toInt() == spi.toInt()) unsigned(sa.outSeqPortC.get()) else 0L,
        if (sa.serverSpiS.toInt() == spi.toInt()) unsigned(sa.outSeqPortS.get()) else 0L
    )

    private fun unsigned(value: Int): Long = value.toLong() and 0xffff_ffffL
}
