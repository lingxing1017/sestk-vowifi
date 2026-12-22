package com.furwolf.openvowifi.ike

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.security.SecureRandom

/**
 * 极简 RFC 1035 DNS 编解码器（仅需 A / AAAA 解析，零外部依赖）。
 * 用于开启 SOCKS5 代理时直接通过代理侧解析 ePDG 域名，绕开本地 TUN fake-ip 或本地 DNS 污染。
 */
internal object DnsPacketCodec {
    const val TYPE_A = 1
    const val TYPE_AAAA = 28
    private const val CLASS_IN = 1

    data class DnsResponse(
        val rcode: Int,
        val truncated: Boolean,
        val addresses: List<InetAddress>
    )

    fun encodeQuery(domain: String, qtype: Int, txId: Int): ByteArray {
        val normalized = domain.trim().trimEnd('.')
        require(normalized.isNotEmpty() && normalized.length <= 253) { "Invalid domain: $domain" }
        val labels = normalized.split('.')
        val out = ByteArrayOutputStream(32 + normalized.length)
        // Header (12 bytes): TXID, Flags(RD=1), QDCOUNT=1, AN=0, NS=0, AR=0
        out.write((txId ushr 8) and 0xFF)
        out.write(txId and 0xFF)
        out.write(0x01) // RD=1
        out.write(0x00)
        out.write(0x00)
        out.write(0x01)
        out.write(ByteArray(6))

        for (label in labels) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            require(bytes.size in 1..63) { "Invalid DNS label '$label' in $domain" }
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00) // root terminator
        out.write((qtype ushr 8) and 0xFF)
        out.write(qtype and 0xFF)
        out.write((CLASS_IN ushr 8) and 0xFF)
        out.write(CLASS_IN and 0xFF)
        return out.toByteArray()
    }

    fun parseResponse(data: ByteArray, length: Int, expectedTxId: Int): DnsResponse? {
        if (length < 12 || length > data.size) return null
        val txId = readUInt16(data, 0)
        if (txId != (expectedTxId and 0xFFFF)) return null
        val flags = readUInt16(data, 2)
        if ((flags and 0x8000) == 0) return null // QR=1 required
        val truncated = (flags and 0x0200) != 0
        val rcode = flags and 0x000F
        val qdCount = readUInt16(data, 4)
        val anCount = readUInt16(data, 6)

        var pos = 12
        repeat(qdCount) {
            pos = skipDnsName(data, pos, length) ?: return null
            if (pos + 4 > length) return null
            pos += 4 // QTYPE + QCLASS
        }

        val addrs = mutableListOf<InetAddress>()
        repeat(anCount) {
            pos = skipDnsName(data, pos, length) ?: return null
            if (pos + 10 > length) return null
            val rType = readUInt16(data, pos)
            val rClass = readUInt16(data, pos + 2)
            // TTL at pos+4..pos+7
            val rdLen = readUInt16(data, pos + 8)
            pos += 10
            if (pos + rdLen > length) return null
            if (rClass == CLASS_IN) {
                if (rType == TYPE_A && rdLen == 4) {
                    addrs.add(InetAddress.getByAddress(data.copyOfRange(pos, pos + 4)))
                } else if (rType == TYPE_AAAA && rdLen == 16) {
                    addrs.add(InetAddress.getByAddress(data.copyOfRange(pos, pos + 16)))
                }
            }
            pos += rdLen
        }
        return DnsResponse(rcode = rcode, truncated = truncated, addresses = addrs)
    }

    /**
     * 解析纯 IPv4 / IPv6 字面量（不触发系统 DNS 查询），域名返回 null。
     */
    fun parseIpLiteralOrNull(rawHost: String): InetAddress? {
        var host = rawHost.trim()
        if (host.startsWith("[") && host.endsWith("]") && host.length > 2) {
            host = host.substring(1, host.length - 1)
        }
        if (host.isEmpty()) return null

        // IPv4 dotted quad
        if (host.all { it in '0'..'9' || it == '.' }) {
            val parts = host.split('.')
            if (parts.size != 4) return null
            val bytes = ByteArray(4)
            for (i in 0..3) {
                if (parts[i].isEmpty() || parts[i].length > 3) return null
                val v = parts[i].toIntOrNull() ?: return null
                if (v !in 0..255) return null
                bytes[i] = v.toByte()
            }
            return InetAddress.getByAddress(bytes)
        }

        // IPv6 literal (must contain ':' and only hex / ':' / '.')
        if (host.contains(':') && host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
            return parseIpv6LiteralOrNull(host)
        }
        return null
    }

    private fun parseIpv6LiteralOrNull(input: String): InetAddress? {
        val parts = input.split("::")
        if (parts.size > 2) return null

        fun parseGroups(segment: String): List<Int>? {
            if (segment.isEmpty()) return emptyList()
            val tokens = segment.split(':')
            val out = mutableListOf<Int>()
            for ((idx, tok) in tokens.withIndex()) {
                if (tok.isEmpty()) return null
                if (tok.contains('.')) {
                    if (idx != tokens.lastIndex) return null
                    val v4 = parseIpLiteralOrNull(tok)?.address ?: return null
                    if (v4.size != 4) return null
                    out.add(((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
                    out.add(((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
                } else {
                    if (tok.length > 4) return null
                    val v = tok.toIntOrNull(16) ?: return null
                    out.add(v)
                }
            }
            return out
        }

        val left = parseGroups(parts[0]) ?: return null
        val right = if (parts.size == 2) parseGroups(parts[1]) ?: return null else null
        val full = if (right == null) {
            if (left.size != 8) return null
            left
        } else {
            val missing = 8 - left.size - right.size
            if (missing < 1) return null
            left + List(missing) { 0 } + right
        }

        val bytes = ByteArray(16)
        for (i in 0..7) {
            bytes[i * 2] = ((full[i] ushr 8) and 0xFF).toByte()
            bytes[i * 2 + 1] = (full[i] and 0xFF).toByte()
        }
        return InetAddress.getByAddress(bytes)
    }

    private fun skipDnsName(data: ByteArray, start: Int, limit: Int): Int? {
        var pos = start
        var steps = 0
        while (pos < limit) {
            if (++steps > 128) return null
            val len = data[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if ((len and 0xC0) == 0xC0) {
                return if (pos + 2 <= limit) pos + 2 else null
            }
            if ((len and 0xC0) != 0) return null
            pos += 1 + len
        }
        return null
    }

    private fun readUInt16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
}

/**
 * 经由 SOCKS5 代理执行 DNS 解析（优先 UDP 53，超时时可回退 TCP 53）与代理连通性探测。
 */
object Socks5DnsResolver {
    private val random = SecureRandom()

    val DEFAULT_DNS_SERVERS: List<InetAddress> = listOf(
        InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)),
        InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
    )

    val DEFAULT_DNS_HOSTS: List<String> = listOf(
        "one.one.one.one",
        "dns.google"
    )

    data class ResolveResult(
        val addresses: List<InetAddress>,
        val viaProtocol: String,
        val relaySummary: String
    )

    /**
     * 通过 SOCKS5 代理侧解析域名。
     * 若代理本身不可达、认证失败或拒绝 UDP ASSOCIATE，会直接抛出 [Socks5ProtocolException] 快速失败。
     */
    fun resolveHost(
        config: Socks5ProxyConfig,
        host: String,
        dnsServers: List<InetAddress> = DEFAULT_DNS_SERVERS,
        dnsPort: Int = 53,
        udpTimeoutMs: Int = 2_500,
        tcpTimeoutMs: Int = 4_000,
        log: (String) -> Unit = {}
    ): ResolveResult {
        DnsPacketCodec.parseIpLiteralOrNull(host)?.let { literal ->
            return ResolveResult(listOf(literal), "literal", config.displayEndpoint())
        }

        val relaySummary: String
        val udpAnswers = mutableListOf<InetAddress>()
        var udpTruncated = false

        Socks5UdpTransport.connect(config).use { transport ->
            relaySummary = transport.routeSummary
            transport.setSoTimeout(udpTimeoutMs)

            for (server in dnsServers) {
                val respA = queryUdp(transport, server, dnsPort, host, DnsPacketCodec.TYPE_A, udpTimeoutMs)
                if (respA != null) {
                    if (respA.addresses.isNotEmpty()) {
                        udpAnswers.addAll(respA.addresses)
                        break
                    }
                    if (respA.truncated) udpTruncated = true
                    if (respA.rcode == 0) {
                        val respAaaa = queryUdp(transport, server, dnsPort, host, DnsPacketCodec.TYPE_AAAA, udpTimeoutMs)
                        if (respAaaa != null && respAaaa.addresses.isNotEmpty()) {
                            udpAnswers.addAll(respAaaa.addresses)
                            break
                        }
                    }
                    if (respA.rcode == 3) { // NXDOMAIN
                        break
                    }
                }
            }
        }

        if (udpAnswers.isNotEmpty()) {
            return ResolveResult(udpAnswers, "SOCKS5-UDP-DNS", relaySummary)
        }

        // UDP 53 被代理上游屏蔽或响应截断时，尝试经 SOCKS5 TCP 53 解析
        if (udpTruncated) {
            log("ℹ️ 代理 UDP DNS 响应被截断，改用 SOCKS5 TCP DNS 重试...")
        } else {
            log("ℹ️ 代理 UDP DNS 未返回结果，尝试 SOCKS5 TCP DNS...")
        }

        for (server in dnsServers) {
            val tcpA = queryTcp(config, server, dnsPort, host, DnsPacketCodec.TYPE_A, tcpTimeoutMs)
            if (tcpA != null && tcpA.addresses.isNotEmpty()) {
                return ResolveResult(tcpA.addresses, "SOCKS5-TCP-DNS", relaySummary)
            }
            if (tcpA != null && tcpA.rcode == 0) {
                val tcpAaaa = queryTcp(config, server, dnsPort, host, DnsPacketCodec.TYPE_AAAA, tcpTimeoutMs)
                if (tcpAaaa != null && tcpAaaa.addresses.isNotEmpty()) {
                    return ResolveResult(tcpAaaa.addresses, "SOCKS5-TCP-DNS", relaySummary)
                }
            }
        }

        return ResolveResult(emptyList(), "none", relaySummary)
    }

    data class ProbeResult(
        val success: Boolean,
        val rttMs: Long? = null,
        val badgeText: String,
        val detailText: String
    )

    /**
     * 独立诊断：验证 SOCKS5 TCP 握手、认证、UDP ASSOCIATE 以及实际 UDP 转发回包。
     */
    fun runConnectivityProbe(
        config: Socks5ProxyConfig,
        testDomain: String = "one.one.one.one",
        dnsServers: List<InetAddress> = DEFAULT_DNS_SERVERS,
        dnsPort: Int = 53,
        udpTimeoutMs: Int = 3_000,
        log: (String) -> Unit
    ): Boolean = runConnectivityProbeDetailed(
        config = config,
        testDomain = testDomain,
        dnsServers = dnsServers,
        dnsPort = dnsPort,
        udpTimeoutMs = udpTimeoutMs,
        log = log
    ).success

    fun runConnectivityProbeDetailed(
        config: Socks5ProxyConfig,
        testDomain: String = "one.one.one.one",
        dnsServers: List<InetAddress> = DEFAULT_DNS_SERVERS,
        dnsHosts: List<String> = DEFAULT_DNS_HOSTS,
        dnsPort: Int = 53,
        udpTimeoutMs: Int = 3_000,
        log: (String) -> Unit
    ): ProbeResult {
        val normalizedConfig = config.copy(enabled = true)
        val validationError = normalizedConfig.validateError()
        if (validationError != null) {
            log("❌ $validationError")
            return ProbeResult(false, null, "参数无效", validationError)
        }
        val queryDomain = testDomain.trim().ifBlank { "one.one.one.one" }
        val modeLabel = if (normalizedConfig.remoteDns) "域名直传" else "IP 模式"
        log("══ SOCKS5 UDP 代理连通性测试 ══")
        log("目标代理 : ${normalizedConfig.displayEndpoint()} (${if (normalizedConfig.hasAuth) "用户名密码认证" else "无认证"}, $modeLabel)")

        val startMs = System.currentTimeMillis()
        return try {
            Socks5UdpTransport.connect(normalizedConfig).use { transport ->
                val handshakeMs = System.currentTimeMillis() - startMs
                log("✅ TCP 握手与 UDP ASSOCIATE 成功 (${handshakeMs}ms)")
                log("   通道详情 : ${transport.routeSummary}")
                transport.setSoTimeout(udpTimeoutMs)

                if (normalizedConfig.remoteDns) {
                    for (dnsHost in dnsHosts) {
                        val dnsStart = System.currentTimeMillis()
                        val resp = queryUdpByHost(transport, dnsHost, dnsPort, queryDomain, DnsPacketCodec.TYPE_A, udpTimeoutMs)
                        if (resp != null) {
                            val rtt = (System.currentTimeMillis() - dnsStart).coerceAtLeast(1L)
                            val addrText = resp.addresses.joinToString { it.hostAddress ?: "?" }
                                .ifEmpty { "(无 A 记录, rcode=${resp.rcode})" }
                            log("✅ UDP 域名直传测试通过 ($dnsHost:$dnsPort, ${rtt}ms)")
                            log("   $queryDomain -> $addrText")
                            return ProbeResult(
                                success = true,
                                rttMs = rtt,
                                badgeText = "UDP ${rtt}ms",
                                detailText = "支持域名直传 · 已解析 ${resp.addresses.size} 条记录"
                            )
                        }
                    }
                    log("⚠️ 代理接受了 UDP ASSOCIATE，但 UDP 域名直传 (${dnsHosts.joinToString()}:$dnsPort) 未收到回包")
                    log("   常见原因：代理不支持 SOCKS5 UDP 域名头 (ATYP=0x03) 或未开启 UDP 转发，可尝试关闭「向代理传递域名」")
                    return ProbeResult(
                        success = false,
                        rttMs = null,
                        badgeText = "域名直传失败",
                        detailText = "未收到 UDP 域名回包，请确认代理支持 ATYP=0x03 或关闭域名直传"
                    )
                }

                for (server in dnsServers) {
                    val dnsStart = System.currentTimeMillis()
                    val resp = queryUdp(transport, server, dnsPort, queryDomain, DnsPacketCodec.TYPE_A, udpTimeoutMs)
                    if (resp != null) {
                        val rtt = (System.currentTimeMillis() - dnsStart).coerceAtLeast(1L)
                        val addrText = resp.addresses.joinToString { it.hostAddress ?: "?" }
                            .ifEmpty { "(无 A 记录, rcode=${resp.rcode})" }
                        log("✅ UDP 转发测试通过 (${server.hostAddress}:$dnsPort, ${rtt}ms)")
                        log("   $queryDomain -> $addrText")
                        return ProbeResult(
                            success = true,
                            rttMs = rtt,
                            badgeText = "UDP ${rtt}ms",
                            detailText = "代理可用 · 已解析 ${resp.addresses.size} 条记录"
                        )
                    }
                }
                log("⚠️ 代理接受了 UDP ASSOCIATE，但 UDP DNS (${dnsServers.joinToString { it.hostAddress ?: "?" }}:$dnsPort) 未收到回包")
                log("   常见原因：代理节点未开启 UDP 转发，或代理上游拦截了 UDP 53；仍可点「测试 ePDG」直接验证 UDP 500/4500")
                ProbeResult(
                    success = false,
                    rttMs = null,
                    badgeText = "UDP 无回包",
                    detailText = "已关联但未收到 UDP 回包，请确认节点开启 UDP"
                )
            }
        } catch (e: Throwable) {
            val rawMsg = e.message ?: e.javaClass.simpleName
            log("❌ SOCKS5 代理测试失败: $rawMsg")
            val shortBadge = when {
                rawMsg.contains("认证") -> "认证失败"
                rawMsg.contains("0x07") || rawMsg.contains("UDP ASSOCIATE") -> "不支持 UDP"
                rawMsg.contains("Timeout", ignoreCase = true) || rawMsg.contains("timed out", ignoreCase = true) -> "连接超时"
                else -> "连接失败"
            }
            ProbeResult(false, null, shortBadge, rawMsg)
        }
    }

    private fun queryUdpByHost(
        transport: UdpTransport,
        dnsHost: String,
        dnsPort: Int,
        domain: String,
        qtype: Int,
        timeoutMs: Int
    ): DnsPacketCodec.DnsResponse? {
        val txId = random.nextInt(0x10000)
        val req = DnsPacketCodec.encodeQuery(domain, qtype, txId)
        return try {
            transport.sendToHost(req, req.size, dnsHost, dnsPort)
            val buf = ByteArray(1500)
            val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
            while (System.nanoTime() < deadlineNs) {
                val remainMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                if (remainMs <= 0) break
                transport.setSoTimeout(remainMs.coerceAtLeast(1))
                val recv = transport.receive(buf)
                val parsed = DnsPacketCodec.parseResponse(buf, recv.length, txId)
                if (parsed != null) return parsed
            }
            null
        } catch (_: SocketTimeoutException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun queryUdp(
        transport: UdpTransport,
        dnsServer: InetAddress,
        dnsPort: Int,
        domain: String,
        qtype: Int,
        timeoutMs: Int
    ): DnsPacketCodec.DnsResponse? {
        val txId = random.nextInt(0x10000)
        val req = DnsPacketCodec.encodeQuery(domain, qtype, txId)
        return try {
            transport.send(req, req.size, dnsServer, dnsPort)
            val buf = ByteArray(1500)
            val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L
            while (System.nanoTime() < deadlineNs) {
                val remainMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                if (remainMs <= 0) break
                transport.setSoTimeout(remainMs.coerceAtLeast(1))
                val recv = transport.receive(buf)
                val parsed = DnsPacketCodec.parseResponse(buf, recv.length, txId)
                if (parsed != null) return parsed
            }
            null
        } catch (_: SocketTimeoutException) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun queryTcp(
        config: Socks5ProxyConfig,
        dnsServer: InetAddress,
        dnsPort: Int,
        domain: String,
        qtype: Int,
        timeoutMs: Int
    ): DnsPacketCodec.DnsResponse? {
        val txId = random.nextInt(0x10000)
        val req = DnsPacketCodec.encodeQuery(domain, qtype, txId)
        return try {
            Socks5UdpTransport.openTcpTunnel(config, dnsServer, dnsPort, timeoutMs).use { sock ->
                val out = sock.getOutputStream()
                val framed = ByteArray(2 + req.size)
                framed[0] = ((req.size ushr 8) and 0xFF).toByte()
                framed[1] = (req.size and 0xFF).toByte()
                System.arraycopy(req, 0, framed, 2, req.size)
                out.write(framed)
                out.flush()

                val input = sock.getInputStream()
                val lenHdr = readExact(input, 2)
                val respLen = ((lenHdr[0].toInt() and 0xFF) shl 8) or (lenHdr[1].toInt() and 0xFF)
                if (respLen < 12 || respLen > 8192) return null
                val respBuf = readExact(input, respLen)
                DnsPacketCodec.parseResponse(respBuf, respLen, txId)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(buf, offset, count - offset)
            if (n < 0) throw EOFException("TCP DNS stream closed")
            offset += n
        }
        return buf
    }
}
