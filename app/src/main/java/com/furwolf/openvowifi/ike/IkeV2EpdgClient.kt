package com.furwolf.openvowifi.ike

import com.furwolf.openvowifi.sim.AkaAuthResult
import com.furwolf.openvowifi.sim.UsimClient
import com.furwolf.openvowifi.sim.SimProfileInfo
import com.furwolf.openvowifi.util.HexUtils

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * 纯 Kotlin 实现的 ePDG IKEv2 客户端 (RFC 7296 + RFC 7383 分片重组 + 3GPP TS 24.302)
 * 对接 OmapiUsimClient 完成真实 USIM EAP-AKA / EAP-AKA' 鉴权并获取 IMS 内网 IP 与 P-CSCF 地址。
 */
class IkeV2EpdgClient {

    companion object {
        // Exchange Types
        private const val EXCH_IKE_SA_INIT = 34
        private const val EXCH_IKE_AUTH = 35
        private const val EXCH_INFORMATIONAL = 37

        // Flags
        private const val FLAG_INITIATOR = 0x08

        // Payload Types
        private const val PL_NONE = 0
        private const val PL_SA = 33
        private const val PL_KE = 34
        private const val PL_IDI = 35
        private const val PL_IDR = 36
        private const val PL_CERT = 37
        private const val PL_AUTH = 39
        private const val PL_NONCE = 40
        private const val PL_NOTIFY = 41
        private const val PL_DELETE = 42
        private const val PL_TSI = 44
        private const val PL_TSR = 45
        private const val PL_SK = 46
        private const val PL_CP = 47
        private const val PL_EAP = 48
        private const val PL_SKF = 53 // RFC 7383 IKEv2 Fragmentation

        // Notify Types
        private const val N_NO_PROPOSAL_CHOSEN = 14
        private const val N_INVALID_KE_PAYLOAD = 17
        private const val N_AUTHENTICATION_FAILED = 24
        private const val N_INTERNAL_ADDRESS_FAILURE = 36
        private const val N_FAILED_CP_REQUIRED = 37
        private const val N_TS_UNACCEPTABLE = 38
        private const val N_INITIAL_CONTACT = 16384
        private const val N_NAT_DETECTION_SOURCE_IP = 16388
        private const val N_NAT_DETECTION_DESTINATION_IP = 16389
        private const val N_COOKIE = 16390
        private const val N_MOBIKE_SUPPORTED = 16396
        private const val N_EAP_ONLY_AUTHENTICATION = 16417
        private const val N_IKEV2_FRAGMENTATION_SUPPORTED = 16430
        private const val N_SIGNATURE_HASH_ALGORITHMS = 16431

        // Configuration Payload Attribute Types (RFC 7296 / RFC 7651 / 3GPP TS 24.302)
        private const val CFG_INTERNAL_IP4_ADDRESS = 1
        private const val CFG_INTERNAL_IP4_NETMASK = 2
        private const val CFG_INTERNAL_IP4_DNS = 3
        private const val CFG_INTERNAL_IP6_ADDRESS = 8
        private const val CFG_INTERNAL_IP6_DNS = 10
        private const val CFG_P_CSCF_IP4_ADDRESS = 20
        private const val CFG_P_CSCF_IP6_ADDRESS = 21
    }

    data class LiveEpdgTunnel(
        val transport: UdpTransport,
        val remoteAddr: InetAddress,
        val remotePort: Int,
        val useNonEspMarkerForIke: Boolean,
        val spiI: ByteArray,
        val spiR: ByteArray,
        val ikeKeys: IkeCrypto.IkeSaKeys,
        val childKeys: IkeCrypto.ChildSaKeys,
        val nextIkeMsgId: Int,
        val internalIpv4: List<String>,
        val internalIpv6: List<String>,
        val pcscfIpv4: List<String>,
        val pcscfIpv6: List<String>,
        val remoteHost: String? = null
    ) {
        val remoteEndpointLabel: String
            get() = "${remoteHost ?: remoteAddr.hostAddress}:$remotePort"
    }

    data class EpdgResult(
        val success: Boolean,
        val internalIpv4: List<String> = emptyList(),
        val internalIpv6: List<String> = emptyList(),
        val pcscfIpv4: List<String> = emptyList(),
        val pcscfIpv6: List<String> = emptyList(),
        val dnsServers: List<String> = emptyList(),
        val extraAttrs: List<String> = emptyList(),
        val negotiatedIkeSuite: String = "",
        val negotiatedChildSuite: String = "",
        val childSpiI: String = "",
        val childSpiR: String = "",
        val liveTunnel: LiveEpdgTunnel? = null,
        val failureReason: String = ""
    )

    private data class Payload(val type: Int, val body: ByteArray)

    private data class AuthAttemptConfig(
        val label: String,
        val nai: String,
        val idr: String,
        val eapOnlyNotify: Boolean
    )

    private data class AttemptOutcome(
        val result: EpdgResult,
        val rejectedAtAuth1: Boolean = false
    )

    fun connectAndAcquireImsConfig(
        usimClient: UsimClient,
        profile: SimProfileInfo,
        epdgHostOverride: String = "",
        apn: String = "ims",
        naiOverride: String = "",
        socks5Proxy: Socks5ProxyConfig = Socks5ProxyConfig(),
        keepAlive: Boolean = false,
        log: (String) -> Unit
    ): EpdgResult {
        val epdgHost = epdgHostOverride.trim().ifEmpty { profile.defaultEpdgFqdn }
        val apnClean = apn.trim().ifEmpty { "ims" }
        val customNai = naiOverride.trim()
        val initialNai = customNai.ifEmpty { profile.defaultEapAkaNai }

        socks5Proxy.validateError()?.let { err ->
            log("❌ $err")
            return EpdgResult(false, failureReason = err)
        }

        log("目标 ePDG 域名/IP : $epdgHost")
        log("目标 APN (IDr)    : $apnClean")
        log("初始 NAI (IDi)    : ${maskNaiForLog(initialNai)}")
        if (socks5Proxy.enabled) {
            val modeText = if (socks5Proxy.remoteDns) "域名直传" else "IP 模式"
            log("UDP 代理通道      : SOCKS5 ${socks5Proxy.displayEndpoint()} (${if (socks5Proxy.hasAuth) "用户名密码认证" else "无认证"}, $modeText)")
        }

        // 1. 目标寻址：启用 SOCKS5 域名直传且目标为域名时，直接将域名写入 SOCKS5 UDP 头 (ATYP=0x03)
        //    交给代理侧完成分流与解析；否则解析出具体 IP 锁定单一 ePDG 节点。
        val literalAddr = DnsPacketCodec.parseIpLiteralOrNull(epdgHost)
        val useProxyDomain = socks5Proxy.enabled && socks5Proxy.remoteDns && literalAddr == null
        val remoteHostForProxy: String?
        val remoteAddr: InetAddress
        if (useProxyDomain) {
            remoteHostForProxy = epdgHost
            remoteAddr = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
            log("代理目标寻址      : 域名直传 ($epdgHost，跳过客户端 DNS，由代理按域名分流与解析)")
        } else {
            remoteHostForProxy = null
            remoteAddr = literalAddr?.also {
                log("目标地址为 IP 字面量，跳过 DNS 解析")
            } ?: resolveEpdgRemoteAddress(epdgHost, socks5Proxy, log)
                ?: return EpdgResult(false, failureReason = "DNS 解析或 SOCKS5 代理初始化失败 ($epdgHost)")
            log("选用 ePDG 地址    : ${remoteAddr.hostAddress}")
        }

        val wlanDomain = "wlan.mnc${profile.mnc3}.mcc${profile.mcc}.3gppnetwork.org"
        val apnOiGprs = "$apnClean.mnc${profile.mnc3}.mcc${profile.mcc}.gprs"
        val candidates = mutableListOf<AuthAttemptConfig>()
        if (customNai.isNotEmpty()) {
            candidates.add(AuthAttemptConfig("自定义 NAI", customNai, apnClean, eapOnlyNotify = false))
            candidates.add(AuthAttemptConfig("自定义 NAI + EAP_ONLY(16417)", customNai, apnClean, eapOnlyNotify = true))
        } else {
            candidates.add(AuthAttemptConfig("默认 0@nai.epc", profile.defaultEapAkaNai, apnClean, eapOnlyNotify = false))
            candidates.add(AuthAttemptConfig("0@nai.epc + EAP_ONLY(16417)", profile.defaultEapAkaNai, apnClean, eapOnlyNotify = true))
            candidates.add(AuthAttemptConfig("0@wlan (经典 WLAN NAI)", "0${profile.imsi}@$wlanDomain", apnClean, eapOnlyNotify = false))
            candidates.add(AuthAttemptConfig("0@wlan + EAP_ONLY(16417)", "0${profile.imsi}@$wlanDomain", apnClean, eapOnlyNotify = true))
            candidates.add(AuthAttemptConfig("6@nai.epc (EAP-AKA')", profile.defaultEapAkaPrimeNai, apnClean, eapOnlyNotify = false))
            candidates.add(AuthAttemptConfig("6@wlan (WLAN EAP-AKA')", "6${profile.imsi}@$wlanDomain", apnClean, eapOnlyNotify = false))
            if (!apnClean.contains(".")) {
                candidates.add(AuthAttemptConfig("完整 APN OI ($apnOiGprs)", profile.defaultEapAkaNai, apnOiGprs, eapOnlyNotify = false))
            }
        }

        var lastResult = EpdgResult(false, failureReason = "IKEv2 建链失败")
        for ((idx, cfg) in candidates.withIndex()) {
            if (idx > 0) {
                log("\n========================================")
                log("↻ [自动回退 #${idx + 1}/${candidates.size}] 尝试方案: ${cfg.label}")
                log("    IDi = ${maskNaiForLog(cfg.nai)}")
                log("    IDr = ${cfg.idr}, EAP_ONLY=${cfg.eapOnlyNotify}")
                log("========================================")
            }
            val outcome = connectOnce(
                usimClient = usimClient,
                remoteAddr = remoteAddr,
                remoteHost = remoteHostForProxy,
                initialIdentity = cfg.nai,
                idrValue = cfg.idr,
                eapOnlyNotify = cfg.eapOnlyNotify,
                allowPrimePrefixUpgrade = customNai.isEmpty(),
                socks5Proxy = socks5Proxy,
                keepAlive = keepAlive,
                log = log
            )
            lastResult = outcome.result
            if (outcome.result.success || !outcome.rejectedAtAuth1) {
                return outcome.result
            }
        }

        if (candidates.size > 1) {
            log("\n❌ 已尝试全部 ${candidates.size} 组 NAI / IDr / EAP_ONLY 组合，均在 IKE_AUTH #1 返回 AUTHENTICATION_FAILED (24)")
            log("ℹ️ 这通常说明运营商后端 AAA/HSS 尚未激活该卡（如 pending activation）或未开通 VoWiFi 权限")
        }
        return lastResult
    }

