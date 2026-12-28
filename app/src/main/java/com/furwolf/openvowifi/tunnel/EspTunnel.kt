package com.furwolf.openvowifi.tunnel

import com.furwolf.openvowifi.ike.IkeCrypto
import com.furwolf.openvowifi.ike.IkeV2EpdgClient
import com.furwolf.openvowifi.util.HexUtils

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 纯用户态 ESP 隧道 + IPv4/IPv6 + UDP + 极简用户态 TCP + ICMP 探测
 * + 可选内层 SIP IPsec Transport Mode (RFC 3329 ipsec-3gpp，同时支持 UDP 与 TCP)
 */
class EspTunnel(
    private val live: IkeV2EpdgClient.LiveEpdgTunnel,
    private val log: (String) -> Unit
) : Closeable {

    data class InnerSipIpsecSa(
        val alg: String,          // "hmac-sha-1-96" or "hmac-md5-96"
        val ealg: String,         // "aes-cbc", "null", "des-ede3-cbc"
        val ik: ByteArray,        // 16B
        val ck: ByteArray,        // 16B
        val clientSpiC: Long,
        val clientSpiS: Long,
        val serverSpiC: Long,
        val serverSpiS: Long,
        val clientPortC: Int,
        val clientPortS: Int,
        val serverPortC: Int,
        val serverPortS: Int
    ) {
        val outSeqPortS = AtomicInteger(0)
        val outSeqPortC = AtomicInteger(0)
    }

    val isIpv6: Boolean
    val localIp: InetAddress
    val pcscfIps: List<InetAddress>
    @Volatile var pcscfIp: InetAddress
    val localIpText: String
    val pcscfIpText: String get() = pcscfIp.hostAddress ?: ""

    private val innerSipSas = InnerSipSaRegistry()
    private val reassembly = InnerIpReassembly()

    var innerSipSa: InnerSipIpsecSa?
        get() = innerSipSas.current()
        set(value) = innerSipSas.install(value)

    /** Called once on a tunnel failure, after closing its socket. Never called for close(). */
    @Volatile var onTunnelBroken: ((String) -> Unit)? = null

    @Volatile
    var onUdpReceived: ((srcPort: Int, dstPort: Int, payload: ByteArray, viaInnerIpsec: Boolean) -> Unit)? = null

    @Volatile
    var onTcpStreamData: ((conn: TcpConn, data: ByteArray) -> Unit)? = null

    @Volatile
    var onTcpConnClosed: ((conn: TcpConn) -> Unit)? = null

    // 按目标本地端口分发 RTP / RTCP 媒体 UDP（直接走外层 ESP 隧道，不经过内层 SIP IPsec）
    private val mediaUdpListeners = ConcurrentHashMap<Int, (srcIp: InetAddress, srcPort: Int, payload: ByteArray) -> Unit>()

    fun registerMediaUdpPort(localPort: Int, listener: (srcIp: InetAddress, srcPort: Int, payload: ByteArray) -> Unit) {
        if (state.get() == State.CLOSED) return
        mediaUdpListeners[localPort] = listener
        if (state.get() == State.CLOSED) mediaUdpListeners.remove(localPort, listener)
    }

    fun unregisterMediaUdpPort(localPort: Int) {
        mediaUdpListeners.remove(localPort)
    }

    private enum class State { NEW, RUNNING, CLOSED }

    private val state = AtomicReference(State.NEW)
    private val outerOutSeq = AtomicInteger(0)
    private val ip4IdCounter = AtomicInteger(1000)
    private val nextIkeMsgId = AtomicInteger(live.nextIkeMsgId)
    private val wireSendLock = Any()
    @Volatile private var keepaliveThread: Thread? = null

    // ICMP Ping 等待器
    @Volatile private var pingLatch: CountDownLatch? = null
    @Volatile private var pingReplyInfo: String? = null

    // 主动 IKEv2 DPD 探测等待器（串行化防 msgId 并发冲突）
    private val ikeProbeLock = Any()
    @Volatile private var pendingDpdMsgId: Int? = null
    @Volatile private var pendingDpdLatch: CountDownLatch? = null
    @Volatile private var pendingDpdAcked: Boolean = false

    // 活跃的用户态 TCP 连接表 (key = "localPort:remotePort") 及同四元组历史序号
    private val tcpConns = ConcurrentHashMap<String, TcpConn>()
    private val lastClientTcpSeq = ConcurrentHashMap<String, Long>()

    init {
        val v4Local = live.internalIpv4.firstOrNull()?.substringBefore("/")
        val v4Pcscfs = live.pcscfIpv4
        val v6Local = live.internalIpv6.firstOrNull()?.substringBefore("/")
        val v6Pcscfs = live.pcscfIpv6

        if (!v4Local.isNullOrBlank() && v4Pcscfs.isNotEmpty()) {
            isIpv6 = false
            localIp = InetAddress.getByName(v4Local)
            pcscfIps = v4Pcscfs.map { InetAddress.getByName(it) }
            pcscfIp = pcscfIps[0]
        } else if (!v6Local.isNullOrBlank() && v6Pcscfs.isNotEmpty()) {
            isIpv6 = true
            localIp = InetAddress.getByName(v6Local)
            pcscfIps = v6Pcscfs.map { InetAddress.getByName(it) }
            pcscfIp = pcscfIps[0]
        } else {
            throw IllegalStateException(
                "未找到匹配地址族的 IMS 内网 IP 与 P-CSCF (IPv4=${live.internalIpv4}/${live.pcscfIpv4}, IPv6=${live.internalIpv6}/${live.pcscfIpv6})"
            )
        }
        localIpText = localIp.hostAddress ?: ""
    }

    fun selectPcscf(index: Int) {
        if (index in pcscfIps.indices) {
            pcscfIp = pcscfIps[index]
        }
    }

    fun formatHostForSip(addrText: String): String =
        if (addrText.contains(":")) "[$addrText]" else addrText

    fun start() {
        if (!state.compareAndSet(State.NEW, State.RUNNING)) return
        try {
            live.transport.setSoTimeout(1000)
        } catch (e: IOException) {
            breakTunnel("ESP socket 无法开始接收: ${e.message}")
            return
        }
        val proxySuffix = if (live.transport.isProxied) ", 代理=${live.transport.routeSummary}" else ""
        log("    ESP 底层参数: ePDG=${live.remoteEndpointLabel}, nonEspMarker=${live.useNonEspMarkerForIke}, Child=${live.childKeys.suite}$proxySuffix")

        if (live.useNonEspMarkerForIke) {
            keepaliveThread = Thread({
                while (state.get() == State.RUNNING) {
                    try {
                        Thread.sleep(20000)
                        if (state.get() != State.RUNNING) break
                        sendRawWire(byteArrayOf(0xFF.toByte()))
                    } catch (_: InterruptedException) {
                        break
                    } catch (_: IOException) {
                        // Fatal socket errors already stop the tunnel; a transient send may recover.
                    }
                }
            }, "EspTunnel-NAT-KA").apply { isDaemon = true }
            if (state.get() == State.RUNNING) keepaliveThread?.start()
        }
        Thread(::receiveLoop, "EspTunnel-RX").apply {
            isDaemon = true
            priority = (Thread.NORM_PRIORITY + 2).coerceAtMost(Thread.MAX_PRIORITY)
            start()
        }
    }

    private fun receiveLoop() {
        val buf = ByteArray(65535) // Never silently truncate an outer ESP datagram at 8 KiB.
        var failures = 0
        try {
            while (state.get() == State.RUNNING) {
                reassembly.expire()
                innerSipSas.expire()
                val received = try {
                    live.transport.receive(buf)
                } catch (_: SocketTimeoutException) {
                    failures = 0 // expected, healthy idle polling
                    continue
                } catch (e: IOException) {
                    if (state.get() != State.RUNNING) break
                    failures++
                    if (isFatalSocketError(e) || failures >= 3) {
                        breakTunnel("ESP socket 接收失败: ${e.javaClass.simpleName}: ${e.message}")
                        break
                    }
                    Thread.sleep(50L * failures)
                    continue
                }
                failures = 0
                if (state.get() != State.RUNNING) break
                try {
                    handleIncomingWirePacket(buf.copyOf(received.length))
                } catch (e: Exception) {
                    if (state.get() == State.RUNNING) log("⚠️ ESP 入站包处理失败: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            if (state.compareAndSet(State.RUNNING, State.CLOSED)) releaseSession()
        }
    }

    private fun isFatalSocketError(error: IOException): Boolean {
        if (live.transport.isClosed) return true
        var cause: Throwable? = error
        repeat(8) {
            val current = cause ?: return false
            val message = current.message.orEmpty()
            if (FATAL_SOCKET_MESSAGES.any { message.contains(it, ignoreCase = true) }) return true
            cause = current.cause
        }
        return false
    }

    /**
     * 向当前 P-CSCF 发送一条 ICMP Echo Request 验证外层 ESP 隧道连通性
     */
    fun pingPcscf(timeoutMs: Long = 2000): String? {
        val latch = CountDownLatch(1)
        pingReplyInfo = null
        pingLatch = latch
        try {
            if (!isIpv6) {
                val icmp = ByteArray(16)
                icmp[0] = 8 // Echo Request
                icmp[1] = 0
                writeUInt16(icmp, 4, 0x1234)
                writeUInt16(icmp, 6, 1)
                val csum = internetChecksum(icmp, 0, icmp.size)
                writeUInt16(icmp, 2, csum)
                sendInnerIpPayload(protocol = 1, payload = icmp)
            } else {
                val icmp6 = ByteArray(16)
                icmp6[0] = 128.toByte() // ICMPv6 Echo Request
                icmp6[1] = 0
                writeUInt16(icmp6, 4, 0x1234)
                writeUInt16(icmp6, 6, 1)
                val csum = transportChecksum(localIp, pcscfIp, 58, icmp6)
                writeUInt16(icmp6, 2, csum)
                sendInnerIpPayload(protocol = 58, payload = icmp6)
            }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            return pingReplyInfo
        } finally {
            pingLatch = null
        }
    }

    /**
     * 按需主动发送一条加密 IKEv2 空载荷 INFORMATIONAL（RFC 7296 DPD）探测外层 ePDG 隧道生死。
     * 仅在收到通过完整性校验且 msgId 匹配的 Responder 响应时返回 true。
     */
    fun probeIkeDpd(timeoutMs: Long = 3_000L): Boolean {
        if (state.get() != State.RUNNING || timeoutMs <= 0L) return false
        if (!live.ikeKeys.suite.isAead && live.ikeKeys.suite.integId == 0) return false
        return synchronized(ikeProbeLock) {
            if (state.get() != State.RUNNING) return@synchronized false
            val msgId = nextIkeMsgId.getAndIncrement()
            val latch = CountDownLatch(1)
            pendingDpdAcked = false
            pendingDpdMsgId = msgId
            pendingDpdLatch = latch
            try {
                val perAttemptMs = (timeoutMs / 2L).coerceAtLeast(1L)
                for (attempt in 1..2) {
                    if (state.get() != State.RUNNING) return@synchronized false
                    try {
                        sendIkeInformational(0x08, msgId, 0, ByteArray(0), reportSocketFailure = false)
                    } catch (_: Exception) {
                        return@synchronized false
                    }
                    if (latch.await(perAttemptMs, TimeUnit.MILLISECONDS)) {
                        return@synchronized pendingDpdAcked && state.get() == State.RUNNING
                    }
                }
                false
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            } finally {
                pendingDpdMsgId = null
                pendingDpdLatch = null
            }
        }
    }

    fun sendUdp(srcPort: Int, dstPort: Int, payload: ByteArray, useInnerIpsec: Boolean) {
        val udpBytes = buildUdpPacket(localIp, pcscfIp, srcPort, dstPort, payload)
        sendTransportPacket(
            nextHeader = 17,
            srcPort = srcPort,
            dstPort = dstPort,
            dstIp = pcscfIp,
            transportBytes = udpBytes,
            useInnerIpsec = useInnerIpsec
        )
    }

    /**
     * 发送任意目标内网 IP 的明文 UDP（用于 RTP / RTCP 语音媒体流，目标为 SDP 里的 MGW 媒体 IP，走外层 ESP 隧道）
     */
    fun sendMediaUdp(dstIp: InetAddress, srcPort: Int, dstPort: Int, payload: ByteArray) {
        val udpBytes = buildUdpPacket(localIp, dstIp, srcPort, dstPort, payload)
        val innerIpBytes = wrapIpHeader(localIp, dstIp, protocol = 17, payload = udpBytes)
        val outerEsp = wrapOuterEsp(innerIpBytes, nextHeader = if (dstIp is Inet6Address) 41 else 4)
        sendRawWire(outerEsp)
    }

    // =========================================================================
    // 极简用户态 TCP 连接（支持明文 TCP 与内层 SIP IPsec Transport Mode TCP）
    // =========================================================================

    inner class TcpConn(
        val localPort: Int,
        val remotePort: Int,
        val useInnerIpsec: Boolean,
        val remoteIp: InetAddress = pcscfIp,
        val isServerAccepted: Boolean = false,
        initialSeqOverride: Long? = null
    ) : Closeable {
        @Volatile var connected = false
        @Volatile var resetOrClosed = false
        val initialLocalSeq: Long = initialSeqOverride
            ?: (IkeCrypto.random.nextInt(0x3FFFFFFF) + 0x10000).toLong()
        var localSeq: Long = initialLocalSeq
        @Volatile var lastPeerAck: Long = initialLocalSeq
        @Volatile private var firstUnackedAtNanos: Long = 0L
        var remoteInitialSeq: Long = 0L
        var remoteSeq: Long = 0L
        @Volatile var synAckAcknowledged = !isServerAccepted
        var pendingFinSeq: Long? = null
        val outOfOrder = LinkedHashMap<Long, ByteArray>()
        var outOfOrderBytes: Int = 0
        val synLatch = CountDownLatch(1)
        private val sendLock = Any()

        internal fun sendSynAck() {
            synchronized(sendLock) {
                val synAck = buildTcpSegment(
                    srcPort = localPort,
                    dstPort = remotePort,
                    seq = initialLocalSeq,
                    ack = (remoteInitialSeq + 1) and 0xFFFFFFFFL,
                    flags = 0x12, // SYN + ACK
                    payload = ByteArray(0),
                    withMssOption = true,
                    dstIp = remoteIp,
                    mssOption = effectiveTcpMss(useInnerIpsec)
                )
                localSeq = (initialLocalSeq + 1) and 0xFFFFFFFFL
                sendTransportPacket(
                    nextHeader = 6,
                    srcPort = localPort,
                    dstPort = remotePort,
                    dstIp = remoteIp,
                    transportBytes = synAck,
                    useInnerIpsec = useInnerIpsec
                )
            }
        }

        fun sendData(data: ByteArray) {
            synchronized(sendLock) {
                var offset = 0
                val mss = effectiveTcpMss(useInnerIpsec)
                while (offset < data.size) {
                    val chunkLen = minOf(mss, data.size - offset)
                    val chunk = data.copyOfRange(offset, offset + chunkLen)
                    val tcp = buildTcpSegment(
                        srcPort = localPort,
                        dstPort = remotePort,
                        seq = localSeq,
                        ack = remoteSeq,
                        flags = 0x18, // PSH + ACK
                        payload = chunk,
                        withMssOption = false,
                        dstIp = remoteIp
                    )
                    sendTransportPacket(
                        nextHeader = 6,
                        srcPort = localPort,
                        dstPort = remotePort,
                        dstIp = remoteIp,
                        transportBytes = tcp,
                        useInnerIpsec = useInnerIpsec
                    )
                    if (lastPeerAck == localSeq) {
                        firstUnackedAtNanos = System.nanoTime()
                    }
                    localSeq = (localSeq + chunkLen) and 0xFFFFFFFFL
                    offset += chunkLen
                }
            }
        }

        fun sendAck() {
            synchronized(sendLock) {
                val tcp = buildTcpSegment(
                    srcPort = localPort,
                    dstPort = remotePort,
                    seq = localSeq,
                    ack = remoteSeq,
                    flags = 0x10, // ACK
                    payload = ByteArray(0),
                    withMssOption = false,
                    dstIp = remoteIp
                )
                sendTransportPacket(
                    nextHeader = 6,
                    srcPort = localPort,
                    dstPort = remotePort,
                    dstIp = remoteIp,
                    transportBytes = tcp,
                    useInnerIpsec = useInnerIpsec
                )
            }
        }

        internal fun sendFinAck() {
            synchronized(sendLock) {
                val tcp = buildTcpSegment(
                    srcPort = localPort,
                    dstPort = remotePort,
                    seq = localSeq,
                    ack = remoteSeq,
                    flags = 0x11, // FIN + ACK
                    payload = ByteArray(0),
                    withMssOption = false,
                    dstIp = remoteIp
                )
                sendTransportPacket(
                    nextHeader = 6,
                    srcPort = localPort,
                    dstPort = remotePort,
                    dstIp = remoteIp,
                    transportBytes = tcp,
                    useInnerIpsec = useInnerIpsec
                )
                localSeq = (localSeq + 1) and 0xFFFFFFFFL
            }
        }

        internal fun onClientHandshakeAck(expectedAck: Long, peerIsn: Long) {
            synchronized(sendLock) {
                localSeq = expectedAck
                lastPeerAck = expectedAck
                firstUnackedAtNanos = 0L
                remoteInitialSeq = peerIsn
                remoteSeq = (peerIsn + 1) and 0xFFFFFFFFL
                connected = true
                sendAck()
            }
            synLatch.countDown()
        }

        internal fun onPeerAck(peerAck: Long) {
            synchronized(sendLock) {
                if (seqDiff(peerAck, lastPeerAck) > 0 && seqDiff(peerAck, localSeq) <= 0) {
                    lastPeerAck = peerAck
                    firstUnackedAtNanos = if (lastPeerAck == localSeq) 0L else System.nanoTime()
                }
            }
        }

        fun unackedAgeMs(nowNanos: Long = System.nanoTime()): Long = synchronized(sendLock) {
            val started = firstUnackedAtNanos
            if (started == 0L || lastPeerAck == localSeq) 0L
            else ((nowNanos - started) / 1_000_000L).coerceAtLeast(0L)
        }

        internal fun sendRstAt(rstSeq: Long) {
            synchronized(sendLock) {
                val tcp = buildTcpSegment(
                    srcPort = localPort,
                    dstPort = remotePort,
                    seq = rstSeq and 0xFFFFFFFFL,
                    ack = 0L,
                    flags = 0x04, // RST
                    payload = ByteArray(0),
                    withMssOption = false,
                    dstIp = remoteIp
                )
                sendTransportPacket(
                    nextHeader = 6,
                    srcPort = localPort,
                    dstPort = remotePort,
                    dstIp = remoteIp,
                    transportBytes = tcp,
                    useInnerIpsec = useInnerIpsec
                )
            }
        }

        internal fun sendRst() {
            synchronized(sendLock) {
                val seqs = if (lastPeerAck != localSeq) listOf(lastPeerAck, localSeq) else listOf(lastPeerAck)
                for (rstSeq in seqs) {
                    sendRstAt(rstSeq)
                }
            }
        }

        fun reset() {
            tcpConns.remove("$localPort:$remotePort", this)
            if (connected && !resetOrClosed) {
                try {
                    sendRst()
                } catch (_: Throwable) {
                }
            }
            markClosed()
        }

        override fun close() {
            tcpConns.remove("$localPort:$remotePort", this)
            if (connected && !resetOrClosed) {
                try {
                    sendFinAck()
                } catch (_: Throwable) {
                }
            }
            markClosed()
        }

        internal fun markClosed() {
            if (!isServerAccepted) {
                recordClientTcpSeq("$localPort:$remotePort", localSeq)
            }
            connected = false
            resetOrClosed = true
            firstUnackedAtNanos = 0L
            outOfOrder.clear()
            outOfOrderBytes = 0
            pendingFinSeq = null
            synLatch.countDown()
            onTcpConnClosed?.invoke(this)
        }
    }

    private fun recordClientTcpSeq(key: String, seq: Long) {
        val normalized = seq and 0xFFFFFFFFL
        lastClientTcpSeq.compute(key) { _, prev ->
            if (prev == null || seqDiff(normalized, prev) > 0) normalized else prev
        }
    }

    fun openTcp(localPort: Int, remotePort: Int, useInnerIpsec: Boolean, timeoutMs: Long = 4000): TcpConn? {
        if (state.get() == State.CLOSED) return null
        val key = "$localPort:$remotePort"
        tcpConns.remove(key)?.reset()
        val prevSeq = lastClientTcpSeq[key]
        val nextIsn = if (prevSeq != null) {
            (prevSeq + 65_536L + IkeCrypto.random.nextInt(65_536).toLong()) and 0xFFFFFFFFL
        } else {
            null
        }
        val conn = TcpConn(localPort, remotePort, useInnerIpsec, initialSeqOverride = nextIsn)
        tcpConns[key] = conn
        var established = false

        try {
            for (attempt in 1..2) {
                if (state.get() == State.CLOSED) return null
                val syn = buildTcpSegment(
                    srcPort = localPort,
                    dstPort = remotePort,
                    seq = conn.localSeq,
                    ack = 0,
                    flags = 0x02, // SYN
                    payload = ByteArray(0),
                    withMssOption = true,
                    dstIp = conn.remoteIp,
                    mssOption = effectiveTcpMss(useInnerIpsec)
                )
                sendTransportPacket(
                    nextHeader = 6,
                    srcPort = localPort,
                    dstPort = remotePort,
                    dstIp = conn.remoteIp,
                    transportBytes = syn,
                    useInnerIpsec = useInnerIpsec
                )
                if (conn.synLatch.await(timeoutMs / 2, TimeUnit.MILLISECONDS)) {
                    established = conn.connected && state.get() != State.CLOSED
                    return if (established) conn else null
                }
            }
            return null
        } finally {
            if (!established || state.get() == State.CLOSED) {
                tcpConns.remove(key, conn)
                if (!established) conn.markClosed()
            }
        }
    }

    private fun sendTransportPacket(
        nextHeader: Int,
        srcPort: Int,
        dstPort: Int,
        dstIp: InetAddress,
        transportBytes: ByteArray,
        useInnerIpsec: Boolean
    ) {
        val outbound = if (useInnerIpsec) innerSipSas.nextOutbound(dstPort, srcPort) else null
        if (outbound != null) {
            val innerEsp = wrapInnerSipEsp(outbound.sa, outbound.spi, outbound.sequence, transportBytes, nextHeader)
            sendInnerIpPayload(protocol = 50, payload = innerEsp, dstIp = dstIp)
        } else {
            sendInnerIpPayload(protocol = nextHeader, payload = transportBytes, dstIp = dstIp)
        }
    }

    private fun sendInnerIpPayload(protocol: Int, payload: ByteArray, dstIp: InetAddress = pcscfIp) {
        val innerIpBytes = wrapIpHeader(localIp, dstIp, protocol = protocol, payload = payload)
        val outerEsp = wrapOuterEsp(innerIpBytes, nextHeader = if (isIpv6) 41 else 4)
        sendRawWire(outerEsp)
    }

    private fun sendRawWire(bytes: ByteArray, reportSocketFailure: Boolean = true) {
        try {
            synchronized(wireSendLock) {
                val host = live.remoteHost
                if (host != null) {
                    live.transport.sendToHost(bytes, bytes.size, host, live.remotePort)
                } else {
                    live.transport.send(bytes, bytes.size, live.remoteAddr, live.remotePort)
                }
            }
        } catch (e: IOException) {
            if (reportSocketFailure && isFatalSocketError(e)) {
                breakTunnel("ESP socket 发送失败: ${e.javaClass.simpleName}: ${e.message}")
            }
            throw e
        }
    }

    private fun handleIncomingWirePacket(pkt: ByteArray) {
        if (pkt.size <= 1) return // NAT-T 1-byte keepalive

        if (live.useNonEspMarkerForIke && pkt.size >= 4 && readInt32(pkt, 0) == 0) {
            handleIncomingIkeControl(pkt.copyOfRange(4, pkt.size))
            return
        }
        if (!live.useNonEspMarkerForIke && pkt.size >= 28 && matchesIkeSpis(pkt)) {
            handleIncomingIkeControl(pkt)
            return
        }

        if (pkt.size < 12) {
            log("    [RX] 收到短包 (${pkt.size}B): ${HexUtils.bytesToHex(pkt)}")
            return
        }

        val spi = pkt.copyOfRange(0, 4)
        if (!spi.contentEquals(live.childKeys.spiI)) {
            log("    [RX] 收到未知 SPI 包 (${pkt.size}B): spi=${HexUtils.bytesToHex(spi)} (期望 ${HexUtils.bytesToHex(live.childKeys.spiI)})")
            return
        }

        val (nextHdr, innerIp) = try {
            unwrapOuterEsp(pkt)
        } catch (e: Throwable) {
            log("⚠️ 外层 ESP 解密失败 (${pkt.size}B): ${e.javaClass.simpleName}: ${e.message}")
            return
        }

        if (nextHdr != 4 && nextHdr != 41) {
            log("    [RX] 外层 ESP 解密成功但 nextHdr=$nextHdr (${innerIp.size}B)")
            return
        }
        val datagram = reassembly.accept(innerIp, version = if (nextHdr == 4) 4 else 6) ?: return
        handleInnerDatagram(datagram)
    }

    private fun matchesIkeSpis(packet: ByteArray): Boolean =
        live.spiI.indices.all { packet[it] == live.spiI[it] } &&
            live.spiR.indices.all { packet[8 + it] == live.spiR[it] }

    private fun handleIncomingIkeControl(ikePkt: ByteArray) {
        if (ikePkt.size < 32 || !matchesIkeSpis(ikePkt)) return
        if ((ikePkt[17].toInt() and 0xf0) != 0x20 || (ikePkt[18].toInt() and 0xff) != 37 ||
            (ikePkt[16].toInt() and 0xff) != 46 || // authenticated SK, not a clear INFORMATIONAL
            readInt32(ikePkt, 24) != ikePkt.size || readUInt16(ikePkt, 30) != ikePkt.size - 28
        ) return
        if (!live.ikeKeys.suite.isAead && live.ikeKeys.suite.integId == 0) return

        val dirFlags = ikePkt[19].toInt() and 0x28
        val msgId = readInt32(ikePkt, 20)
        if (dirFlags == 0x20) {
            // Responder 对我方主动 DPD 请求的回复：需先通过 SK 完整性校验再放行等待器
            if (pendingDpdMsgId != msgId) return
            try {
                IkeCrypto.decryptSkOrSkfPayload(live.ikeKeys, ikePkt, 32)
            } catch (_: Exception) {
                return
            }
            if (pendingDpdMsgId == msgId) {
                pendingDpdAcked = true
                pendingDpdLatch?.countDown()
            }
            return
        }
        if (dirFlags != 0x00) return // must be a request from the original responder

        val plain = try {
            IkeCrypto.decryptSkOrSkfPayload(live.ikeKeys, ikePkt, 32)
        } catch (_: Exception) {
            return
        }
        val deletes = parseInformational(ikePkt[28].toInt() and 0xff, plain) ?: return
        val reason = when {
            deletes.ike -> "收到 ePDG 已认证的 IKE DELETE，当前 IKE SA 已关闭"
            deletes.child -> "收到 ePDG 已认证的 IKE DELETE，当前 ESP Child SA 已关闭"
            else -> null
        }
        val replyChildDelete = deletes.child && !deletes.ike
        val response = if (replyChildDelete) {
            // Peer deletes its inbound SPI (our outbound); acknowledge our matching inbound SPI.
            byteArrayOf(0, 0, 0, 12, 3, 4, 0, 1) + live.childKeys.spiI
        } else {
            ByteArray(0)
        }
        try {
            if (plain.isEmpty()) log("💓 收到 ePDG IKEv2 DPD 心跳，自动回复响应")
            sendIkeInformational(0x28, readInt32(ikePkt, 20), if (replyChildDelete) 42 else 0, response, reason == null)
        } catch (e: Exception) {
            if (reason == null && state.get() == State.RUNNING) log("⚠️ 回复 IKEv2 INFORMATIONAL 失败: ${e.message}")
        } finally {
            if (reason != null) breakTunnel(reason)
        }
    }

    private data class IkeDeletes(val ike: Boolean, val child: Boolean)

    private fun parseInformational(firstPayload: Int, plain: ByteArray): IkeDeletes? {
        var payload = firstPayload
        var offset = 0
        var deleteIke = false
        var deleteChild = false
        while (payload != 0) {
            if (plain.size - offset < 4) return null
            val length = readUInt16(plain, offset + 2)
            if (length !in 4..(plain.size - offset)) return null
            when (payload) {
                42 -> {
                    if (length < 8) return null
                    val protocol = plain[offset + 4].toInt() and 0xff
                    val spiSize = plain[offset + 5].toInt() and 0xff
                    val count = readUInt16(plain, offset + 6)
                    if (length != 8 + spiSize * count) return null
                    when (protocol) {
                        1 -> {
                            if (spiSize != 0 || count != 0) return null
                            deleteIke = true
                        }
                        2, 3 -> {
                            if (spiSize != 4 || count == 0) return null
                            if (protocol == 3) {
                                val outboundSpi = readInt32(live.childKeys.spiR, 0)
                                for (i in 0 until count) {
                                    if (readInt32(plain, offset + 8 + i * 4) == outboundSpi) deleteChild = true
                                }
                            }
                        }
                    }
                }
                41 -> if (length < 8 || (plain[offset + 5].toInt() and 0xff) > length - 8) return null
                else -> if ((plain[offset + 1].toInt() and 0x80) != 0) return null
            }
            payload = plain[offset].toInt() and 0xff
            offset += length
        }
        return if (offset == plain.size) IkeDeletes(deleteIke, deleteChild) else null
    }

    private fun sendIkeInformational(
        flags: Int,
        msgId: Int,
        payloadType: Int,
        payload: ByteArray,
        reportSocketFailure: Boolean = true
    ) {
        val packet = IkeCrypto.buildEncryptedIkeMessage(
            keys = live.ikeKeys,
            spiI = live.spiI,
            spiR = live.spiR,
            exchangeType = 37,
            flags = flags,
            messageId = msgId,
            firstInnerPayloadType = payloadType,
            innerPlaintext = payload
        )
        val wire = if (live.useNonEspMarkerForIke) ByteArray(4) + packet else packet
        sendRawWire(wire, reportSocketFailure)
    }

    private fun handleInnerDatagram(datagram: InnerIpReassembly.Datagram) {
        val (version, source, protocol, payload) = datagram
        when (protocol) {
            1, 58 -> {
                val type = payload[0].toInt() and 0xff
                val code = if (payload.size > 1) payload[1].toInt() and 0xff else 0
                val info = "ICMP(v$version) from ${source.hostAddress} type=$type code=$code (${payload.size}B)"
                log("    [RX] $info")
                if ((protocol == 1 && type == 0) || (protocol == 58 && type == 129)) {
                    pingReplyInfo = info
                    pingLatch?.countDown()
                }
            }
            17 -> deliverUdp(source, payload, viaInnerIpsec = false)
            6 -> deliverTcp(source, payload, viaInnerIpsec = false)
            50 -> {
                if (payload.size < 8) return
                val spi = readInt32(payload, 0)
                val seq = readInt32(payload, 4)
                val decoded = innerSipSas.receive(spi, seq) { sa ->
                    try {
                        unwrapInnerSipEsp(sa, payload)
                    } catch (_: Exception) {
                        null // this SPI candidate did not authenticate/decode; try the retained generation
                    }
                }
                if (decoded == null) {
                    val spiLabel = innerSipSas.describeInboundSpi(spi)
                    log("    [RX-InnerESP] 内层 SIP ESP 丢弃 (${payload.size}B, target=$spiLabel, seq=${seq.toLong() and 0xFFFFFFFFL})")
                    return
                }
                val (innerNext, innerData) = decoded
                when (innerNext) {
                    17 -> deliverUdp(source, innerData, viaInnerIpsec = true)
                    6 -> deliverTcp(source, innerData, viaInnerIpsec = true)
                }
            }
            else -> log("    [RX] 内层 IPv$version from ${source.hostAddress} proto=$protocol (${payload.size}B)")
        }
    }

    private fun deliverUdp(srcAddr: InetAddress, udpPkt: ByteArray, viaInnerIpsec: Boolean) {
        if (udpPkt.size < 8) return
        val srcPort = readUInt16(udpPkt, 0)
        val dstPort = readUInt16(udpPkt, 2)
        val end = readUInt16(udpPkt, 4)
        if (end !in 8..udpPkt.size) return
        if (!viaInnerIpsec) {
            val mediaCb = mediaUdpListeners[dstPort]
            if (mediaCb != null) {
                mediaCb(srcAddr, srcPort, udpPkt.copyOfRange(8, end))
                return
            }
        }
        // RTP/RTCP can arrive after the listener is removed, or on an unregistered RTCP port.
        // Don't feed it to IMS. Do not impose a hard-coded SIP port or inspect binary SIP bodies.
        if (looksLikeSipDatagram(udpPkt, 8, end)) {
            onUdpReceived?.invoke(srcPort, dstPort, udpPkt.copyOfRange(8, end), viaInnerIpsec)
        }
    }

    private fun deliverTcp(source: InetAddress, tcpPkt: ByteArray, viaInnerIpsec: Boolean) {
        if (tcpPkt.size < 20) return
        val srcPort = readUInt16(tcpPkt, 0)
        val dstPort = readUInt16(tcpPkt, 2)
        val peerSeq = readInt32(tcpPkt, 4).toLong() and 0xFFFFFFFFL
        val peerAck = readInt32(tcpPkt, 8).toLong() and 0xFFFFFFFFL
        val dataOffset = ((tcpPkt[12].toInt() ushr 4) and 0x0F) * 4
        val flags = tcpPkt[13].toInt() and 0xFF
        val payload = if (dataOffset in 20..tcpPkt.size) tcpPkt.copyOfRange(dataOffset, tcpPkt.size) else ByteArray(0)

        val key = "$dstPort:$srcPort"
        val isPureSyn = (flags and 0x02) != 0 && (flags and 0x10) == 0
        val conn = tcpConns[key]

        // 若服务端主动向 clientPortS 发起 TCP SYN（某些 IMS 通过 TCP 推送 MT SMS / 来电），自动接受并处理重传/新连接
        if (isPureSyn) {
            if (conn == null) {
                log("    [RX-TCP] 收到 P-CSCF 主动 TCP SYN ($srcPort -> $dstPort, innerIPsec=$viaInnerIpsec)，自动接受")
                acceptIncomingTcpSyn(key, dstPort, srcPort, source, viaInnerIpsec, peerSeq)
                return
            }
            if (conn.isServerAccepted && conn.useInnerIpsec == viaInnerIpsec &&
                peerSeq == conn.remoteInitialSeq && !conn.synAckAcknowledged
            ) {
                log("    [RX-TCP] 收到 P-CSCF 重传 TCP SYN ($srcPort -> $dstPort, innerIPsec=$viaInnerIpsec)，重发 SYN-ACK")
                conn.sendSynAck()
                return
            }
            if (conn.isServerAccepted && peerSeq == conn.remoteInitialSeq && conn.synAckAcknowledged) {
                conn.sendAck()
                return
            }
            if (conn.isServerAccepted || !conn.connected) {
                log("    [RX-TCP] 收到 P-CSCF 新 TCP SYN ($srcPort -> $dstPort, innerIPsec=$viaInnerIpsec)，替换旧连接并接受")
                tcpConns.remove(key, conn)
                conn.markClosed()
                acceptIncomingTcpSyn(key, dstPort, srcPort, source, viaInnerIpsec, peerSeq)
                return
            }
            return
        }

        if (conn == null) return

        // RST
        if ((flags and 0x04) != 0) {
            log("    [RX-TCP] 收到 RST ($srcPort -> $dstPort)")
            tcpConns.remove(key, conn)
            conn.markClosed()
            return
        }

        // SYN + ACK
        if ((flags and 0x12) == 0x12 && !conn.connected) {
            val expectedAck = (conn.localSeq + 1) and 0xFFFFFFFFL
            if (peerAck == expectedAck) {
                conn.onClientHandshakeAck(expectedAck, peerSeq)
            }
            return
        }

        // SYN_SENT 收到纯 ACK（RFC 5961 Challenge ACK / 半开残留）：用对端期待序号发 RST 清理
        if (!conn.connected && (flags and 0x10) != 0 && (flags and 0x02) == 0) {
            log("    [RX-TCP] SYN_SENT 收到对端 ACK ($srcPort -> $dstPort，疑似半开残留/TIME_WAIT)，发送 RST 清理")
            conn.sendRstAt(peerAck)
            return
        }

        if (conn.connected && (flags and 0x10) != 0) {
            conn.onPeerAck(peerAck)
        }

        // 服务端主动建链的三次握手完成 ACK（可能同时携带数据或 FIN）
        if (conn.isServerAccepted && !conn.synAckAcknowledged && (flags and 0x10) != 0 && peerAck == conn.localSeq) {
            conn.synAckAcknowledged = true
            log("    [RX-TCP] P-CSCF 主动 TCP 握手完成 ($srcPort -> $dstPort)")
        }

        // 数据段（支持重叠裁剪与有限乱序缓存）
        if (payload.isNotEmpty()) {
            val delivered = acceptTcpPayload(conn, peerSeq, payload)
            conn.sendAck()
            if (delivered.isNotEmpty()) {
                if (conn.isServerAccepted) {
                    log("    [RX-TCP] 收到服务端数据 (${delivered.size}B, $srcPort -> $dstPort)")
                }
                onTcpStreamData?.invoke(conn, delivered)
            } else if (conn.isServerAccepted) {
                log("    [RX-TCP] 收到乱序或重复分段 (${payload.size}B, $srcPort -> $dstPort)，已补发 ACK")
            }
        }

        // FIN（等待所有前置数据收齐后再关闭，并回复 FIN+ACK 避免对端滞留 FIN_WAIT_2）
        if ((flags and 0x01) != 0) {
            val finSeq = (peerSeq + payload.size) and 0xFFFFFFFFL
            if (seqDiff(finSeq, conn.remoteSeq) >= 0) {
                conn.pendingFinSeq = finSeq
            }
        }
        val finSeq = conn.pendingFinSeq
        if (finSeq != null && finSeq == conn.remoteSeq) {
            conn.remoteSeq = (conn.remoteSeq + 1) and 0xFFFFFFFFL
            conn.sendFinAck()
            tcpConns.remove(key, conn)
            conn.markClosed()
            log("    [RX-TCP] 收到 FIN ($srcPort -> $dstPort)，已回复 FIN-ACK 并关闭")
        }
    }

    private fun acceptIncomingTcpSyn(
        key: String,
        localPort: Int,
        remotePort: Int,
        remoteIp: InetAddress,
        viaInnerIpsec: Boolean,
        peerSeq: Long
    ) {
        val inConn = TcpConn(
            localPort = localPort,
            remotePort = remotePort,
            useInnerIpsec = viaInnerIpsec,
            remoteIp = remoteIp,
            isServerAccepted = true
        ).apply {
            remoteInitialSeq = peerSeq
            remoteSeq = (peerSeq + 1) and 0xFFFFFFFFL
            connected = true
        }
        tcpConns[key] = inConn
        if (state.get() == State.CLOSED) {
            tcpConns.remove(key, inConn)
            inConn.markClosed()
            return
        }
        inConn.sendSynAck()
    }

    private fun seqDiff(a: Long, b: Long): Int = ((a - b) and 0xFFFFFFFFL).toInt()

    private fun acceptTcpPayload(conn: TcpConn, peerSeq: Long, payload: ByteArray): ByteArray {
        val diff = seqDiff(peerSeq, conn.remoteSeq)
        if (diff > 0) {
            val existing = conn.outOfOrder[peerSeq]
            val delta = payload.size - (existing?.size ?: 0)
            if (diff <= MAX_TCP_OOO_BYTES &&
                (existing != null || conn.outOfOrder.size < MAX_TCP_OOO_SEGMENTS) &&
                delta > 0 &&
                conn.outOfOrderBytes + delta <= MAX_TCP_OOO_BYTES
            ) {
                conn.outOfOrder[peerSeq] = payload
                conn.outOfOrderBytes += delta
            }
            return ByteArray(0)
        }

        if (diff <= -payload.size) return ByteArray(0)
        val skip = -diff
        val out = ByteArrayOutputStream(payload.size - skip)
        out.write(payload, skip, payload.size - skip)
        conn.remoteSeq = (conn.remoteSeq + (payload.size - skip)) and 0xFFFFFFFFL

        while (conn.outOfOrder.isNotEmpty()) {
            var nextKey: Long? = null
            var nextSeg: ByteArray? = null
            for ((seqKey, seg) in conn.outOfOrder) {
                if (seqDiff(seqKey, conn.remoteSeq) <= 0) {
                    nextKey = seqKey
                    nextSeg = seg
                    break
                }
            }
            if (nextKey == null || nextSeg == null) break
            conn.outOfOrder.remove(nextKey)
            conn.outOfOrderBytes -= nextSeg.size
            val segDiff = seqDiff(nextKey, conn.remoteSeq)
            if (segDiff > -nextSeg.size) {
                val segSkip = -segDiff
                out.write(nextSeg, segSkip, nextSeg.size - segSkip)
                conn.remoteSeq = (conn.remoteSeq + (nextSeg.size - segSkip)) and 0xFFFFFFFFL
            }
        }
        return out.toByteArray()
    }

    // =========================================================================
    // 外层 ESP Tunnel Mode 加解密 (RFC 4303 / RFC 4106)
    // =========================================================================

    private fun wrapOuterEsp(innerIp: ByteArray, nextHeader: Int): ByteArray {
        val keys = live.childKeys
        val suite = keys.suite
        val seq = outerOutSeq.incrementAndGet()
        val header = ByteArray(8)
        System.arraycopy(keys.spiR, 0, header, 0, 4)
        writeInt32(header, 4, seq)

        return if (suite.isAead) {
            val plain = padEspPayload(innerIp, nextHeader, 4)
            val key = keys.encrI.copyOfRange(0, suite.encrKeyBytes)
            val salt = keys.encrI.copyOfRange(suite.encrKeyBytes, suite.encrKeyBytes + 4)
            val iv = ByteArray(8).also { IkeCrypto.random.nextBytes(it) }
            val nonce = ByteArray(12)
            System.arraycopy(salt, 0, nonce, 0, 4)
            System.arraycopy(iv, 0, nonce, 4, 8)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            val ctAndTag = cipher.doFinal(plain)

            val out = ByteArray(8 + 8 + ctAndTag.size)
            System.arraycopy(header, 0, out, 0, 8)
            System.arraycopy(iv, 0, out, 8, 8)
            System.arraycopy(ctAndTag, 0, out, 16, ctAndTag.size)
            out
        } else {
            val plain = padEspPayload(innerIp, nextHeader, 16)
            val iv = ByteArray(16).also { IkeCrypto.random.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys.encrI, "AES"), IvParameterSpec(iv))
            val ct = cipher.doFinal(plain)

            val icvLen = if (suite.integId == 0) 0 else IkeCrypto.integIcvLength(suite.integId)
            val bodyLen = 8 + 16 + ct.size
            val out = ByteArray(bodyLen + icvLen)
            System.arraycopy(header, 0, out, 0, 8)
            System.arraycopy(iv, 0, out, 8, 16)
            System.arraycopy(ct, 0, out, 24, ct.size)

            if (icvLen > 0) {
                val icv = IkeCrypto.computeIntegrityIcv(suite.integId, keys.integI, out.copyOfRange(0, bodyLen))
                System.arraycopy(icv, 0, out, bodyLen, icvLen)
            }
            out
        }
    }

    private fun unwrapOuterEsp(esp: ByteArray): Pair<Int, ByteArray> {
        val keys = live.childKeys
        val suite = keys.suite

        val plain = if (suite.isAead) {
            if (esp.size < 8 + 8 + 16 + 2) throw IllegalArgumentException("ESP GCM 包过短")
            val header = esp.copyOfRange(0, 8)
            val key = keys.encrR.copyOfRange(0, suite.encrKeyBytes)
            val salt = keys.encrR.copyOfRange(suite.encrKeyBytes, suite.encrKeyBytes + 4)
            val iv = esp.copyOfRange(8, 16)
            val nonce = ByteArray(12)
            System.arraycopy(salt, 0, nonce, 0, 4)
            System.arraycopy(iv, 0, nonce, 4, 8)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(header)
            cipher.doFinal(esp.copyOfRange(16, esp.size))
        } else {
            val icvLen = if (suite.integId == 0) 0 else IkeCrypto.integIcvLength(suite.integId)
            val bodyLen = esp.size - icvLen
            if (bodyLen <= 24) throw IllegalArgumentException("ESP CBC 包过短")
            if (icvLen > 0) {
                val expectedIcv = esp.copyOfRange(bodyLen, esp.size)
                val computedIcv = IkeCrypto.computeIntegrityIcv(suite.integId, keys.integR, esp.copyOfRange(0, bodyLen))
                if (!MessageDigest.isEqual(computedIcv, expectedIcv)) throw SecurityException("外层 ESP ICV 校验失败")
            }

            val iv = esp.copyOfRange(8, 24)
            val ct = esp.copyOfRange(24, bodyLen)
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keys.encrR, "AES"), IvParameterSpec(iv))
            cipher.doFinal(ct)
        }
        return unpadEspPayload(plain)
    }

    // =========================================================================
    // 内层 SIP IPsec Transport Mode 加解密 (支持 UDP=17 与 TCP=6)
    // =========================================================================

    private fun wrapInnerSipEsp(
        sa: InnerSipIpsecSa,
        spi: Long,
        seq: Int,
        transportBytes: ByteArray,
        nextHeader: Int
    ): ByteArray {
        val header = ByteArray(8)
        writeInt32(header, 0, spi.toInt())
        writeInt32(header, 4, seq)

        val encryptedBody = when (sa.ealg.lowercase()) {
            "null" -> padEspPayload(transportBytes, nextHeader, 4)
            "aes-cbc" -> {
                val plain = padEspPayload(transportBytes, nextHeader, 16)
                val iv = ByteArray(16).also { IkeCrypto.random.nextBytes(it) }
                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sa.ck, "AES"), IvParameterSpec(iv))
                val ct = cipher.doFinal(plain)
                ByteArray(16 + ct.size).also {
                    System.arraycopy(iv, 0, it, 0, 16)
                    System.arraycopy(ct, 0, it, 16, ct.size)
                }
            }
            "des-ede3-cbc" -> {
                val plain = padEspPayload(transportBytes, nextHeader, 8)
                val key24 = ByteArray(24)
                System.arraycopy(sa.ck, 0, key24, 0, 16)
                System.arraycopy(sa.ck, 0, key24, 16, 8)
                val iv = ByteArray(8).also { IkeCrypto.random.nextBytes(it) }
                val cipher = Cipher.getInstance("DESede/CBC/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key24, "DESede"), IvParameterSpec(iv))
                val ct = cipher.doFinal(plain)
                ByteArray(8 + ct.size).also {
                    System.arraycopy(iv, 0, it, 0, 8)
                    System.arraycopy(ct, 0, it, 8, ct.size)
                }
            }
            else -> throw UnsupportedOperationException("不支持的内层 SIP ealg: ${sa.ealg}")
        }

        val macInput = ByteArray(8 + encryptedBody.size)
        System.arraycopy(header, 0, macInput, 0, 8)
        System.arraycopy(encryptedBody, 0, macInput, 8, encryptedBody.size)
        val icv = computeInnerSipIcv(sa, macInput)

        return ByteArray(macInput.size + icv.size).also {
            System.arraycopy(macInput, 0, it, 0, macInput.size)
            System.arraycopy(icv, 0, it, macInput.size, icv.size)
        }
    }

    private fun unwrapInnerSipEsp(sa: InnerSipIpsecSa, esp: ByteArray): Pair<Int, ByteArray>? {
        val icvLen = 12
        if (esp.size <= 8 + icvLen) return null
        val bodyLen = esp.size - icvLen
        val expectedIcv = esp.copyOfRange(bodyLen, esp.size)
        val computedIcv = computeInnerSipIcv(sa, esp.copyOfRange(0, bodyLen))
        if (!MessageDigest.isEqual(computedIcv, expectedIcv)) return null

        val plain = when (sa.ealg.lowercase()) {
            "null" -> esp.copyOfRange(8, bodyLen)
            "aes-cbc" -> {
                val iv = esp.copyOfRange(8, 24)
                val ct = esp.copyOfRange(24, bodyLen)
                val cipher = Cipher.getInstance("AES/CBC/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(sa.ck, "AES"), IvParameterSpec(iv))
                cipher.doFinal(ct)
            }
            "des-ede3-cbc" -> {
                val key24 = ByteArray(24)
                System.arraycopy(sa.ck, 0, key24, 0, 16)
                System.arraycopy(sa.ck, 0, key24, 16, 8)
                val iv = esp.copyOfRange(8, 16)
                val ct = esp.copyOfRange(16, bodyLen)
                val cipher = Cipher.getInstance("DESede/CBC/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key24, "DESede"), IvParameterSpec(iv))
                cipher.doFinal(ct)
            }
            else -> throw UnsupportedOperationException("不支持的内层 SIP ealg: ${sa.ealg}")
        }
        val (next, data) = unpadEspPayload(plain, verifyPadding = true)
        // ICV can match both keys if only CK was renegotiated; also validate the decoded transport.
        val valid = when (next) {
            17 -> data.size >= 8 && readUInt16(data, 4) in 8..data.size
            6 -> data.size >= 20 && (((data[12].toInt() and 0xff) ushr 4) * 4) in 20..data.size
            else -> false
        }
        return if (valid) next to data else null
    }

    private fun computeInnerSipIcv(sa: InnerSipIpsecSa, data: ByteArray): ByteArray {
        return when (sa.alg.lowercase()) {
            "hmac-md5-96" -> {
                val mac = Mac.getInstance("HmacMD5")
                mac.init(SecretKeySpec(sa.ik, "HmacMD5"))
                mac.doFinal(data).copyOfRange(0, 12)
            }
            else -> {
                val key20 = ByteArray(20)
                System.arraycopy(sa.ik, 0, key20, 0, minOf(sa.ik.size, 16))
                val mac = Mac.getInstance("HmacSHA1")
                mac.init(SecretKeySpec(key20, "HmacSHA1"))
                mac.doFinal(data).copyOfRange(0, 12)
            }
        }
    }

    private fun padEspPayload(data: ByteArray, nextHeader: Int, align: Int): ByteArray {
        val rem = (data.size + 2) % align
        val padLen = if (rem == 0) 0 else (align - rem)
        val out = ByteArray(data.size + padLen + 2)
        System.arraycopy(data, 0, out, 0, data.size)
        for (i in 0 until padLen) out[data.size + i] = (i + 1).toByte()
        out[out.size - 2] = padLen.toByte()
        out[out.size - 1] = nextHeader.toByte()
        return out
    }

    private fun unpadEspPayload(plain: ByteArray, verifyPadding: Boolean = false): Pair<Int, ByteArray> {
        if (plain.size < 2) throw IllegalArgumentException("ESP 明文过短")
        val nextHdr = plain[plain.size - 1].toInt() and 0xFF
        val padLen = plain[plain.size - 2].toInt() and 0xFF
        val dataLen = plain.size - 2 - padLen
        if (dataLen < 0) throw IllegalArgumentException("ESP 填充长度非法: $padLen")
        if (verifyPadding) {
            for (i in 0 until padLen) require(plain[dataLen + i] == (i + 1).toByte()) { "内层 ESP 填充非法" }
        }
        return nextHdr to plain.copyOfRange(0, dataLen)
    }

    // =========================================================================
    // IPv4 / IPv6 + UDP + TCP 封包与校验和
    // =========================================================================

    private fun wrapIpHeader(src: InetAddress, dst: InetAddress, protocol: Int, payload: ByteArray): ByteArray {
        return if (src is Inet4Address && dst is Inet4Address) {
            val totalLen = 20 + payload.size
            val ip = ByteArray(totalLen)
            ip[0] = 0x45.toByte()
            ip[1] = 0x00
            writeUInt16(ip, 2, totalLen)
            writeUInt16(ip, 4, ip4IdCounter.incrementAndGet() and 0xFFFF)
            ip[6] = 0x00 // 允许必要时分片，避免 MTU 偏小环境黑洞
            ip[7] = 0x00
            ip[8] = 64.toByte()
            ip[9] = protocol.toByte()
            System.arraycopy(src.address, 0, ip, 12, 4)
            System.arraycopy(dst.address, 0, ip, 16, 4)
            writeUInt16(ip, 10, internetChecksum(ip, 0, 20))
            System.arraycopy(payload, 0, ip, 20, payload.size)
            ip
        } else if (src is Inet6Address && dst is Inet6Address) {
            val ip = ByteArray(40 + payload.size)
            ip[0] = 0x60.toByte()
            writeUInt16(ip, 4, payload.size)
            ip[6] = protocol.toByte()
            ip[7] = 64.toByte()
            System.arraycopy(src.address, 0, ip, 8, 16)
            System.arraycopy(dst.address, 0, ip, 24, 16)
            System.arraycopy(payload, 0, ip, 40, payload.size)
            ip
        } else {
            throw IllegalArgumentException("源/目标 IP 地址族不匹配")
        }
    }

    private fun buildUdpPacket(
        src: InetAddress,
        dst: InetAddress,
        srcPort: Int,
        dstPort: Int,
        payload: ByteArray
    ): ByteArray {
        val udpLen = 8 + payload.size
        val udp = ByteArray(udpLen)
        writeUInt16(udp, 0, srcPort)
        writeUInt16(udp, 2, dstPort)
        writeUInt16(udp, 4, udpLen)
        System.arraycopy(payload, 0, udp, 8, payload.size)
        var csum = transportChecksum(src, dst, 17, udp)
        if (csum == 0) csum = 0xFFFF
        writeUInt16(udp, 6, csum)
        return udp
    }

    internal fun effectiveTcpMss(useInnerIpsec: Boolean): Int {
        val socks5Overhead = if (!live.transport.isProxied) {
            0
        } else {
            val host = live.remoteHost
            if (host != null) {
                7 + host.toByteArray(Charsets.US_ASCII).size
            } else if (live.remoteAddr is Inet6Address) {
                22
            } else {
                10
            }
        }
        return computeTcpMss(
            isIpv6 = isIpv6,
            useInnerIpsec = useInnerIpsec,
            innerEalg = innerSipSa?.ealg,
            outerSuite = live.childKeys.suite,
            isProxied = live.transport.isProxied,
            socks5HeaderBytes = socks5Overhead
        )
    }

    private fun buildTcpSegment(
        srcPort: Int,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        payload: ByteArray,
        withMssOption: Boolean,
        dstIp: InetAddress = pcscfIp,
        mssOption: Int = MAX_TCP_MSS
    ): ByteArray {
        val hdrLen = if (withMssOption) 24 else 20
        val seg = ByteArray(hdrLen + payload.size)
        writeUInt16(seg, 0, srcPort)
        writeUInt16(seg, 2, dstPort)
        writeInt32(seg, 4, seq.toInt())
        writeInt32(seg, 8, ack.toInt())
        seg[12] = ((hdrLen / 4) shl 4).toByte()
        seg[13] = flags.toByte()
        writeUInt16(seg, 14, 32768) // Window
        if (withMssOption) {
            seg[20] = 0x02
            seg[21] = 0x04
            writeUInt16(seg, 22, mssOption)
        }
        if (payload.isNotEmpty()) {
            System.arraycopy(payload, 0, seg, hdrLen, payload.size)
        }
        val csum = transportChecksum(localIp, dstIp, 6, seg)
        writeUInt16(seg, 16, csum)
        return seg
    }

    private fun transportChecksum(src: InetAddress, dst: InetAddress, proto: Int, segment: ByteArray): Int {
        val pseudoLen = if (src is Inet6Address) 40 else 12
        val buf = ByteArray(pseudoLen + segment.size)
        if (src is Inet6Address) {
            System.arraycopy(src.address, 0, buf, 0, 16)
            System.arraycopy(dst.address, 0, buf, 16, 16)
            writeInt32(buf, 32, segment.size)
            buf[39] = proto.toByte()
        } else {
            System.arraycopy(src.address, 0, buf, 0, 4)
            System.arraycopy(dst.address, 0, buf, 4, 4)
            buf[9] = proto.toByte()
            writeUInt16(buf, 10, segment.size)
        }
        System.arraycopy(segment, 0, buf, pseudoLen, segment.size)
        return internetChecksum(buf, 0, buf.size)
    }

    private fun internetChecksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0L
        var i = offset
        val end = offset + length
        while (i + 1 < end) {
            val word = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            sum += word
            i += 2
        }
        if (i < end) {
            sum += (data[i].toInt() and 0xFF) shl 8
        }
        while ((sum ushr 16) != 0L) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFF).toInt()
    }

    override fun close() {
        val previous = state.getAndSet(State.CLOSED)
        if (previous == State.CLOSED) return
        try {
            if (previous == State.RUNNING) {
                tcpConns.values.toList().forEach { try { it.close() } catch (_: Exception) {} }
                // Generic payload header + protocol IKE, SPI Size zero, zero SPIs.
                val delete = byteArrayOf(0, 0, 0, 8, 1, 0, 0, 0)
                sendIkeInformational(0x08, nextIkeMsgId.getAndIncrement(), 42, delete, reportSocketFailure = false)
            }
        } catch (_: Exception) {
            // A graceful DELETE is best effort on an intentional close.
        } finally {
            releaseSession()
        }
    }

    private fun breakTunnel(reason: String) {
        if (!state.compareAndSet(State.RUNNING, State.CLOSED)) return
        val notify = onTunnelBroken
        releaseSession()
        try {
            log("⚠️ $reason")
        } finally {
            try {
                notify?.invoke(reason)
            } catch (e: Exception) {
                log("⚠️ 隧道故障回调异常: ${e.message}")
            }
        }
    }

    private fun releaseSession() {
        val keepalive = keepaliveThread
        keepaliveThread = null
        if (keepalive !== Thread.currentThread()) keepalive?.interrupt()
        try {
            live.transport.close()
        } finally {
            reassembly.close()
            innerSipSas.close()
            mediaUdpListeners.clear()
            pingLatch?.countDown()
            pendingDpdLatch?.countDown()
            tcpConns.values.toList().forEach { it.markClosed() }
            tcpConns.clear()
        }
    }

    companion object {
        private const val DIRECT_OUTER_UDP_BUDGET = 1200
        private const val PROXIED_OUTER_UDP_BUDGET = 1120
        private const val MIN_TCP_MSS = 536
        private const val MAX_TCP_MSS = 1180
        private const val MAX_TCP_OOO_SEGMENTS = 32
        private const val MAX_TCP_OOO_BYTES = 64 * 1024
        private val FATAL_SOCKET_MESSAGES = listOf(
            "ECONNABORTED", "connection aborted", "connection abort",
            "socket closed", "socket is closed", "EBADF", "ENOTSOCK", "bad file descriptor"
        )

        internal fun computeTcpMss(
            isIpv6: Boolean,
            useInnerIpsec: Boolean,
            innerEalg: String?,
            outerSuite: IkeCrypto.NegotiatedChildSuite,
            isProxied: Boolean,
            socks5HeaderBytes: Int
        ): Int {
            val outerBudget = if (isProxied) PROXIED_OUTER_UDP_BUDGET else DIRECT_OUTER_UDP_BUDGET
            val tcpHeaderBytes = 20
            val innerIpBytes = if (isIpv6) 40 else 20
            val innerEspBytes = if (!useInnerIpsec) {
                0
            } else {
                when (innerEalg?.lowercase()) {
                    "null" -> 8 + 0 + 5 + 12            // SPI+Seq + max pad/trailer(align 4) + 12B ICV
                    "des-ede3-cbc" -> 8 + 8 + 9 + 12    // SPI+Seq + 8B IV + max pad/trailer(align 8) + 12B ICV
                    else -> 8 + 16 + 17 + 12            // aes-cbc or conservative worst-case
                }
            }
            val outerEspBytes = if (outerSuite.isAead) {
                8 + 8 + 5 + 16                          // SPI+Seq + 8B IV + max pad/trailer(align 4) + 16B tag
            } else {
                val icvLen = if (outerSuite.integId == 0) 0 else IkeCrypto.integIcvLength(outerSuite.integId)
                8 + 16 + 17 + icvLen                    // SPI+Seq + 16B IV + max pad/trailer(align 16) + ICV
            }
            val overhead = tcpHeaderBytes + innerIpBytes + innerEspBytes + outerEspBytes + socks5HeaderBytes.coerceAtLeast(0)
            val rawMss = (outerBudget - overhead).coerceIn(MIN_TCP_MSS, MAX_TCP_MSS)
            return rawMss and 0xFFFC
        }
    }

    private fun readUInt16(d: ByteArray, o: Int): Int =
        ((d[o].toInt() and 0xFF) shl 8) or (d[o + 1].toInt() and 0xFF)

    private fun writeUInt16(d: ByteArray, o: Int, v: Int) {
        d[o] = ((v ushr 8) and 0xFF).toByte()
        d[o + 1] = (v and 0xFF).toByte()
    }

    private fun readInt32(d: ByteArray, o: Int): Int =
        ((d[o].toInt() and 0xFF) shl 24) or
            ((d[o + 1].toInt() and 0xFF) shl 16) or
            ((d[o + 2].toInt() and 0xFF) shl 8) or
            (d[o + 3].toInt() and 0xFF)

    private fun writeInt32(d: ByteArray, o: Int, v: Int) {
        d[o] = ((v ushr 24) and 0xFF).toByte()
        d[o + 1] = ((v ushr 16) and 0xFF).toByte()
        d[o + 2] = ((v ushr 8) and 0xFF).toByte()
        d[o + 3] = (v and 0xFF).toByte()
    }
}
