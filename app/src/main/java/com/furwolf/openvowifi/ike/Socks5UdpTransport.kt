package com.furwolf.openvowifi.ike

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SOCKS5 代理配置（用于经支持 UDP ASSOCIATE 的代理转发 ePDG IKEv2 / ESP-in-UDP 流量）。
 */
data class Socks5ProxyConfig(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = DEFAULT_PORT,
    val username: String = "",
    val password: String = "",
    val remoteDns: Boolean = false
) {
    val cleanHost: String
        get() = normalizeHost(host)

    val hasAuth: Boolean
        get() = username.isNotEmpty() || password.isNotEmpty()

    val isConfigured: Boolean
        get() = enabled && validateError() == null

    fun validateError(): String? {
        if (!enabled) return null
        val h = cleanHost
        if (h.isBlank()) return "已启用 SOCKS5 代理，但代理主机为空"
        if (h.any { it.isWhitespace() || it == '/' || it == '@' }) return "SOCKS5 代理主机格式无效"
        if (h.count { it == ':' } == 1) return "代理地址格式无效，请使用 host:port 或 socks5:// 链接"
        if (port !in 1..65535) return "SOCKS5 代理端口需在 1~65535 之间"
        if (username.toByteArray(Charsets.UTF_8).size > 255) return "SOCKS5 用户名不能超过 255 字节"
        if (password.toByteArray(Charsets.UTF_8).size > 255) return "SOCKS5 密码不能超过 255 字节"
        return null
    }

    /** 仅输出脱敏后的主机与端口，绝不暴露用户名与密码。 */
    fun displayEndpoint(): String {
        val h = cleanHost
        return if (h.contains(':')) "[$h]:$port" else "$h:$port"
    }

    companion object {
        const val DEFAULT_PORT = 1080

        data class EndpointParseResult(
            val config: Socks5ProxyConfig? = null,
            val extractedCredentials: Boolean = false,
            val extractedRemoteDns: Boolean = false,
            val error: String? = null
        )

        fun normalizeHost(raw: String): String {
            var s = raw.trim()
            if (s.startsWith("socks5h://", ignoreCase = true)) s = s.substring(10)
            else if (s.startsWith("socks5://", ignoreCase = true)) s = s.substring(9)
            if (s.startsWith("[") && s.endsWith("]") && s.length > 2) {
                s = s.substring(1, s.length - 1)
            }
            return s.trim()
        }

        /**
         * 统一解析单行代理输入，兼容：
         * - `socks5://[user[:pass]@]host[:port]` / `socks5h://...`
         * - `host:port`（如 `127.0.0.1:7890`、`uk.proxy.com:10808`）
         * - `[ipv6]:port`（如 `[::1]:7890`）
         * - 纯主机或纯 IPv6（默认端口 1080）
         */
        fun parseEndpointInput(
            raw: String,
            username: String = "",
            password: String = "",
            remoteDns: Boolean = false
        ): EndpointParseResult {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                return EndpointParseResult(error = "请输入代理地址，例如 127.0.0.1:7890")
            }
            if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
                return EndpointParseResult(error = "HTTP 代理不支持 UDP，请使用 SOCKS5 代理")
            }

            if (trimmed.startsWith("socks5://", ignoreCase = true) || trimmed.startsWith("socks5h://", ignoreCase = true)) {
                val uriParsed = parseSocksUriOrNull(trimmed)
                    ?: return EndpointParseResult(error = "SOCKS5 链接格式无效，示例 socks5://host:1080")
                val hasUriCreds = uriParsed.hasAuth
                val uriForcesRemoteDns = uriParsed.remoteDns
                val merged = uriParsed.copy(
                    username = if (hasUriCreds) uriParsed.username else username,
                    password = if (hasUriCreds) uriParsed.password else password,
                    remoteDns = if (uriForcesRemoteDns) true else remoteDns
                )
                merged.validateError()?.let { return EndpointParseResult(error = it) }
                return EndpointParseResult(
                    config = merged,
                    extractedCredentials = hasUriCreds,
                    extractedRemoteDns = uriForcesRemoteDns
                )
            }

            if (trimmed.any { it.isWhitespace() || it == '/' || it == '@' }) {
                return EndpointParseResult(error = "代理地址格式无效，请填 host:port 或 socks5:// 链接")
            }

            val parsedHost: String
            val parsedPort: Int
            if (trimmed.startsWith("[")) {
                val close = trimmed.indexOf(']')
                if (close <= 1) return EndpointParseResult(error = "IPv6 地址缺少闭合括号 ]")
                parsedHost = trimmed.substring(1, close).trim()
                val rest = trimmed.substring(close + 1)
                parsedPort = when {
                    rest.isEmpty() -> DEFAULT_PORT
                    rest.startsWith(":") -> {
                        val p = rest.substring(1).toIntOrNull()
                            ?: return EndpointParseResult(error = "端口格式无效")
                        p
                    }
                    else -> return EndpointParseResult(error = "IPv6 地址后仅可跟 :端口")
                }
            } else {
                val firstColon = trimmed.indexOf(':')
                val lastColon = trimmed.lastIndexOf(':')
                if (firstColon >= 0 && firstColon == lastColon) {
                    parsedHost = trimmed.substring(0, firstColon).trim()
                    val portStr = trimmed.substring(firstColon + 1).trim()
                    if (parsedHost.isEmpty()) return EndpointParseResult(error = "缺少代理主机或 IP")
                    parsedPort = portStr.toIntOrNull()
                        ?: return EndpointParseResult(error = "端口格式无效（需为 1~65535 数字）")
                } else {
                    // 纯域名、IPv4 或未加括号的 IPv6（含多个冒号）
                    parsedHost = trimmed
                    parsedPort = DEFAULT_PORT
                }
            }

            val cfg = Socks5ProxyConfig(
                enabled = true,
                host = parsedHost,
                port = parsedPort,
                username = username,
                password = password,
                remoteDns = remoteDns
            )
            cfg.validateError()?.let { return EndpointParseResult(error = it) }
            return EndpointParseResult(config = cfg, extractedCredentials = false)
        }

        /**
         * 解析粘贴的 `socks5://[user[:pass]@]host[:port]` 或 `socks5h://...` URI，
         * 便于在配置页一键粘贴代理串；非 URI 输入返回 null。
         */
        fun parseSocksUriOrNull(raw: String): Socks5ProxyConfig? {
            val trimmed = raw.trim()
            val isRemoteDnsUri = trimmed.startsWith("socks5h://", ignoreCase = true)
            val body = when {
                isRemoteDnsUri -> trimmed.substring(10)
                trimmed.startsWith("socks5://", ignoreCase = true) -> trimmed.substring(9)
                else -> return null
            }.substringBefore('/').trim()
            if (body.isEmpty()) return null

            var user = ""
            var pass = ""
            val hostPort: String
            val atIdx = body.lastIndexOf('@')
            if (atIdx >= 0) {
                val userInfo = body.substring(0, atIdx)
                hostPort = body.substring(atIdx + 1)
                val colon = userInfo.indexOf(':')
                if (colon >= 0) {
                    user = userInfo.substring(0, colon)
                    pass = userInfo.substring(colon + 1)
                } else {
                    user = userInfo
                }
            } else {
                hostPort = body
            }
            if (hostPort.isEmpty()) return null

            val parsedHost: String
            val parsedPort: Int
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                if (close <= 1) return null
                parsedHost = hostPort.substring(1, close)
                val rest = hostPort.substring(close + 1)
                parsedPort = when {
                    rest.isEmpty() -> DEFAULT_PORT
                    rest.startsWith(":") -> rest.substring(1).toIntOrNull() ?: return null
                    else -> return null
                }
            } else {
                val firstColon = hostPort.indexOf(':')
                val lastColon = hostPort.lastIndexOf(':')
                if (firstColon >= 0 && firstColon == lastColon) {
                    parsedHost = hostPort.substring(0, firstColon)
                    parsedPort = hostPort.substring(firstColon + 1).toIntOrNull() ?: return null
                } else {
                    parsedHost = hostPort
                    parsedPort = DEFAULT_PORT
                }
            }
            if (parsedHost.isBlank() || parsedPort !in 1..65535) return null
            return Socks5ProxyConfig(
                enabled = true,
                host = parsedHost.trim(),
                port = parsedPort,
                username = user,
                password = pass,
                remoteDns = isRemoteDnsUri
            )
        }
    }
}