    private fun resolveEpdgRemoteAddress(
        epdgHost: String,
        socks5Proxy: Socks5ProxyConfig,
        log: (String) -> Unit
    ): InetAddress? {
        DnsPacketCodec.parseIpLiteralOrNull(epdgHost)?.let { literal ->
            log("目标地址为 IP 字面量，跳过 DNS 解析")
            return literal
        }

        if (socks5Proxy.enabled) {
            val proxied = try {
                Socks5DnsResolver.resolveHost(socks5Proxy, epdgHost, log = log)
            } catch (e: Socks5ProtocolException) {
                log("❌ ${e.message}")
                return null
            }
            if (proxied.addresses.isNotEmpty()) {
                log("代理 DNS 解析成功 (${proxied.viaProtocol}, ${proxied.addresses.size} 条): ${proxied.addresses.joinToString { it.hostAddress ?: "?" }}")
                val ordered = IkeAddressPolicy.preferRealAddresses(proxied.addresses)
                return ordered.firstOrNull { it is Inet4Address } ?: ordered.firstOrNull() ?: proxied.addresses[0]
            }
            log("⚠️ 代理侧 DNS 未返回结果，回退本机 DNS 解析...")
        }

        return try {
            val all = InetAddress.getAllByName(epdgHost)
            log("DNS 解析成功 (${all.size} 条): ${all.joinToString { it.hostAddress ?: "?" }}")
            // 198.18.0.0/15 fake-ip 处理：真实用户踩过本机代理 TUN 的 fake-ip DNS
            // 把 ePDG FQDN 解析进保留段导致 IKE/UDP 全部超时。
            // 有真实地址则优先真实地址（不硬失败）；仅剩 fake-ip 时保留并给出明确提示。
            val fake = IkeAddressPolicy.fakeIpAddresses(all.toList())
            if (fake.isNotEmpty()) {
                log("⚠️ DNS 结果包含 ${IkeAddressPolicy.FAKE_IP_RANGE} fake-ip 地址: ${fake.joinToString { it.hostAddress ?: "?" }}")
                log("   （常见于本机代理 TUN 的 fake-ip DNS 模式，IKE/UDP 无法经该隧道转发）")
                val real = all.filterNot { IkeAddressPolicy.isFakeIp19818(it) }
                if (real.isNotEmpty()) {
                    log("   已优先选用真实地址，fake-ip 仅作后备")
                } else {
                    log("   ⚠️ 本域名当前全部解析为 fake-ip，若建链超时请为 ePDG 域名关闭 fake-ip / 改用真实 DNS 后重试")
                }
            }
            val ordered = IkeAddressPolicy.preferRealAddresses(all.toList())
            // 优先选真实 IPv4，其次真实 IPv6，最后 fake-ip
            ordered.firstOrNull { it is Inet4Address } ?: ordered.firstOrNull() ?: all[0]
        } catch (e: Throwable) {
            val msg = "DNS 解析失败 ($epdgHost): ${e.javaClass.simpleName}: ${e.message}"
            log("❌ $msg")
            null
        }
    }

