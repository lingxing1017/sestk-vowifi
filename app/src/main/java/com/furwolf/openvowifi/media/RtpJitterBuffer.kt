package com.furwolf.openvowifi.media

import java.util.TreeMap
import kotlin.math.abs
import kotlin.math.ceil

/**
 * 面向跨国/代理高抖动链路的自适应 RTP 抖动缓冲：
 * - 按 16-bit 回绕序号有序缓存，自动处理 SSRC 切换与序号跳变
 * - 根据包到达间隔抖动与欠载动态升降目标缓冲水位（默认 80ms ~ 220ms）
 * - 采用渐进追帧（优先丢弃静音/低能量帧，语音段每次最多微裁 1 帧）替代一次性硬切多帧
 * - 拆分统计真丢包、抖动欠载、迟到丢弃、平滑追帧、溢出丢弃与峰值水位
 */
internal class RtpJitterBuffer(
    private val minTargetPackets: Int = DEFAULT_MIN_TARGET_PACKETS,
    private val maxTargetPackets: Int = DEFAULT_MAX_TARGET_PACKETS,
    private val maxCapacityPackets: Int = DEFAULT_MAX_CAPACITY_PACKETS,
    private val dtxIdleThresholdMisses: Int = DEFAULT_DTX_IDLE_MISSES,
    private val stableDecayTicks: Int = DEFAULT_STABLE_DECAY_TICKS,
    private val isQuietPayload: (ByteArray) -> Boolean = { false }
) {

    companion object {
        const val FRAME_MS = 20L
        const val DEFAULT_MIN_TARGET_PACKETS = 4       // 80ms 基准预缓冲
        const val DEFAULT_MAX_TARGET_PACKETS = 11      // 220ms 自适应目标上限
        const val DEFAULT_MAX_CAPACITY_PACKETS = 24    // 480ms 绝对容量上限（极端积压保护）
        const val DEFAULT_DTX_IDLE_MISSES = 10         // 连续 200ms 欠载后进入空闲重预缓冲
        const val DEFAULT_STABLE_DECAY_TICKS = 250     // 连续 5s 平稳播放后逐步回落目标水位

        private const val QUIET_TRIM_INTERVAL_TICKS = 2
        private const val ACTIVE_TRIM_INTERVAL_TICKS = 8
        private const val HEAVY_BACKLOG_TRIM_INTERVAL_TICKS = 4
        private const val HEAVY_BACKLOG_EXCESS = 6
        private const val LARGE_SEQ_JUMP_RESET = 500
        private const val MAX_COUNTED_BURST_LOSS = 20

        internal fun seqDiff(a: Int, b: Int): Int = ((a - b) shl 16) shr 16
    }

    data class RtpPacket(
        val seq: Int,
        val ssrc: Int,
        val marker: Boolean,
        val payload: ByteArray,
        val arrivalMs: Long
    )

    data class PollResult(
        val packet: RtpPacket?,
        val isPrimingOrIdle: Boolean,
        val isLoss: Boolean,
        val isUnderrun: Boolean = false,
        val trimmedBeforePacket: Boolean = false
    )

    data class StatsSnapshot(
        val rxCount: Int,
        val reorderedCount: Int,
        val packetLossCount: Int,
        val underrunPlcCount: Int,
        val lateDropCount: Int,
        val smoothCatchupDropCount: Int,
        val overflowDropCount: Int,
        val peakBufferPackets: Int,
        val peakTargetPackets: Int,
        val currentTargetPackets: Int
    ) {
        val totalPlcCount: Int get() = packetLossCount + underrunPlcCount
    }

    private val lock = Any()
    private val map = TreeMap<Int, RtpPacket>()

    private var initialized = false
    private var primed = false
    private var hasEverPrimed = false
    private var currentSsrc = 0
    private var baseSeq = 0
    private var nextPlayExtSeq = 0
    private var firstArrivalMs = 0L

    private var maxSeenExtSeq = Int.MIN_VALUE
    private var lastArrivalExtSeq = Int.MIN_VALUE
    private var lastArrivalMs = 0L
    private var jitterMs = 0.0

    private var targetPackets = minTargetPackets
    private var targetBeforeUnderrunStreak = minTargetPackets
    private var peakTargetBeforeUnderrunStreak = minTargetPackets
    private var consecutiveUnderruns = 0
    private var enteredDtxIdle = false
    private var stablePlayCount = 0
    private var ticksSinceLastTrim = ACTIVE_TRIM_INTERVAL_TICKS

    private var rxCount = 0
    private var reorderedCount = 0
    private var packetLossCount = 0
    private var underrunPlcCount = 0
    private var lateDropCount = 0
    private var smoothCatchupDropCount = 0
    private var overflowDropCount = 0
    private var peakBufferPackets = 0
    private var peakTargetPackets = minTargetPackets

    init {
        require(minTargetPackets >= 1) { "minTargetPackets must be >= 1" }
        require(maxTargetPackets >= minTargetPackets) { "maxTargetPackets must be >= minTargetPackets" }
        require(maxCapacityPackets >= maxTargetPackets + 2) { "maxCapacityPackets must exceed maxTargetPackets + 1" }
    }

    fun clear() {
        synchronized(lock) {
            map.clear()
            initialized = false
            primed = false
            hasEverPrimed = false
            maxSeenExtSeq = Int.MIN_VALUE
            lastArrivalExtSeq = Int.MIN_VALUE
            lastArrivalMs = 0L
            jitterMs = 0.0
            targetPackets = minTargetPackets
            targetBeforeUnderrunStreak = minTargetPackets
            peakTargetBeforeUnderrunStreak = minTargetPackets
            consecutiveUnderruns = 0
            enteredDtxIdle = false
            stablePlayCount = 0
            ticksSinceLastTrim = ACTIVE_TRIM_INTERVAL_TICKS
            rxCount = 0
            reorderedCount = 0
            packetLossCount = 0
            underrunPlcCount = 0
            lateDropCount = 0
            smoothCatchupDropCount = 0
            overflowDropCount = 0
            peakBufferPackets = 0
            peakTargetPackets = minTargetPackets
        }
    }

    fun snapshotStats(): StatsSnapshot = synchronized(lock) {
        StatsSnapshot(
            rxCount = rxCount,
            reorderedCount = reorderedCount,
            packetLossCount = packetLossCount,
            underrunPlcCount = underrunPlcCount,
            lateDropCount = lateDropCount,
            smoothCatchupDropCount = smoothCatchupDropCount,
            overflowDropCount = overflowDropCount,
            peakBufferPackets = peakBufferPackets,
            peakTargetPackets = peakTargetPackets,
            currentTargetPackets = targetPackets
        )
    }

    fun hasStartedPlayout(): Boolean = synchronized(lock) { hasEverPrimed }

    fun push(pkt: RtpPacket) {
        synchronized(lock) {
            rxCount++
            if (!initialized || pkt.ssrc != currentSsrc) {
                resetLocked(pkt)
                return
            }

            val extSeq = toExtendedSeqLocked(pkt.seq)
            if (abs(extSeq - nextPlayExtSeq) > LARGE_SEQ_JUMP_RESET) {
                resetLocked(pkt)
                return
            }

            // 丢弃已播放过期的迟到包
            if ((primed || hasEverPrimed) && extSeq < nextPlayExtSeq) {
                lateDropCount++
                return
            }

            if (enteredDtxIdle && pkt.marker) {
                // DTX 静音段结束后带 Marker 恢复：回退静音期间因等待触发的目标抬升
                targetPackets = minOf(targetPackets, targetBeforeUnderrunStreak).coerceAtLeast(minTargetPackets)
                peakTargetPackets = minOf(peakTargetPackets, peakTargetBeforeUnderrunStreak).coerceAtLeast(targetPackets)
                enteredDtxIdle = false
            } else if (enteredDtxIdle) {
                enteredDtxIdle = false
            }

            if (maxSeenExtSeq != Int.MIN_VALUE && extSeq < maxSeenExtSeq) {
                reorderedCount++
            }
            if (extSeq > maxSeenExtSeq) {
                maxSeenExtSeq = extSeq
            }

            updateJitterEstimateLocked(extSeq, pkt)

            if (!primed && map.isEmpty()) {
                firstArrivalMs = pkt.arrivalMs
            }

            map[extSeq] = pkt

            // 仅在极端积压超过绝对上限时硬丢最旧帧；常规偏高水位交由 pollForPlayout 平滑追帧
            while (map.size > maxCapacityPackets) {
                val firstKey = map.firstKey()
                map.remove(firstKey)
                overflowDropCount++
                if (nextPlayExtSeq <= firstKey) {
                    nextPlayExtSeq = firstKey + 1
                }
            }

            if (map.size > peakBufferPackets) {
                peakBufferPackets = map.size
            }
        }
    }

    fun pollForPlayout(nowMs: Long): PollResult {
        synchronized(lock) {
            if (!initialized) {
                return PollResult(null, isPrimingOrIdle = true, isLoss = false)
            }

            if (!primed) {
                val primeThreshold = targetPackets.coerceIn(minTargetPackets, maxTargetPackets)
                val maxWaitMs = (primeThreshold * FRAME_MS + 40L).coerceAtLeast(100L)
                val waitedMs = nowMs - firstArrivalMs
                if (map.size >= primeThreshold || (map.isNotEmpty() && waitedMs >= maxWaitMs)) {
                    primed = true
                    hasEverPrimed = true
                    nextPlayExtSeq = map.firstKey()
                    consecutiveUnderruns = 0
                } else {
                    return PollResult(null, isPrimingOrIdle = true, isLoss = false)
                }
            }

            ticksSinceLastTrim++

            // 队列为空：抖动欠载或对方静音停顿 (DTX)
            if (map.isEmpty()) {
                if (consecutiveUnderruns == 0) {
                    targetBeforeUnderrunStreak = targetPackets
                    peakTargetBeforeUnderrunStreak = peakTargetPackets
                }
                consecutiveUnderruns++
                underrunPlcCount++
                stablePlayCount = 0

                if (consecutiveUnderruns == 1 || consecutiveUnderruns == 3 || consecutiveUnderruns == 6) {
                    raiseTargetLocked(targetPackets + 1)
                }
                if (consecutiveUnderruns >= dtxIdleThresholdMisses) {
                    primed = false
                    firstArrivalMs = 0L
                    enteredDtxIdle = true
                }
                return PollResult(null, isPrimingOrIdle = false, isLoss = false, isUnderrun = true)
            }

            consecutiveUnderruns = 0

            // 平滑追帧：在缓冲持续高于目标水位时，优先裁静音帧或间隔单帧微裁，避免一次性硬切多帧
            val trimmed = maybeSmoothTrimLocked()

            // 精准命中期望序号
            val exact = map.remove(nextPlayExtSeq)
            if (exact != null) {
                nextPlayExtSeq++
                onHealthyPlayoutLocked()
                return PollResult(
                    packet = exact,
                    isPrimingOrIdle = false,
                    isLoss = false,
                    isUnderrun = false,
                    trimmedBeforePacket = trimmed
                )
            }

            // 队列非空但缺少当前序号
            val earliestKey = map.firstKey()
            if (earliestKey < nextPlayExtSeq) {
                val older = map.remove(earliestKey)
                return PollResult(
                    packet = older,
                    isPrimingOrIdle = false,
                    isLoss = false,
                    isUnderrun = false,
                    trimmedBeforePacket = trimmed
                )
            }

            val earliestPkt = map[earliestKey]!!
            val gap = earliestKey - nextPlayExtSeq

            // Talkspurt Marker 或大幅静音跳空：直接跳到新语音起点，不计入丢包
            if (earliestPkt.marker || gap > MAX_COUNTED_BURST_LOSS) {
                val pkt = map.remove(earliestKey)
                nextPlayExtSeq = earliestKey + 1
                return PollResult(
                    packet = pkt,
                    isPrimingOrIdle = false,
                    isLoss = false,
                    isUnderrun = false,
                    trimmedBeforePacket = trimmed
                )
            }

            // 突发连续丢包 5~20 帧：直接跳至最新可用帧避免大段死静音，同时准确记录丢包数
            if (gap > 4) {
                packetLossCount += gap
                stablePlayCount = 0
                val pkt = map.remove(earliestKey)
                nextPlayExtSeq = earliestKey + 1
                return PollResult(
                    packet = pkt,
                    isPrimingOrIdle = false,
                    isLoss = false,
                    isUnderrun = false,
                    trimmedBeforePacket = true
                )
            }

            // 短丢包 (1~4 帧)：推进期望序号并输出 1 帧 PLC
            nextPlayExtSeq++
            packetLossCount++
            stablePlayCount = 0
            return PollResult(
                packet = null,
                isPrimingOrIdle = false,
                isLoss = true,
                isUnderrun = false,
                trimmedBeforePacket = trimmed
            )
        }
    }

    private fun maybeSmoothTrimLocked(): Boolean {
        if (map.size < 2) return false

        // 若期望序号本身缺失且缓冲已偏高，直接跳过该缺失空洞完成追帧，避免既补 PLC 又丢真实包
        val earliestKey = map.firstKey()
        if (!map.containsKey(nextPlayExtSeq) && earliestKey > nextPlayExtSeq) {
            val gap = earliestKey - nextPlayExtSeq
            if (gap in 1..4 && map.size > targetPackets + 1 && map[earliestKey]?.marker != true) {
                nextPlayExtSeq++
                packetLossCount++
                stablePlayCount = 0
                ticksSinceLastTrim = 0
                return true
            }
            return false
        }

        // 1) 优先在静音/低能量帧裁剪 1 帧（几乎无听感痕迹）
        if (map.size > targetPackets + 1 && ticksSinceLastTrim >= QUIET_TRIM_INTERVAL_TICKS) {
            val candidateKey = if (map.containsKey(nextPlayExtSeq)) nextPlayExtSeq else earliestKey
            val candidate = map[candidateKey]
            if (candidate != null && isQuietPayload(candidate.payload)) {
                map.remove(candidateKey)
                if (nextPlayExtSeq <= candidateKey) {
                    nextPlayExtSeq = candidateKey + 1
                }
                smoothCatchupDropCount++
                ticksSinceLastTrim = 0
                return true
            }
        }

        // 2) 语音段积压超阈值：按间隔每次只裁 1 帧 (20ms)
        val excess = map.size - targetPackets
        if (excess > 2) {
            val interval = if (excess > HEAVY_BACKLOG_EXCESS) {
                HEAVY_BACKLOG_TRIM_INTERVAL_TICKS
            } else {
                ACTIVE_TRIM_INTERVAL_TICKS
            }
            if (ticksSinceLastTrim >= interval) {
                val dropKey = if (map.containsKey(nextPlayExtSeq)) nextPlayExtSeq else earliestKey
                map.remove(dropKey)
                if (nextPlayExtSeq <= dropKey) {
                    nextPlayExtSeq = dropKey + 1
                }
                smoothCatchupDropCount++
                ticksSinceLastTrim = 0
                return true
            }
        }

        return false
    }

    private fun updateJitterEstimateLocked(extSeq: Int, pkt: RtpPacket) {
        if (lastArrivalExtSeq != Int.MIN_VALUE && !pkt.marker) {
            val seqStep = extSeq - lastArrivalExtSeq
            if (seqStep in 1..25) {
                val expectedDeltaMs = seqStep * FRAME_MS
                val actualDeltaMs = (pkt.arrivalMs - lastArrivalMs).coerceAtLeast(0L)
                val transitJitter = abs(actualDeltaMs - expectedDeltaMs).toDouble()
                val alpha = if (transitJitter > jitterMs) 0.25 else 0.04
                jitterMs += (transitJitter - jitterMs) * alpha

                val jitterTarget = ceil((jitterMs * 2.0) / FRAME_MS).toInt() + 1
                if (jitterTarget > targetPackets) {
                    raiseTargetLocked(jitterTarget)
                }
            }
        }
        if (lastArrivalExtSeq == Int.MIN_VALUE || extSeq > lastArrivalExtSeq) {
            lastArrivalExtSeq = extSeq
            lastArrivalMs = pkt.arrivalMs
        }
    }

    private fun onHealthyPlayoutLocked() {
        stablePlayCount++
        if (targetPackets > minTargetPackets && stablePlayCount >= stableDecayTicks) {
            val jitterNeeded = ceil((jitterMs * 2.0) / FRAME_MS).toInt() + 1
            if (jitterNeeded <= targetPackets - 1) {
                targetPackets--
            }
            stablePlayCount = 0
        }
    }

    private fun raiseTargetLocked(desired: Int) {
        val clamped = desired.coerceIn(minTargetPackets, maxTargetPackets)
        if (clamped > targetPackets) {
            targetPackets = clamped
            if (targetPackets > peakTargetPackets) {
                peakTargetPackets = targetPackets
            }
        }
    }

    private fun resetLocked(firstPkt: RtpPacket) {
        map.clear()
        initialized = true
        primed = false
        hasEverPrimed = false
        currentSsrc = firstPkt.ssrc
        baseSeq = firstPkt.seq
        nextPlayExtSeq = 0
        maxSeenExtSeq = 0
        lastArrivalExtSeq = 0
        lastArrivalMs = firstPkt.arrivalMs
        firstArrivalMs = firstPkt.arrivalMs
        consecutiveUnderruns = 0
        enteredDtxIdle = false
        map[0] = firstPkt
        if (map.size > peakBufferPackets) {
            peakBufferPackets = map.size
        }
    }

    private fun toExtendedSeqLocked(seq16: Int): Int {
        val ref16 = (baseSeq + nextPlayExtSeq) and 0xFFFF
        val delta = seqDiff(seq16, ref16)
        return nextPlayExtSeq + delta
    }
}