data class ReceivedDatagram(
    val length: Int,
    val sourceAddr: InetAddress?,
    val sourcePort: Int,
    val sourceHost: String? = sourceAddr?.hostAddress
)

/**
 * 统一的 UDP 收发传输抽象：屏蔽直连 DatagramSocket 与 SOCKS5 UDP ASSOCIATE 封装差异。
 */
interface UdpTransport : Closeable {
    val isClosed: Boolean
    val isProxied: Boolean
    val localAddress: InetAddress
    val localPort: Int
    val routeSummary: String

    fun setSoTimeout(timeoutMs: Int)
    fun send(data: ByteArray, length: Int = data.size, targetAddr: InetAddress, targetPort: Int)
    fun sendToHost(data: ByteArray, length: Int = data.size, targetHost: String, targetPort: Int) {
        val addr = DnsPacketCodec.parseIpLiteralOrNull(targetHost) ?: InetAddress.getByName(targetHost)
        send(data, length, addr, targetPort)
    }
    fun receive(buffer: ByteArray): ReceivedDatagram
}

/**
 * 直连 UDP 传输（封装标准 DatagramSocket，兼容单元测试用的内存 FixtureSocket）。
 */
class DirectUdpTransport(
    private val socket: DatagramSocket = DatagramSocket(),
    probeRemote: InetAddress? = null
) : UdpTransport {

    override val isClosed: Boolean
        get() = socket.isClosed

    override val isProxied: Boolean = false

    override val localAddress: InetAddress = probeRemote?.let(::resolveLocalAddressFor)
        ?: socket.localAddress
        ?: InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))

    override val localPort: Int
        get() = socket.localPort

    override val routeSummary: String
        get() = "${localAddress.hostAddress}:$localPort"

    override fun setSoTimeout(timeoutMs: Int) {
        socket.soTimeout = timeoutMs
    }

    override fun send(data: ByteArray, length: Int, targetAddr: InetAddress, targetPort: Int) {
        socket.send(DatagramPacket(data, 0, length, targetAddr, targetPort))
    }

    override fun receive(buffer: ByteArray): ReceivedDatagram {
        val dp = DatagramPacket(buffer, buffer.size)
        socket.receive(dp)
        return ReceivedDatagram(dp.length, dp.address, dp.port)
    }

    override fun close() {
        socket.close()
    }

    companion object {
        fun resolveLocalAddressFor(remote: InetAddress): InetAddress {
            val probe = DatagramSocket()
            return try {
                probe.connect(remote, 500)
                probe.localAddress ?: InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
            } catch (_: Throwable) {
                InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
            } finally {
                probe.close()
            }
        }
    }
}