    private fun connectOnce(
        usimClient: UsimClient,
        remoteAddr: InetAddress,
        remoteHost: String?,
        initialIdentity: String,
        idrValue: String,
        eapOnlyNotify: Boolean,
        allowPrimePrefixUpgrade: Boolean,
        socks5Proxy: Socks5ProxyConfig,
        keepAlive: Boolean,
        log: (String) -> Unit
    ): AttemptOutcome {
        var identity = initialIdentity
        val transport: UdpTransport = try {
            if (socks5Proxy.enabled) {
                Socks5UdpTransport.connect(socks5Proxy)
            } else {
                DirectUdpTransport(probeRemote = remoteAddr)
            }
        } catch (e: Throwable) {
            val msg = e.message ?: "UDP 传输初始化失败: ${e.javaClass.simpleName}"
            log("❌ $msg")
            return AttemptOutcome(EpdgResult(false, failureReason = msg))
        }
        transport.setSoTimeout(7000)
        var keepSocketOpen = false
        try {
            val localAddr = transport.localAddress
            val localPort = transport.localPort
            if (transport.isProxied) {
                log("代理中继通道      : ${transport.routeSummary}")
            } else {
                log("本地出口地址      : ${transport.routeSummary}")
            }

            val spiI = ByteArray(8).also { IkeCrypto.random.nextBytes(it) }
            var spiR = ByteArray(8)
            val ni = ByteArray(32).also { IkeCrypto.random.nextBytes(it) }
            var currentDhGroup = IkeCrypto.DH_GROUP_14
            var cookie: ByteArray? = null

            // =================================================================
            // 2. IKE_SA_INIT (支持 COOKIE 重试与 INVALID_KE_PAYLOAD 自动切换 DH)
            // =================================================================
            var dhPair: IkeCrypto.DhKeyPair
            var realMessage1: ByteArray
            var realMessage2: ByteArray // RFC 7296 §2.15: ResponderSignedOctets 的起始字节（原始响应，不含 Non-ESP 标记）
            var initRespPayloads: List<Payload>
            var usePort4500 = true

            var initAttempt = 0
            while (true) {
                initAttempt++
                if (initAttempt > 4) {
                    return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT 重试次数超限"))
                }

                dhPair = IkeCrypto.generateDhKeyPair(currentDhGroup)
                val initPayloads = mutableListOf<Payload>()
                if (cookie != null) {
                    initPayloads.add(Payload(PL_NOTIFY, buildNotifyBody(0, ByteArray(0), N_COOKIE, cookie)))
                }
                initPayloads.add(Payload(PL_SA, buildIkeSaProposals()))
                initPayloads.add(Payload(PL_KE, buildKeBody(currentDhGroup, dhPair.publicKeyBytes)))
                initPayloads.add(Payload(PL_NONCE, ni))
                initPayloads.add(
                    Payload(
                        PL_NOTIFY,
                        buildNotifyBody(
                            0, ByteArray(0), N_NAT_DETECTION_SOURCE_IP,
                            computeNatHash(spiI, ByteArray(8), localAddr, localPort)
                        )
                    )
                )
                initPayloads.add(
                    Payload(
                        PL_NOTIFY,
                        buildNotifyBody(
                            0, ByteArray(0), N_NAT_DETECTION_DESTINATION_IP,
                            computeNatHash(spiI, ByteArray(8), remoteAddr, 500)
                        )
                    )
                )
                initPayloads.add(
                    Payload(PL_NOTIFY, buildNotifyBody(0, ByteArray(0), N_IKEV2_FRAGMENTATION_SUPPORTED, ByteArray(0)))
                )
                initPayloads.add(
                    Payload(
                        PL_NOTIFY,
                        buildNotifyBody(
                            0, ByteArray(0), N_SIGNATURE_HASH_ALGORITHMS,
                            byteArrayOf(0x00, 0x02, 0x00, 0x03, 0x00, 0x04) // SHA-256, SHA-384, SHA-512
                        )
                    )
                )

                realMessage1 = encodeUnencryptedIkeMessage(
                    spiI = spiI,
                    spiR = ByteArray(8),
                    exchangeType = EXCH_IKE_SA_INIT,
                    flags = FLAG_INITIATOR,
                    messageId = 0,
                    payloads = initPayloads
                )

                val targetLabel = remoteHost ?: remoteAddr.hostAddress
                log("\n>>> [Step 1] 发送 IKE_SA_INIT -> $targetLabel:500 (DH=$currentDhGroup, ${realMessage1.size}B)")
                val initTimeoutReason = when {
                    remoteHost != null ->
                        "IKE_SA_INIT 经 SOCKS5 代理（域名直传）超时无响应（请确认代理支持 UDP 域名转发 ATYP=0x03，或关闭「向代理传递域名」改用 IP 模式）"
                    transport.isProxied ->
                        "IKE_SA_INIT 经 SOCKS5 代理超时无响应（请确认代理与上游节点已开启 UDP 转发并放行 UDP 500/4500）"
                    else ->
                        "IKE_SA_INIT 超时无响应（请检查运营商是否屏蔽当前IP/网络是否放行UDP 500）"
                }
                val respRaw = sendAndReceive(
                    transport = transport,
                    remoteAddr = remoteAddr,
                    remoteHost = remoteHost,
                    port = 500,
                    addNonEspMarker = false,
                    ikePacket = realMessage1,
                    log = log,
                    acceptResponse = { IkeMessageGuard.isAssociatedResponse(it, spiI, null, EXCH_IKE_SA_INIT, 0) }
                ) ?: return AttemptOutcome(EpdgResult(false, failureReason = initTimeoutReason))

                if (respRaw.size < 28) {
                    return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT 响应长度异常: ${respRaw.size}"))
                }

                // 关联性门卫：按 IKE Length 截断，并校验版本/响应标志/Exchange/MessageID/SPIi。
                // 只有真正对应当前 SA_INIT 请求的响应才允许进入密钥派生。
                val resp = IkeMessageGuard.trimToIkeLength(respRaw)
                    ?: return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT 响应长度字段非法: ${respRaw.size}B"))
                if (!IkeMessageGuard.isAssociatedResponse(resp, spiI, null, EXCH_IKE_SA_INIT, 0)) {
                    log("⚠️ 丢弃关联性校验失败的 IKE_SA_INIT 响应（版本/标志/MessageID/SPI 不匹配），重新发起...")
                    continue
                }
                realMessage2 = resp

                spiR = resp.copyOfRange(8, 16)
                val firstPl = resp[16].toInt() and 0xFF
                initRespPayloads = parsePayloads(firstPl, resp, 28, resp.size)
                log("<<< 收到 IKE_SA_INIT 响应 (${resp.size}B), SPIr=${HexUtils.bytesToHex(spiR)}, 载荷=${initRespPayloads.map { payloadName(it.type) }}")

                val notifies = initRespPayloads.filter { it.type == PL_NOTIFY }.map { parseNotify(it.body) }
                for (n in notifies) {
                    log("    Notify: ${notifyName(n.type)} (${n.type}), data=${HexUtils.bytesToHex(n.data)}")
                }

                val cookieNotify = notifies.firstOrNull { it.type == N_COOKIE }
                if (cookieNotify != null) {
                    log("↻ 服务端要求 COOKIE，自动携带 COOKIE 重发 IKE_SA_INIT...")
                    cookie = cookieNotify.data
                    continue
                }

                val invalidKe = notifies.firstOrNull { it.type == N_INVALID_KE_PAYLOAD && it.data.size >= 2 }
                if (invalidKe != null) {
                    val reqGroup = ((invalidKe.data[0].toInt() and 0xFF) shl 8) or (invalidKe.data[1].toInt() and 0xFF)
                    log("↻ 服务端要求切换 DH Group -> $reqGroup，自动重试 IKE_SA_INIT...")
                    currentDhGroup = reqGroup
                    continue
                }

                val fatalNotify = notifies.firstOrNull { it.type in 1..16383 }
                if (fatalNotify != null && initRespPayloads.none { it.type == PL_SA }) {
                    val reason = "IKE_SA_INIT 被拒绝: ${notifyName(fatalNotify.type)} (${fatalNotify.type})"
                    log("❌ $reason")
                    return AttemptOutcome(EpdgResult(false, failureReason = reason))
                }

                // 判断是否检测到 NAT（如果本地是公网且两个 NAT hash 均匹配，可留 500；否则统一浮动到 4500）
                val expectedSrcHash = computeNatHash(spiI, spiR, localAddr, localPort)
                val expectedDstHash = computeNatHash(spiI, spiR, remoteAddr, 500)
                val srcMatches = notifies.any { it.type == N_NAT_DETECTION_SOURCE_IP && it.data.contentEquals(expectedSrcHash) }
                val dstMatches = notifies.any { it.type == N_NAT_DETECTION_DESTINATION_IP && it.data.contentEquals(expectedDstHash) }
                val hasNatNotify = notifies.any { it.type == N_NAT_DETECTION_SOURCE_IP || it.type == N_NAT_DETECTION_DESTINATION_IP }
                usePort4500 = hasNatNotify && !(srcMatches && dstMatches)
                log("    NAT 检测结果: srcMatch=$srcMatches, dstMatch=$dstMatches -> 后续使用 UDP ${if (usePort4500) 4500 else 500}")
                break
            }

            // 解析 SAr1, KEr, Nr 并派生密钥
            val sar1 = initRespPayloads.firstOrNull { it.type == PL_SA }
                ?: return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT 响应缺少 SA 载荷"))
            val ker = initRespPayloads.firstOrNull { it.type == PL_KE }
                ?: return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT 响应缺少 KE 载荷"))
            val nr = initRespPayloads.firstOrNull { it.type == PL_NONCE }?.body
                ?: return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT 响应缺少 Nonce 载荷"))

            val suite = parseChosenIkeProposal(sar1.body)
            log("✅ 协商 IKE 算法套件: $suite")

            if (ker.body.size <= 4) {
                return AttemptOutcome(EpdgResult(false, failureReason = "IKE_SA_INIT 响应 KE 载荷过短: ${ker.body.size}B"))
            }
            val peerKePub = ker.body.copyOfRange(4, ker.body.size)
            val sharedSecret = dhPair.computeSharedSecret(peerKePub)
            val ikeKeys = IkeCrypto.deriveIkeSaKeys(suite, ni, nr, sharedSecret, spiI, spiR)
            log("✅ IKE SA 密钥派生完成 (SK_ei=${ikeKeys.skEi.size}B, SK_ai=${ikeKeys.skAi.size}B)")

            // =================================================================
            // 3. IKE_AUTH #1 (发起 EAP-AKA，附带 IDi/IDr/CP/SAi2/TSi/TSr)
            // =================================================================
            val targetPort = if (usePort4500) 4500 else 500
            val childSpiI = ByteArray(4).also { IkeCrypto.random.nextBytes(it) }
            val idiBody = buildIdBody(3, identity.toByteArray(Charsets.US_ASCII)) // ID_RFC822_ADDR
            val idrBody = buildIdBody(2, idrValue.toByteArray(Charsets.US_ASCII)) // ID_FQDN

            val auth1Inner = mutableListOf(
                Payload(PL_IDI, idiBody),
                Payload(PL_IDR, idrBody),
                Payload(PL_CP, buildCpRequestBody()),
                Payload(PL_SA, buildChildSaProposals(childSpiI)),
                Payload(PL_TSI, buildAllTrafficSelectors()),
                Payload(PL_TSR, buildAllTrafficSelectors()),
                Payload(PL_NOTIFY, buildNotifyBody(0, ByteArray(0), N_INITIAL_CONTACT, ByteArray(0))),
                Payload(PL_NOTIFY, buildNotifyBody(0, ByteArray(0), N_MOBIKE_SUPPORTED, ByteArray(0)))
            )
            if (eapOnlyNotify) {
                auth1Inner.add(Payload(PL_NOTIFY, buildNotifyBody(0, ByteArray(0), N_EAP_ONLY_AUTHENTICATION, ByteArray(0))))
            }

            var msgId = 1
            log("\n>>> [Step 2] 发送 IKE_AUTH #$msgId (启动 EAP 认证 + 请求 IMS IP / P-CSCF) -> :$targetPort")
            var respPayloads = sendEncryptedAndReceive(
                transport, remoteAddr, remoteHost, targetPort, usePort4500,
                ikeKeys, spiI, spiR, EXCH_IKE_AUTH, msgId, auth1Inner, log
            ) ?: return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "IKE_AUTH #1 超时无响应"))

            // =================================================================
            // 4. EAP-AKA / EAP-AKA' 交互循环 -> 最终 AUTH -> 解析 CP(CFG_REPLY)
            // =================================================================
            var msk: ByteArray? = null
            var sentFinalAuth = false
            var responderAuthVerified = false
            // RFC 7296 §2.15: IDr' 取自首个 IKE_AUTH 响应（报文 4）中的 IDr 载荷（去通用头）
            var idrPrimeBody: ByteArray? = null
            var loopCount = 0

            while (loopCount < 8) {
                loopCount++
                log("<<< 收到 IKE_AUTH #$msgId 响应载荷: ${respPayloads.map { payloadName(it.type) }}")

                // 首个 IKE_AUTH 响应（报文 4）：捕获响应方 IDr'，供末轮 ResponderSignedOctets 使用
                if (msgId == 1 && idrPrimeBody == null) {
                    respPayloads.firstOrNull { it.type == PL_IDR }?.let { idrPl ->
                        idrPrimeBody = idrPl.body
                    }
                    if (eapOnlyNotify) {
                        val earlyAuth = respPayloads.firstOrNull { it.type == PL_AUTH }
                        if (earlyAuth != null) {
                            // RFC 5998 §3: 响应方若不接受 EAP-only 会在报文 4 附带签名 AUTH；
                            // 本端无 PKI 信任锚无法验签，不在此处失败，改以末轮 MSK AUTH 绑定为准。
                            log("    ⚠️ 已请求 EAP_ONLY(16417) 但服务端首轮仍返回 AUTH(method=${IkeAuthCrypto.authMethod(earlyAuth.body)})，本端无法验签，以末轮 MSK AUTH 绑定校验为准")
                        }
                    }
                }

                // 打印服务端 IDr 和 X.509 证书（方便确认连对了运营商 ePDG）
                respPayloads.firstOrNull { it.type == PL_IDR }?.let { idrPl ->
                    val idStr = decodeIdBody(idrPl.body)
                    log("    服务端 IDr : $idStr")
                }
                respPayloads.filter { it.type == PL_CERT }.forEachIndexed { idx, certPl ->
                    log("    服务端证书#$idx: ${summarizeCertPayload(certPl.body)}")
                }

                // 检查 Notify
                val notifies = respPayloads.filter { it.type == PL_NOTIFY }.map { parseNotify(it.body) }
                for (n in notifies) {
                    log("    Notify: ${notifyName(n.type)} (${n.type}), data=${HexUtils.bytesToHex(n.data)}")
                }

                // ===== 末轮 AUTH 绑定校验（RFC 7296 §2.15/§2.16 + RFC 5998 §3）=====
                // 我方已发出 MSK AUTH 后，服务端末轮响应必须携带 AUTH 且通过 MSK 绑定校验；
                // 未通过前任何 CP/SA 都不得视为建链成功（此时对端尚未被认证）。
                // 注：本版无 X.509 信任锚，属明确边界——服务端身份仅由 EAP-MSK AUTH 绑定证明，
                // 不做证书链验证（RFC 5998 §3 的签名 AUTH 路径不在本版支持范围内）。
                if (sentFinalAuth && !responderAuthVerified) {
                    val authPl = respPayloads.firstOrNull { it.type == PL_AUTH }
                    val validMsk = msk
                    val verifyResult: IkeAuthCrypto.AuthVerifyResult = when {
                        authPl == null -> {
                            // 缺 AUTH 时优先按致命 Notify 解读，避免把真实拒绝误报为“缺 AUTH”
                            val fatal = notifies.firstOrNull { it.type in 1..16383 }
                            if (fatal != null) {
                                IkeAuthCrypto.AuthVerifyResult(
                                    false,
                                    "服务端在末轮返回错误: ${notifyName(fatal.type)} (${fatal.type})"
                                )
                            } else {
                                IkeAuthCrypto.AuthVerifyResult(
                                    false,
                                    "服务端末轮响应缺少 AUTH 载荷（RFC 7296 §2.16 要求 EAP 成功后双向 AUTH）"
                                )
                            }
                        }
                        validMsk == null -> IkeAuthCrypto.AuthVerifyResult(false, "末轮 AUTH 校验时 MSK 缺失")
                        idrPrimeBody == null -> IkeAuthCrypto.AuthVerifyResult(
                            false,
                            "首个 IKE_AUTH 响应缺少 IDr，无法计算 ResponderSignedOctets"
                        )
                        else -> IkeAuthCrypto.verifyResponderSharedKeyAuth(
                            authBody = authPl.body,
                            prfId = suite.prfId,
                            msk = validMsk,
                            realMessage2 = realMessage2,
                            ni = ni,
                            idrBody = idrPrimeBody!!,
                            skPr = ikeKeys.skPr
                        )
                    }
                    if (!verifyResult.verified) {
                        val reason = "服务端 AUTH 绑定校验失败: ${verifyResult.failureReason}"
                        log("❌ $reason")
                        return AttemptOutcome(
                            EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = reason)
                        )
                    }
                    responderAuthVerified = true
                    log("    ✅ 服务端末轮 AUTH (Shared Key MIC=2) 与 MSK 绑定校验通过（恒时比较）")
                }

