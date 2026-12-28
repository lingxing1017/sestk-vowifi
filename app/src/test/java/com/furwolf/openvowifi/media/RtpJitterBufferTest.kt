package com.furwolf.openvowifi.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RtpJitterBufferTest {

    private fun pkt(
        seq: Int,
        arrivalMs: Long,
        ssrc: Int = 0x11223344,
        marker: Boolean = false,
        quiet: Boolean = false
    ): RtpJitterBuffer.RtpPacket = RtpJitterBuffer.RtpPacket(
        seq = seq and 0xFFFF,
        ssrc = ssrc,
        marker = marker,
        payload = byteArrayOf(if (quiet) 0 else 100),
        arrivalMs = arrivalMs
    )

    @Test
    fun steadyInOrderStreamPlaysWithoutLossOrDrops() {
        val jb = RtpJitterBuffer()
        var now = 1_000L

        // 前 3 帧尚未达到 4 帧预缓冲
        for (seq in 0 until 3) {
            jb.push(pkt(seq, now))
            val res = jb.pollForPlayout(now)
            assertEquals(RtpJitterBuffer.PollStatus.INITIAL_PRIMING, res.status)
            assertNull(res.packet)
            now += 20L
        }

        // 第 4 帧到达完成预缓冲，立即播出 seq=0
        jb.push(pkt(3, now))
        val played = mutableListOf<Int>()
        val first = jb.pollForPlayout(now)
        assertEquals(RtpJitterBuffer.PollStatus.PACKET, first.status)
        assertEquals(0, first.packet?.seq)
        played.add(first.packet!!.seq)
        now += 20L

        for (seq in 4 until 60) {
            jb.push(pkt(seq, now))
            val res = jb.pollForPlayout(now)
            assertNotNull(res.packet)
            assertFalse(res.trimmedBeforePacket)
            played.add(res.packet!!.seq)
            now += 20L
        }

        val stats = jb.snapshotStats()
        assertEquals(60, stats.rxCount)
        assertEquals(0, stats.reorderedCount)
        assertEquals(0, stats.packetLossCount)
        assertEquals(0, stats.underrunPlcCount)
        assertEquals(0, stats.lateDropCount)
        assertEquals(0, stats.smoothCatchupDropCount)
        assertEquals(0, stats.overflowDropCount)
        assertEquals(RtpJitterBuffer.DEFAULT_MIN_TARGET_PACKETS, stats.currentTargetPackets)
        assertEquals((0 until played.size).toList(), played)
    }

    @Test
    fun burstyProxyJitterAdaptsTargetAndAvoidsHardOverflowChop() {
        val jb = RtpJitterBuffer()
        var now = 0L

        // 预缓冲 4 帧 (seq 0..3)
        for (seq in 0..3) {
            jb.push(pkt(seq, now))
            now += 20L
        }
        // 正常播出 seq 0..3 后队列清空
        for (expected in 0..3) {
            val res = jb.pollForPlayout(now)
            assertEquals(expected, res.packet?.seq)
            now += 20L
        }

        // 模拟代理 160ms 卡顿：连续 4 个 20ms 节拍无包到达 -> 欠载补帧并抬升自适应目标水位
        repeat(4) {
            val res = jb.pollForPlayout(now)
            assertNull(res.packet)
            assertEquals(RtpJitterBuffer.PollStatus.UNDERRUN, res.status)
            now += 20L
        }

        // 紧接着 10 个包按原顺序扎堆到达（旧实现会在第 9 帧触发一次性硬切 5 帧）
        for (seq in 4..13) {
            jb.push(pkt(seq, now))
        }

        val statsAfterBurst = jb.snapshotStats()
        assertEquals(0, statsAfterBurst.overflowDropCount)
        assertEquals(0, statsAfterBurst.reorderedCount)
        assertTrue(statsAfterBurst.peakTargetPackets > RtpJitterBuffer.DEFAULT_MIN_TARGET_PACKETS)
        assertEquals(10, statsAfterBurst.peakBufferPackets)

        // 后续恢复正常 20ms 节拍，逐帧平滑播放，不允许单次跳掉 5 帧
        var prevSeq = -1
        for (seq in 14..40) {
            jb.push(pkt(seq, now))
            val res = jb.pollForPlayout(now)
            val cur = res.packet!!.seq
            if (prevSeq >= 0) {
                assertTrue("Expected at most 1-frame smooth skip, got $prevSeq -> $cur", cur - prevSeq <= 2)
            }
            prevSeq = cur
            now += 20L
        }

        val finalStats = jb.snapshotStats()
        assertEquals(0, finalStats.overflowDropCount)
        assertEquals(4, finalStats.underrunPlcCount)
        assertEquals(0, finalStats.packetLossCount)
    }

    @Test
    fun smoothCatchUpPrefersQuietFramesAndPacesActiveSpeech() {
        val jb = RtpJitterBuffer(
            minTargetPackets = 4,
            maxTargetPackets = 4,
            maxCapacityPackets = 20,
            isQuietPayload = { it.isNotEmpty() && it[0] == 0.toByte() }
        )
        var now = 0L
        for (seq in 0..3) {
            jb.push(pkt(seq, now, quiet = false))
            now += 20L
        }
        assertEquals(0, jb.pollForPlayout(now).packet?.seq)
        now += 20L

        // 灌入 7 帧积压（其中 seq 5 为静音帧，其余为语音帧）
        jb.push(pkt(4, now, quiet = false))
        jb.push(pkt(5, now, quiet = true))
        jb.push(pkt(6, now, quiet = false))
        jb.push(pkt(7, now, quiet = false))
        jb.push(pkt(8, now, quiet = false))
        jb.push(pkt(9, now, quiet = false))
        jb.push(pkt(10, now, quiet = false))

        // 此时队列大小 10（超过 target=4 达 6 帧），但单次 poll 最多只裁 1 帧（seq=1），播出 seq=2
        val firstTrim = jb.pollForPlayout(now)
        assertTrue(firstTrim.trimmedBeforePacket)
        assertEquals(2, firstTrim.packet?.seq)
        now += 20L

        // 紧接着下一个 tick 在冷却期内不应再裁语音帧，正常播出 seq=3
        val next = jb.pollForPlayout(now)
        assertFalse(next.trimmedBeforePacket)
        assertEquals(3, next.packet?.seq)
        now += 20L

        // 再过 1 帧正常播出 seq=4；此时剩余 6 帧（> target+1=5）且队首是静音帧 seq=5，
        // 满足 2 帧静音冷却即可优先裁掉静音帧 seq=5 并播出 seq=6
        assertEquals(4, jb.pollForPlayout(now).packet?.seq)
        now += 20L
        val quietTrim = jb.pollForPlayout(now)
        assertTrue(quietTrim.trimmedBeforePacket)
        assertEquals(6, quietTrim.packet?.seq)

        val stats = jb.snapshotStats()
        assertEquals(2, stats.smoothCatchupDropCount)
        assertEquals(0, stats.overflowDropCount)
    }

    @Test
    fun targetDecaysBackToBaselineAfterSustainedHealthyPlayout() {
        val jb = RtpJitterBuffer(
            minTargetPackets = 4,
            maxTargetPackets = 10,
            stableDecayTicks = 20
        )
        var now = 0L
        for (seq in 0..3) {
            jb.push(pkt(seq, now))
            now += 20L
        }
        for (i in 0..3) {
            jb.pollForPlayout(now)
            now += 20L
        }
        // 触发 1 次欠载抬高 targetPackets 到 5
        assertEquals(RtpJitterBuffer.PollStatus.UNDERRUN, jb.pollForPlayout(now).status)
        assertEquals(5, jb.snapshotStats().currentTargetPackets)
        now += 20L

        // 恢复连续平稳到达 200 帧后，jitter 衰减且 target 回落回基准 4
        for (seq in 4..220) {
            jb.push(pkt(seq, now))
            jb.pollForPlayout(now)
            now += 20L
        }

        assertEquals(4, jb.snapshotStats().currentTargetPackets)
        assertTrue(jb.snapshotStats().peakTargetPackets >= 5)
    }

    @Test
    fun separatesTrueSequenceLossFromUnderrunAndDtxMarker() {
        val jb = RtpJitterBuffer(
            minTargetPackets = 4,
            maxTargetPackets = 10,
            dtxIdleThresholdMisses = 5
        )
        var now = 0L
        // 推送 0, 1, [缺 2, 3], 4, 5
        jb.push(pkt(0, now)); now += 20L
        jb.push(pkt(1, now)); now += 20L
        jb.push(pkt(4, now)); now += 20L
        jb.push(pkt(5, now)); now += 20L

        assertEquals(0, jb.pollForPlayout(now).packet?.seq); now += 20L
        assertEquals(1, jb.pollForPlayout(now).packet?.seq); now += 20L

        // 序号 2 与 3 缺失：计为真丢包而非欠载
        val loss1 = jb.pollForPlayout(now)
        assertNull(loss1.packet)
        assertEquals(RtpJitterBuffer.PollStatus.LOSS, loss1.status)
        now += 20L

        val loss2 = jb.pollForPlayout(now)
        assertNull(loss2.packet)
        assertEquals(RtpJitterBuffer.PollStatus.LOSS, loss2.status)
        now += 20L

        assertEquals(4, jb.pollForPlayout(now).packet?.seq); now += 20L
        assertEquals(5, jb.pollForPlayout(now).packet?.seq); now += 20L

        val beforeDtx = jb.snapshotStats()
        assertEquals(2, beforeDtx.packetLossCount)
        assertEquals(0, beforeDtx.underrunPlcCount)
        assertEquals(4, beforeDtx.currentTargetPackets)

        // 连续 5 帧队列空进入 DTX 空闲重预缓冲
        repeat(5) {
            val underrun = jb.pollForPlayout(now)
            assertEquals(RtpJitterBuffer.PollStatus.UNDERRUN, underrun.status)
            now += 20L
        }
        assertEquals(RtpJitterBuffer.PollStatus.REPRIMING_IDLE, jb.pollForPlayout(now).status)
        now += 200L

        // 新语音段带 Marker 恢复（序号跳过静音段到 20）：回退 DTX 抬升且不计真丢包
        for (seq in 20..23) {
            jb.push(pkt(seq, now, marker = (seq == 20)))
            now += 20L
        }
        val resumed = jb.pollForPlayout(now)
        assertEquals(20, resumed.packet?.seq)

        val afterDtx = jb.snapshotStats()
        assertEquals(2, afterDtx.packetLossCount)
        assertEquals(5, afterDtx.underrunPlcCount)
        assertEquals(4, afterDtx.currentTargetPackets)
    }

    @Test
    fun handles16BitWraparoundReorderingAndLateDrops() {
        val jb = RtpJitterBuffer()
        var now = 0L
        // 跨越 65535 -> 0，且 0 先于 65535 到达（乱序）
        jb.push(pkt(65534, now)); now += 20L
        jb.push(pkt(0, now)); now += 20L
        jb.push(pkt(65535, now)); now += 20L
        jb.push(pkt(1, now)); now += 20L

        assertEquals(65534, jb.pollForPlayout(now).packet?.seq); now += 20L
        assertEquals(65535, jb.pollForPlayout(now).packet?.seq); now += 20L
        assertEquals(0, jb.pollForPlayout(now).packet?.seq); now += 20L
        assertEquals(1, jb.pollForPlayout(now).packet?.seq); now += 20L

        // 已播放过的旧包 65535 迟到，应被计为迟到丢弃
        jb.push(pkt(65535, now))

        val stats = jb.snapshotStats()
        assertEquals(1, stats.reorderedCount)
        assertEquals(1, stats.lateDropCount)
        assertEquals(0, stats.packetLossCount)
    }

    @Test
    fun backloggedMissingHoleSkipsWithoutDroppingRealPacket() {
        val jb = RtpJitterBuffer(minTargetPackets = 4, maxTargetPackets = 4)
        var now = 0L
        for (seq in 0..3) {
            jb.push(pkt(seq, now))
            now += 20L
        }
        assertEquals(0, jb.pollForPlayout(now).packet?.seq)
        now += 20L

        // 此时期望 seq=1，先取出 1..3 后，构造 seq=4 缺失但 5..10 全部积压（map.size=6 > target+1=5）
        assertEquals(1, jb.pollForPlayout(now).packet?.seq); now += 20L
        assertEquals(2, jb.pollForPlayout(now).packet?.seq); now += 20L
        assertEquals(3, jb.pollForPlayout(now).packet?.seq); now += 20L
        for (seq in 5..10) {
            jb.push(pkt(seq, now))
        }

        // 期望 seq=4 缺失且缓冲积压：应直接跳过缺失空洞 4 并播出真实包 5（计 1 丢包、0 平滑删真实包）
        val res = jb.pollForPlayout(now)
        assertEquals(5, res.packet?.seq)
        assertTrue(res.trimmedBeforePacket)

        val stats = jb.snapshotStats()
        assertEquals(1, stats.packetLossCount)
        assertEquals(0, stats.smoothCatchupDropCount)
    }

    @Test
    fun ssrcSwitchAndExtremeCapacityOverflowAreHandledSafely() {
        val jb = RtpJitterBuffer(
            minTargetPackets = 4,
            maxTargetPackets = 8,
            maxCapacityPackets = 12
        )
        var now = 0L
        for (seq in 10..13) {
            jb.push(pkt(seq, now, ssrc = 1))
            now += 20L
        }
        assertEquals(10, jb.pollForPlayout(now).packet?.seq)

        // 切换 SSRC（例如 183 彩铃切到 200 OK 接听）
        for (seq in 500..515) {
            jb.push(pkt(seq, now, ssrc = 2))
            now += 5L
        }

        val stats = jb.snapshotStats()
        assertEquals(20, stats.rxCount)
        assertEquals(4, stats.overflowDropCount) // 16 - 12 = 4
        assertEquals(12, stats.peakBufferPackets)

        val afterSwitch = jb.pollForPlayout(now)
        // 满载 12 帧（高于 target）在开播时仅平滑微裁 1 帧 (504)，从 505 开始连续播放
        assertTrue(afterSwitch.trimmedBeforePacket)
        assertEquals(505, afterSwitch.packet?.seq)
        assertEquals(506, jb.pollForPlayout(now + 20L).packet?.seq)
        assertEquals(1, jb.snapshotStats().smoothCatchupDropCount)
    }
}