class Socks5ProtocolException(message: String, cause: Throwable? = null) : IOException(message, cause)

/**
 * RFC 1928 / RFC 1929 SOCKS5 UDP 报文编解码与错误码辅助。
 */
internal object Socks5Codec {
    const val VERSION = 0x05
    const val METHOD_NO_AUTH = 0x00
    const val METHOD_USER_PASS = 0x02
    const val METHOD_NO_ACCEPTABLE = 0xFF
    const val USERPASS_VERSION = 0x01

    const val CMD_CONNECT = 0x01
    const val CMD_UDP_ASSOCIATE = 0x03

    const val ATYP_IPV4 = 0x01
    const val ATYP_DOMAIN = 0x03
    const val ATYP_IPV6 = 0x04

    data class DecodedUdpPacket(
        val sourceAddr: InetAddress?,
        val sourceHost: String?,
        val sourcePort: Int,
        val payloadOffset: Int,
        val payloadLength: Int
    )

    fun encodeUdpRequest(
        targetAddr: InetAddress,
        targetPort: Int,
        payload: ByteArray,
        length: Int = payload.size
    ): ByteArray {
        require(targetPort in 1..65535) { "Invalid UDP target port: $targetPort" }
        require(length in 0..payload.size) { "Invalid payload length: $length" }
        val addrBytes = targetAddr.address
        val atyp = when {
            targetAddr is Inet4Address && addrBytes.size == 4 -> ATYP_IPV4
            targetAddr is Inet6Address && addrBytes.size == 16 -> ATYP_IPV6
            else -> throw IllegalArgumentException("Unsupported target InetAddress: $targetAddr")
        }
        val headerLen = 4 + addrBytes.size + 2
        val out = ByteArray(headerLen + length)
        out[0] = 0x00
        out[1] = 0x00
        out[2] = 0x00 // FRAG = 0
        out[3] = atyp.toByte()
        System.arraycopy(addrBytes, 0, out, 4, addrBytes.size)
        val portOffset = 4 + addrBytes.size
        out[portOffset] = ((targetPort ushr 8) and 0xFF).toByte()
        out[portOffset + 1] = (targetPort and 0xFF).toByte()
        System.arraycopy(payload, 0, out, headerLen, length)
        return out
    }

