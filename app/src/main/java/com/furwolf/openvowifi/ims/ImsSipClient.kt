package com.furwolf.openvowifi.ims

import com.furwolf.openvowifi.ike.IkeCrypto
import com.furwolf.openvowifi.media.RtpAudioEngine
import com.furwolf.openvowifi.media.SdpCodec
import com.furwolf.openvowifi.sim.AkaAuthResult
import com.furwolf.openvowifi.sim.UsimClient
import com.furwolf.openvowifi.sim.SimProfileInfo
import com.furwolf.openvowifi.tunnel.EspTunnel

import android.os.SystemClock
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * IMS SIP 客户端：支持 IMS 注册、SMS over IMS 短信收发与 VoWiFi 语音通话（自动适配 TCP / UDP + 多 P-CSCF + 内层 SIP IPsec）
 */
class ImsSipClient(
    private val tunnel: EspTunnel,
    private val usimClient: UsimClient,
    private val profile: SimProfileInfo,
    private val log: (String) -> Unit,
    private val onSmsReceived: (Sms3gppCodec.DecodedRpMessage.MtSms) -> Unit,
    private val onRpDeliveryReport: ((rpMr: Int, ok: Boolean, cause: Int) -> Unit)? = null,
    private val callListener: CallEventListener? = null,
    private val onRegistrationLost: ((String) -> Unit)? = null,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val tcpResponseTimeoutMs: Long = 7_000L,
    private val tcpConnectTimeoutMs: Long = 4_000L,
    private val tcpStaleUnackedMs: Long = 10_000L,
    private val tcpKeepaliveIntervalMs: Long = 30_000L,
    private val dpdProbeTimeoutMs: Long = 3_000L,
    private val keepaliveFailProbeThreshold: Int = 2,
    private val innerSaFailRecoverThreshold: Int = 3,
    private val reRegFailProbeThreshold: Int = 2,
    private val asyncProbeCooldownMs: Long = 15_000L
) : Closeable {

    enum class CallState { IDLE, OUTGOING_DIALING, OUTGOING_RINGING, INCOMING_RINGING, ACTIVE }

    data class ActiveCallInfo(
        val callId: String,
        val peerDisplay: String,
        val isOutgoing: Boolean,
        val state: CallState,
        val codecName: String = "",
        val startedAtMs: Long = 0L
    )

    interface CallEventListener {
        fun onCallStateChanged(info: ActiveCallInfo?)
        fun onCallEnded(reason: String)
        fun onEarlyMediaStarted()
    }

    private data class CallDialog(
        val callId: String,
        val peerDisplay: String,
        val isOutgoing: Boolean,
        val localTag: String,
        var remoteTag: String = "",
        val localUri: String,
        val remoteUri: String,
        var remoteTarget: String,
        var routeSet: List<String>,
        val inviteCseq: Int,
        val inviteBranch: String,
        val localRtpPort: Int,
        var state: CallState,
        var codecName: String = "",
        var startedAtMs: Long = 0L,
        var rtpEngine: RtpAudioEngine? = null,
        val incoming: IncomingInvite? = null,
        val outgoing: OutgoingInvite? = null,
        var parsedRemoteOffer: SdpCodec.ParsedSdp? = null,
        var lastAnswerSdp: String? = null,
        var earlyMediaStarted: Boolean = false
    ) {
        val inviteKey: SipInviteKey get() = SipInviteKey(callId, inviteCseq)
        fun toInfo(): ActiveCallInfo = ActiveCallInfo(callId, peerDisplay, isOutgoing, state, codecName, startedAtMs)
        fun isRingingIncoming(expectedCallId: String? = null): Boolean =
            !isOutgoing && state == CallState.INCOMING_RINGING && (expectedCallId == null || expectedCallId == callId)
    }

    private data class ReplyPath(
        val tcp: EspTunnel.TcpConn?,
        val peerPort: Int,
        val localPort: Int,
        val viaInnerIpsec: Boolean
    )

    private class IncomingInvite(val request: SipMessage, var replyPath: ReplyPath, val localTag: String) {
        lateinit var lastResponse: ByteArray
        var ackWindow: SipInviteAckWindow? = null
        var ackTask: ScheduledFuture<*>? = null
        var deferredBye: CallDialog? = null
    }

    private data class OutgoingInvite(
        val initialRoutes: List<String>,
        val useTcp: Boolean,
        val targetPort: Int,
        val viaInnerIpsec: Boolean,
        val securityVerify: String?
    ) {
        val progress = OutgoingSipInvite()
        val successfulAcks = mutableMapOf<String, ByteArray>()
        val sentByes = mutableSetOf<String>()
    }

    data class SipMessage(
        val startLine: String,
        val isResponse: Boolean,
        val statusCode: Int,
        val method: String,
        val headers: LinkedHashMap<String, MutableList<String>>,
        val body: ByteArray
    ) {
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()

        fun allHeaders(name: String): List<String> =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value ?: emptyList()

        private fun cseqParts(): List<String> = header("CSeq")?.trim()?.split(Regex("[ \\t]+"), limit = 2).orEmpty()
        fun cseqNum(): Int = cseqParts().firstOrNull()?.toIntOrNull() ?: -1
        fun cseqMethod(): String = cseqParts().getOrNull(1)?.uppercase().orEmpty()
    }

    private data class PendingWaiter(
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var response: SipMessage? = null
    )

    private val localHost = tunnel.formatHostForSip(tunnel.localIpText)
    private val pcscfHost: String get() = tunnel.formatHostForSip(tunnel.pcscfIpText)
    private val imsDomain = profile.imsDomain
    private val impi = profile.imsImpi
    private val impu = profile.imsImpu
    private val sipUser = impu.removePrefix("sip:").substringBefore("@")

    private val clientPortC: Int
    private val clientPortS: Int
    private val clientSpiC: Long
    private val clientSpiS: Long

    private val regCallId = "${UUID.randomUUID().toString().replace("-", "").take(16)}@${tunnel.localIpText}"
    private val regFromTag = UUID.randomUUID().toString().replace("-", "").take(10)
    private val sipInstanceUuid = UUID.randomUUID().toString()
    private val cseqCounter = AtomicInteger(0)
    private val rpMrCounter = AtomicInteger(1)
    private val tpMrCounter = AtomicInteger(1)
    private val concatRefCounter = AtomicInteger(IkeCrypto.random.nextInt(250) + 1)

    @Volatile private var useTcp: Boolean = false
    private val tcpConnLock = Any()
    @Volatile private var activeTcpConn: EspTunnel.TcpConn? = null
    @Volatile private var targetPort: Int = 5060
    @Volatile private var useInnerIpsec: Boolean = false
    @Volatile private var securityVerifyHeader: String? = null
    @Volatile private var lastAuthHeader: String? = null
    @Volatile private var useSecAgree: Boolean = true

    @Volatile var isRegistered: Boolean = false
        private set
    @Volatile var associatedSipUri: String? = null
        private set
    @Volatile var associatedTelUri: String? = null
        private set
    @Volatile var associatedUris: List<String> = emptyList()
        private set
    @Volatile var learnedSmsc: String? = profile.smscNumber
        private set
    @Volatile private var serviceRoutes: List<String> = emptyList()
    @Volatile private var regExpiresSec: Int = 3600
    private val registrationLock = Any()
    private var registrationLease: ImsRegistrationLease? = null
    private var registrationExpiryTask: ScheduledFuture<*>? = null
    private val healthProbeRunning = AtomicBoolean(false)
    @Volatile private var lastAsyncProbeAtMs: Long = Long.MIN_VALUE / 2

    private val pendingResponses = ConcurrentHashMap<Int, PendingWaiter>()
    private val tcpRxBuffers = ConcurrentHashMap<EspTunnel.TcpConn, ByteArrayOutputStream>()
    private val closed = AtomicBoolean(false)
    @Volatile private var reRegThread: Thread? = null
    @Volatile private var tcpKeepaliveThread: Thread? = null

    private val callLock = Any()
    private val recentIncomingInvites = RecentSipInvites<IncomingInvite>()
    private val recentOutgoingInvites = RecentSipInvites<CallDialog>()
    private val sipTimers = ScheduledThreadPoolExecutor(2) { task ->
        Thread(task, "ImsSip-Timer").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private val callSignalingIo = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ImsSip-CallTx").apply { isDaemon = true }
    }
    @Volatile private var activeDialog: CallDialog? = null

    fun getActiveCallInfo(): ActiveCallInfo? = activeDialog?.toInfo()

    init {
        val basePort = 31000 + (IkeCrypto.random.nextInt(4000) * 2)
        clientPortC = basePort
        clientPortS = basePort + 1
        val baseSpi = (IkeCrypto.random.nextInt(0x3FFFFFFF) + 0x10000).toLong()
        clientSpiC = baseSpi
        clientSpiS = baseSpi + 1

        tunnel.onUdpReceived = { srcPort, dstPort, payload, viaInnerIpsec ->
            val sa = tunnel.innerSipSa
            if (isKnownSipUdpPort(srcPort, dstPort, clientPortC, clientPortS, targetPort, sa?.serverPortC, sa?.serverPortS)) {
                handleSipPacket(payload, fromTcpConn = null, udpSrcPort = srcPort, udpDstPort = dstPort, viaInnerIpsec = viaInnerIpsec)
            }
        }
        tunnel.onTcpStreamData = { conn, chunk ->
            handleTcpChunk(conn, chunk)
        }
        tunnel.onTcpConnClosed = { conn ->
            tcpRxBuffers.remove(conn)
        }
    }

    /**
     * 先探测外层 ESP 连通性（ICMP Ping + TCP 5060 探测），再自动选 TCP 或 UDP 完成 IMS REGISTER
     */
    fun register(): Boolean {
        log("\n========================================")
        log("开始探测 P-CSCF 连通性 & 发起 IMS SIP REGISTER")
        log("========================================")
        log("IMS 通道   : ${if (tunnel.isIpv6) "IPv6" else "IPv4"}，${tunnel.pcscfIps.size} 个 P-CSCF 候选")
        log("本地 SIP 端口: port-c=$clientPortC, port-s=$clientPortS")

        // 0. 连通性探测：依次检查候选 P-CSCF 的 ICMP 与 TCP 5060
        var chosenPcscfIdx = 0
        var tcp5060Conn: EspTunnel.TcpConn? = null
        for (idx in tunnel.pcscfIps.indices) {
            if (closed.get()) return false
            tunnel.selectPcscf(idx)
            log("\n>>> [连通性探测] 目标 P-CSCF#${idx + 1}")
            val pingRes = tunnel.pingPcscf(1500)
            if (pingRes != null) {
                log("    ✅ 收到 ICMP Ping 回包")
            } else {
                log("    ℹ️ ICMP Ping 无回包（继续测 TCP 5060）")
            }

            log("    尝试 TCP SYN -> P-CSCF:5060 (本地端口 $clientPortC)...")
            val conn = tunnel.openTcp(clientPortC, 5060, useInnerIpsec = false, timeoutMs = minOf(3_000L, tcpConnectTimeoutMs))
            if (conn != null && conn.connected) {
                log("    ✅ TCP 5060 握手成功 (SYN-ACK)！外层 ESP 畅通且 P-CSCF 支持 SIP/TCP！")
                chosenPcscfIdx = idx
                tcp5060Conn = conn
                break
            } else {
                log("    ⚠️ TCP 5060 未连上（可能被拒或仅开放 UDP）")
            }
        }

        tunnel.selectPcscf(chosenPcscfIdx)
        if (tcp5060Conn != null) {
            useTcp = true
            synchronized(tcpConnLock) { activeTcpConn = tcp5060Conn }
            log("👉 自动选用传输协议: SIP over TCP (5060)")
        } else {
            useTcp = false
            log("👉 自动选用传输协议: SIP over UDP (5060)")
        }

        val resp = runRegisterLoop() ?: return false
        val lease = applyRegistration(resp) ?: return false
        startPeriodicReRegister(lease)
        startTcpKeepalive()
        return true
    }

    private fun initialRegisterAuth(): String =
        "Digest username=\"$impi\", realm=\"$imsDomain\", nonce=\"\", uri=\"sip:$imsDomain\", response=\"\""

    private fun runRegisterLoop(deadlineMs: Long = Long.MAX_VALUE): SipMessage? {
        var authHeader = lastAuthHeader ?: initialRegisterAuth()

        for (attempt in 1..6) {
            if (closed.get() || remainingWaitMs(deadlineMs) == 0L) return null
            val cseq = cseqCounter.incrementAndGet()
            val req = buildRegisterRequest(cseq, authHeader, regExpiresSec)
            val transportStr = if (useTcp) "TCP" else "UDP"
            log("\n>>> [SIP #$attempt] 发送 REGISTER ($transportStr, CSeq=$cseq, dstPort=$targetPort, innerIPsec=$useInnerIpsec, secAgree=$useSecAgree)...")

            val resp = sendSipAndWait(cseq, req, deadlineMs)
            if (closed.get() || remainingWaitMs(deadlineMs) == 0L) return null
            if (resp == null) {
                // 若未建立内层 SA 且 TCP 无响应，可尝试 UDP。
                if (useTcp && !useInnerIpsec) {
                    log("⚠️ TCP 5060 未收到 SIP 响应，自动回退尝试 UDP 5060...")
                    closeActiveTcp()
                    useTcp = false
                    continue
                }
                log("❌ REGISTER (CSeq=$cseq) 超时未收到 P-CSCF 响应")
                return null
            }

            log("<<< 收到 REGISTER 响应: ${resp.statusSummary()}")

            when (resp.statusCode) {
                200 -> {
                    lastAuthHeader = authHeader
                    return resp
                }

                420 -> {
                    log("⚠️ P-CSCF 返回 420 Bad Extension，尝试关闭内层 sec-agree...")
                    if (useSecAgree) {
                        if (useInnerIpsec) closeActiveTcp()
                        useSecAgree = false
                        useInnerIpsec = false
                        targetPort = 5060
                        securityVerifyHeader = null
                        tunnel.innerSipSa = null
                        continue
                    }
                    return null
                }

                401 -> {
                    val wwwAuth = resp.header("WWW-Authenticate")
                    if (wwwAuth.isNullOrBlank()) {
                        log("❌ 401 响应缺少 WWW-Authenticate 头")
                        return null
                    }

                    val params = parseDigestParams(wwwAuth)
                    val realm = params["realm"] ?: imsDomain
                    val nonceB64 = params["nonce"] ?: run {
                        log("❌ WWW-Authenticate 缺少 nonce")
                        return null
                    }
                    val qop = params["qop"]
                    val opaque = params["opaque"]
                    val alg = params["algorithm"] ?: "AKAv1-MD5"

                    val nonceBytes = try {
                        Base64.decode(nonceB64, Base64.DEFAULT)
                    } catch (_: IllegalArgumentException) {
                        log("❌ 401 nonce 编码无效")
                        return null
                    }
                    if (nonceBytes.size < 32) {
                        log("❌ 401 nonce 解码后不足 32 字节")
                        return null
                    }
                    val rand = nonceBytes.copyOfRange(0, 16)
                    val autn = nonceBytes.copyOfRange(16, 32)
                    log("    调用 OMAPI (${if (profile.hasIsim) "ISIM/USIM" else "USIM"}) 执行硬件 IMS-AKA...")

                    val aka = usimClient.authenticateImsAka(rand, autn) { /* 不记录 SIM 原始鉴权诊断。 */ }
                    if (closed.get() || remainingWaitMs(deadlineMs) == 0L) return null
                    when (aka) {
                        is AkaAuthResult.SyncFailure -> {
                            val autsB64 = Base64.encodeToString(aka.auts, Base64.NO_WRAP)
                            log("↻ 发送带 auts 的 REGISTER 重新同步 SQN...")
                            authHeader = buildString {
                                append("Digest username=\"$impi\", realm=\"$realm\", nonce=\"$nonceB64\", ")
                                append("uri=\"sip:$imsDomain\", response=\"\", algorithm=$alg, auts=\"$autsB64\"")
                                if (!opaque.isNullOrBlank()) append(", opaque=\"$opaque\"")
                            }
                            continue
                        }

                        is AkaAuthResult.Error -> {
                            val sw = aka.sw.takeIf { it.length == 4 && it.all { c -> c in '0'..'9' || c in 'A'..'F' || c in 'a'..'f' } }
                            log("❌ OMAPI IMS-AKA 鉴权失败${sw?.let { " (SW=$it)" } ?: ""}")
                            return null
                        }

                        is AkaAuthResult.Success -> {
                            val secServerHeaders = resp.allHeaders("Security-Server")
                            if (secServerHeaders.isNotEmpty() && useSecAgree) {
                                val combinedSecServer = secServerHeaders.joinToString(", ")
                                val sa = parseSecurityServerAndCreateSa(combinedSecServer, aka.ik, aka.ck)
                                if (sa != null) {
                                    closeActiveTcp()
                                    tunnel.innerSipSa = sa
                                    targetPort = sa.serverPortS
                                    useInnerIpsec = true
                                    securityVerifyHeader = combinedSecServer
                                    log("    ✅ 已安装内层 SIP IPsec SA (alg=${sa.alg}, ealg=${sa.ealg}, server port-s=${sa.serverPortS}, port-c=${sa.serverPortC})")

                                    // 若当前是 TCP 模式，切换到内层 IPsec 保护的 TCP 连接
                                    if (useTcp) {
                                        val timeoutMs = remainingWaitMs(deadlineMs, tcpConnectTimeoutMs)
                                        if (timeoutMs == 0L) return null
                                        log("    -> 建立内层 IPsec 保护的 TCP 连接 ($clientPortC -> ${sa.serverPortS})...")
                                        val protConn = tunnel.openTcp(clientPortC, sa.serverPortS, useInnerIpsec = true, timeoutMs = timeoutMs)
                                        if (protConn != null && protConn.connected) {
                                            synchronized(tcpConnLock) { activeTcpConn = protConn }
                                            log("    ✅ 内层 IPsec 保护的 TCP 连接建立成功!")
                                        } else {
                                            log("    ⚠️ 内层 IPsec TCP 建链未响应，自动切为内层 IPsec UDP ($clientPortC -> ${sa.serverPortS})")
                                            useTcp = false
                                        }
                                    }
                                } else {
                                    log("    ⚠️ 未能匹配 Security-Server 算法，继续当前通道")
                                }
                            } else {
                                log("    ℹ️ P-CSCF 未返回 Security-Server，继续当前通道")
                            }

                            val nc = "00000001"
                            val cnonce = UUID.randomUUID().toString().replace("-", "").take(16)
                            val digestResp = computeAkav1Md5Response(
                                username = impi,
                                realm = realm,
                                resBytes = aka.res,
                                method = "REGISTER",
                                uri = "sip:$imsDomain",
                                nonce = nonceB64,
                                qop = qop,
                                nc = nc,
                                cnonce = cnonce
                            )

                            authHeader = buildString {
                                append("Digest username=\"$impi\", realm=\"$realm\", nonce=\"$nonceB64\", ")
                                append("uri=\"sip:$imsDomain\", response=\"$digestResp\", algorithm=$alg")
                                if (!qop.isNullOrBlank() && qop.contains("auth")) {
                                    append(", qop=auth, nc=$nc, cnonce=\"$cnonce\"")
                                }
                                if (!opaque.isNullOrBlank()) {
                                    append(", opaque=\"$opaque\"")
                                }
                            }
                            continue
                        }
                    }
                }

                423 -> {
                    val minExp = resp.header("Min-Expires")?.trim()?.toIntOrNull()
                    if (minExp != null && minExp > regExpiresSec) {
                        log("↻ P-CSCF 要求 Min-Expires=$minExp，自动调整后重试...")
                        regExpiresSec = minExp
                        continue
                    }
                    return null
                }

                else -> return null // 状态码已记录，不输出响应头和正文。
            }
        }
        return null
    }

    data class SendSmsResult(
        val accepted: Boolean,
        val lastRpMr: Int = -1,
        val error: String = ""
    )

    fun sendSms(destNumber: String, text: String, smscOverride: String = ""): SendSmsResult {
        if (!isRegistered) {
            val err = "尚未完成 IMS 注册，无法发送短信"
            log("❌ $err")
            return SendSmsResult(false, error = err)
        }
        val smsc = smscOverride.trim().ifEmpty { learnedSmsc ?: "" }
        if (smsc.isBlank()) {
            val err = "缺少短信中心号码 (SMSC)，请先在配置页填写 SMSC，或先收一条短信自动学习"
            log("❌ $err")
            return SendSmsResult(false, error = err)
        }
        val cleanDest = destNumber.trim()
        if (cleanDest.isBlank() || text.isEmpty()) {
            val err = "目标号码或短信内容不能为空"
            log("❌ $err")
            return SendSmsResult(false, error = err)
        }

        val concatRef = concatRefCounter.getAndIncrement() and 0xFF
        val parts = Sms3gppCodec.encodeMoSmsParts(
            nextRpMr = { rpMrCounter.getAndIncrement() and 0xFF },
            nextTpMr = { tpMrCounter.getAndIncrement() and 0xFF },
            concatRef = concatRef,
            smscNumber = smsc,
            destNumber = cleanDest,
            text = text
        )

        val reqUri = "sip:${smsc.trim()}@$imsDomain;user=phone"
        val myUri = associatedSipUri ?: impu
        var lastRpMr = -1

        for ((idx, pair) in parts.withIndex()) {
            val (rpMr, rpData) = pair
            lastRpMr = rpMr
            val cseq = cseqCounter.incrementAndGet()
            val msgBytes = buildSipMessageRequest(
                requestUri = reqUri,
                fromUri = myUri,
                toUri = reqUri,
                cseq = cseq,
                body = rpData
            )
            val partTag = if (parts.size > 1) " [${idx + 1}/${parts.size}]" else ""
            log("\n>>> [发短信$partTag] RP-MR=$rpMr, body=${rpData.size}B")
            val resp = sendSipAndWait(cseq, msgBytes)
            if (resp == null) {
                val err = "发送短信$partTag 超时未收到 SIP 响应"
                log("❌ $err")
                return SendSmsResult(false, lastRpMr = lastRpMr, error = err)
            }
            log("<<< [发短信响应$partTag] ${resp.statusSummary()}")
            if (resp.statusCode !in 200..299) {
                val err = "短信提交失败: ${resp.statusSummary()}"
                log("❌ $err")
                return SendSmsResult(false, lastRpMr = lastRpMr, error = err)
            }
            log("✅ 运营商已接收短信提交$partTag (${resp.statusCode})，等待 RP 层中继确认...")
        }
        return SendSmsResult(true, lastRpMr = lastRpMr)
    }

    private fun applyRegistration(resp: SipMessage, previous: ImsRegistrationLease? = null): ImsRegistrationLease? {
        val assocAll = resp.allHeaders("P-Associated-URI")
            .flatMap { it.split(",") }
            .map { extractUri(it) }
            .filter { it.isNotBlank() }
        val routes = resp.allHeaders("Service-Route")
            .flatMap { it.split(",") }
            .map { it.trim() }
            .filter { it.isNotBlank() }
        val contactExp = resp.header("Contact")?.let { c ->
            Regex(";\\s*expires\\s*=\\s*(\\d+)", RegexOption.IGNORE_CASE).find(c)?.groupValues?.get(1)?.toIntOrNull()
        }
        val hdrExp = resp.header("Expires")?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
        val grantedSec = contactExp ?: hdrExp ?: regExpiresSec
        if (grantedSec <= 0) {
            log("⚠️ IMS REGISTER 200 未授予有效注册期")
            return null
        }

        val lease = synchronized(registrationLock) {
            val now = clockMs()
            if (closed.get() || registrationLease !== previous || (previous != null && now >= previous.expiresAtMs)) return null
            if (previous == null || assocAll.isNotEmpty()) {
                associatedUris = assocAll
                associatedSipUri = assocAll.firstOrNull { it.startsWith("sip:", ignoreCase = true) } ?: impu
                associatedTelUri = assocAll.firstOrNull { it.startsWith("tel:", ignoreCase = true) }
            }
            if (previous == null || routes.isNotEmpty()) serviceRoutes = routes
            regExpiresSec = grantedSec
            val newLease = ImsRegistrationLease(now, grantedSec)
            registrationLease = newLease
            isRegistered = true
            registrationExpiryTask?.cancel(false)
            registrationExpiryTask = sipTimers.schedule(
                { expireRegistration(newLease, "IMS 注册已到期，重注册未成功") },
                grantedSec.toLong(),
                TimeUnit.SECONDS
            )
            newLease
        }
        val label = if (previous == null) "注册" else "重注册"
        log("✅ IMS SIP REGISTER $label 成功 (200 OK)，有效期 ${grantedSec}s，传输=${if (useTcp) "TCP" else "UDP"}，内层 IPsec=$useInnerIpsec")
        return lease
    }

    private fun expireRegistration(lease: ImsRegistrationLease, reason: String) {
        synchronized(registrationLock) {
            if (closed.get() || registrationLease !== lease) return
            registrationLease = null
            registrationExpiryTask?.cancel(false)
            registrationExpiryTask = null
            isRegistered = false
            reRegThread?.takeUnless { it === Thread.currentThread() }?.interrupt()
            tcpKeepaliveThread?.interrupt()
        }
        if (closed.get()) return
        log("⚠️ $reason")
        try {
            onRegistrationLost?.invoke(reason)
        } catch (e: Exception) {
            log("⚠️ IMS 注册失效回调异常 (${e.javaClass.simpleName})")
        }
    }

    private fun expireCurrentRegistration(reason: String): Boolean {
        val currentLease = synchronized(registrationLock) { registrationLease } ?: return false
        expireRegistration(currentLease, reason)
        return true
    }

    private fun verifySessionHealthAndRecover(source: String, allowInnerSaRecovery: Boolean): Boolean {
        if (closed.get() || !isRegistered) return false
        if (activeDialog != null) {
            log("ℹ️ [$source] 当前存在活跃通话，暂缓隧道健康检测与重建")
            return false
        }
        if (!healthProbeRunning.compareAndSet(false, true)) return false
        try {
            if (closed.get() || !isRegistered || activeDialog != null) return false
            log("🩺 [$source] 发送主动 IKEv2 DPD 探测外层 ePDG 隧道连通性...")
            val dpdAlive = tunnel.probeIkeDpd(dpdProbeTimeoutMs)
            if (closed.get() || !isRegistered) return false
            if (activeDialog != null) {
                log("ℹ️ [$source] 探测期间进入通话，暂缓重建")
                return false
            }
            if (!dpdAlive) {
                log("❌ [$source] ePDG DPD 探活无响应，外层隧道已静默断开，触发自动重建")
                return expireCurrentRegistration("ePDG 隧道已静默断开")
            }
            if (allowInnerSaRecovery) {
                log("⚠️ [$source] 外层 ePDG 隧道正常，但内层 SIP 通道 (dstPort=$targetPort) 持续不可用，触发重新注册")
                return expireCurrentRegistration("IMS 内层 SIP 通道失效")
            }
            log("✅ [$source] 外层 ePDG 隧道 DPD 探活正常，保留当前会话")
            return false
        } finally {
            healthProbeRunning.set(false)
        }
    }

    private fun triggerAsyncDeadTunnelProbe(source: String) {
        if (closed.get() || !isRegistered || activeDialog != null) return
        val now = clockMs()
        if (now - lastAsyncProbeAtMs < asyncProbeCooldownMs) return
        if (healthProbeRunning.get()) return
        lastAsyncProbeAtMs = now
        Thread({
            verifySessionHealthAndRecover(source = source, allowInnerSaRecovery = false)
        }, "ImsSip-HealthProbe").apply { isDaemon = true; start() }
    }

    private fun startTcpKeepalive() {
        tcpKeepaliveThread?.interrupt()
        if (!useTcp) return
        tcpKeepaliveThread = Thread({
            var consecutiveFailures = 0
            while (!closed.get() && isRegistered && useTcp) {
                try {
                    Thread.sleep(tcpKeepaliveIntervalMs)
                    if (closed.get() || !isRegistered || !useTcp) break
                    val conn = synchronized(tcpConnLock) { activeTcpConn }
                    if (conn != null && isTcpConnHealthy(conn, targetPort, useInnerIpsec)) {
                        try {
                            // RFC 5626 TCP SIP CRLF keepalive
                            conn.sendData("\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            consecutiveFailures = 0
                        } catch (_: Throwable) {
                            log("⚠️ [TCP 保活] 保活发送异常，重置并重连...")
                            resetActiveTcp(conn)
                            val reconnected = ensureActiveTcp(targetPort, useInnerIpsec, timeoutMs = tcpConnectTimeoutMs)
                            if (reconnected != null && reconnected.connected) {
                                consecutiveFailures = 0
                                log("✅ [TCP 保活] 重连成功 (dstPort=$targetPort)")
                            } else {
                                consecutiveFailures++
                                log("⚠️ [TCP 保活] 自动重连失败 (连续第 $consecutiveFailures 次，dstPort=$targetPort)")
                            }
                        }
                    } else {
                        if (conn != null && conn.connected) {
                            log("⚠️ [TCP 保活] 检测到连接存在长期未确认数据，主动重置并重连...")
                            resetActiveTcp(conn)
                        } else {
                            log("🔄 [TCP 保活] 检测到空闲 TCP 已断开，自动重连...")
                        }
                        val reconnected = ensureActiveTcp(targetPort, useInnerIpsec, timeoutMs = tcpConnectTimeoutMs)
                        if (reconnected != null && reconnected.connected) {
                            consecutiveFailures = 0
                            log("✅ [TCP 保活] 空闲 TCP 重连成功 (dstPort=$targetPort)")
                        } else {
                            consecutiveFailures++
                            log("⚠️ [TCP 保活] 自动重连失败 (连续第 $consecutiveFailures 次，dstPort=$targetPort)")
                        }
                    }

                    if (consecutiveFailures >= keepaliveFailProbeThreshold) {
                        val recovered = verifySessionHealthAndRecover(
                            source = "TCP 保活连续 $consecutiveFailures 次重连失败",
                            allowInnerSaRecovery = consecutiveFailures >= innerSaFailRecoverThreshold
                        )
                        if (recovered) break
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                }
            }
        }, "ImsSip-TcpKA").apply { isDaemon = true; start() }
    }

    private fun startPeriodicReRegister(initialLease: ImsRegistrationLease) {
        reRegThread?.interrupt()
        reRegThread = Thread({
            var lease = initialLease
            var nextAttemptMs = lease.firstRefreshAtMs
            var consecutiveFailures = 0
            while (!closed.get() && isRegistered) {
                val now = clockMs()
                if (now >= lease.expiresAtMs) {
                    expireRegistration(lease, "IMS 注册已到期，重注册未成功")
                    break
                }
                try {
                    if (now < nextAttemptMs) {
                        Thread.sleep(nextAttemptMs - now)
                        continue
                    }
                    log("🔄 [IMS 保活] 尝试重注册 REGISTER")
                    val resp = runRegisterLoop(deadlineMs = lease.expiresAtMs)
                    if (closed.get() || !isRegistered) break
                    if (resp != null) {
                        consecutiveFailures = 0
                        val renewal = applyRegistration(resp, previous = lease)
                        if (renewal == null) {
                            val reason = if (remainingWaitMs(lease.expiresAtMs) == 0L) {
                                "IMS 注册已到期，重注册未成功"
                            } else {
                                "IMS 重注册未授予有效注册期"
                            }
                            expireRegistration(lease, reason)
                            break
                        }
                        lease = renewal
                        nextAttemptMs = lease.firstRefreshAtMs
                        continue
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (e: Exception) {
                    log("⚠️ [IMS 保活] 重注册异常 (${e.javaClass.simpleName})")
                }
                consecutiveFailures++
                if (consecutiveFailures >= reRegFailProbeThreshold) {
                    val recovered = verifySessionHealthAndRecover(
                        source = "IMS 重注册连续 $consecutiveFailures 次无响应",
                        allowInnerSaRecovery = consecutiveFailures >= innerSaFailRecoverThreshold
                    )
                    if (recovered || closed.get() || !isRegistered) break
                }
                val failedAt = clockMs()
                nextAttemptMs = lease.nextRetryAtMs(failedAt)
                if (nextAttemptMs < lease.expiresAtMs) {
                    log("⚠️ [IMS 保活] 重注册未成功，${nextAttemptMs - failedAt}ms 后重试；旧注册仍有效")
                }
            }
        }, "ImsSip-ReReg").apply { isDaemon = true; start() }
    }

    private fun remainingWaitMs(deadlineMs: Long, limitMs: Long = Long.MAX_VALUE): Long {
        if (deadlineMs == Long.MAX_VALUE) return limitMs
        return minOf(limitMs, (deadlineMs - clockMs()).coerceAtLeast(0L))
    }

    /**
     * TCP SIP 流按 \r\n\r\n + Content-Length 精确拆帧
     */
    private fun handleTcpChunk(conn: EspTunnel.TcpConn, chunk: ByteArray) {
        val buf = tcpRxBuffers.getOrPut(conn) { ByteArrayOutputStream() }
        val completeMessages = mutableListOf<ByteArray>()
        synchronized(buf) {
            buf.write(chunk)
            while (true) {
                var bytes = buf.toByteArray()
                // 跳过前导 CRLF 保活空行
                var skip = 0
                while (skip + 1 < bytes.size && bytes[skip] == 13.toByte() && bytes[skip + 1] == 10.toByte()) {
                    skip += 2
                }
                if (skip > 0) {
                    bytes = bytes.copyOfRange(skip, bytes.size)
                    buf.reset()
                    buf.write(bytes)
                }
                if (bytes.isEmpty()) break

                val sep = findHeaderEnd(bytes)
                if (sep < 0) break

                val hdrText = String(bytes, 0, sep, Charsets.UTF_8)
                val cl = Regex("""(?im)^(?:Content-Length|l)\s*:\s*(\d+)""").find(hdrText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                if (cl > bytes.size - sep - 4) break
                val totalLen = sep + 4 + cl

                completeMessages.add(bytes.copyOfRange(0, totalLen))
                val rem = bytes.copyOfRange(totalLen, bytes.size)
                buf.reset()
                if (rem.isNotEmpty()) buf.write(rem)
            }
        }
        for (m in completeMessages) {
            handleSipPacket(m, fromTcpConn = conn, udpSrcPort = conn.remotePort, udpDstPort = conn.localPort, viaInnerIpsec = conn.useInnerIpsec)
        }
    }

    // =========================================================================
    // IMS VoWiFi 语音通话 (INVITE / 183 / PRACK / 180 / 200 / ACK / BYE / CANCEL)
    // =========================================================================

    fun placeCall(destNumber: String, rtpEngineFactory: (localRtpPort: Int) -> RtpAudioEngine): Boolean {
        if (!isRegistered) {
            log("❌ IMS 尚未上线，无法拨打电话")
            return false
        }
        val cleanDest = destNumber.trim().replace(" ", "").replace("-", "")
        if (cleanDest.isEmpty()) return false

        synchronized(callLock) {
            if (closed.get() || !isRegistered) return false
            if (activeDialog != null) {
                return false
            }
            val localRtpPort = 40000 + (IkeCrypto.random.nextInt(4000) * 2)
            val callId = "call-${UUID.randomUUID().toString().replace("-", "").take(14)}@${tunnel.localIpText}"
            val localTag = UUID.randomUUID().toString().replace("-", "").take(10)
            val branch = "z9hG4bK${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val invCseq = cseqCounter.incrementAndGet()
            val myUri = associatedSipUri ?: impu
            val targetUri = if (cleanDest.startsWith("+")) {
                "sip:$cleanDest@$imsDomain;user=phone"
            } else {
                // 3GPP TS 24.229 / RFC 3966: 非 + 国际格式本地号码/短号需携带 phone-context
                "sip:$cleanDest;phone-context=$imsDomain@$imsDomain;user=phone"
            }
            val transportParam = if (useTcp) ";transport=tcp" else ""
            val initialRoutes = mutableListOf("<sip:$pcscfHost:$targetPort$transportParam;lr>").apply {
                addAll(serviceRoutes)
            }

            val outgoing = OutgoingInvite(initialRoutes, useTcp, targetPort, useInnerIpsec, securityVerifyHeader.takeIf { useSecAgree })
            val engine = rtpEngineFactory(localRtpPort)
            val dlg = CallDialog(
                callId = callId,
                peerDisplay = cleanDest,
                isOutgoing = true,
                localTag = localTag,
                localUri = myUri,
                remoteUri = targetUri,
                remoteTarget = targetUri,
                routeSet = initialRoutes,
                inviteCseq = invCseq,
                inviteBranch = branch,
                localRtpPort = localRtpPort,
                state = CallState.OUTGOING_DIALING,
                rtpEngine = engine,
                outgoing = outgoing
            )
            activeDialog = dlg

            val offerSdp = SdpCodec.buildOffer(tunnel.localIpText, localRtpPort, tunnel.isIpv6)
            val inviteBytes = buildInviteRequest(dlg, offerSdp)
            log("\n📞 [呼出] 发送 INVITE (CSeq=$invCseq, localRTP=$localRtpPort)")
            if (!sendCallRequest(inviteBytes, outgoing)) {
                endCall(dlg, "呼叫信令发送失败")
                return false
            }
            callListener?.onCallStateChanged(dlg.toInfo())
            return true
        }
    }

    fun answerIncomingCall(
        expectedCallId: String? = null,
        rtpEngineFactory: (localRtpPort: Int) -> RtpAudioEngine
    ): Boolean {
        synchronized(callLock) {
            if (closed.get()) return false
            val dlg = activeDialog ?: return false
            if (!dlg.isRingingIncoming(expectedCallId)) return false
            val remoteOffer = dlg.parsedRemoteOffer

            val engine = rtpEngineFactory(dlg.localRtpPort)
            dlg.rtpEngine = engine

            val answerSdp = if (remoteOffer != null && remoteOffer.chosenCodec != null) {
                val chosen = remoteOffer.chosenCodec
                dlg.codecName = chosen.type.displayName
                try {
                    val mediaIp = SdpCodec.resolveMediaAddress(remoteOffer.remoteIp)
                    engine.startOrUpdate(mediaIp, remoteOffer.remotePort, chosen)
                } catch (e: Exception) {
                    log("⚠️ 启动来电 RTP 引擎失败 (${e.javaClass.simpleName})")
                }
                SdpCodec.buildAnswer(tunnel.localIpText, dlg.localRtpPort, tunnel.isIpv6, remoteOffer)
            } else {
                SdpCodec.buildOffer(tunnel.localIpText, dlg.localRtpPort, tunnel.isIpv6)
            }

            dlg.lastAnswerSdp = answerSdp
            dlg.state = CallState.ACTIVE
            dlg.startedAtMs = System.currentTimeMillis()

            log("📞 [接听] 回复来电 200 OK (localRTP=${dlg.localRtpPort}, codec=${dlg.codecName})")
            replyToIncomingInvite(dlg, 200, "OK", answerSdp)
            callListener?.onCallStateChanged(dlg.toInfo())
            return true
        }
    }

    fun hangupOrRejectCall(expectedCallId: String? = null, requireRinging: Boolean = expectedCallId != null) {
        hangupOrRejectCallInternal(expectedCallId, requireRinging, bestEffortOnClose = false)
    }

    private fun hangupOrRejectCallInternal(
        expectedCallId: String?,
        requireRinging: Boolean,
        bestEffortOnClose: Boolean
    ) {
        synchronized(callLock) {
            val dlg = activeDialog ?: return
            if (expectedCallId != null && dlg.callId != expectedCallId) return
            if (requireRinging && !dlg.isRingingIncoming()) return
            try {
                when {
                    dlg.isRingingIncoming() -> {
                        log("📞 [拒接] 回复来电 603 Decline")
                        replyToIncomingInvite(dlg, 603, "Decline")
                    }
                    dlg.outgoing != null && !dlg.outgoing.progress.hasFinal -> {
                        recentOutgoingInvites.remember(dlg.inviteKey, dlg, clockMs())
                        if (dlg.outgoing.progress.requestCancel()) {
                            sendCancel(dlg, dlg.outgoing, bestEffortOnly = bestEffortOnClose)
                        } else {
                            log("📞 [取消呼出] 等待首个 INVITE 临时响应后再发送 CANCEL")
                        }
                    }
                    else -> {
                        val incoming = dlg.incoming
                        if (incoming != null && incoming.ackWindow != null) {
                            // UAS 在收到 ACK（或等到 64*T1）前不可发 BYE。
                            if (closed.get()) {
                                stopInviteAck(incoming)
                            } else {
                                incoming.deferredBye = dlg
                                log("📞 [挂断] 等待来电 ACK 后发送 BYE")
                            }
                        } else {
                            sendBye(dlg, bestEffortOnly = bestEffortOnClose)
                        }
                        rememberEndedInvite(dlg)
                    }
                }
            } finally {
                endCall(dlg, "已挂断")
            }
        }
    }

    private fun rememberEndedInvite(dlg: CallDialog) {
        val now = clockMs()
        dlg.outgoing?.let { recentOutgoingInvites.remember(dlg.inviteKey, dlg, now) }
        dlg.incoming?.let { recentIncomingInvites.remember(dlg.inviteKey, it, now) }
    }

    private fun endCall(dlg: CallDialog, reason: String) {
        if (activeDialog !== dlg) return
        activeDialog = null
        try { dlg.rtpEngine?.close() } catch (_: Exception) {}
        dlg.rtpEngine = null
        callListener?.onCallStateChanged(null)
        callListener?.onCallEnded(reason)
    }

    private fun sendCancel(
        dlg: CallDialog,
        invite: OutgoingInvite,
        bestEffortOnly: Boolean = false,
        deferReconnect: Boolean = false
    ) {
        log("📞 [取消呼出] 发送 CANCEL (CSeq=${dlg.inviteCseq})")
        sendCallRequest(
            buildCancelRequest(dlg, invite),
            invite,
            bestEffortOnly = bestEffortOnly,
            deferReconnect = deferReconnect
        )
    }

    private fun sendBye(
        dlg: CallDialog,
        invite: OutgoingInvite? = null,
        bestEffortOnly: Boolean = false,
        deferReconnect: Boolean = false
    ): Boolean {
        log("📞 发送 BYE")
        return sendCallRequest(
            buildInDialogRequest(dlg, "BYE", cseqCounter.incrementAndGet(), invite = invite),
            invite,
            bestEffortOnly = bestEffortOnly,
            deferReconnect = deferReconnect
        )
    }

    fun sendDtmf(digit: Char) {
        activeDialog?.rtpEngine?.sendDtmf(digit)
    }

    fun setCallMuted(mute: Boolean) {
        activeDialog?.rtpEngine?.setMuted(mute)
    }

    fun isCallMuted(): Boolean = activeDialog?.rtpEngine?.isMuted() == true

    fun setCallSpeaker(on: Boolean) {
        activeDialog?.rtpEngine?.setSpeakerphone(on)
    }

    fun isCallSpeakerOn(): Boolean = activeDialog?.rtpEngine?.isSpeakerphoneOn() == true

    private fun handleCallResponse(msg: SipMessage): Boolean = synchronized(callLock) {
        if (closed.get()) return@synchronized true
        val method = msg.cseqMethod()
        val current = activeDialog
        val code = msg.statusCode
        if (method != "INVITE") {
            if (current == null || current.callId != msg.header("Call-ID")) return@synchronized false
            log("<<< [通话响应] ${msg.statusSummary()} (CSeq=${msg.cseqNum()} ${sipMethodForLog(method)})")
            return@synchronized true
        }

        val key = msg.inviteKey() ?: return@synchronized false
        val now = clockMs()
        val dlg = current?.takeIf { it.outgoing != null && it.inviteKey == key }
            ?: recentOutgoingInvites[key, now] ?: return@synchronized false
        val invite = checkNotNull(dlg.outgoing)
        log("<<< [INVITE 响应] ${msg.statusSummary()} (CSeq=${key.cseq})")

        val remoteTag = headerTag(msg.header("To"))
        val routed = dlg.copy(
            remoteTag = remoteTag,
            remoteTarget = msg.header("Contact")?.let { extractUri(it) }?.takeIf {
                it.startsWith("sip:", ignoreCase = true) || it.startsWith("sips:", ignoreCase = true)
            } ?: dlg.remoteUri,
            routeSet = recordRoutes(msg).asReversed().ifEmpty { invite.initialRoutes }
        )
        val sdpText = if (msg.body.isNotEmpty() && (msg.header("Content-Type") ?: "").contains("sdp", ignoreCase = true)) {
            String(msg.body, Charsets.UTF_8)
        } else null

        if (code < 200) {
            val action = invite.progress.onProvisional()
            if (action == OutgoingSipInvite.Provisional.IGNORE) return@synchronized true
            if (code > 100) {
                // 可靠临时应答仍需 PRACK，即使用户已请求取消。
                val rseq = msg.header("RSeq")?.trim()?.toIntOrNull()?.takeIf { it > 0 }
                if (rseq != null) {
                    val prackCseq = cseqCounter.incrementAndGet()
                    val rack = "$rseq ${dlg.inviteCseq} INVITE"
                    log("    -> 收到 100rel (RSeq=$rseq)，发送 PRACK (CSeq=$prackCseq)")
                    sendCallRequest(
                        buildInDialogRequest(routed, "PRACK", prackCseq, listOf("RAck: $rack"), invite = invite),
                        invite,
                        deferReconnect = true
                    )
                }
            }
            if (action == OutgoingSipInvite.Provisional.SEND_CANCEL) {
                recentOutgoingInvites.remember(key, dlg, now)
                sendCancel(dlg, invite, deferReconnect = true)
            } else if (activeDialog === dlg && code in 180..189) {
                if (sdpText != null) startRtpFromRemoteSdp(dlg, sdpText, isEarlyMedia = true)
                if ((code == 180 || code == 183) && dlg.state == CallState.OUTGOING_DIALING) {
                    dlg.state = CallState.OUTGOING_RINGING
                    callListener?.onCallStateChanged(dlg.toInfo())
                }
            }
            return@synchronized true
        }

        val wasComplete = invite.progress.hasFinal
        val action = invite.progress.onFinal(code, remoteTag)
        if (!wasComplete) {
            recentOutgoingInvites.remember(key, dlg, now)
        }
        if (code >= 300) {
            // 非 2xx ACK 属于原 INVITE 事务，沿用原 Request-URI、Via branch 和 Route。
            sendCallRequest(buildAckRequest(routed, invite, sameBranchAsInvite = true), invite, deferReconnect = true)
            if (action == OutgoingSipInvite.Final.ACK_AND_END) {
                endCall(dlg, "呼叫未接通: ${msg.statusSummary()}")
            }
        } else {
            val ack = invite.successfulAcks.getOrPut(remoteTag) {
                buildAckRequest(routed, invite, sameBranchAsInvite = false)
            }
            val ackSent = sendCallRequest(ack, invite, deferReconnect = true)
            when (action) {
                OutgoingSipInvite.Final.CONNECT -> {
                    log("✅ 对方已接听 ($code)，发送 ACK")
                    dlg.remoteTag = remoteTag
                    dlg.remoteTarget = routed.remoteTarget
                    dlg.routeSet = routed.routeSet
                    if (sdpText != null) startRtpFromRemoteSdp(dlg, sdpText, isEarlyMedia = false)
                    dlg.state = CallState.ACTIVE
                    dlg.startedAtMs = System.currentTimeMillis()
                    callListener?.onCallStateChanged(dlg.toInfo())
                }
                OutgoingSipInvite.Final.ACK_AND_BYE -> {
                    // CANCEL 与 2xx 交叉：必须 ACK，再结束不再需要的对话；不重开 UI 或 RTP。
                    if (ackSent && remoteTag !in invite.sentByes && sendBye(routed, invite, deferReconnect = true)) {
                        invite.sentByes.add(remoteTag)
                    }
                }
                else -> Unit // 重传的 2xx 重新 ACK，但不重复进入通话或发 BYE。
            }
        }
        true
    }

    private fun startRtpFromRemoteSdp(dlg: CallDialog, sdpText: String, isEarlyMedia: Boolean) {
        val parsed = SdpCodec.parseRemoteSdp(sdpText)
        if (parsed == null || parsed.chosenCodec == null) {
            log("⚠️ 无法从远端 SDP 解析出支持的语音编码")
            return
        }
        dlg.codecName = parsed.chosenCodec.type.displayName
        try {
            val ip = SdpCodec.resolveMediaAddress(parsed.remoteIp)
            dlg.rtpEngine?.startOrUpdate(ip, parsed.remotePort, parsed.chosenCodec) {
                synchronized(callLock) {
                    if (isEarlyMedia && activeDialog === dlg && !dlg.earlyMediaStarted) {
                        dlg.earlyMediaStarted = true
                        log("🔊 收到运营商早期媒体 RTP (彩铃/语音提示)")
                        callListener?.onEarlyMediaStarted()
                    }
                }
            }
        } catch (e: Exception) {
            log("⚠️ 启动 RTP 失败 (${e.javaClass.simpleName})")
        }
    }

    private fun handleIncomingInvite(msg: SipMessage, path: ReplyPath) {
        synchronized(callLock) {
            if (closed.get()) return
            val key = msg.inviteKey()?.takeIf { msg.cseqMethod() == "INVITE" }
            if (key == null) {
                sendSipResponse(msg, 400, "Bad Request", path)
                return
            }
            val current = activeDialog
            val cached = current?.takeIf { it.inviteKey == key }?.incoming
                ?: recentIncomingInvites[key, clockMs()]
            if (cached != null) {
                cached.replyPath = path
                sendReplyBytes(cached.lastResponse, path)
                return
            }
            if (current != null) {
                log("📞 收到新来电但当前正忙，回复 486 Busy Here")
                sendSipResponse(msg, 486, "Busy Here", path)
                return
            }

            val fromHdr = msg.header("From") ?: ""
            val paiHdr = msg.header("P-Asserted-Identity")
            val callerDisplay = extractCallerDisplay(paiHdr ?: fromHdr)
            val remoteTag = headerTag(fromHdr)
            val remoteUri = extractUri(fromHdr)
            val remoteTarget = msg.header("Contact")?.let { extractUri(it) }?.ifBlank { remoteUri } ?: remoteUri
            val transportParam = if (useTcp) ";transport=tcp" else ""
            val effectiveRoutes = recordRoutes(msg).ifEmpty { listOf("<sip:$pcscfHost:$targetPort$transportParam;lr>") }

            val localTag = UUID.randomUUID().toString().replace("-", "").take(10)
            val localRtpPort = 40000 + (IkeCrypto.random.nextInt(4000) * 2)
            val parsedOffer = if (msg.body.isNotEmpty()) {
                SdpCodec.parseRemoteSdp(String(msg.body, Charsets.UTF_8))
            } else null

            val dlg = CallDialog(
                callId = key.callId,
                peerDisplay = callerDisplay,
                isOutgoing = false,
                localTag = localTag,
                remoteTag = remoteTag,
                localUri = associatedSipUri ?: impu,
                remoteUri = remoteUri,
                remoteTarget = remoteTarget,
                routeSet = effectiveRoutes,
                inviteCseq = key.cseq,
                inviteBranch = "",
                localRtpPort = localRtpPort,
                state = CallState.INCOMING_RINGING,
                codecName = parsedOffer?.chosenCodec?.type?.displayName ?: "",
                incoming = IncomingInvite(msg, path, localTag),
                parsedRemoteOffer = parsedOffer
            )
            activeDialog = dlg

            log("📞 【收到来电】编码: ${dlg.codecName.ifEmpty { "待协商" }}")
            sendSipResponse(msg, 100, "Trying", path)
            val reqHdr = msg.header("Require") ?: ""
            val extra180 = if (reqHdr.contains("100rel", ignoreCase = true)) {
                listOf("Require: 100rel", "RSeq: 1")
            } else emptyList()
            replyToIncomingInvite(dlg, 180, "Ringing", extraHeaders = extra180)
            callListener?.onCallStateChanged(dlg.toInfo())
        }
    }

    private fun replyToIncomingInvite(
        dlg: CallDialog,
        code: Int,
        reason: String,
        sdp: String? = null,
        extraHeaders: List<String> = emptyList()
    ) {
        val invite = checkNotNull(dlg.incoming)
        val path = invite.replyPath
        val response = buildInviteResponse(invite.request, code, reason, dlg.localTag, sdp, extraHeaders, path.tcp != null)
        invite.lastResponse = response
        val now = clockMs()
        if (code >= 200) recentIncomingInvites.remember(dlg.inviteKey, invite, now)
        if (code == 200 && !closed.get()) {
            val window = SipInviteAckWindow(dlg.inviteKey, dlg.remoteTag, dlg.localTag, now)
            invite.ackWindow = window
            scheduleInviteAck(dlg, invite, window)
        }
        sendReplyBytes(response, path)
    }

    private fun scheduleInviteAck(dlg: CallDialog, invite: IncomingInvite, window: SipInviteAckWindow) {
        if (closed.get()) return
        invite.ackTask = sipTimers.schedule({
            synchronized(callLock) {
                if (closed.get() || invite.ackWindow !== window) return@synchronized
                when (window.onTimer(clockMs())) {
                    SipInviteAckWindow.Event.WAIT -> scheduleInviteAck(dlg, invite, window)
                    SipInviteAckWindow.Event.RETRANSMIT -> {
                        log("↻ 未收到来电 ACK，重传 200 OK (CSeq=${dlg.inviteCseq})")
                        sendReplyBytes(invite.lastResponse, invite.replyPath)
                        scheduleInviteAck(dlg, invite, window)
                    }
                    SipInviteAckWindow.Event.EXPIRED -> {
                        log("⚠️ 来电 200 OK 等待 ACK 超时")
                        val pendingBye = stopInviteAck(invite)
                        if (pendingBye != null || activeDialog === dlg) sendBye(dlg)
                        if (activeDialog === dlg) {
                            rememberEndedInvite(dlg)
                            endCall(dlg, "来电 ACK 超时")
                        }
                    }
                    SipInviteAckWindow.Event.ACKNOWLEDGED -> Unit
                }
            }
        }, remainingWaitMs(window.nextWakeMs), TimeUnit.MILLISECONDS)
    }

    private fun stopInviteAck(invite: IncomingInvite): CallDialog? {
        invite.ackTask?.cancel(false)
        invite.ackTask = null
        invite.ackWindow = null
        return invite.deferredBye.also { invite.deferredBye = null }
    }

    private fun handleIncomingCallControl(msg: SipMessage, path: ReplyPath) {
        synchronized(callLock) {
            if (closed.get()) return
            val method = msg.method
            val callId = msg.header("Call-ID")
            val dlg = activeDialog?.takeIf { it.callId == callId }
            when (method) {
                "ACK" -> {
                    val key = msg.inviteKey()?.takeIf { msg.cseqMethod() == "ACK" } ?: return
                    val invite = dlg?.takeIf { it.inviteKey == key }?.incoming
                        ?: recentIncomingInvites[key, clockMs()] ?: return
                    val window = invite.ackWindow ?: return
                    if (window.acknowledge(key, headerTag(msg.header("From")), headerTag(msg.header("To")))) {
                        log("    ✅ 收到来电 ACK (CSeq=${key.cseq})")
                        stopInviteAck(invite)?.let { sendBye(it, deferReconnect = true) }
                    }
                }
                "PRACK" -> {
                    sendSipResponse(msg, 200, "OK", path)
                    log("    -> 已回复 200 OK (PRACK)")
                }
                "UPDATE" -> {
                    val answerSdp = dlg?.lastAnswerSdp
                    if (msg.body.isNotEmpty() && answerSdp != null) {
                        sendReplyBytes(buildInviteResponse(msg, 200, "OK", dlg.localTag, answerSdp, emptyList(), path.tcp != null), path)
                    } else {
                        sendSipResponse(msg, 200, "OK", path)
                    }
                    log("    -> 已回复 200 OK (UPDATE)")
                }
                "CANCEL" -> {
                    val key = msg.inviteKey()?.takeIf { msg.cseqMethod() == "CANCEL" }
                    val invite = key?.let {
                        dlg?.takeIf { current -> current.inviteKey == it }?.incoming
                            ?: recentIncomingInvites[it, clockMs()]
                    }
                    if (invite == null || headerTag(invite.request.header("From")) != headerTag(msg.header("From"))) {
                        sendSipResponse(msg, 481, "Call/Transaction Does Not Exist", path)
                        return
                    }
                    sendSipResponse(msg, 200, "OK", path, invite.localTag)
                    if (dlg != null && dlg.incoming === invite && dlg.isRingingIncoming()) {
                        replyToIncomingInvite(dlg, 487, "Request Terminated")
                        log("📞 对方已取消来电 (CANCEL)")
                        endCall(dlg, "对方已取消")
                    }
                }
                "BYE" -> {
                    sendSipResponse(msg, 200, "OK", path)
                    if (dlg != null) {
                        dlg.incoming?.let { stopInviteAck(it) }
                        rememberEndedInvite(dlg)
                        log("📞 对方已挂断通话 (BYE)")
                        endCall(dlg, "对方已挂断")
                    }
                }
            }
        }
    }

    private fun buildInviteRequest(dlg: CallDialog, sdp: String): ByteArray {
        val invite = checkNotNull(dlg.outgoing)
        val protoUpper = if (invite.useTcp) "TCP" else "UDP"
        val transportParam = if (invite.useTcp) ";transport=tcp" else ""
        val contactPort = if (useSecAgree) clientPortS else clientPortC
        val sdpBytes = sdp.toByteArray(Charsets.UTF_8)

        val sb = StringBuilder()
        sb.append("INVITE ${dlg.remoteTarget} SIP/2.0\r\n")
        sb.append("Via: SIP/2.0/$protoUpper $localHost:$clientPortC;branch=${dlg.inviteBranch};rport\r\n")
        sb.append("Max-Forwards: 70\r\n")
        for (r in dlg.routeSet) sb.append("Route: $r\r\n")
        sb.append("From: <${dlg.localUri}>;tag=${dlg.localTag}\r\n")
        sb.append("To: <${dlg.remoteUri}>\r\n")
        sb.append("Call-ID: ${dlg.callId}\r\n")
        sb.append("CSeq: ${dlg.inviteCseq} INVITE\r\n")
        sb.append("Contact: <sip:$sipUser@$localHost:$contactPort$transportParam>;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\";+sip.instance=\"<urn:uuid:$sipInstanceUuid>\"\r\n")
        sb.append("P-Preferred-Identity: <${dlg.localUri}>\r\n")
        sb.append("P-Preferred-Service: urn:urn-7:3gpp-service.ims.icsi.mmtel\r\n")
        sb.append("Accept-Contact: *;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\"\r\n")
        sb.append("Allow: INVITE, ACK, CANCEL, BYE, UPDATE, PRACK, MESSAGE, NOTIFY, OPTIONS\r\n")
        sb.append("Supported: 100rel, timer${if (useSecAgree) ", sec-agree" else ""}\r\n")
        if (useSecAgree && !securityVerifyHeader.isNullOrBlank()) {
            sb.append("Require: sec-agree\r\n")
            sb.append("Proxy-Require: sec-agree\r\n")
            sb.append("Security-Verify: $securityVerifyHeader\r\n")
        }
        sb.append("P-Access-Network-Info: IEEE-802.11;i-wlan-node-id=000000000000\r\n")
        sb.append("User-Agent: IM-client/OMA1.0 SESTK-VoWiFi/2.3\r\n")
        sb.append("Content-Type: application/sdp\r\n")
        sb.append("Content-Length: ${sdpBytes.size}\r\n\r\n")

        val hdr = sb.toString().toByteArray(Charsets.UTF_8)
        return ByteArray(hdr.size + sdpBytes.size).also {
            System.arraycopy(hdr, 0, it, 0, hdr.size)
            System.arraycopy(sdpBytes, 0, it, hdr.size, sdpBytes.size)
        }
    }

    private fun buildAckRequest(dlg: CallDialog, invite: OutgoingInvite, sameBranchAsInvite: Boolean): ByteArray {
        val protoUpper = if (invite.useTcp) "TCP" else "UDP"
        val branch = if (sameBranchAsInvite) dlg.inviteBranch else "z9hG4bK${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val uri = if (sameBranchAsInvite) dlg.remoteUri else dlg.remoteTarget
        val routes = if (sameBranchAsInvite) invite.initialRoutes else dlg.routeSet
        val sb = StringBuilder()
        sb.append("ACK $uri SIP/2.0\r\n")
        sb.append("Via: SIP/2.0/$protoUpper $localHost:$clientPortC;branch=$branch;rport\r\n")
        sb.append("Max-Forwards: 70\r\n")
        for (r in routes) sb.append("Route: $r\r\n")
        sb.append("From: <${dlg.localUri}>;tag=${dlg.localTag}\r\n")
        sb.append("To: <${dlg.remoteUri}>${if (dlg.remoteTag.isNotEmpty()) ";tag=${dlg.remoteTag}" else ""}\r\n")
        sb.append("Call-ID: ${dlg.callId}\r\n")
        sb.append("CSeq: ${dlg.inviteCseq} ACK\r\n")
        invite.securityVerify?.let { sb.append("Security-Verify: $it\r\n") }
        sb.append("Content-Length: 0\r\n\r\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun buildCancelRequest(dlg: CallDialog, invite: OutgoingInvite): ByteArray {
        val protoUpper = if (invite.useTcp) "TCP" else "UDP"
        val sb = StringBuilder()
        sb.append("CANCEL ${dlg.remoteUri} SIP/2.0\r\n")
        sb.append("Via: SIP/2.0/$protoUpper $localHost:$clientPortC;branch=${dlg.inviteBranch};rport\r\n")
        sb.append("Max-Forwards: 70\r\n")
        for (r in invite.initialRoutes) sb.append("Route: $r\r\n")
        sb.append("From: <${dlg.localUri}>;tag=${dlg.localTag}\r\n")
        sb.append("To: <${dlg.remoteUri}>\r\n")
        sb.append("Call-ID: ${dlg.callId}\r\n")
        sb.append("CSeq: ${dlg.inviteCseq} CANCEL\r\n")
        invite.securityVerify?.let { sb.append("Security-Verify: $it\r\n") }
        sb.append("Content-Length: 0\r\n\r\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun buildInDialogRequest(
        dlg: CallDialog,
        method: String,
        cseq: Int,
        extraHeaders: List<String> = emptyList(),
        invite: OutgoingInvite? = null
    ): ByteArray {
        val protoUpper = if (invite?.useTcp ?: useTcp) "TCP" else "UDP"
        val branch = "z9hG4bK${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val sb = StringBuilder()
        sb.append("$method ${dlg.remoteTarget} SIP/2.0\r\n")
        sb.append("Via: SIP/2.0/$protoUpper $localHost:$clientPortC;branch=$branch;rport\r\n")
        sb.append("Max-Forwards: 70\r\n")
        for (r in dlg.routeSet) sb.append("Route: $r\r\n")
        sb.append("From: <${dlg.localUri}>;tag=${dlg.localTag}\r\n")
        sb.append("To: <${dlg.remoteUri}>${if (dlg.remoteTag.isNotEmpty()) ";tag=${dlg.remoteTag}" else ""}\r\n")
        sb.append("Call-ID: ${dlg.callId}\r\n")
        sb.append("CSeq: $cseq $method\r\n")
        val verify = if (invite != null) invite.securityVerify else securityVerifyHeader.takeIf { useSecAgree }
        if (!verify.isNullOrBlank()) {
            sb.append("Require: sec-agree\r\n")
            sb.append("Proxy-Require: sec-agree\r\n")
            sb.append("Security-Verify: $verify\r\n")
        }
        sb.append("P-Access-Network-Info: IEEE-802.11;i-wlan-node-id=000000000000\r\n")
        for (h in extraHeaders) sb.append("$h\r\n")
        sb.append("Content-Length: 0\r\n\r\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun buildInviteResponse(
        req: SipMessage,
        code: Int,
        reason: String,
        localTag: String,
        sdpBody: String?,
        extraHeaders: List<String>,
        overTcp: Boolean
    ): ByteArray {
        val transportParam = if (overTcp) ";transport=tcp" else ""
        val contactPort = if (useSecAgree) clientPortS else clientPortC
        val bodyBytes = sdpBody?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)

        val sb = StringBuilder()
        sb.append("SIP/2.0 $code $reason\r\n")
        for (v in req.allHeaders("Via")) sb.append("Via: $v\r\n")
        for (rr in req.allHeaders("Record-Route")) sb.append("Record-Route: $rr\r\n")
        req.header("From")?.let { sb.append("From: $it\r\n") }
        req.header("To")?.let { toVal ->
            val withTag = if (toVal.contains(";tag=", ignoreCase = true)) toVal else "$toVal;tag=$localTag"
            sb.append("To: $withTag\r\n")
        }
        req.header("Call-ID")?.let { sb.append("Call-ID: $it\r\n") }
        req.header("CSeq")?.let { sb.append("CSeq: $it\r\n") }
        sb.append("Contact: <sip:$sipUser@$localHost:$contactPort$transportParam>;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\";+sip.instance=\"<urn:uuid:$sipInstanceUuid>\"\r\n")
        sb.append("Allow: INVITE, ACK, CANCEL, BYE, UPDATE, PRACK, MESSAGE, NOTIFY, OPTIONS\r\n")
        for (h in extraHeaders) sb.append("$h\r\n")
        if (bodyBytes.isNotEmpty()) {
            sb.append("Content-Type: application/sdp\r\n")
        }
        sb.append("Content-Length: ${bodyBytes.size}\r\n\r\n")

        val hdrBytes = sb.toString().toByteArray(Charsets.UTF_8)
        return ByteArray(hdrBytes.size + bodyBytes.size).also {
            System.arraycopy(hdrBytes, 0, it, 0, hdrBytes.size)
            if (bodyBytes.isNotEmpty()) System.arraycopy(bodyBytes, 0, it, hdrBytes.size, bodyBytes.size)
        }
    }

    private fun sendReplyBytes(bytes: ByteArray, path: ReplyPath) {
        try {
            if (path.tcp != null) {
                if (path.tcp.connected) path.tcp.sendData(bytes)
            } else {
                val sendSrcPort = if (path.viaInnerIpsec) clientPortS else path.localPort
                tunnel.sendUdp(sendSrcPort, path.peerPort, bytes, path.viaInnerIpsec)
            }
        } catch (e: Exception) {
            log("⚠️ SIP 响应发送异常 (${e.javaClass.simpleName})")
        }
    }

    private fun sendCallRequest(
        bytes: ByteArray,
        invite: OutgoingInvite? = null,
        bestEffortOnly: Boolean = false,
        deferReconnect: Boolean = false
    ): Boolean {
        val tcp = invite?.useTcp ?: useTcp
        val port = invite?.targetPort ?: targetPort
        val innerIpsec = invite?.viaInnerIpsec ?: useInnerIpsec
        try {
            if (tcp) {
                val conn = if (bestEffortOnly) {
                    synchronized(tcpConnLock) { activeTcpConn }?.takeIf {
                        it.connected && it.remotePort == port && it.useInnerIpsec == innerIpsec
                    }
                } else if (deferReconnect) {
                    val healthy = synchronized(tcpConnLock) { activeTcpConn }?.takeIf {
                        isTcpConnHealthy(it, port, innerIpsec)
                    }
                    if (healthy != null) {
                        healthy
                    } else {
                        if (closed.get()) return false
                        return try {
                            callSignalingIo.execute {
                                if (!closed.get()) {
                                    sendCallRequest(
                                        bytes = bytes,
                                        invite = invite,
                                        bestEffortOnly = false,
                                        deferReconnect = false
                                    )
                                }
                            }
                            log("↻ [通话信令] SIP/TCP 需重建，已转异步发送避免阻塞 RX 线程")
                            true
                        } catch (_: Exception) {
                            false
                        }
                    }
                } else {
                    ensureActiveTcp(
                        port = port,
                        innerIpsec = innerIpsec,
                        timeoutMs = tcpConnectTimeoutMs,
                        staleLogPrefix = "↻ [通话信令]"
                    )
                }
                if (conn == null || !conn.connected) {
                    log("⚠️ 未建立 SIP/TCP 连接")
                    return false
                }
                try {
                    conn.sendData(bytes)
                } catch (e: Exception) {
                    resetActiveTcp(conn)
                    throw e
                }
            } else {
                tunnel.sendUdp(clientPortC, port, bytes, innerIpsec)
            }
            return true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } catch (e: Exception) {
            log("⚠️ SIP 通话信令发送异常 (${e.javaClass.simpleName})")
            return false
        }
    }

    private fun extractCallerDisplay(hdr: String): String {
        val uri = extractUri(hdr)
        val cleaned = uri
            .removePrefix("sip:")
            .removePrefix("sips:")
            .removePrefix("tel:")
            .substringBefore("@")
            .substringBefore(";")
            .trim()
        return cleaned.ifEmpty { hdr.take(24) }
    }

    private fun handleSipPacket(
        payload: ByteArray,
        fromTcpConn: EspTunnel.TcpConn?,
        udpSrcPort: Int,
        udpDstPort: Int,
        viaInnerIpsec: Boolean
    ) {
        if (closed.get()) return
        val mode = if (fromTcpConn != null) "TCP" else "UDP"
        val msg = parseSipMessage(payload) ?: run {
            log("⚠️ 收到无法解析的 SIP 报文 (${payload.size}B, $mode, srcPort=$udpSrcPort -> dstPort=$udpDstPort, innerIPsec=$viaInnerIpsec)")
            return
        }
        if (msg.isResponse) {
            if (handleCallResponse(msg)) return
            val cseq = msg.cseqNum()
            if (msg.statusCode in 100..199) {
                log("<<< 收到临时响应: ${msg.statusSummary()} (CSeq=$cseq)")
                return
            }
            pendingResponses[cseq]?.let { waiter ->
                waiter.response = msg
                waiter.latch.countDown()
            }
            return
        }

        val path = ReplyPath(fromTcpConn, udpSrcPort, udpDstPort, viaInnerIpsec)
        log("\n📩 收到 SIP 请求 ($mode): ${sipMethodForLog(msg.method)} (srcPort=$udpSrcPort -> dstPort=$udpDstPort, innerIPsec=$viaInnerIpsec)")
        when (msg.method) {
            "MESSAGE" -> handleIncomingSipMessage(msg, path)
            "INVITE" -> handleIncomingInvite(msg, path)
            "ACK", "PRACK", "UPDATE", "CANCEL", "BYE" -> handleIncomingCallControl(msg, path)
            else -> {
                sendSipResponse(msg, 200, "OK", path)
                log("    -> 已回复 200 OK (${sipMethodForLog(msg.method)})")
            }
        }
    }

    private fun handleIncomingSipMessage(msg: SipMessage, path: ReplyPath) {
        sendSipResponse(msg, 200, "OK", path)

        val contentType = msg.header("Content-Type")?.substringBefore(';')?.trim()
        if (!contentType.equals("application/vnd.3gpp.sms", ignoreCase = true)) {
            log("    收到非 3GPP SMS 消息 (${msg.body.size}B)")
            return
        }

        when (val decoded = Sms3gppCodec.decodeRpMessage(msg.body)) {
            is Sms3gppCodec.DecodedRpMessage.MtSms,
            is Sms3gppCodec.DecodedRpMessage.MalformedMtSms -> {
                respondToMtRpData(decoded, ::acceptIncomingSms) { label, rpMsgRef, body ->
                    Thread({
                        try {
                            sendRpMessageReply(msg, label, rpMsgRef, body)
                        } catch (e: Exception) {
                            log("⚠️ 发送 $label 异常 (${e.javaClass.simpleName})")
                        }
                    }, "Sms-RpReply").apply { isDaemon = true; start() }
                }
            }
            is Sms3gppCodec.DecodedRpMessage.RpAck -> {
                log("✅ 运营商 RP 层中继确认 (RP-ACK, RP-MR=${decoded.rpMsgRef})，不代表收件手机已收到")
                onRpDeliveryReport?.invoke(decoded.rpMsgRef, true, 0)
            }
            is Sms3gppCodec.DecodedRpMessage.RpError -> {
                log("❌ 运营商短信发送失败回报 (RP-ERROR, RP-MR=${decoded.rpMsgRef}, cause=${decoded.cause})")
                onRpDeliveryReport?.invoke(decoded.rpMsgRef, false, decoded.cause)
            }
            is Sms3gppCodec.DecodedRpMessage.Unknown -> {
                log("ℹ️ 收到未知 3GPP RP 报文 (mti=${decoded.mti}, body=${msg.body.size}B)")
            }
        }
    }

    private fun acceptIncomingSms(sms: Sms3gppCodec.DecodedRpMessage.MtSms) {
        if (sms.smsc.isNotBlank() && learnedSmsc.isNullOrBlank()) {
            learnedSmsc = sms.smsc
            log("    ✅ 已从收信学习到 SMSC")
        }
        log("✉️ 【收到新短信 (MT SMS over IMS)】RP-MR=${sms.rpMsgRef}")
        onSmsReceived(sms)
    }

    private fun sendRpMessageReply(incomingMsg: SipMessage, label: String, rpMsgRef: Int, body: ByteArray) {
        val pai = incomingMsg.header("P-Asserted-Identity")
        val fromUri = extractUri(pai ?: incomingMsg.header("From") ?: "sip:$imsDomain")
        val myUri = associatedSipUri ?: impu
        val cseq = cseqCounter.incrementAndGet()
        val request = buildSipMessageRequest(
            requestUri = fromUri,
            fromUri = myUri,
            toUri = fromUri,
            cseq = cseq,
            body = body,
            extraHeaders = listOf("In-Reply-To: ${incomingMsg.header("Call-ID") ?: ""}")
        )
        log("    -> 发送 $label (RP-MR=$rpMsgRef)")
        val resp = sendSipAndWait(cseq, request)
        log("    <- $label 响应: ${resp?.statusSummary() ?: "超时"}")
    }

    private fun sendSipResponse(
        req: SipMessage,
        code: Int,
        reason: String,
        path: ReplyPath,
        localTag: String = regFromTag
    ) {
        val sb = StringBuilder()
        sb.append("SIP/2.0 $code $reason\r\n")
        for (v in req.allHeaders("Via")) sb.append("Via: $v\r\n")
        req.header("From")?.let { sb.append("From: $it\r\n") }
        req.header("To")?.let { toVal ->
            val withTag = if (code == 100 || headerTag(toVal).isNotEmpty()) toVal else "$toVal;tag=$localTag"
            sb.append("To: $withTag\r\n")
        }
        req.header("Call-ID")?.let { sb.append("Call-ID: $it\r\n") }
        req.header("CSeq")?.let { sb.append("CSeq: $it\r\n") }
        sb.append("Content-Length: 0\r\n\r\n")
        sendReplyBytes(sb.toString().toByteArray(Charsets.UTF_8), path)
    }

    private fun buildRegisterRequest(cseq: Int, authHeader: String, expires: Int): ByteArray {
        val branch = "z9hG4bK${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val protoUpper = if (useTcp) "TCP" else "UDP"
        val transportParam = if (useTcp) ";transport=tcp" else ""
        val contactPort = if (useSecAgree) clientPortS else clientPortC

        val sb = StringBuilder()
        sb.append("REGISTER sip:$imsDomain SIP/2.0\r\n")
        sb.append("Via: SIP/2.0/$protoUpper $localHost:$clientPortC;branch=$branch;rport\r\n")
        sb.append("Max-Forwards: 70\r\n")
        sb.append("From: <$impu>;tag=$regFromTag\r\n")
        sb.append("To: <$impu>\r\n")
        sb.append("Call-ID: $regCallId\r\n")
        sb.append("CSeq: $cseq REGISTER\r\n")
        sb.append("Contact: <sip:$sipUser@$localHost:$contactPort$transportParam>;+g.3gpp.icsi-ref=\"urn%3Aurn-7%3A3gpp-service.ims.icsi.mmtel\";+g.3gpp.smsip;+sip.instance=\"<urn:uuid:$sipInstanceUuid>\";expires=$expires\r\n")
        sb.append("Expires: $expires\r\n")
        sb.append("Allow: INVITE, ACK, CANCEL, BYE, UPDATE, PRACK, MESSAGE, NOTIFY, OPTIONS\r\n")
        if (useSecAgree) {
            sb.append("Supported: path, sec-agree\r\n")
            sb.append("Require: sec-agree\r\n")
            sb.append("Proxy-Require: sec-agree\r\n")
            sb.append("Security-Client: ")
            sb.append("ipsec-3gpp; alg=hmac-sha-1-96; ealg=aes-cbc; prot=esp; mod=trans; spi-c=$clientSpiC; spi-s=$clientSpiS; port-c=$clientPortC; port-s=$clientPortS, ")
            sb.append("ipsec-3gpp; alg=hmac-sha-1-96; ealg=null; prot=esp; mod=trans; spi-c=$clientSpiC; spi-s=$clientSpiS; port-c=$clientPortC; port-s=$clientPortS\r\n")
            securityVerifyHeader?.let { sb.append("Security-Verify: $it\r\n") }
        } else {
            sb.append("Supported: path\r\n")
        }
        sb.append("Authorization: $authHeader\r\n")
        sb.append("P-Access-Network-Info: IEEE-802.11;i-wlan-node-id=000000000000\r\n")
        sb.append("User-Agent: IM-client/OMA1.0 SESTK-VoWiFi/2.3\r\n")
        sb.append("Content-Length: 0\r\n\r\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun buildSipMessageRequest(
        requestUri: String,
        fromUri: String,
        toUri: String,
        cseq: Int,
        body: ByteArray,
        extraHeaders: List<String> = emptyList()
    ): ByteArray {
        val branch = "z9hG4bK${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val callId = "${UUID.randomUUID().toString().replace("-", "").take(16)}@${tunnel.localIpText}"
        val tag = UUID.randomUUID().toString().replace("-", "").take(10)
        val protoUpper = if (useTcp) "TCP" else "UDP"
        val transportParam = if (useTcp) ";transport=tcp" else ""

        val sb = StringBuilder()
        sb.append("MESSAGE $requestUri SIP/2.0\r\n")
        sb.append("Via: SIP/2.0/$protoUpper $localHost:$clientPortC;branch=$branch;rport\r\n")
        sb.append("Max-Forwards: 70\r\n")
        sb.append("Route: <sip:$pcscfHost:$targetPort$transportParam;lr>\r\n")
        for (sr in serviceRoutes) sb.append("Route: $sr\r\n")
        sb.append("From: <$fromUri>;tag=$tag\r\n")
        sb.append("To: <$toUri>\r\n")
        sb.append("Call-ID: $callId\r\n")
        sb.append("CSeq: $cseq MESSAGE\r\n")
        sb.append("P-Preferred-Identity: <$fromUri>\r\n")
        sb.append("Accept-Contact: *;+g.3gpp.smsip\r\n")
        sb.append("P-Access-Network-Info: IEEE-802.11;i-wlan-node-id=000000000000\r\n")
        if (useSecAgree && !securityVerifyHeader.isNullOrBlank()) {
            sb.append("Require: sec-agree\r\n")
            sb.append("Proxy-Require: sec-agree\r\n")
            sb.append("Security-Verify: $securityVerifyHeader\r\n")
        }
        for (h in extraHeaders) {
            if (h.isNotBlank()) sb.append("$h\r\n")
        }
        sb.append("Content-Type: application/vnd.3gpp.sms\r\n")
        sb.append("Content-Length: ${body.size}\r\n\r\n")

        val headerBytes = sb.toString().toByteArray(Charsets.UTF_8)
        return ByteArray(headerBytes.size + body.size).also {
            System.arraycopy(headerBytes, 0, it, 0, headerBytes.size)
            System.arraycopy(body, 0, it, headerBytes.size, body.size)
        }
    }

    private fun isTcpConnHealthy(conn: EspTunnel.TcpConn, port: Int, innerIpsec: Boolean): Boolean =
        conn.connected &&
            conn.remotePort == port &&
            conn.useInnerIpsec == innerIpsec &&
            conn.unackedAgeMs() < tcpStaleUnackedMs

    private fun ensureActiveTcp(
        port: Int,
        innerIpsec: Boolean,
        timeoutMs: Long,
        staleLogPrefix: String? = null
    ): EspTunnel.TcpConn? = synchronized(tcpConnLock) {
        if (closed.get() || timeoutMs <= 0L) return null
        val existing = activeTcpConn
        if (existing != null) {
            if (isTcpConnHealthy(existing, port, innerIpsec)) {
                return existing
            }
            if (existing.connected && existing.remotePort == port && existing.useInnerIpsec == innerIpsec) {
                staleLogPrefix?.let { log("$it 检测到 SIP/TCP 存在长期未确认数据，主动重置并重建连接...") }
                releaseActiveTcpLocked(existing, reset = true)
            } else if (port == targetPort && innerIpsec == useInnerIpsec) {
                releaseActiveTcpLocked(existing, reset = false)
            }
        }
        val opened = tunnel.openTcp(clientPortC, port, innerIpsec, timeoutMs = timeoutMs)
        if (opened != null && opened.connected) {
            if (port == targetPort && innerIpsec == useInnerIpsec) {
                activeTcpConn = opened
            }
            return opened
        }
        if (port == targetPort && innerIpsec == useInnerIpsec) {
            activeTcpConn = null
        }
        return null
    }

    private fun sendSipAndWait(cseq: Int, sipBytes: ByteArray, deadlineMs: Long = Long.MAX_VALUE): SipMessage? {
        if (closed.get() || remainingWaitMs(deadlineMs) == 0L) return null
        val waiter = PendingWaiter()
        pendingResponses[cseq] = waiter
        try {
            if (useTcp) {
                for (attempt in 1..2) {
                    if (closed.get() || remainingWaitMs(deadlineMs) == 0L) return null
                    waiter.response?.let { return it }

                    val connectMs = remainingWaitMs(deadlineMs, tcpConnectTimeoutMs)
                    if (connectMs == 0L) return null
                    val conn = ensureActiveTcp(
                        port = targetPort,
                        innerIpsec = useInnerIpsec,
                        timeoutMs = connectMs,
                        staleLogPrefix = "    ↻"
                    )
                    if (conn == null || !conn.connected) {
                        log("    ❌ SIP/TCP 连接未建立 (dstPort=$targetPort)")
                        if (isRegistered) {
                            triggerAsyncDeadTunnelProbe("SIP/TCP 建链失败")
                        }
                        return null
                    }
                    if (closed.get() || remainingWaitMs(deadlineMs) == 0L) return null

                    val sent = try {
                        conn.sendData(sipBytes)
                        true
                    } catch (e: Exception) {
                        log("    ⚠️ SIP/TCP (CSeq=$cseq) 发送异常 (${e.javaClass.simpleName})")
                        resetActiveTcp(conn)
                        false
                    }

                    if (sent) {
                        val waitMs = remainingWaitMs(deadlineMs, tcpResponseTimeoutMs)
                        if (waitMs > 0L && waiter.latch.await(waitMs, TimeUnit.MILLISECONDS)) {
                            return waiter.response
                        }
                        waiter.response?.let { return it }
                    }

                    if (closed.get()) return null
                    resetActiveTcp(conn)
                    if (attempt == 1 && remainingWaitMs(deadlineMs) > 0L) {
                        val reason = if (sent) "超时" else "发送异常"
                        log("    ↻ SIP/TCP (CSeq=$cseq) $reason，重建连接并重试...")
                        continue
                    }
                    return null
                }
                return null
            }
            for (retry in 1..3) {
                if (closed.get() || remainingWaitMs(deadlineMs) == 0L) return null
                tunnel.sendUdp(clientPortC, targetPort, sipBytes, useInnerIpsec)
                if (waiter.latch.await(remainingWaitMs(deadlineMs, 4_000L), TimeUnit.MILLISECONDS)) {
                    return waiter.response
                }
                if (retry < 3 && remainingWaitMs(deadlineMs) > 0L) {
                    log("    ↻ SIP/UDP (CSeq=$cseq) 等待超时，准备第 $retry 次重传...")
                }
            }
            return null
        } finally {
            pendingResponses.remove(cseq)
        }
    }

    internal fun hasActiveTcpConn(): Boolean = synchronized(tcpConnLock) {
        activeTcpConn?.connected == true
    }

    private fun closeActiveTcp(target: EspTunnel.TcpConn? = null) = synchronized(tcpConnLock) {
        releaseActiveTcpLocked(target, reset = false)
    }

    private fun resetActiveTcp(target: EspTunnel.TcpConn? = null) = synchronized(tcpConnLock) {
        releaseActiveTcpLocked(target, reset = true)
    }

    private fun releaseActiveTcpLocked(target: EspTunnel.TcpConn?, reset: Boolean) {
        val conn = when {
            target == null -> activeTcpConn.also { activeTcpConn = null }
            activeTcpConn === target -> target.also { activeTcpConn = null }
            else -> target
        } ?: return
        tcpRxBuffers.remove(conn)
        try {
            if (reset) conn.reset() else conn.close()
        } catch (_: Throwable) {
        }
    }

    private fun parseSipMessage(raw: ByteArray): SipMessage? {
        val start = parseSipStartLine(raw) ?: return null
        val sepIdx = findHeaderEnd(raw)
        if (sepIdx < start.end) return null
        val bodyBytes = raw.copyOfRange(sepIdx + 4, raw.size)

        val headerText = String(raw, 0, sepIdx, Charsets.UTF_8)
        val lines = headerText.split("\r\n")
        val startLine = lines[0]

        val headers = LinkedHashMap<String, MutableList<String>>()
        var lastHeaderKey: String? = null
        for (i in 1 until lines.size) {
            val line = lines[i]
            // RFC 3261 Section 7.3.1: 多行折叠头（续行以空格或制表符开头）展开拼回上一行
            if ((line.startsWith(" ") || line.startsWith("\t")) && lastHeaderKey != null) {
                val list = headers[lastHeaderKey]
                if (!list.isNullOrEmpty()) {
                    val trimmed = line.trim()
                    if (trimmed.isNotEmpty()) {
                        list[list.lastIndex] = "${list[list.lastIndex]} $trimmed"
                    }
                }
                continue
            }
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val field = line.substring(0, colon).trim()
            val name = when (field.lowercase()) {
                "i" -> "Call-ID"
                "f" -> "From"
                "t" -> "To"
                "v" -> "Via"
                "m" -> "Contact"
                "c" -> "Content-Type"
                "l" -> "Content-Length"
                else -> field
            }
            val value = line.substring(colon + 1).trim()
            val existingKey = headers.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: name
            headers.getOrPut(existingKey) { mutableListOf() }.add(value)
            lastHeaderKey = existingKey
        }

        val contentLen = headers.entries.firstOrNull { it.key.equals("Content-Length", ignoreCase = true) }
            ?.value?.firstOrNull()?.toIntOrNull()
        val finalBody = if (contentLen != null && contentLen in 0..bodyBytes.size) {
            bodyBytes.copyOfRange(0, contentLen)
        } else {
            bodyBytes
        }

        return SipMessage(startLine, start.statusCode != 0, start.statusCode, start.method, headers, finalBody)
    }

    private fun findHeaderEnd(raw: ByteArray): Int {
        for (i in 0..raw.size - 4) {
            if (raw[i] == 13.toByte() && raw[i + 1] == 10.toByte() && raw[i + 2] == 13.toByte() && raw[i + 3] == 10.toByte()) {
                return i
            }
        }
        return -1
    }

    private fun parseDigestParams(header: String): Map<String, String> {
        val cleaned = header.replaceFirst(Regex("^Digest\\s+", RegexOption.IGNORE_CASE), "").trim()
        val map = LinkedHashMap<String, String>()
        val regex = Regex("""(\w+)\s*=\s*(?:"([^"]*)"|([^,\s]+))""")
        for (m in regex.findAll(cleaned)) {
            val key = m.groupValues[1].lowercase()
            val value = m.groupValues[2].ifEmpty { m.groupValues[3] }
            map[key] = value
        }
        return map
    }

    private fun computeAkav1Md5Response(
        username: String,
        realm: String,
        resBytes: ByteArray,
        method: String,
        uri: String,
        nonce: String,
        qop: String?,
        nc: String,
        cnonce: String
    ): String {
        val ha1Input = ByteArrayOutputStream().apply {
            write("$username:$realm:".toByteArray(Charsets.ISO_8859_1))
            write(resBytes)
        }.toByteArray()
        val ha1 = md5HexLower(ha1Input)
        val ha2 = md5HexLower("$method:$uri".toByteArray(Charsets.ISO_8859_1))
        return if (!qop.isNullOrBlank() && qop.contains("auth")) {
            md5HexLower("$ha1:$nonce:$nc:$cnonce:auth:$ha2".toByteArray(Charsets.ISO_8859_1))
        } else {
            md5HexLower("$ha1:$nonce:$ha2".toByteArray(Charsets.ISO_8859_1))
        }
    }

    private fun md5HexLower(data: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(data)
        val sb = StringBuilder(32)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private fun parseSecurityServerAndCreateSa(
        secServer: String,
        ik: ByteArray,
        ck: ByteArray
    ): EspTunnel.InnerSipIpsecSa? {
        val entries = secServer.split(",").map { it.trim() }.filter { it.startsWith("ipsec-3gpp", ignoreCase = true) }
        if (entries.isEmpty()) return null

        data class Candidate(
            val q: Double,
            val alg: String,
            val ealg: String,
            val spiC: Long,
            val spiS: Long,
            val portC: Int,
            val portS: Int
        )

        val candidates = entries.mapNotNull { entry ->
            val params = entry.split(";").drop(1).associate { part ->
                val kv = part.split("=", limit = 2)
                kv[0].trim().lowercase() to (kv.getOrNull(1)?.trim()?.lowercase() ?: "")
            }
            val alg = params["alg"] ?: return@mapNotNull null
            val ealg = params["ealg"] ?: "null"
            if (alg !in setOf("hmac-sha-1-96", "hmac-md5-96")) return@mapNotNull null
            if (ealg !in setOf("aes-cbc", "null", "des-ede3-cbc")) return@mapNotNull null
            val spiC = params["spi-c"]?.toLongOrNull() ?: return@mapNotNull null
            val spiS = params["spi-s"]?.toLongOrNull() ?: return@mapNotNull null
            val portC = params["port-c"]?.toIntOrNull() ?: return@mapNotNull null
            val portS = params["port-s"]?.toIntOrNull() ?: return@mapNotNull null
            val q = params["q"]?.toDoubleOrNull() ?: 0.5
            Candidate(q, alg, ealg, spiC, spiS, portC, portS)
        }.sortedByDescending { it.q }

        val best = candidates.firstOrNull() ?: return null
        return EspTunnel.InnerSipIpsecSa(
            alg = best.alg,
            ealg = best.ealg,
            ik = ik,
            ck = ck,
            clientSpiC = clientSpiC,
            clientSpiS = clientSpiS,
            serverSpiC = best.spiC,
            serverSpiS = best.spiS,
            clientPortC = clientPortC,
            clientPortS = clientPortS,
            serverPortC = best.portC,
            serverPortS = best.portS
        )
    }

    private fun extractUri(headerVal: String): String {
        val lt = headerVal.indexOf('<')
        val gt = headerVal.indexOf('>')
        if (lt in 0 until gt) return headerVal.substring(lt + 1, gt).trim()
        return headerVal.substringBefore(';').trim()
    }

    private fun SipMessage.inviteKey(): SipInviteKey? {
        val id = header("Call-ID")?.takeIf { it.isNotBlank() } ?: return null
        val cseq = cseqNum().takeIf { it >= 0 } ?: return null
        return SipInviteKey(id, cseq)
    }

    private fun headerTag(header: String?): String {
        val parameters = header?.substringAfterLast('>') ?: return ""
        return Regex(""";\s*tag\s*=\s*([^;\s,]+)""", RegexOption.IGNORE_CASE)
            .find(parameters)?.groupValues?.get(1).orEmpty()
    }

    private fun recordRoutes(msg: SipMessage): List<String> = msg.allHeaders("Record-Route")
        .flatMap { it.split(",") }.map { it.trim() }.filter { it.isNotBlank() }

    private fun SipMessage.statusSummary(): String {
        val hasCreditWarning = statusCode == 403 && (
            isSipCreditWarning(startLine) || allHeaders("Reason").any(::isSipCreditWarning) ||
                allHeaders("Warning").any(::isSipCreditWarning) ||
                isSipCreditWarning(String(body, 0, minOf(body.size, 4096), Charsets.UTF_8))
            )
        return sipStatusForLog(statusCode, hasCreditWarning)
    }

    override fun close() {
        val unregisterAuth = synchronized(registrationLock) {
            if (!closed.compareAndSet(false, true)) return
            val auth = lastAuthHeader.takeIf { isRegistered }
            isRegistered = false
            registrationLease = null
            registrationExpiryTask?.cancel(false)
            registrationExpiryTask = null
            auth
        }
        reRegThread?.takeUnless { it === Thread.currentThread() }?.interrupt()
        tcpKeepaliveThread?.interrupt()
        tunnel.onUdpReceived = null
        tunnel.onTcpStreamData = null
        tunnel.onTcpConnClosed = null
        try {
            synchronized(callLock) {
                try {
                    hangupOrRejectCallInternal(
                        expectedCallId = null,
                        requireRinging = false,
                        bestEffortOnClose = true
                    )
                } finally {
                    recentIncomingInvites.clear()
                    recentOutgoingInvites.clear()
                    sipTimers.shutdownNow()
                    callSignalingIo.shutdownNow()
                }
            }
            if (unregisterAuth != null) {
                try {
                    val cseq = cseqCounter.incrementAndGet()
                    val req = buildRegisterRequest(cseq, unregisterAuth, 0)
                    val activeConn = synchronized(tcpConnLock) { activeTcpConn }
                    if (useTcp && activeConn?.connected == true) {
                        activeConn.sendData(req)
                    } else {
                        tunnel.sendUdp(clientPortC, targetPort, req, useInnerIpsec)
                    }
                } catch (_: Exception) {}
            }
        } finally {
            closeActiveTcp()
            tcpRxBuffers.clear()
            pendingResponses.values.forEach { it.latch.countDown() }
        }
    }
}