                // 检查致命错误 Notify（在成功判定之前，认证后收到错误 Notify 不得误报成功）
                val errNotify = notifies.firstOrNull { it.type in 1..16383 }
                if (errNotify != null && respPayloads.none { it.type == PL_EAP }) {
                    val reason = "ePDG 拒绝 IKE_AUTH: ${notifyName(errNotify.type)} (${errNotify.type})"
                    log("❌ $reason")
                    return AttemptOutcome(
                        result = EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = reason),
                        rejectedAtAuth1 = (msgId == 1 && errNotify.type == N_AUTHENTICATION_FAILED)
                    )
                }

                // 只有响应方 AUTH 验证通过、且 CP(IMS 配置) 与 SAr2(Child SA) 齐备才判定建链成功。
                // 本项目目的就是获取 IMS 内网 IP/P-CSCF 并建 ESP 隧道，VOXI 实测末轮为
                // [AUTH,CP,SA,TSi,TSr]，缺一即失败（不再把缺 Child SA/CP 的响应显示成成功）。
                val cpPl = respPayloads.firstOrNull { it.type == PL_CP }
                val sar2Pl = respPayloads.firstOrNull { it.type == PL_SA }
                if (!responderAuthVerified && (cpPl != null || sar2Pl != null)) {
                    log("    ⚠️ 认证未完成（AUTH 绑定未通过），忽略本轮 CP/SA 载荷，继续等待 EAP/末轮 AUTH")
                }
                if (responderAuthVerified && (cpPl == null || sar2Pl == null)) {
                    val missing = buildList {
                        if (cpPl == null) add("CP")
                        if (sar2Pl == null) add("SA")
                    }.joinToString("+")
                    val reason = "末轮响应缺少 $missing 载荷，未完成 IMS 配置/Child SA 协商: ${respPayloads.map { payloadName(it.type) }}"
                    log("❌ $reason")
                    return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = reason))
                }
                if (responderAuthVerified && cpPl != null && sar2Pl != null) {
                    log("\n🎉🎉🎉 IKE_AUTH 全部完成！ePDG 隧道建立成功！")
                    val baseResult = parseFinalSuccess(
                        cpBody = cpPl?.body,
                        sar2Body = sar2Pl?.body,
                        ikeKeys = ikeKeys,
                        ni = ni,
                        nr = nr,
                        childSpiI = childSpiI,
                        log = log
                    )
                    if (keepAlive && baseResult.liveTunnel == null && sar2Pl != null) {
                        val (childSuite, childSpiRBytes) = parseChosenChildProposal(sar2Pl.body)
                        val childKeys = IkeCrypto.deriveChildSaKeys(
                            ikeKeys = ikeKeys,
                            childSuite = childSuite,
                            ni = ni,
                            nr = nr,
                            spiI = childSpiI,
                            spiR = childSpiRBytes
                        )
                        keepSocketOpen = true
                        return AttemptOutcome(
                            baseResult.copy(
                                negotiatedChildSuite = childSuite.toString(),
                                liveTunnel = LiveEpdgTunnel(
                                    transport = transport,
                                    remoteAddr = remoteAddr,
                                    remotePort = targetPort,
                                    useNonEspMarkerForIke = usePort4500,
                                    spiI = spiI,
                                    spiR = spiR,
                                    ikeKeys = ikeKeys,
                                    childKeys = childKeys,
                                    nextIkeMsgId = msgId + 1,
                                    internalIpv4 = baseResult.internalIpv4,
                                    internalIpv6 = baseResult.internalIpv6,
                                    pcscfIpv4 = baseResult.pcscfIpv4,
                                    pcscfIpv6 = baseResult.pcscfIpv6,
                                    remoteHost = remoteHost
                                )
                            )
                        )
                    }
                    // 单次连通性测试模式：礼貌发送 INFORMATIONAL DELETE 释放测试隧道
                    try {
                        msgId++
                        val delBody = byteArrayOf(1, 0, 0, 0) // Protocol=IKE(1), SPI size=0, Num SPIs=0
                        log("\n>>> [清理] 发送 INFORMATIONAL DELETE 释放测试隧道...")
                        sendEncryptedAndReceive(
                            transport, remoteAddr, remoteHost, targetPort, usePort4500,
                            ikeKeys, spiI, spiR, EXCH_INFORMATIONAL, msgId,
                            listOf(Payload(PL_DELETE, delBody)), log
                        )
                    } catch (_: Throwable) {
                    }
                    return AttemptOutcome(baseResult)
                }

                // 处理 EAP 载荷
                val eapPl = respPayloads.firstOrNull { it.type == PL_EAP }
                    ?: return AttemptOutcome(
                        EpdgResult(
                            false,
                            negotiatedIkeSuite = suite.toString(),
                            failureReason = "IKE_AUTH 响应无可处理的 EAP/完成载荷: ${respPayloads.map { payloadName(it.type) }}"
                        )
                    )

                val eap = EapAkaCrypto.parseEap(eapPl.body)
                log("    EAP 报文: code=${eap.code} (1=Req,3=Succ,4=Fail), id=${eap.identifier}, type=${eap.type} (23=AKA,50=AKA'), subtype=${eap.subtype}")

                // RFC 5998 §3/§4: EAP-only 需要互鉴权 + 密钥生成方法；本端仅实现 EAP-AKA(23)/EAP-AKA'(50)，
                // 其他 EAP 方法（TLS/SIM/PEAP 等）无法提供本端可校验的 MSK AUTH 绑定，必须立即中止。
                if (eap.code == EapAkaCrypto.EAP_CODE_REQUEST &&
                    eap.type != EapAkaCrypto.EAP_TYPE_IDENTITY &&
                    eap.type !in IkeAuthCrypto.SUPPORTED_EAP_TYPES
                ) {
                    val reason = "ePDG 提议的 EAP 方法 type=${eap.type} 非 EAP-AKA(23)/EAP-AKA'(50)，按 RFC 5998 无法建立 MSK AUTH 绑定，中止"
                    log("❌ $reason")
                    return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = reason))
                }

                // 已发出最终 AUTH 后不应再收到 EAP 载荷（EAP 会话已以 EAP-Success 结束）
                if (sentFinalAuth && eap.code == EapAkaCrypto.EAP_CODE_REQUEST) {
                    val reason = "已发送最终 AUTH 后仍收到 EAP-Request（协议状态异常）"
                    log("❌ $reason")
                    return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = reason))
                }

                when (eap.code) {
                    EapAkaCrypto.EAP_CODE_FAILURE -> {
                        val reason = "运营商返回 EAP-Failure (鉴权未通过或该卡未开通 VoWiFi 业务)"
                        log("❌ $reason")
                        return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = reason))
                    }

                    EapAkaCrypto.EAP_CODE_SUCCESS -> {
                        val validMsk = msk
                            ?: return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "收到 EAP-Success 但尚未生成 MSK"))
                        log("✅ 收到 EAP-Success！正在用 MSK 计算最终 IKE AUTH 载荷...")

                        // RFC 7296 §2.15/§2.16 + RFC 5998 §3:
                        // AUTH(method=2) = prf(prf(MSK, "Key Pad for IKEv2"),
                        //                     RealMessage1 | Nr | prf(SK_pi, IDi'))
                        val authBody = IkeAuthCrypto.buildSharedKeyAuthBody(
                            prfId = suite.prfId,
                            msk = validMsk,
                            signedOctets = IkeAuthCrypto.initiatorSignedOctets(
                                realMessage1 = realMessage1,
                                nr = nr,
                                idiBody = idiBody,
                                prfId = suite.prfId,
                                skPi = ikeKeys.skPi
                            )
                        )

                        sentFinalAuth = true
                        msgId++
                        log("\n>>> [Step 4] 发送最终 IKE_AUTH #$msgId (携带 MSK AUTH)...")
                        respPayloads = sendEncryptedAndReceive(
                            transport, remoteAddr, remoteHost, targetPort, usePort4500,
                            ikeKeys, spiI, spiR, EXCH_IKE_AUTH, msgId,
                            listOf(Payload(PL_AUTH, authBody)), log
                        ) ?: return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "最终 IKE_AUTH 超时无响应"))
                    }

                    EapAkaCrypto.EAP_CODE_REQUEST -> {
                        val eapResponse: ByteArray = when {
                            eap.type == EapAkaCrypto.EAP_TYPE_IDENTITY -> {
                                log("    -> 回复 EAP-Response/Identity (${maskNaiForLog(identity)})")
                                EapAkaCrypto.buildEapIdentityResponse(eap.identifier, identity)
                            }
                            (eap.type == EapAkaCrypto.EAP_TYPE_AKA || eap.type == EapAkaCrypto.EAP_TYPE_AKA_PRIME) &&
                                eap.subtype == EapAkaCrypto.SUBTYPE_AKA_IDENTITY -> {
                                if (eap.type == EapAkaCrypto.EAP_TYPE_AKA_PRIME && allowPrimePrefixUpgrade && identity.startsWith("0")) {
                                    identity = "6" + identity.substring(1)
                                }
                                log("    -> 回复 AKA-Identity (${maskNaiForLog(identity)})")
                                EapAkaCrypto.buildAkaIdentityResponse(eap.identifier, eap.type, identity)
                            }
                            (eap.type == EapAkaCrypto.EAP_TYPE_AKA || eap.type == EapAkaCrypto.EAP_TYPE_AKA_PRIME) &&
                                eap.subtype == EapAkaCrypto.SUBTYPE_AKA_CHALLENGE -> {
                                val rand = EapAkaCrypto.extractRand(eap)
                                val autn = EapAkaCrypto.extractAutn(eap)
                                if (rand == null || autn == null) {
                                    return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "AKA-Challenge 缺少 AT_RAND 或 AT_AUTN"))
                                }
                                // 隐私要求：RAND/AUTN/AUTS/密钥一律不落日志，只记录尺寸
                                log("    收到真实 ${if (eap.type == 50) "EAP-AKA'" else "EAP-AKA"} 挑战 (RAND ${rand.size}B / AUTN ${autn.size}B，内容不入日志)")
                                log("    -> 调用 OMAPI USIM 执行硬件 AUTHENTICATE...")

                                when (val akaRes = usimClient.authenticateAka(rand, autn, log)) {
                                    is AkaAuthResult.SyncFailure -> {
                                        log("    -> 发送 AKA-Synchronization-Failure (携带 14B AUTS) 同步 SQN...")
                                        EapAkaCrypto.buildAkaSyncFailureResponse(eap.identifier, eap.type, akaRes.auts)
                                    }
                                    is AkaAuthResult.Error -> {
                                        val reason = "OMAPI USIM 鉴权失败: ${akaRes.message}"
                                        log("❌ $reason")
                                        return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = reason))
                                    }
                                    is AkaAuthResult.Success -> {
                                        val keys = if (eap.type == EapAkaCrypto.EAP_TYPE_AKA_PRIME) {
                                            val netName = EapAkaCrypto.extractKdfInput(eap)
                                                ?: "WLAN".toByteArray(Charsets.US_ASCII)
                                            log("      EAP-AKA' KDF_INPUT = ${String(netName, Charsets.US_ASCII)}")
                                            EapAkaCrypto.deriveEapAkaPrimeKeys(identity, akaRes.ck, akaRes.ik, autn, netName)
                                        } else {
                                            EapAkaCrypto.deriveEapAkaKeys(identity, akaRes.ck, akaRes.ik)
                                        }

                                        // RFC 4187 §10.15: AKA-Challenge 的 AT_MAC 必须存在且匹配（恒时校验）。
                                        // 失败即视为服务端未持有与该身份对应的 AKA 密钥或存在中间人，直接中止。
                                        if (!EapAkaCrypto.hasValidAtMac(eap)) {
                                            val reason = "AKA-Challenge 缺少合法的 AT_MAC (RFC 4187 §10.15 强制存在)"
                                            log("❌ $reason")
                                            return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = reason))
                                        }
                                        if (!EapAkaCrypto.verifyAtMac(eap, keys)) {
                                            val reason = "AKA-Challenge AT_MAC 校验失败（恒时比较不匹配；可能是身份/NAI 与服务端密钥派生预期不一致或存在中间人）"
                                            log("❌ $reason")
                                            return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = reason))
                                        }
                                        log("      服务端 AT_MAC 校验: ✅ 通过 (恒时比较)")
                                        msk = keys.msk

                                        EapAkaCrypto.buildAkaChallengeResponse(
                                            identifier = eap.identifier,
                                            eapType = eap.type,
                                            res = akaRes.res,
                                            keys = keys
                                        )
                                    }
                                }
                            }
                            (eap.type == EapAkaCrypto.EAP_TYPE_AKA || eap.type == EapAkaCrypto.EAP_TYPE_AKA_PRIME) &&
                                eap.subtype == EapAkaCrypto.SUBTYPE_AKA_NOTIFICATION -> {
                                val code = EapAkaCrypto.extractNotificationCode(eap)
                                log("    ⚠️ 收到 AKA-Notification, code=$code (0x${String.format("%04X", code ?: 0)})")
                                EapAkaCrypto.buildAkaNotificationResponse(eap.identifier, eap.type)
                            }
                            else -> {
                                val reason = "不支持的 EAP 请求: type=${eap.type}, subtype=${eap.subtype}"
                                log("❌ $reason")
                                return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = reason))
                            }
                        }

                        msgId++
                        log("\n>>> [Step 3] 发送 IKE_AUTH #$msgId (携带 EAP-Response, ${eapResponse.size}B)...")
                        respPayloads = sendEncryptedAndReceive(
                            transport, remoteAddr, remoteHost, targetPort, usePort4500,
                            ikeKeys, spiI, spiR, EXCH_IKE_AUTH, msgId,
                            listOf(Payload(PL_EAP, eapResponse)), log
                        ) ?: return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "IKE_AUTH #$msgId 超时无响应"))
                    }

                    else -> {
                        return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "未知 EAP Code: ${eap.code}"))
                    }
                }
            }

            return AttemptOutcome(EpdgResult(false, negotiatedIkeSuite = suite.toString(), failureReason = "EAP 交互轮次超限"))
        } catch (e: Throwable) {
            val msg = "IKEv2 过程异常: ${e.javaClass.simpleName}: ${e.message}"
            log("❌ $msg")
            return AttemptOutcome(EpdgResult(false, failureReason = msg))
        } finally {
            if (!keepSocketOpen) {
                try { transport.close() } catch (_: Throwable) {}
            }
        }
    }

    /**
     * 发送加密 IKE 报文并接收响应（自动支持 RFC 7383 SKF 分片重组）。
     *
     * 加密阶段仅接受“正确关联且加密/完整性校验通过”的响应：
     *  - IKE Length 字段与实际字节一致、版本 2.0、R=1/I=0、Exchange 与 MessageID 匹配、
     *    SPIi/SPIr 精确匹配本 IKE SA；
     *  - SK/SKF 载荷长度字段与报文一致，解密/ICV 失败的报文按无效丢弃并继续等待
     *    （不中断建链、不输出密钥相关数据）；
     *  - SKF 分片编号/总数需合法且一致，重复分片不覆盖既有值；
     *  - 非法长度字段/截断报文直接丢弃；
     *  - 任何明文载荷（含纯 Notify 错误响应）一律丢弃：IKE SA 已建立，该阶段错误必须
     *    在 SK 内加密携带（RFC 7296 §2.21.2），明文报文绝不进入协议状态机。
     */
    private fun sendEncryptedAndReceive(
        transport: UdpTransport,
        remoteAddr: InetAddress,
        remoteHost: String?,
        port: Int,
        addNonEspMarker: Boolean,
        keys: IkeCrypto.IkeSaKeys,
        spiI: ByteArray,
        spiR: ByteArray,
        exchangeType: Int,
        messageId: Int,
        innerPayloads: List<Payload>,
        log: (String) -> Unit
    ): List<Payload>? {
        val (firstInnerType, innerBytes) = encodePayloadChain(innerPayloads)
        val packet = IkeCrypto.buildEncryptedIkeMessage(
            keys = keys,
            spiI = spiI,
            spiR = spiR,
            exchangeType = exchangeType,
            flags = FLAG_INITIATOR,
            messageId = messageId,
            firstInnerPayloadType = firstInnerType,
            innerPlaintext = innerBytes
        )

        val wireBytes = wrapUdpWire(packet, addNonEspMarker)
        val fragMap = mutableMapOf<Int, ByteArray>()
        var totalFrags = -1
        var firstInnerFromFrag1 = PL_NONE
        var loggedCryptoDrop = false
        var loggedPlaintextDrop = false

        try {
            for (retry in 1..2) {
                if (remoteHost != null) {
                    transport.sendToHost(wireBytes, wireBytes.size, remoteHost, port)
                } else {
                    transport.send(wireBytes, wireBytes.size, remoteAddr, port)
                }
                val deadlineNs = System.nanoTime() + 7_000_000_000L
                while (true) {
                    val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                    if (remainingMs <= 0) break
                    transport.setSoTimeout(remainingMs)
                    val buf = ByteArray(8192)
                    val recv = try {
                        transport.receive(buf)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    val unwrapped = unwrapUdpWire(buf.copyOfRange(0, recv.length), addNonEspMarker)

                    // ① 长度与关联性门卫（失败报文直接丢弃，继续等待真实响应）
                    val raw = IkeMessageGuard.trimToIkeLength(unwrapped) ?: continue
                    if (!IkeMessageGuard.isAssociatedResponse(
                            raw, spiI, spiR, exchangeType, messageId
                        )
                    ) {
                        continue
                    }

                    val nextPl = raw[16].toInt() and 0xFF
                    if (nextPl == PL_SK) {
                        if (raw.size < 32 || !IkeMessageGuard.skPayloadLengthMatches(raw)) continue
                        val innerFirst = raw[28].toInt() and 0xFF
                        val plain = try {
                            IkeCrypto.decryptSkOrSkfPayload(keys, raw, 32)
                        } catch (e: Throwable) {
                            if (!loggedCryptoDrop) {
                                loggedCryptoDrop = true
                                log("    ⚠️ 丢弃加密/完整性校验失败的 IKE 响应 (msgId=$messageId, ${e.javaClass.simpleName})，继续等待")
                            }
                            continue
                        }
                        return parsePayloads(innerFirst, plain, 0, plain.size)
                    } else if (nextPl == PL_SKF) {
                        // RFC 7383 IKEv2 分片重组
                        if (raw.size < 36) continue
                        if (!IkeMessageGuard.skPayloadLengthMatches(raw)) continue
                        val fragHeader = IkeMessageGuard.parseSkfFragmentHeader(raw) ?: continue
                        val (fragNum, total) = fragHeader
                        if (totalFrags >= 0 && total != totalFrags) continue // 分片总数前后不一致
                        val innerFirst = raw[28].toInt() and 0xFF
                        val plainFrag = try {
                            IkeCrypto.decryptSkOrSkfPayload(keys, raw, 36)
                        } catch (e: Throwable) {
                            if (!loggedCryptoDrop) {
                                loggedCryptoDrop = true
                                log("    ⚠️ 丢弃加密/完整性校验失败的 IKE 分片 (msgId=$messageId, frag=$fragNum, ${e.javaClass.simpleName})，继续等待")
                            }
                            continue
                        }
                        if (fragMap[fragNum] == null) { // 重复/重放分片不覆盖首个有效值
                            fragMap[fragNum] = plainFrag
                        }
                        totalFrags = total
                        if (fragNum == 1) firstInnerFromFrag1 = innerFirst

                        if (totalFrags > 0 && (1..totalFrags).all { fragMap[it] != null }) {
                            val combined = ByteArrayOutputStream()
                            for (i in 1..totalFrags) {
                                combined.write(fragMap[i])
                            }
                            val fullPlain = combined.toByteArray()
                            log("    ✅ IKEv2 分片重组完成 (共 $totalFrags 片, ${fullPlain.size}B)")
                            return parsePayloads(firstInnerFromFrag1, fullPlain, 0, fullPlain.size)
                        }
                    } else {
                        // 加密阶段一律忽略明文载荷（含纯 Notify 错误响应）：
                        // IKE SA 已建立（密钥已派生），按 RFC 7296 §2.21.2 该阶段错误必须在 SK 内携带；
                        // 未认证明文报文一律丢弃并继续等待真实 SK/SKF 响应，绝不进入协议状态机
                        // （否则伪造错误 Notify 可触发 NAI 回退/终止建链）。VOXI 实测 IKE_AUTH 响应均为 SK/SKF。
                        if (!loggedPlaintextDrop) {
                            loggedPlaintextDrop = true
                            log("    ⚠️ 丢弃加密阶段收到的明文 IKE 报文 (nextPayload=$nextPl, msgId=$messageId)，等待 SK/SKF")
                        }
                        continue
                    }
                }
                if (retry == 1) log("    ↻ 等待响应超时，重发报文 (msgId=$messageId)...")
            }
            return null
        } finally {
            runCatching { transport.setSoTimeout(7000) }
        }
    }

    private fun sendAndReceive(
        transport: UdpTransport,
        remoteAddr: InetAddress,
        remoteHost: String?,
        port: Int,
        addNonEspMarker: Boolean,
        ikePacket: ByteArray,
        log: (String) -> Unit,
        acceptResponse: (ByteArray) -> Boolean = { true }
    ): ByteArray? {
        val wire = wrapUdpWire(ikePacket, addNonEspMarker)
        try {
            for (retry in 1..2) {
                if (remoteHost != null) {
                    transport.sendToHost(wire, wire.size, remoteHost, port)
                } else {
                    transport.send(wire, wire.size, remoteAddr, port)
                }
                val deadlineNs = System.nanoTime() + 7_000_000_000L
                while (true) {
                    val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                    if (remainingMs <= 0) break
                    transport.setSoTimeout(remainingMs)
                    val buf = ByteArray(8192)
                    val recv = try {
                        transport.receive(buf)
                    } catch (_: SocketTimeoutException) {
                        break
                    }
                    val unwrapped = unwrapUdpWire(buf.copyOfRange(0, recv.length), addNonEspMarker)
                    // IKE Length 字段非法或非关联报文直接丢弃，继续等待，不消耗重试次数
                    val trimmed = IkeMessageGuard.trimToIkeLength(unwrapped) ?: continue
                    if (!acceptResponse(trimmed)) continue
                    return trimmed
                }
                if (retry == 1) log("    ↻ UDP :$port 超时，重试一次...")
            }
            return null
        } finally {
            runCatching { transport.setSoTimeout(7000) }
        }
    }

    private fun wrapUdpWire(ikePacket: ByteArray, addNonEspMarker: Boolean): ByteArray {
        if (!addNonEspMarker) return ikePacket
        val out = ByteArray(4 + ikePacket.size)
        System.arraycopy(ikePacket, 0, out, 4, ikePacket.size)
        return out
    }

    private fun unwrapUdpWire(raw: ByteArray, stripNonEspMarker: Boolean): ByteArray {
        if (!stripNonEspMarker) return raw
        if (raw.size >= 4 && raw[0].toInt() == 0 && raw[1].toInt() == 0 && raw[2].toInt() == 0 && raw[3].toInt() == 0) {
            return raw.copyOfRange(4, raw.size)
        }
        return raw
    }

    private fun computeNatHash(spiI: ByteArray, spiR: ByteArray, addr: InetAddress, port: Int): ByteArray {
        val portBytes = byteArrayOf(((port ushr 8) and 0xFF).toByte(), (port and 0xFF).toByte())
        return IkeCrypto.sha1(spiI, spiR, addr.address, portBytes)
    }

    private fun encodeUnencryptedIkeMessage(
        spiI: ByteArray,
        spiR: ByteArray,
        exchangeType: Int,
        flags: Int,
        messageId: Int,
        payloads: List<Payload>
    ): ByteArray {
        val (firstType, body) = encodePayloadChain(payloads)
        val totalLen = 28 + body.size
        val packet = ByteArray(totalLen)
        IkeCrypto.writeIkeHeader(packet, spiI, spiR, firstType, exchangeType, flags, messageId, totalLen)
        System.arraycopy(body, 0, packet, 28, body.size)
        return packet
    }

    private fun encodePayloadChain(payloads: List<Payload>): Pair<Int, ByteArray> {
        if (payloads.isEmpty()) return PL_NONE to ByteArray(0)
        val out = ByteArrayOutputStream()
        for (i in payloads.indices) {
            val pl = payloads[i]
            val nextType = if (i + 1 < payloads.size) payloads[i + 1].type else PL_NONE
            val totalLen = 4 + pl.body.size
            out.write(nextType)
            out.write(0)
            out.write((totalLen ushr 8) and 0xFF)
            out.write(totalLen and 0xFF)
            out.write(pl.body)
        }
        return payloads[0].type to out.toByteArray()
    }

    private fun parsePayloads(firstType: Int, data: ByteArray, startOffset: Int, endOffset: Int): List<Payload> {
        val list = mutableListOf<Payload>()
        var curType = firstType
        var pos = startOffset
        while (curType != PL_NONE && pos + 4 <= endOffset) {
            val nextType = data[pos].toInt() and 0xFF
            val len = readUInt16(data, pos + 2)
            if (len < 4 || pos + len > endOffset) break
            list.add(Payload(curType, data.copyOfRange(pos + 4, pos + len)))
            pos += len
            curType = nextType
        }
        return list
    }

    /**
     * 构造兼容性最广的 IKE_SA_INIT SAi1 提议（CBC 套件 + AES-GCM 套件）
     */
    private fun buildIkeSaProposals(): ByteArray {
        val prop1Transforms = listOf(
            // ENCR: AES-CBC 256 & 128
            buildTransform(1, IkeCrypto.ENCR_AES_CBC, 256),
            buildTransform(1, IkeCrypto.ENCR_AES_CBC, 128),
            // PRF: SHA256, SHA1, SHA384, SHA512
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA2_256),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA1),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA2_384),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA2_512),
            // INTEG: SHA256-128, SHA1-96, SHA384-192, SHA512-256
            buildTransform(3, IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128),
            buildTransform(3, IkeCrypto.INTEG_AUTH_HMAC_SHA1_96),
            buildTransform(3, IkeCrypto.INTEG_AUTH_HMAC_SHA2_384_192),
            buildTransform(3, IkeCrypto.INTEG_AUTH_HMAC_SHA2_512_256),
            // DH: 14, 19, 2, 15, 16, 20
            buildTransform(4, IkeCrypto.DH_GROUP_14),
            buildTransform(4, IkeCrypto.DH_GROUP_19),
            buildTransform(4, IkeCrypto.DH_GROUP_2),
            buildTransform(4, IkeCrypto.DH_GROUP_15),
            buildTransform(4, IkeCrypto.DH_GROUP_16),
            buildTransform(4, IkeCrypto.DH_GROUP_20)
        )
        val prop2Transforms = listOf(
            buildTransform(1, IkeCrypto.ENCR_AES_GCM_16, 256),
            buildTransform(1, IkeCrypto.ENCR_AES_GCM_16, 128),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA2_256),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA2_384),
            buildTransform(2, IkeCrypto.PRF_HMAC_SHA1),
            buildTransform(4, IkeCrypto.DH_GROUP_14),
            buildTransform(4, IkeCrypto.DH_GROUP_19),
            buildTransform(4, IkeCrypto.DH_GROUP_15),
            buildTransform(4, IkeCrypto.DH_GROUP_20)
        )
        val out = ByteArrayOutputStream()
        out.write(buildProposal(isLast = false, proposalNum = 1, protocolId = 1, spi = ByteArray(0), transforms = prop1Transforms))
        out.write(buildProposal(isLast = true, proposalNum = 2, protocolId = 1, spi = ByteArray(0), transforms = prop2Transforms))
        return out.toByteArray()
    }

    private fun buildChildSaProposals(spi: ByteArray): ByteArray {
        val prop1 = listOf(
            buildTransform(1, IkeCrypto.ENCR_AES_CBC, 256),
            buildTransform(1, IkeCrypto.ENCR_AES_CBC, 128),
            buildTransform(3, IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128),
            buildTransform(3, IkeCrypto.INTEG_AUTH_HMAC_SHA1_96),
            buildTransform(5, 0) // ESN = No ESN
        )
        val prop2 = listOf(
            buildTransform(1, IkeCrypto.ENCR_AES_GCM_16, 256),
            buildTransform(1, IkeCrypto.ENCR_AES_GCM_16, 128),
            buildTransform(5, 0)
        )
        val out = ByteArrayOutputStream()
        out.write(buildProposal(isLast = false, proposalNum = 1, protocolId = 3, spi = spi, transforms = prop1))
        out.write(buildProposal(isLast = true, proposalNum = 2, protocolId = 3, spi = spi, transforms = prop2))
        return out.toByteArray()
    }

    private fun buildProposal(
        isLast: Boolean,
        proposalNum: Int,
        protocolId: Int,
        spi: ByteArray,
        transforms: List<ByteArray>
    ): ByteArray {
        val tfBytes = ByteArrayOutputStream()
        for (i in transforms.indices) {
            val t = transforms[i].copyOf()
            t[0] = if (i + 1 < transforms.size) 3 else 0 // 3=more transforms, 0=last
            tfBytes.write(t)
        }
        val tfAll = tfBytes.toByteArray()
        val totalLen = 8 + spi.size + tfAll.size
        val out = ByteArrayOutputStream()
        out.write(if (isLast) 0 else 2) // 2=more proposals, 0=last
        out.write(0)
        out.write((totalLen ushr 8) and 0xFF)
        out.write(totalLen and 0xFF)
        out.write(proposalNum)
        out.write(protocolId)
        out.write(spi.size)
        out.write(transforms.size)
        out.write(spi)
        out.write(tfAll)
        return out.toByteArray()
    }

    private fun buildTransform(type: Int, id: Int, keyLenBits: Int? = null): ByteArray {
        val len = if (keyLenBits != null) 12 else 8
        val out = ByteArray(len)
        out[0] = 3
        out[1] = 0
        out[2] = ((len ushr 8) and 0xFF).toByte()
        out[3] = (len and 0xFF).toByte()
        out[4] = type.toByte()
        out[5] = 0
        out[6] = ((id ushr 8) and 0xFF).toByte()
        out[7] = (id and 0xFF).toByte()
        if (keyLenBits != null) {
            out[8] = 0x80.toByte() // TV format, Key Length (14)
            out[9] = 14
            out[10] = ((keyLenBits ushr 8) and 0xFF).toByte()
            out[11] = (keyLenBits and 0xFF).toByte()
        }
        return out
    }

    private fun parseChosenIkeProposal(saBody: ByteArray): IkeCrypto.NegotiatedIkeSuite {
        require(saBody.size >= 8) { "IKE SA 响应载荷过短: ${saBody.size}B" }
        val spiSize = saBody[6].toInt() and 0xFF
        val numTransforms = saBody[7].toInt() and 0xFF
        var pos = 8 + spiSize
        require(pos <= saBody.size) { "IKE SA 响应 SPI 长度越界: spiSize=$spiSize, size=${saBody.size}" }
        var encrId = IkeCrypto.ENCR_AES_CBC
        var encrBits = 128
        var prfId = IkeCrypto.PRF_HMAC_SHA2_256
        var integId = 0
        var dhGroup = IkeCrypto.DH_GROUP_14

        for (i in 0 until numTransforms) {
            if (pos + 8 > saBody.size) break
            val tLen = readUInt16(saBody, pos + 2)
            require(tLen >= 8 && pos + tLen <= saBody.size) {
                "IKE SA Transform 长度非法: tLen=$tLen, pos=$pos, size=${saBody.size}"
            }
            val tType = saBody[pos + 4].toInt() and 0xFF
            val tId = readUInt16(saBody, pos + 6)
            when (tType) {
                1 -> {
                    encrId = tId
                    if (tLen >= 12 && pos + 12 <= saBody.size && (saBody[pos + 8].toInt() and 0x80) != 0 && (saBody[pos + 9].toInt() and 0xFF) == 14) {
                        encrBits = readUInt16(saBody, pos + 10)
                    }
                }
                2 -> prfId = tId
                3 -> integId = tId
                4 -> dhGroup = tId
            }
            pos += tLen
        }
        return IkeCrypto.NegotiatedIkeSuite(encrId, encrBits, prfId, integId, dhGroup)
    }

    private fun buildKeBody(dhGroup: Int, pubBytes: ByteArray): ByteArray {
        val out = ByteArray(4 + pubBytes.size)
        out[0] = ((dhGroup ushr 8) and 0xFF).toByte()
        out[1] = (dhGroup and 0xFF).toByte()
        System.arraycopy(pubBytes, 0, out, 4, pubBytes.size)
        return out
    }

    private fun buildIdBody(idType: Int, value: ByteArray): ByteArray {
        val out = ByteArray(4 + value.size)
        out[0] = idType.toByte()
        System.arraycopy(value, 0, out, 4, value.size)
        return out
    }

    private fun decodeIdBody(body: ByteArray): String {
        if (body.size <= 4) return "(empty)"
        val idType = body[0].toInt() and 0xFF
        val data = body.copyOfRange(4, body.size)
        return when (idType) {
            1 -> try { InetAddress.getByAddress(data).hostAddress ?: HexUtils.bytesToHex(data) } catch (_: Throwable) { HexUtils.bytesToHex(data) }
            2, 3 -> "type=$idType (${String(data, Charsets.UTF_8)})"
            else -> "type=$idType (${HexUtils.bytesToHex(data)})"
        }
    }

    private fun buildNotifyBody(protocolId: Int, spi: ByteArray, notifyType: Int, data: ByteArray): ByteArray {
        val out = ByteArray(4 + spi.size + data.size)
        out[0] = protocolId.toByte()
        out[1] = spi.size.toByte()
        out[2] = ((notifyType ushr 8) and 0xFF).toByte()
        out[3] = (notifyType and 0xFF).toByte()
        System.arraycopy(spi, 0, out, 4, spi.size)
        System.arraycopy(data, 0, out, 4 + spi.size, data.size)
        return out
    }

    private data class NotifyInfo(val protocolId: Int, val type: Int, val data: ByteArray)

    private fun parseNotify(body: ByteArray): NotifyInfo {
        if (body.size < 4) return NotifyInfo(0, 0, ByteArray(0))
        val proto = body[0].toInt() and 0xFF
        val spiSize = body[1].toInt() and 0xFF
        val type = readUInt16(body, 2)
        val dataStart = minOf(4 + spiSize, body.size)
        return NotifyInfo(proto, type, body.copyOfRange(dataStart, body.size))
    }

    private fun buildCpRequestBody(): ByteArray {
        val attrs = listOf(
            CFG_INTERNAL_IP4_ADDRESS,
            CFG_INTERNAL_IP4_DNS,
            CFG_INTERNAL_IP6_ADDRESS,
            CFG_INTERNAL_IP6_DNS,
            CFG_P_CSCF_IP4_ADDRESS,
            CFG_P_CSCF_IP6_ADDRESS
        )
        val out = ByteArrayOutputStream()
        out.write(1) // CFG_REQUEST
        out.write(0); out.write(0); out.write(0)
        for (a in attrs) {
            out.write((a ushr 8) and 0xFF)
            out.write(a and 0xFF)
            out.write(0); out.write(0) // length = 0
        }
        return out.toByteArray()
    }

    private fun buildAllTrafficSelectors(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(2) // Number of TS = 2 (IPv4 + IPv6)
        out.write(0); out.write(0); out.write(0)
        // TS_IPV4_ADDR_RANGE (Type=7, Len=16): 0.0.0.0 - 255.255.255.255, port 0-65535
        out.write(byteArrayOf(
            7, 0, 0, 16,
            0, 0, 0xFF.toByte(), 0xFF.toByte(),
            0, 0, 0, 0,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()
        ))
        // TS_IPV6_ADDR_RANGE (Type=8, Len=40): :: - ffff:...ffff, port 0-65535
        out.write(byteArrayOf(8, 0, 0, 40, 0, 0, 0xFF.toByte(), 0xFF.toByte()))
        out.write(ByteArray(16))
        out.write(ByteArray(16) { 0xFF.toByte() })
        return out.toByteArray()
    }

    private fun parseChosenChildProposal(saBody: ByteArray): Pair<IkeCrypto.NegotiatedChildSuite, ByteArray> {
        require(saBody.size >= 8) { "Child SA 响应载荷过短: ${saBody.size}B" }
        val spiSize = saBody[6].toInt() and 0xFF
        val numTransforms = saBody[7].toInt() and 0xFF
        require(8 + spiSize <= saBody.size) { "Child SA 响应 SPI 长度越界: spiSize=$spiSize, size=${saBody.size}" }
        val spiR = if (spiSize > 0) {
            saBody.copyOfRange(8, 8 + spiSize)
        } else {
            ByteArray(4)
        }
        var pos = 8 + spiSize
        var encrId = IkeCrypto.ENCR_AES_CBC
        var encrBits = 128
        var integId = 0
        for (i in 0 until numTransforms) {
            if (pos + 8 > saBody.size) break
            val tLen = readUInt16(saBody, pos + 2)
            require(tLen >= 8 && pos + tLen <= saBody.size) {
                "Child SA Transform 长度非法: tLen=$tLen, pos=$pos, size=${saBody.size}"
            }
            val tType = saBody[pos + 4].toInt() and 0xFF
            val tId = readUInt16(saBody, pos + 6)
            when (tType) {
                1 -> {
                    encrId = tId
                    if (tLen >= 12 && pos + 12 <= saBody.size && (saBody[pos + 8].toInt() and 0x80) != 0 && (saBody[pos + 9].toInt() and 0xFF) == 14) {
                        encrBits = readUInt16(saBody, pos + 10)
                    }
                }
                3 -> integId = tId
            }
            pos += tLen
        }
        return IkeCrypto.NegotiatedChildSuite(encrId, encrBits, integId) to spiR
    }

    private fun parseFinalSuccess(
        cpBody: ByteArray?,
        sar2Body: ByteArray?,
        ikeKeys: IkeCrypto.IkeSaKeys,
        ni: ByteArray,
        nr: ByteArray,
        childSpiI: ByteArray,
        log: (String) -> Unit
    ): EpdgResult {
        val suite = ikeKeys.suite
        // 先收集 InetAddress，统一做 fake-ip(198.18.0.0/15) 提示与真实地址优先排序
        val ipv4Addrs = mutableListOf<InetAddress>()
        val ipv6Addrs = mutableListOf<String>()
        val pcscf4Addrs = mutableListOf<InetAddress>()
        val pcscf6s = mutableListOf<String>()
        val dnsAddrs = mutableListOf<InetAddress>()
        val extras = mutableListOf<String>()

        if (cpBody != null && cpBody.size >= 4) {
            var pos = 4
            while (pos + 4 <= cpBody.size) {
                val attrType = readUInt16(cpBody, pos) and 0x7FFF
                val attrLen = readUInt16(cpBody, pos + 2)
                if (pos + 4 + attrLen > cpBody.size) break
                val v = cpBody.copyOfRange(pos + 4, pos + 4 + attrLen)
                pos += 4 + attrLen

                when (attrType) {
                    CFG_INTERNAL_IP4_ADDRESS -> if (v.size == 4) ipv4Addrs.add(InetAddress.getByAddress(v))
                    CFG_INTERNAL_IP4_NETMASK -> if (v.size == 4) extras.add("NETMASK4=${InetAddress.getByAddress(v).hostAddress}")
                    CFG_INTERNAL_IP4_DNS -> if (v.size == 4) dnsAddrs.add(InetAddress.getByAddress(v))
                    CFG_INTERNAL_IP6_ADDRESS -> if (v.size >= 16) {
                        val ip = InetAddress.getByAddress(v.copyOfRange(0, 16)).hostAddress ?: ""
                        val prefix = if (v.size >= 17) "/${v[16].toInt() and 0xFF}" else ""
                        ipv6Addrs.add("$ip$prefix")
                    }
                    CFG_INTERNAL_IP6_DNS -> if (v.size == 16) dnsAddrs.add(InetAddress.getByAddress(v))
                    CFG_P_CSCF_IP4_ADDRESS -> if (v.size == 4) pcscf4Addrs.add(InetAddress.getByAddress(v))
                    CFG_P_CSCF_IP6_ADDRESS -> if (v.size == 16) pcscf6s.add(InetAddress.getByAddress(v).hostAddress ?: "")
                    else -> {
                        val parsed = when (v.size) {
                            4 -> InetAddress.getByAddress(v).hostAddress
                            16 -> InetAddress.getByAddress(v).hostAddress
                            else -> HexUtils.bytesToHex(v)
                        }
                        extras.add("Attr($attrType)=$parsed")
                    }
                }
            }
        }

        // 198.18.0.0/15 fake-ip 明确提示 + 真实地址优先（不硬失败）
        val allAssigned = ipv4Addrs + pcscf4Addrs + dnsAddrs
        val fakeCp = IkeAddressPolicy.fakeIpAddresses(allAssigned)
        if (fakeCp.isNotEmpty()) {
            log("⚠️ 运营商下发地址中含 ${IkeAddressPolicy.FAKE_IP_RANGE} fake-ip 段: ${fakeCp.joinToString { it.hostAddress ?: "?" }}")
            log("   （部分网络确以该段作内网寻址；若隧道不通请检查本机代理 DNS/fake-ip 配置）已优先选用真实地址")
        }
        val ipv4s = IkeAddressPolicy.preferRealAddresses(ipv4Addrs).mapNotNull { it.hostAddress }
        val pcscf4s = IkeAddressPolicy.preferRealAddresses(pcscf4Addrs).mapNotNull { it.hostAddress }
        val dns = IkeAddressPolicy.preferRealAddresses(dnsAddrs).mapNotNull { it.hostAddress }
        val ipv6s = ipv6Addrs

        var childSpiR = ""
        var childSuiteStr = ""
        if (sar2Body != null && sar2Body.size >= 8) {
            val (cSuite, spiRBytes) = parseChosenChildProposal(sar2Body)
            childSpiR = HexUtils.bytesToHex(spiRBytes)
            childSuiteStr = cSuite.toString()
            if (!cSuite.isAead && cSuite.integId == 0) {
                log("    ℹ️ 服务端 Child SA 未携带 INTEG (raw SAr2=${HexUtils.bytesToHex(sar2Body)})")
            }
        }

        log("========================================")
        log("【ePDG 建链成功：运营商下发参数】")
        log("========================================")
        log("协商 IKE 套件   : $suite")
        log("协商 Child ESP  : $childSuiteStr")
        log("Child ESP SPI   : in=${HexUtils.bytesToHex(childSpiI)} / out=$childSpiR")
        log("IMS 内网 IPv4   : ${ipv4s.ifEmpty { listOf("(无)") }.joinToString()}")
        log("IMS 内网 IPv6   : ${ipv6s.ifEmpty { listOf("(无)") }.joinToString()}")
        log("P-CSCF IPv4     : ${pcscf4s.ifEmpty { listOf("(无)") }.joinToString()}")
        log("P-CSCF IPv6     : ${pcscf6s.ifEmpty { listOf("(无)") }.joinToString()}")
        log("DNS 服务器      : ${dns.ifEmpty { listOf("(无)") }.joinToString()}")
        if (extras.isNotEmpty()) {
            log("其他 CP 属性    : ${extras.joinToString()}")
        }

        return EpdgResult(
            success = true,
            internalIpv4 = ipv4s,
            internalIpv6 = ipv6s,
            pcscfIpv4 = pcscf4s,
            pcscfIpv6 = pcscf6s,
            dnsServers = dns,
            extraAttrs = extras,
            negotiatedIkeSuite = suite.toString(),
            negotiatedChildSuite = childSuiteStr,
            childSpiI = HexUtils.bytesToHex(childSpiI),
            childSpiR = childSpiR
        )
    }

    private fun summarizeCertPayload(body: ByteArray): String {
        if (body.size < 2) return "(empty)"
        val encoding = body[0].toInt() and 0xFF
        if (encoding != 4) return "encoding=$encoding (${body.size - 1}B)"
        return try {
            val cf = CertificateFactory.getInstance("X.509")
            val cert = cf.generateCertificate(ByteArrayInputStream(body, 1, body.size - 1)) as X509Certificate
            "X.509 Subject=[${cert.subjectX500Principal.name}]"
        } catch (e: Throwable) {
            "X.509 解析失败 (${body.size - 1}B): ${e.message}"
        }
    }

    private fun payloadName(t: Int): String = when (t) {
        PL_SA -> "SA"
        PL_KE -> "KE"
        PL_IDI -> "IDi"
        PL_IDR -> "IDr"
        PL_CERT -> "CERT"
        PL_AUTH -> "AUTH"
        PL_NONCE -> "Nonce"
        PL_NOTIFY -> "N"
        PL_DELETE -> "D"
        PL_TSI -> "TSi"
        PL_TSR -> "TSr"
        PL_SK -> "SK"
        PL_CP -> "CP"
        PL_EAP -> "EAP"
        PL_SKF -> "SKF"
        else -> "PL($t)"
    }

    private fun notifyName(t: Int): String = when (t) {
        N_NO_PROPOSAL_CHOSEN -> "NO_PROPOSAL_CHOSEN"
        N_INVALID_KE_PAYLOAD -> "INVALID_KE_PAYLOAD"
        N_AUTHENTICATION_FAILED -> "AUTHENTICATION_FAILED"
        N_INTERNAL_ADDRESS_FAILURE -> "INTERNAL_ADDRESS_FAILURE"
        N_FAILED_CP_REQUIRED -> "FAILED_CP_REQUIRED"
        N_TS_UNACCEPTABLE -> "TS_UNACCEPTABLE"
        N_INITIAL_CONTACT -> "INITIAL_CONTACT"
        N_NAT_DETECTION_SOURCE_IP -> "NAT_DETECTION_SOURCE_IP"
        N_NAT_DETECTION_DESTINATION_IP -> "NAT_DETECTION_DESTINATION_IP"
        N_COOKIE -> "COOKIE"
        16394 -> "ESP_TFC_PADDING_NOT_SUPPORTED"
        16395 -> "NON_FIRST_FRAGMENTS_ALSO"
        N_MOBIKE_SUPPORTED -> "MOBIKE_SUPPORTED"
        N_EAP_ONLY_AUTHENTICATION -> "EAP_ONLY_AUTHENTICATION"
        N_IKEV2_FRAGMENTATION_SUPPORTED -> "IKEV2_FRAGMENTATION_SUPPORTED"
        N_SIGNATURE_HASH_ALGORITHMS -> "SIGNATURE_HASH_ALGORITHMS"
        10500 -> "3GPP_PDN_CONNECTION_REJECTION"
        11000 -> "3GPP_NO_SUBSCRIPTION (可能未开通VoWiFi)"
        11001 -> "3GPP_NETWORK_FAILURE"
        else -> "NOTIFY_$t"
    }

    private fun maskNaiForLog(nai: String): String {
        // 隐私要求：IMSI/私人号码不明文落日志，仅保留前缀位与长度
        val at = nai.indexOf('@')
        if (at <= 0) return "(masked)"
        val user = nai.substring(0, at)
        val domain = nai.substring(at)
        if (user.length <= 3) return "***$domain"
        val masked = user.take(3) + "*".repeat(user.length - 3) + "(" + user.length + "位)"
        return masked + domain
    }

    private fun readUInt16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readInt32(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
}