    fun encodeUdpRequestByDomain(
        domain: String,
        targetPort: Int,
        payload: ByteArray,
        length: Int = payload.size
    ): ByteArray {
        require(targetPort in 1..65535) { "Invalid UDP target port: $targetPort" }
        require(length in 0..payload.size) { "Invalid payload length: $length" }
        val domainBytes = domain.toByteArray(Charsets.US_ASCII)
        require(domainBytes.size in 1..255) { "Invalid domain length: ${domainBytes.size}" }
        val headerLen = 4 + 1 + domainBytes.size + 2
        val out = ByteArray(headerLen + length)
        out[0] = 0x00
        out[1] = 0x00
        out[2] = 0x00
        out[3] = ATYP_DOMAIN.toByte()
        out[4] = domainBytes.size.toByte()
        System.arraycopy(domainBytes, 0, out, 5, domainBytes.size)
        val portOffset = 5 + domainBytes.size
        out[portOffset] = ((targetPort ushr 8) and 0xFF).toByte()
        out[portOffset + 1] = (targetPort and 0xFF).toByte()
        System.arraycopy(payload, 0, out, headerLen, length)
        return out
    }

    /**
     * 解码 SOCKS5 UDP 响应头。
     * 按 RFC 1928 §7：不支持分片重组的实现必须丢弃 FRAG != 0 的报文，此处返回 null。
     */
    fun decodeUdpResponse(raw: ByteArray, length: Int): DecodedUdpPacket? {
        if (length < 7 || length > raw.size) return null
        if (raw[0].toInt() != 0 || raw[1].toInt() != 0) return null
        if (raw[2].toInt() != 0) return null // FRAG != 0 -> drop

        return when (raw[3].toInt() and 0xFF) {
            ATYP_IPV4 -> {
                if (length < 10) return null
                val addr = InetAddress.getByAddress(raw.copyOfRange(4, 8))
                val port = ((raw[8].toInt() and 0xFF) shl 8) or (raw[9].toInt() and 0xFF)
                DecodedUdpPacket(addr, addr.hostAddress, port, 10, length - 10)
            }
            ATYP_IPV6 -> {
                if (length < 22) return null
                val addr = InetAddress.getByAddress(raw.copyOfRange(4, 20))
                val port = ((raw[20].toInt() and 0xFF) shl 8) or (raw[21].toInt() and 0xFF)
                DecodedUdpPacket(addr, addr.hostAddress, port, 22, length - 22)
            }
            ATYP_DOMAIN -> {
                if (length < 7) return null
                val dlen = raw[4].toInt() and 0xFF
                val headerLen = 5 + dlen + 2
                if (dlen == 0 || length < headerLen) return null
                val host = String(raw, 5, dlen, Charsets.US_ASCII)
                val portOff = 5 + dlen
                val port = ((raw[portOff].toInt() and 0xFF) shl 8) or (raw[portOff + 1].toInt() and 0xFF)
                DecodedUdpPacket(null, host, port, headerLen, length - headerLen)
            }
            else -> null
        }
    }

