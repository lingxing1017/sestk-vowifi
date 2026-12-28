package com.furwolf.openvowifi.media

import com.furwolf.openvowifi.ike.IkeCrypto
import com.furwolf.openvowifi.tunnel.EspTunnel

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Process
import java.io.Closeable
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * 纯 Kotlin 零 NDK 实时 RTP 语音引擎
 * - 使用 Android 原生 MediaCodec (audio/amr-wb & audio/3gpp) + RFC 4867 (octet-align=1/0) 封包/解包
 * - 内置自适应抖动缓冲 (Jitter Buffer)、RTP 乱序重排、轻量丢包隐藏 (PLC) 与 20ms 恒定节拍播放
 * - 同时内置 G.711 PCMU / PCMA 与 RFC 4733 DTMF 按键音发送
 * - 使用 VOICE_COMMUNICATION 音频通路自动启用硬件回声消除 (AEC) 与降噪
 */
class RtpAudioEngine(
    private val context: Context,
    private val tunnel: EspTunnel,
    private val localRtpPort: Int,
    private val log: (String) -> Unit
) : Closeable {

    companion object {
        // 3GPP TS 26.201 AMR-WB 各 FT 模式的语音载荷比特数
        private val AMR_WB_BITS = intArrayOf(132, 177, 253, 285, 317, 365, 397, 461, 477, 40, 0, 0, 0, 0, 0, 0)
        // 3GPP TS 26.101 AMR-NB 各 FT 模式的语音载荷比特数
        private val AMR_NB_BITS = intArrayOf(95, 103, 118, 134, 148, 159, 204, 244, 39, 0, 0, 0, 0, 0, 0, 0)

        // G.711 低能量静音帧判定阈值（约 -43 dBFS，用于优先在静音段平滑追帧）
        private const val G711_QUIET_MEAN_ABS_THRESHOLD = 240

        private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L
    }

    private val running = AtomicBoolean(false)
    @Volatile private var sessionActive = AtomicBoolean(false)
    private val muted = AtomicBoolean(false)
    private val speakerOn = AtomicBoolean(false)
    private val dtmfLock = Any()

    @Volatile private var remoteIp: InetAddress? = null
    @Volatile private var remotePort: Int = -1
    @Volatile private var codec: SdpCodec.CodecChoice? = null
    @Volatile private var onFirstRtpReceived: (() -> Unit)? = null
    private val firstRtpNotified = AtomicBoolean(false)

    @Volatile private var jitterBuffer = RtpJitterBuffer()
    private val rtpSeq = AtomicInteger(IkeCrypto.random.nextInt(30000))
    private val rtpSsrc = IkeCrypto.random.nextInt()
    @Volatile private var rtpTimestamp: Long = (IkeCrypto.random.nextInt(0x1FFFFFFF)).toLong()
    private val sendLock = Any()

    private var txThread: Thread? = null
    private var rxThread: Thread? = null

    private var audioManager: AudioManager? = null
    private var prevAudioMode: Int = AudioManager.MODE_NORMAL
    private var prevSpeaker: Boolean = false

    fun setMuted(mute: Boolean) {
        muted.set(mute)
    }

    fun isMuted(): Boolean = muted.get()

    @Suppress("DEPRECATION")
    fun setSpeakerphone(on: Boolean) {
        speakerOn.set(on)
        try {
            audioManager?.isSpeakerphoneOn = on
        } catch (_: Throwable) {
        }
    }

    fun isSpeakerphoneOn(): Boolean = speakerOn.get()

    /**
     * 启动（或更新远端媒体地址/端口）双向 RTP 语音引擎
     */
    @Synchronized
    fun startOrUpdate(
        remoteMediaIp: InetAddress,
        remoteMediaPort: Int,
        chosenCodec: SdpCodec.CodecChoice,
        onFirstIncomingRtp: (() -> Unit)? = null
    ) {
        remoteIp = remoteMediaIp
        remotePort = remoteMediaPort
        if (onFirstIncomingRtp != null) onFirstRtpReceived = onFirstIncomingRtp

        if (running.get()) {
            if (codec == chosenCodec) {
                log("🔊 RTP 目标更新为 ${remoteMediaIp.hostAddress}:$remoteMediaPort (${chosenCodec.type.displayName})")
                return
            }
            stopSession(joinThreads = true)
        }

        codec = chosenCodec
        firstRtpNotified.set(false)
        val activeJitterBuffer = RtpJitterBuffer(
            isQuietPayload = { payload -> isQuietRtpPayload(chosenCodec, payload) }
        )
        jitterBuffer = activeJitterBuffer
        val activeToken = AtomicBoolean(true)
        sessionActive = activeToken
        running.set(true)

        configureAudioRouting()

        tunnel.registerMediaUdpPort(localRtpPort) { _, _, raw ->
            if (!activeToken.get()) return@registerMediaUdpPort
            val parsed = parseRtpPacket(raw, chosenCodec.payloadType) ?: return@registerMediaUdpPort
            if (firstRtpNotified.compareAndSet(false, true)) {
                onFirstRtpReceived?.invoke()
            }
            activeJitterBuffer.push(parsed)
        }

        log("🔊 启动 RTP 语音引擎 (自适应 JitterBuffer 80~220ms+PLC): 本地:$localRtpPort <-> ${remoteMediaIp.hostAddress}:$remoteMediaPort | ${chosenCodec.type.displayName}, PT=${chosenCodec.payloadType}, octetAlign=${chosenCodec.octetAlign}, DTMF=${chosenCodec.dtmfPayloadType}")

        rxThread = Thread({ runRxLoop(chosenCodec, activeJitterBuffer, activeToken) }, "Rtp-RX").apply { isDaemon = true; start() }
        txThread = Thread({ runTxLoop(chosenCodec, activeToken) }, "Rtp-TX").apply { isDaemon = true; start() }
    }

    /**
     * 发送 RFC 4733 DTMF 按键（用于拨打客服/银行 IVR 菜单）
     */
    fun sendDtmf(digit: Char) {
        val c = codec ?: return
        val dtmfPt = c.dtmfPayloadType ?: run {
            log("⚠️ 当前通话未协商 telephone-event，无法发送 DTMF '$digit'")
            return
        }
        val eventCode = when (digit) {
            in '0'..'9' -> digit - '0'
            '*' -> 10
            '#' -> 11
            else -> return
        }
        val dstIp = remoteIp ?: return
        val dstPort = remotePort
        val activeToken = sessionActive
        if (dstPort <= 0 || !activeToken.get()) return

        Thread({
            synchronized(dtmfLock) {
                try {
                    if (!activeToken.get()) return@synchronized
                    val step = c.type.sampleRate / 50
                    val ts = rtpTimestamp
                    for (i in 1..6) {
                        if (!activeToken.get()) return@synchronized
                        val isEnd = i >= 4
                        val duration = minOf(i, 4) * step
                        val payload = byteArrayOf(
                            eventCode.toByte(),
                            ((if (isEnd) 0x80 else 0x00) or 10).toByte(),
                            ((duration ushr 8) and 0xFF).toByte(),
                            (duration and 0xFF).toByte()
                        )
                        sendRtpPacket(dstIp, dstPort, dtmfPt, marker = (i == 1), ts = ts, payload = payload)
                        if (i < 6) Thread.sleep(20)
                    }
                    log("🔢 已发送 DTMF '$digit' (PT=$dtmfPt)")
                } catch (_: Throwable) {
                }
            }
        }, "Rtp-DTMF").apply { isDaemon = true; start() }
    }

    @Suppress("DEPRECATION")
    private fun configureAudioRouting() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager = am
            prevAudioMode = am.mode
            prevSpeaker = am.isSpeakerphoneOn
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isSpeakerphoneOn = speakerOn.get()
        } catch (e: Throwable) {
            log("⚠️ 配置音频通路失败: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreAudioRouting() {
        try {
            audioManager?.let { am ->
                am.isSpeakerphoneOn = prevSpeaker
                am.mode = prevAudioMode
            }
        } catch (_: Throwable) {
        }
    }

    // =========================================================================
    // 上行 TX：高优先级麦克风采集 -> MediaCodec/G711 编码 -> RFC 4867 打包 -> RTP 发送
    // =========================================================================

    @SuppressLint("MissingPermission")
    private fun runTxLoop(c: SdpCodec.CodecChoice, active: AtomicBoolean) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }

        val sampleRate = c.type.sampleRate
        val frameSamples = sampleRate / 50 // 20ms: 320 (16kHz) or 160 (8kHz)
        val frameBytes = frameSamples * 2

        var recorder: AudioRecord? = null
        var encoder: MediaCodec? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            recorder = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, frameBytes * 8)
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                log("❌ AudioRecord 初始化失败（请确认已授予麦克风权限 RECORD_AUDIO）")
                return
            }

            if (c.type == SdpCodec.AudioCodecType.AMR_WB || c.type == SdpCodec.AudioCodecType.AMR_NB) {
                val mime = if (c.type == SdpCodec.AudioCodecType.AMR_WB) "audio/amr-wb" else "audio/3gpp"
                val bitrate = if (c.type == SdpCodec.AudioCodecType.AMR_WB) 12650 else 12200
                val fmt = MediaFormat.createAudioFormat(mime, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                }
                encoder = MediaCodec.createEncoderByType(mime).apply {
                    configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }

            recorder.startRecording()
            val pcmBuf = ByteArray(frameBytes)
            val silenceBuf = ByteArray(frameBytes)
            val info = MediaCodec.BufferInfo()
            var isFirstPacket = true
            var ptsUs = 0L

            while (active.get()) {
                val read = readFully(recorder, pcmBuf, active)
                if (read < frameBytes) continue
                val inputPcm = if (muted.get()) silenceBuf else pcmBuf

                val dstIp = remoteIp ?: continue
                val dstPort = remotePort
                if (dstPort <= 0) continue

                when (c.type) {
                    SdpCodec.AudioCodecType.PCMU -> {
                        val encoded = encodePcmu(inputPcm)
                        val ts = rtpTimestamp
                        rtpTimestamp = (rtpTimestamp + frameSamples) and 0xFFFFFFFFL
                        sendRtpPacket(dstIp, dstPort, c.payloadType, isFirstPacket, ts, encoded)
                        isFirstPacket = false
                    }
                    SdpCodec.AudioCodecType.PCMA -> {
                        val encoded = encodePcma(inputPcm)
                        val ts = rtpTimestamp
                        rtpTimestamp = (rtpTimestamp + frameSamples) and 0xFFFFFFFFL
                        sendRtpPacket(dstIp, dstPort, c.payloadType, isFirstPacket, ts, encoded)
                        isFirstPacket = false
                    }
                    SdpCodec.AudioCodecType.AMR_WB, SdpCodec.AudioCodecType.AMR_NB -> {
                        val enc = encoder ?: continue
                        val inIdx = enc.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = enc.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(inputPcm)
                            enc.queueInputBuffer(inIdx, 0, inputPcm.size, ptsUs, 0)
                            ptsUs += 20_000L
                        }
                        var outIdx = enc.dequeueOutputBuffer(info, 10_000)
                        while (outIdx >= 0) {
                            val outBuf = enc.getOutputBuffer(outIdx)
                            if (outBuf != null && info.size > 0) {
                                val frame = ByteArray(info.size)
                                outBuf.position(info.offset)
                                outBuf.get(frame)
                                val rtpPayload = packAmrFrameToRtp(
                                    codecFrame = frame,
                                    isWideband = (c.type == SdpCodec.AudioCodecType.AMR_WB),
                                    octetAlign = c.octetAlign
                                )
                                if (rtpPayload != null) {
                                    val ts = rtpTimestamp
                                    rtpTimestamp = (rtpTimestamp + frameSamples) and 0xFFFFFFFFL
                                    sendRtpPacket(dstIp, dstPort, c.payloadType, isFirstPacket, ts, rtpPayload)
                                    isFirstPacket = false
                                }
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                            outIdx = enc.dequeueOutputBuffer(info, 0)
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            if (active.get()) {
                log("⚠️ RTP 上行音频线程异常: ${e.javaClass.simpleName}: ${e.message}")
            }
        } finally {
            try { recorder?.stop() } catch (_: Throwable) {}
            try { recorder?.release() } catch (_: Throwable) {}
            try { encoder?.stop() } catch (_: Throwable) {}
            try { encoder?.release() } catch (_: Throwable) {}
        }
    }

    // =========================================================================
    // 下行 RX：Jitter Buffer 20ms 恒定节拍取出 -> 解码 / PLC 补帧 -> AudioTrack 播放
    // =========================================================================

    private fun runRxLoop(c: SdpCodec.CodecChoice, activeJitterBuffer: RtpJitterBuffer, active: AtomicBoolean) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {
        }

        val sampleRate = c.type.sampleRate
        val frameSamples = sampleRate / 50
        val frameBytes = frameSamples * 2
        val silencePcm = ByteArray(frameBytes)
        var lastGoodPcm = ByteArray(frameBytes)

        var track: AudioTrack? = null
        var decoder: MediaCodec? = null
        try {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, frameBytes * 6))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()

            if (c.type == SdpCodec.AudioCodecType.AMR_WB || c.type == SdpCodec.AudioCodecType.AMR_NB) {
                val mime = if (c.type == SdpCodec.AudioCodecType.AMR_WB) "audio/amr-wb" else "audio/3gpp"
                val fmt = MediaFormat.createAudioFormat(mime, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                }
                decoder = MediaCodec.createDecoderByType(mime).apply {
                    configure(fmt, null, null, 0)
                    start()
                }
            }

            track.play()
            val info = MediaCodec.BufferInfo()
            var ptsUs = 0L
            var consecutiveMisses = 0
            val frameNs = 20_000_000L // 20ms
            var nextTickNs = System.nanoTime()

            while (active.get()) {
                val nowNs = System.nanoTime()
                val sleepNs = nextTickNs - nowNs
                if (sleepNs > 1_000_000L) {
                    try {
                        Thread.sleep(sleepNs / 1_000_000L, (sleepNs % 1_000_000L).toInt())
                    } catch (_: InterruptedException) {
                        break
                    }
                } else if (sleepNs < -100_000_000L) {
                    // 调度大幅滞后时重对齐基准时钟
                    nextTickNs = nowNs
                }

                val poll = activeJitterBuffer.pollForPlayout(monotonicMs())
                when (poll.status) {
                    RtpJitterBuffer.PollStatus.INITIAL_PRIMING -> {
                        // 首包尚未完成预缓冲：短休眠 10ms 轮询，不提前积压静音
                        nextTickNs = System.nanoTime() + 10_000_000L
                        continue
                    }
                    RtpJitterBuffer.PollStatus.REPRIMING_IDLE -> {
                        // 通话中重预缓冲期间持续喂静音帧，避免 AudioTrack 硬件欠载产生咔哒杂音
                        track.write(silencePcm, 0, silencePcm.size)
                        nextTickNs += frameNs
                        continue
                    }
                    RtpJitterBuffer.PollStatus.LOSS, RtpJitterBuffer.PollStatus.UNDERRUN -> {
                        // 丢包或欠载/DTX：前 2 帧柔和衰减，第 3 帧线性淡出至 0，之后平滑输出静音
                        consecutiveMisses++
                        when {
                            consecutiveMisses <= 2 -> {
                                attenuatePcmInPlace(lastGoodPcm)
                                track.write(lastGoodPcm, 0, lastGoodPcm.size)
                            }
                            consecutiveMisses == 3 -> {
                                fadeOutPcmInPlace(lastGoodPcm)
                                track.write(lastGoodPcm, 0, lastGoodPcm.size)
                            }
                            else -> {
                                track.write(silencePcm, 0, silencePcm.size)
                            }
                        }
                        nextTickNs += frameNs
                        continue
                    }
                    RtpJitterBuffer.PollStatus.PACKET -> Unit
                }

                val pkt = poll.packet ?: continue
                val needsFadeIn = consecutiveMisses > 0 || poll.trimmedBeforePacket
                consecutiveMisses = 0
                var playedFrames = 0

                when (c.type) {
                    SdpCodec.AudioCodecType.PCMU, SdpCodec.AudioCodecType.PCMA -> {
                        val pcm = if (c.type == SdpCodec.AudioCodecType.PCMU) {
                            decodePcmu(pkt.payload)
                        } else {
                            decodePcma(pkt.payload)
                        }
                        if (needsFadeIn) applyShortFadeIn(pcm, sampleRate)
                        track.write(pcm, 0, pcm.size)
                        if (pcm.size >= frameBytes) lastGoodPcm = pcm.copyOfRange(pcm.size - frameBytes, pcm.size)
                        playedFrames = maxOf(1, pcm.size / frameBytes)
                    }
                    SdpCodec.AudioCodecType.AMR_WB, SdpCodec.AudioCodecType.AMR_NB -> {
                        val dec = decoder ?: continue
                        val frames = unpackRtpToAmrFrames(
                            rtpPayload = pkt.payload,
                            isWideband = (c.type == SdpCodec.AudioCodecType.AMR_WB),
                            octetAlign = c.octetAlign
                        )
                        if (frames.isEmpty()) {
                            // 收到 NO_DATA (FT=15) 帧：按平滑静音处理保持节拍
                            track.write(silencePcm, 0, silencePcm.size)
                            playedFrames = 1
                        } else {
                            var fadedFirstDecoded = !needsFadeIn
                            for (frame in frames) {
                                val inIdx = dec.dequeueInputBuffer(5_000)
                                if (inIdx >= 0) {
                                    val inBuf = dec.getInputBuffer(inIdx)
                                    inBuf?.clear()
                                    inBuf?.put(frame)
                                    dec.queueInputBuffer(inIdx, 0, frame.size, ptsUs, 0)
                                    ptsUs += 20_000L
                                }
                                var outIdx = dec.dequeueOutputBuffer(info, 5_000)
                                while (outIdx >= 0) {
                                    val outBuf = dec.getOutputBuffer(outIdx)
                                    if (outBuf != null && info.size > 0) {
                                        val pcm = ByteArray(info.size)
                                        outBuf.position(info.offset)
                                        outBuf.get(pcm)
                                        if (!fadedFirstDecoded) {
                                            applyShortFadeIn(pcm, sampleRate)
                                            fadedFirstDecoded = true
                                        }
                                        track.write(pcm, 0, pcm.size)
                                        if (pcm.size >= frameBytes) {
                                            lastGoodPcm = pcm.copyOfRange(pcm.size - frameBytes, pcm.size)
                                        }
                                        playedFrames += maxOf(1, pcm.size / frameBytes)
                                    }
                                    dec.releaseOutputBuffer(outIdx, false)
                                    outIdx = dec.dequeueOutputBuffer(info, 0)
                                }
                            }
                            if (playedFrames == 0) playedFrames = 1
                        }
                    }
                }

                nextTickNs += frameNs * playedFrames
            }
        } catch (e: Throwable) {
            if (active.get()) {
                log("⚠️ RTP 下行音频线程异常: ${e.javaClass.simpleName}: ${e.message}")
            }
        } finally {
            try { track?.stop() } catch (_: Throwable) {}
            try { track?.release() } catch (_: Throwable) {}
            try { decoder?.stop() } catch (_: Throwable) {}
            try { decoder?.release() } catch (_: Throwable) {}
        }
    }

    private inline fun transformPcm16Le(
        pcm16Le: ByteArray,
        sampleLimit: Int = pcm16Le.size / 2,
        transform: (idx: Int, sample: Int) -> Int
    ) {
        val count = minOf(sampleLimit, pcm16Le.size / 2)
        for (idx in 0 until count) {
            val byteOff = idx * 2
            val lo = pcm16Le[byteOff].toInt() and 0xFF
            val hi = pcm16Le[byteOff + 1].toInt() shl 8
            val out = transform(idx, (lo or hi).toShort().toInt())
            pcm16Le[byteOff] = (out and 0xFF).toByte()
            pcm16Le[byteOff + 1] = ((out ushr 8) and 0xFF).toByte()
        }
    }

    /**
     * 轻量 PLC：对上一帧 16-bit LE PCM 做柔和衰减 (x 0.625)，避免丢包瞬间跳零产生咔哒杂音
     */
    private fun attenuatePcmInPlace(pcm16Le: ByteArray) {
        transformPcm16Le(pcm16Le) { _, sample -> (sample * 5) / 8 }
    }

    /**
     * PLC 尾帧线性淡出到 0，消除过渡到静音帧时的台阶爆音
     */
    private fun fadeOutPcmInPlace(pcm16Le: ByteArray) {
        val sampleCount = pcm16Le.size / 2
        if (sampleCount <= 0) return
        transformPcm16Le(pcm16Le, sampleCount) { idx, sample ->
            (sample * 5 * (sampleCount - idx)) / (8 * sampleCount)
        }
    }

    /**
     * 欠载恢复或平滑追帧后对新帧头部做 2.5ms 短淡入，消除波形相位跳变造成的咔哒感
     */
    private fun applyShortFadeIn(pcm16Le: ByteArray, sampleRate: Int) {
        val fadeSamples = minOf(pcm16Le.size / 2, maxOf(1, sampleRate / 400))
        if (fadeSamples <= 0) return
        transformPcm16Le(pcm16Le, fadeSamples) { idx, sample ->
            (sample * (idx + 1)) / fadeSamples
        }
    }

    /**
     * 判断 RTP 载荷是否为静音/低能量帧（G.711 低幅值或 AMR SID/NO_DATA），
     * 供 JitterBuffer 优先在无声段完成平滑追帧。
     */
    private fun isQuietRtpPayload(c: SdpCodec.CodecChoice, payload: ByteArray): Boolean {
        if (payload.isEmpty()) return true
        return when (c.type) {
            SdpCodec.AudioCodecType.PCMA, SdpCodec.AudioCodecType.PCMU -> {
                val isAlaw = c.type == SdpCodec.AudioCodecType.PCMA
                var sumAbs = 0L
                for (b in payload) {
                    sumAbs += abs(if (isAlaw) alawToLinear(b) else ulawToLinear(b))
                }
                (sumAbs / payload.size) < G711_QUIET_MEAN_ABS_THRESHOLD
            }
            SdpCodec.AudioCodecType.AMR_WB, SdpCodec.AudioCodecType.AMR_NB -> {
                if (payload.size < 2) return true
                val ft = if (c.octetAlign) {
                    (payload[1].toInt() ushr 3) and 0x0F
                } else {
                    ((payload[0].toInt() and 0x07) shl 1) or ((payload[1].toInt() ushr 7) and 0x01)
                }
                val isWideband = c.type == SdpCodec.AudioCodecType.AMR_WB
                ft == 15 || (isWideband && ft == 9) || (!isWideband && ft == 8)
            }
        }
    }

    private fun sendRtpPacket(
        dstIp: InetAddress,
        dstPort: Int,
        pt: Int,
        marker: Boolean,
        ts: Long,
        payload: ByteArray
    ) {
        val seq = rtpSeq.incrementAndGet() and 0xFFFF
        val pkt = ByteArray(12 + payload.size)
        pkt[0] = 0x80.toByte()
        pkt[1] = ((if (marker) 0x80 else 0x00) or (pt and 0x7F)).toByte()
        pkt[2] = ((seq ushr 8) and 0xFF).toByte()
        pkt[3] = (seq and 0xFF).toByte()
        pkt[4] = ((ts ushr 24) and 0xFF).toByte()
        pkt[5] = ((ts ushr 16) and 0xFF).toByte()
        pkt[6] = ((ts ushr 8) and 0xFF).toByte()
        pkt[7] = (ts and 0xFF).toByte()
        pkt[8] = ((rtpSsrc ushr 24) and 0xFF).toByte()
        pkt[9] = ((rtpSsrc ushr 16) and 0xFF).toByte()
        pkt[10] = ((rtpSsrc ushr 8) and 0xFF).toByte()
        pkt[11] = (rtpSsrc and 0xFF).toByte()
        System.arraycopy(payload, 0, pkt, 12, payload.size)
        synchronized(sendLock) {
            tunnel.sendMediaUdp(dstIp, localRtpPort, dstPort, pkt)
        }
    }

    private fun parseRtpPacket(rtp: ByteArray, expectedPt: Int): RtpJitterBuffer.RtpPacket? {
        if (rtp.size < 12) return null
        if ((rtp[0].toInt() and 0xC0) != 0x80) return null
        val pt = rtp[1].toInt() and 0x7F
        if (pt != expectedPt) return null
        val marker = (rtp[1].toInt() and 0x80) != 0
        val seq = ((rtp[2].toInt() and 0xFF) shl 8) or (rtp[3].toInt() and 0xFF)
        val ssrc = ((rtp[8].toInt() and 0xFF) shl 24) or
            ((rtp[9].toInt() and 0xFF) shl 16) or
            ((rtp[10].toInt() and 0xFF) shl 8) or
            (rtp[11].toInt() and 0xFF)

        val cc = rtp[0].toInt() and 0x0F
        val hasExt = (rtp[0].toInt() and 0x10) != 0
        val hasPad = (rtp[0].toInt() and 0x20) != 0
        var offset = 12 + cc * 4
        if (hasExt) {
            if (offset + 4 > rtp.size) return null
            val extWords = ((rtp[offset + 2].toInt() and 0xFF) shl 8) or (rtp[offset + 3].toInt() and 0xFF)
            offset += 4 + extWords * 4
        }
        var end = rtp.size
        if (hasPad && end > offset) {
            val padLen = rtp[end - 1].toInt() and 0xFF
            end -= padLen
        }
        if (offset >= end) return null
        return RtpJitterBuffer.RtpPacket(
            seq = seq,
            ssrc = ssrc,
            marker = marker,
            payload = rtp.copyOfRange(offset, end),
            arrivalMs = monotonicMs()
        )
    }

    // =========================================================================
    // RFC 4867 AMR-WB / AMR-NB RTP 封包与解包 (同时支持 octet-align=1 与 0)
    // =========================================================================

    private fun packAmrFrameToRtp(codecFrame: ByteArray, isWideband: Boolean, octetAlign: Boolean): ByteArray? {
        if (codecFrame.isEmpty()) return null
        val header = codecFrame[0].toInt() and 0xFF
        val ft = (header ushr 3) and 0x0F
        val q = (header ushr 2) and 0x01
        val bitsTable = if (isWideband) AMR_WB_BITS else AMR_NB_BITS
        val speechBits = bitsTable[ft]

        return if (octetAlign) {
            val out = ByteArray(1 + codecFrame.size)
            out[0] = 0xF0.toByte()
            System.arraycopy(codecFrame, 0, out, 1, codecFrame.size)
            out
        } else {
            val writer = BitWriter((10 + speechBits + 7) / 8)
            writer.writeBits(0x0F, 4)
            writer.writeBits(0, 1)
            writer.writeBits(ft, 4)
            writer.writeBits(q, 1)
            if (speechBits > 0) {
                writer.writeBytesBits(codecFrame, 1, speechBits)
            }
            writer.toByteArray()
        }
    }

    private fun unpackRtpToAmrFrames(rtpPayload: ByteArray, isWideband: Boolean, octetAlign: Boolean): List<ByteArray> {
        val frames = mutableListOf<ByteArray>()
        val bitsTable = if (isWideband) AMR_WB_BITS else AMR_NB_BITS
        if (rtpPayload.size < 2) return frames

        if (octetAlign) {
            val tocs = mutableListOf<Pair<Int, Int>>()
            var pos = 1
            while (pos < rtpPayload.size) {
                val b = rtpPayload[pos++].toInt() and 0xFF
                val f = (b ushr 7) and 0x01
                val ft = (b ushr 3) and 0x0F
                val q = (b ushr 2) and 0x01
                tocs.add(ft to q)
                if (f == 0) break
            }
            for ((ft, q) in tocs) {
                val byteLen = (bitsTable[ft] + 7) / 8
                if (ft == 15) continue
                if (pos + byteLen > rtpPayload.size) break
                val frame = ByteArray(1 + byteLen)
                frame[0] = ((ft shl 3) or (q shl 2)).toByte()
                if (byteLen > 0) System.arraycopy(rtpPayload, pos, frame, 1, byteLen)
                pos += byteLen
                frames.add(frame)
            }
        } else {
            val reader = BitReader(rtpPayload)
            if (reader.remainingBits() < 10) return frames
            reader.readBits(4)
            val tocs = mutableListOf<Pair<Int, Int>>()
            while (reader.remainingBits() >= 6) {
                val f = reader.readBits(1)
                val ft = reader.readBits(4)
                val q = reader.readBits(1)
                tocs.add(ft to q)
                if (f == 0) break
            }
            for ((ft, q) in tocs) {
                val speechBits = bitsTable[ft]
                if (ft == 15) continue
                if (reader.remainingBits() < speechBits) break
                val speechBytes = reader.readBytesBits(speechBits)
                val frame = ByteArray(1 + speechBytes.size)
                frame[0] = ((ft shl 3) or (q shl 2)).toByte()
                if (speechBytes.isNotEmpty()) System.arraycopy(speechBytes, 0, frame, 1, speechBytes.size)
                frames.add(frame)
            }
        }
        return frames
    }

    private class BitWriter(capacityBytes: Int) {
        private val buf = ByteArray(capacityBytes)
        private var bitPos = 0

        fun writeBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) {
                val bit = (value ushr i) and 1
                if (bit == 1) {
                    val byteIdx = bitPos / 8
                    val shift = 7 - (bitPos % 8)
                    if (byteIdx < buf.size) {
                        buf[byteIdx] = (buf[byteIdx].toInt() or (1 shl shift)).toByte()
                    }
                }
                bitPos++
            }
        }

        fun writeBytesBits(src: ByteArray, offset: Int, countBits: Int) {
            for (i in 0 until countBits) {
                val srcByteIdx = offset + (i / 8)
                val srcShift = 7 - (i % 8)
                val bit = if (srcByteIdx < src.size) ((src[srcByteIdx].toInt() ushr srcShift) and 1) else 0
                writeBits(bit, 1)
            }
        }

        fun toByteArray(): ByteArray = buf.copyOf((bitPos + 7) / 8)
    }

    private class BitReader(private val data: ByteArray) {
        private var bitPos = 0
        fun remainingBits(): Int = data.size * 8 - bitPos

        fun readBits(count: Int): Int {
            var v = 0
            for (i in 0 until count) {
                val byteIdx = bitPos / 8
                val shift = 7 - (bitPos % 8)
                val bit = (data[byteIdx].toInt() ushr shift) and 1
                v = (v shl 1) or bit
                bitPos++
            }
            return v
        }

        fun readBytesBits(countBits: Int): ByteArray {
            val out = ByteArray((countBits + 7) / 8)
            for (i in 0 until countBits) {
                val bit = readBits(1)
                if (bit == 1) {
                    val byteIdx = i / 8
                    val shift = 7 - (i % 8)
                    out[byteIdx] = (out[byteIdx].toInt() or (1 shl shift)).toByte()
                }
            }
            return out
        }
    }

    // =========================================================================
    // ITU-T G.711 PCMU / PCMA 编解码（兜底用）
    // =========================================================================

    private fun encodePcmu(pcm16Le: ByteArray): ByteArray {
        val out = ByteArray(pcm16Le.size / 2)
        for (i in out.indices) {
            val sample = (pcm16Le[i * 2].toInt() and 0xFF) or (pcm16Le[i * 2 + 1].toInt() shl 8)
            out[i] = linearToUlaw(sample.toShort().toInt())
        }
        return out
    }

    private fun decodePcmu(ulaw: ByteArray): ByteArray {
        val out = ByteArray(ulaw.size * 2)
        for (i in ulaw.indices) {
            val s = ulawToLinear(ulaw[i])
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun linearToUlaw(sampleIn: Int): Byte {
        var sample = sampleIn
        val sign = if (sample < 0) { sample = -sample; 0x80 } else 0
        if (sample > 32635) sample = 32635
        sample += 0x84
        var exp = 7
        var mask = 0x4000
        while (exp > 0 && (sample and mask) == 0) { exp--; mask = mask ushr 1 }
        val mant = (sample ushr (exp + 3)) and 0x0F
        return (sign or (exp shl 4) or mant).inv().toByte()
    }

    private fun ulawToLinear(uByte: Byte): Int {
        val u = uByte.toInt().inv() and 0xFF
        val sign = u and 0x80
        val exp = (u ushr 4) and 0x07
        val mant = u and 0x0F
        var s = ((mant shl 3) + 0x84) shl exp
        s -= 0x84
        return if (sign != 0) -s else s
    }

    private fun encodePcma(pcm16Le: ByteArray): ByteArray {
        val out = ByteArray(pcm16Le.size / 2)
        for (i in out.indices) {
            val sample = (pcm16Le[i * 2].toInt() and 0xFF) or (pcm16Le[i * 2 + 1].toInt() shl 8)
            out[i] = linearToAlaw(sample.toShort().toInt())
        }
        return out
    }

    private fun decodePcma(alaw: ByteArray): ByteArray {
        val out = ByteArray(alaw.size * 2)
        for (i in alaw.indices) {
            val s = alawToLinear(alaw[i])
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun linearToAlaw(sampleIn: Int): Byte {
        var sample = sampleIn
        val sign = if (sample >= 0) 0x80 else { sample = -sample - 1; 0x00 }
        if (sample > 32767) sample = 32767
        val comp = if (sample >= 256) {
            var exp = 7
            var mask = 0x4000
            while (exp > 1 && (sample and mask) == 0) { exp--; mask = mask ushr 1 }
            val mant = (sample ushr (exp + 3)) and 0x0F
            (exp shl 4) or mant
        } else {
            sample ushr 4
        }
        return ((comp or sign) xor 0x55).toByte()
    }

    private fun alawToLinear(aByte: Byte): Int {
        val a = (aByte.toInt() xor 0x55) and 0xFF
        val exp = (a and 0x70) ushr 4
        var s = ((a and 0x0F) shl 4) + 8
        if (exp > 0) s = (s + 0x100) shl (exp - 1)
        return if ((a and 0x80) != 0) s else -s
    }

    private fun readFully(recorder: AudioRecord, buf: ByteArray, active: AtomicBoolean): Int {
        var total = 0
        while (total < buf.size && active.get()) {
            val n = recorder.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun stopSession(joinThreads: Boolean) {
        if (!running.compareAndSet(true, false)) return
        sessionActive.set(false)
        tunnel.unregisterMediaUdpPort(localRtpPort)
        val stats = jitterBuffer.snapshotStats()
        log(
            "🔇 RTP 语音引擎已停止 (统计: 收包=${stats.rxCount}, 乱序=${stats.reorderedCount}, " +
                "真丢包=${stats.packetLossCount}, 欠载补帧=${stats.underrunPlcCount}, " +
                "迟到丢弃=${stats.lateDropCount}, 平滑追帧=${stats.smoothCatchupDropCount}, " +
                "溢出丢弃=${stats.overflowDropCount}, 峰值缓冲=${stats.peakBufferPackets}帧/目标${stats.peakTargetPackets}帧)"
        )
        jitterBuffer = RtpJitterBuffer()
        val oldTx = txThread
        val oldRx = rxThread
        txThread = null
        rxThread = null
        oldTx?.interrupt()
        oldRx?.interrupt()
        if (joinThreads) {
            val current = Thread.currentThread()
            if (oldTx != null && oldTx !== current) runCatching { oldTx.join(300) }
            if (oldRx != null && oldRx !== current) runCatching { oldRx.join(300) }
        }
        restoreAudioRouting()
    }

    @Synchronized
    override fun close() {
        stopSession(joinThreads = false)
    }
}