    fun resolveEffectiveRelayAddress(bndAddr: InetAddress, tcpRemoteAddr: InetAddress): InetAddress = when {
        bndAddr.isAnyLocalAddress -> tcpRemoteAddr
        bndAddr.isLoopbackAddress && !tcpRemoteAddr.isLoopbackAddress -> tcpRemoteAddr
        else -> bndAddr
    }

    fun replyCodeDescription(rep: Int): String = when (rep) {
        0x00 -> "成功"
        0x01 -> "代理服务器内部错误 (0x01)"
        0x02 -> "规则不允许该连接 (0x02)"
        0x03 -> "网络不可达 (0x03)"
        0x04 -> "目标主机不可达 (0x04)"
        0x05 -> "目标拒绝连接 (0x05)"
        0x06 -> "TTL 超时 (0x06)"
        0x07 -> "代理不支持该命令/未开启 UDP ASSOCIATE (0x07)"
        0x08 -> "不支持的地址类型 (0x08)"
        else -> "未知 SOCKS5 错误码 (0x${rep.toString(16)})"
    }
}

/**
 * RFC 1928 / RFC 1929 SOCKS5 UDP ASSOCIATE 传输实现。
 *
 * 维护一条长驻 TCP 控制连接（协议规定 TCP 断开即终止 UDP 关联），并自动在
 * 发送/接收 UDP 数据报时封装/解封 SOCKS5 UDP 头部。
 */
class Socks5UdpTransport private constructor(
    private val controlSocket: Socket,
    private val udpSocket: DatagramSocket,
    val relayAddress: InetAddress,
    val relayPort: Int,
    private val proxyEndpointLabel: String,
    private val authEnabled: Boolean,
    private val remoteDnsEnabled: Boolean
) : UdpTransport {

    private val closed = AtomicBoolean(false)
    @Volatile private var controlDropReason: String? = null
    @Volatile private var configuredTimeoutMs: Int = 0
    private val rxLock = Any()
    private var rxBuffer = ByteArray(8500)

    override val isClosed: Boolean
        get() = closed.get() || udpSocket.isClosed

    override val isProxied: Boolean = true

    override val localAddress: InetAddress =
        controlSocket.localAddress?.takeUnless { it.isAnyLocalAddress }
            ?: udpSocket.localAddress
            ?: InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))

    override val localPort: Int
        get() = udpSocket.localPort

    override val routeSummary: String
        get() {
            val relayText = relayAddress.hostAddress.orEmpty().let {
                if (it.contains(':')) "[$it]:$relayPort" else "$it:$relayPort"
            }
            val authText = if (authEnabled) "认证=用户名密码" else "认证=无"
            val modeText = if (remoteDnsEnabled) ", 域名直传" else ""
            return "SOCKS5 $proxyEndpointLabel -> UDP Relay $relayText ($authText$modeText)"
        }

    init {
        startControlMonitor()
    }

    private fun startControlMonitor() {
        Thread({
            try {
                val input = controlSocket.getInputStream()
                val sink = ByteArray(64)
                while (!closed.get()) {
                    val n = input.read(sink)
                    if (n < 0) break
                }
            } catch (_: IOException) {
                // 控制连接异常断开，走下方统一清理
            } finally {
                if (closed.compareAndSet(false, true)) {
                    controlDropReason = "SOCKS5 控制连接已断开"
                    runCatching { udpSocket.close() }
                    runCatching { controlSocket.close() }
                }
            }
        }, "SESTK-Socks5Ctrl").apply {
            isDaemon = true
            start()
        }
    }

    override fun setSoTimeout(timeoutMs: Int) {
        configuredTimeoutMs = timeoutMs.coerceAtLeast(0)
        udpSocket.soTimeout = configuredTimeoutMs
    }

    override fun send(data: ByteArray, length: Int, targetAddr: InetAddress, targetPort: Int) {
        if (isClosed) {
            throw SocketException(controlDropReason ?: "SOCKS5 UDP 通道已关闭")
        }
        val framed = Socks5Codec.encodeUdpRequest(targetAddr, targetPort, data, length)
        udpSocket.send(DatagramPacket(framed, framed.size, relayAddress, relayPort))
    }

    override fun sendToHost(data: ByteArray, length: Int, targetHost: String, targetPort: Int) {
        if (isClosed) {
            throw SocketException(controlDropReason ?: "SOCKS5 UDP 通道已关闭")
        }
        val literal = DnsPacketCodec.parseIpLiteralOrNull(targetHost)
        val framed = if (literal != null) {
            Socks5Codec.encodeUdpRequest(literal, targetPort, data, length)
        } else {
            Socks5Codec.encodeUdpRequestByDomain(targetHost.trim(), targetPort, data, length)
        }
        udpSocket.send(DatagramPacket(framed, framed.size, relayAddress, relayPort))
    }

    override fun receive(buffer: ByteArray): ReceivedDatagram {
        synchronized(rxLock) {
            val neededSize = buffer.size + 300
            if (rxBuffer.size < neededSize) {
                rxBuffer = ByteArray(neededSize)
            }
            val timeout = configuredTimeoutMs
            val deadlineNs = if (timeout > 0) System.nanoTime() + timeout * 1_000_000L else Long.MAX_VALUE
            while (true) {
                if (isClosed) {
                    throw SocketException(controlDropReason ?: "SOCKS5 UDP 通道已关闭")
                }
                if (timeout > 0) {
                    val remainMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).toInt()
                    if (remainMs <= 0) throw SocketTimeoutException("SOCKS5 UDP receive timed out")
                    udpSocket.soTimeout = remainMs.coerceAtLeast(1)
                } else {
                    udpSocket.soTimeout = 0
                }
                val dp = DatagramPacket(rxBuffer, rxBuffer.size)
                udpSocket.receive(dp)
                val decoded = Socks5Codec.decodeUdpResponse(rxBuffer, dp.length) ?: continue
                val copyLen = minOf(decoded.payloadLength, buffer.size)
                System.arraycopy(rxBuffer, decoded.payloadOffset, buffer, 0, copyLen)
                return ReceivedDatagram(copyLen, decoded.sourceAddr, decoded.sourcePort, decoded.sourceHost)
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { udpSocket.close() }
            runCatching { controlSocket.close() }
        } else {
            runCatching { udpSocket.close() }
            runCatching { controlSocket.close() }
        }
    }

    companion object {
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 8_000

        /**
         * 建立 SOCKS5 TCP 控制连接并协商 UDP ASSOCIATE。
         */
        fun connect(
            config: Socks5ProxyConfig,
            connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS
        ): Socks5UdpTransport {
            config.validateError()?.let { throw Socks5ProtocolException(it) }
            val tcp = Socket()
            var udp: DatagramSocket? = null
            try {
                tcp.tcpNoDelay = true
                tcp.keepAlive = true
                tcp.connect(InetSocketAddress(config.cleanHost, config.port), connectTimeoutMs)
                tcp.soTimeout = connectTimeoutMs

                negotiateAuth(tcp, config)
                val (bndAddr, bndPort) = sendCommand(
                    tcp = tcp,
                    cmd = Socks5Codec.CMD_UDP_ASSOCIATE,
                    targetAddr = if (tcp.inetAddress is Inet6Address) {
                        InetAddress.getByAddress(ByteArray(16))
                    } else {
                        InetAddress.getByAddress(ByteArray(4))
                    },
                    targetPort = 0
                )
                if (bndPort !in 1..65535) {
                    throw Socks5ProtocolException("SOCKS5 UDP ASSOCIATE 返回无效中继端口: $bndPort")
                }
                val relayAddr = Socks5Codec.resolveEffectiveRelayAddress(bndAddr, tcp.inetAddress)
                udp = DatagramSocket()
                tcp.soTimeout = 0
                return Socks5UdpTransport(
                    controlSocket = tcp,
                    udpSocket = udp,
                    relayAddress = relayAddr,
                    relayPort = bndPort,
                    proxyEndpointLabel = config.displayEndpoint(),
                    authEnabled = config.hasAuth,
                    remoteDnsEnabled = config.remoteDns
                )
            } catch (e: Throwable) {
                runCatching { udp?.close() }
                runCatching { tcp.close() }
                if (e is Socks5ProtocolException) throw e
                throw Socks5ProtocolException(
                    "连接 SOCKS5 代理 (${config.displayEndpoint()}) 失败: ${e.javaClass.simpleName}: ${e.message}",
                    e
                )
            }
        }

        /**
         * 通过 SOCKS5 TCP CONNECT 建立一次性隧道（用于代理侧 TCP DNS 兜底）。
         */
        fun openTcpTunnel(
            config: Socks5ProxyConfig,
            targetAddr: InetAddress,
            targetPort: Int,
            timeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS
        ): Socket {
            config.validateError()?.let { throw Socks5ProtocolException(it) }
            val tcp = Socket()
            try {
                tcp.tcpNoDelay = true
                tcp.connect(InetSocketAddress(config.cleanHost, config.port), timeoutMs)
                tcp.soTimeout = timeoutMs
                negotiateAuth(tcp, config)
                sendCommand(tcp, Socks5Codec.CMD_CONNECT, targetAddr, targetPort)
                return tcp
            } catch (e: Throwable) {
                runCatching { tcp.close() }
                if (e is Socks5ProtocolException) throw e
                throw Socks5ProtocolException(
                    "SOCKS5 TCP CONNECT 失败 (${config.displayEndpoint()}): ${e.javaClass.simpleName}: ${e.message}",
                    e
                )
            }
        }

        private fun negotiateAuth(tcp: Socket, config: Socks5ProxyConfig) {
            val out = tcp.getOutputStream()
            val input = tcp.getInputStream()
            val method = if (config.hasAuth) Socks5Codec.METHOD_USER_PASS else Socks5Codec.METHOD_NO_AUTH
            out.write(byteArrayOf(Socks5Codec.VERSION.toByte(), 0x01, method.toByte()))
            out.flush()

            val greetingResp = readExact(input, 2)
            val ver = greetingResp[0].toInt() and 0xFF
            val chosen = greetingResp[1].toInt() and 0xFF
            if (ver != Socks5Codec.VERSION) {
                throw Socks5ProtocolException("非 SOCKS5 服务端响应 (VER=$ver)")
            }
            if (chosen == Socks5Codec.METHOD_NO_ACCEPTABLE) {
                val hint = if (config.hasAuth) {
                    "SOCKS5 代理不接受用户名/密码认证方式"
                } else {
                    "SOCKS5 代理要求认证，请填写用户名和密码"
                }
                throw Socks5ProtocolException(hint)
            }
            if (chosen != method) {
                throw Socks5ProtocolException("SOCKS5 代理返回非预期认证方式: 0x${chosen.toString(16)}")
            }

            if (chosen == Socks5Codec.METHOD_USER_PASS) {
                val userBytes = config.username.toByteArray(Charsets.UTF_8)
                val passBytes = config.password.toByteArray(Charsets.UTF_8)
                val authReq = ByteArrayOutputStream(3 + userBytes.size + passBytes.size)
                authReq.write(Socks5Codec.USERPASS_VERSION)
                authReq.write(userBytes.size)
                authReq.write(userBytes)
                authReq.write(passBytes.size)
                authReq.write(passBytes)
                out.write(authReq.toByteArray())
                out.flush()

                val authResp = readExact(input, 2)
                val authStatus = authResp[1].toInt() and 0xFF
                if (authStatus != 0x00) {
                    throw Socks5ProtocolException("SOCKS5 用户名或密码认证失败 (status=0x${authStatus.toString(16)})")
                }
            }
        }

        private fun sendCommand(
            tcp: Socket,
            cmd: Int,
            targetAddr: InetAddress,
            targetPort: Int
        ): Pair<InetAddress, Int> {
            val out = tcp.getOutputStream()
            val input = tcp.getInputStream()
            val addrBytes = targetAddr.address
            val atyp = when {
                targetAddr is Inet4Address && addrBytes.size == 4 -> Socks5Codec.ATYP_IPV4
                targetAddr is Inet6Address && addrBytes.size == 16 -> Socks5Codec.ATYP_IPV6
                else -> throw Socks5ProtocolException("不支持的 SOCKS5 地址类型: $targetAddr")
            }

            val req = ByteArray(4 + addrBytes.size + 2)
            req[0] = Socks5Codec.VERSION.toByte()
            req[1] = cmd.toByte()
            req[2] = 0x00
            req[3] = atyp.toByte()
            System.arraycopy(addrBytes, 0, req, 4, addrBytes.size)
            req[4 + addrBytes.size] = ((targetPort ushr 8) and 0xFF).toByte()
            req[5 + addrBytes.size] = (targetPort and 0xFF).toByte()
            out.write(req)
            out.flush()

            val hdr = readExact(input, 4)
            val ver = hdr[0].toInt() and 0xFF
            val rep = hdr[1].toInt() and 0xFF
            val respAtyp = hdr[3].toInt() and 0xFF
            if (ver != Socks5Codec.VERSION) {
                throw Socks5ProtocolException("SOCKS5 响应版本异常 (VER=$ver)")
            }
            if (rep != 0x00) {
                throw Socks5ProtocolException("SOCKS5 命令被拒绝: ${Socks5Codec.replyCodeDescription(rep)}")
            }

            val bndAddr = when (respAtyp) {
                Socks5Codec.ATYP_IPV4 -> InetAddress.getByAddress(readExact(input, 4))
                Socks5Codec.ATYP_IPV6 -> InetAddress.getByAddress(readExact(input, 16))
                Socks5Codec.ATYP_DOMAIN -> {
                    val dlen = readExact(input, 1)[0].toInt() and 0xFF
                    val domain = String(readExact(input, dlen), Charsets.US_ASCII)
                    InetAddress.getByName(domain)
                }
                else -> throw Socks5ProtocolException("SOCKS5 响应包含未知地址类型: $respAtyp")
            }
            val portBytes = readExact(input, 2)
            val bndPort = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
            return bndAddr to bndPort
        }

        private fun readExact(input: InputStream, count: Int): ByteArray {
            val buf = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val n = input.read(buf, offset, count - offset)
                if (n < 0) throw EOFException("SOCKS5 代理提前关闭连接")
                offset += n
            }
            return buf
        }
    }
}
