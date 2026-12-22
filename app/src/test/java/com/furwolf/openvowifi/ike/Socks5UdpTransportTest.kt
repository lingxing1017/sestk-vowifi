package com.furwolf.openvowifi.ike

import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Socks5UdpTransportTest {

    @Test
    fun configValidationAndUriParsingWork() {
        val uri = Socks5ProxyConfig.parseSocksUriOrNull("socks5://uk-user:s3cr3t@proxy.example.com:10808")
        assertNotNull(uri)
        assertTrue(uri!!.enabled)
        assertEquals("proxy.example.com", uri.cleanHost)
        assertEquals(10808, uri.port)
        assertEquals("uk-user", uri.username)
        assertEquals("s3cr3t", uri.password)
        assertEquals("proxy.example.com:10808", uri.displayEndpoint())
        assertFalse(uri.displayEndpoint().contains("uk-user"))
        assertFalse(uri.displayEndpoint().contains("s3cr3t"))

        val v6 = Socks5ProxyConfig.parseSocksUriOrNull("socks5h://[::1]:7890")
        assertNotNull(v6)
        assertEquals("::1", v6!!.cleanHost)
        assertEquals(7890, v6.port)
        assertTrue(v6.remoteDns)
        assertEquals("[::1]:7890", v6.displayEndpoint())
        assertFalse(uri.remoteDns)

        assertNull(Socks5ProxyConfig.parseSocksUriOrNull("127.0.0.1:7890"))
        assertNotNull(Socks5ProxyConfig(enabled = true, host = "127.0.0.1:7890", port = 1080).validateError())
        assertNull(Socks5ProxyConfig(enabled = true, host = "::1", port = 1080).validateError())
        assertNotNull(Socks5ProxyConfig(enabled = true, host = "", port = 1080).validateError())
        assertNotNull(Socks5ProxyConfig(enabled = true, host = "127.0.0.1", port = 0).validateError())
        assertNotNull(Socks5ProxyConfig(enabled = true, host = "127.0.0.1", port = 70000).validateError())
        assertNull(Socks5ProxyConfig(enabled = false, host = "", port = 0).validateError())
    }

    @Test
    fun mergedEndpointParserHandlesHostPortIpv6AndSocksUri() {
        val hp = Socks5ProxyConfig.parseEndpointInput("192.168.31.90:7890")
        assertNull(hp.error)
        assertEquals("192.168.31.90", hp.config?.cleanHost)
        assertEquals(7890, hp.config?.port)
        assertFalse(hp.extractedCredentials)

        val bare = Socks5ProxyConfig.parseEndpointInput("uk.proxy.example", username = "u", password = "p")
        assertNull(bare.error)
        assertEquals("uk.proxy.example", bare.config?.cleanHost)
        assertEquals(1080, bare.config?.port)
        assertEquals("u", bare.config?.username)
        assertEquals("p", bare.config?.password)

        val v6 = Socks5ProxyConfig.parseEndpointInput("[2001:db8::1]:10808")
        assertNull(v6.error)
        assertEquals("2001:db8::1", v6.config?.cleanHost)
        assertEquals(10808, v6.config?.port)

        val uri = Socks5ProxyConfig.parseEndpointInput("socks5://alice:sec@gb.example:9000", remoteDns = true)
        assertNull(uri.error)
        assertTrue(uri.extractedCredentials)
        assertFalse(uri.extractedRemoteDns)
        assertEquals("gb.example", uri.config?.cleanHost)
        assertEquals(9000, uri.config?.port)
        assertEquals("alice", uri.config?.username)
        assertEquals("sec", uri.config?.password)
        assertEquals(true, uri.config?.remoteDns)

        val uriH = Socks5ProxyConfig.parseEndpointInput("socks5h://gb.example:9000", remoteDns = false)
        assertNull(uriH.error)
        assertFalse(uriH.extractedCredentials)
        assertTrue(uriH.extractedRemoteDns)
        assertEquals(true, uriH.config?.remoteDns)

        assertNotNull(Socks5ProxyConfig.parseEndpointInput("http://127.0.0.1:7890").error)
        assertNotNull(Socks5ProxyConfig.parseEndpointInput("127.0.0.1:99999").error)
        assertNotNull(Socks5ProxyConfig.parseEndpointInput(":7890").error)
        assertNotNull(Socks5ProxyConfig.parseEndpointInput("").error)
    }

    @Test
    fun udpCodecRoundTripsIpv4Ipv6AndDropsFragmentedOrTruncated() {
        val v4 = InetAddress.getByAddress(byteArrayOf(178.toByte(), 250.toByte(), 1, 2))
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val encodedV4 = Socks5Codec.encodeUdpRequest(v4, 4500, payload)
        assertEquals(10 + payload.size, encodedV4.size)
        val decodedV4 = Socks5Codec.decodeUdpResponse(encodedV4, encodedV4.size)
        assertNotNull(decodedV4)
        assertEquals(v4, decodedV4!!.sourceAddr)
        assertEquals(4500, decodedV4.sourcePort)
        assertArrayEquals(payload, encodedV4.copyOfRange(decodedV4.payloadOffset, decodedV4.payloadOffset + decodedV4.payloadLength))

        val v6 = InetAddress.getByName("2001:db8::1234")
        val encodedV6 = Socks5Codec.encodeUdpRequest(v6, 500, payload)
        assertEquals(22 + payload.size, encodedV6.size)
        val decodedV6 = Socks5Codec.decodeUdpResponse(encodedV6, encodedV6.size)
        assertNotNull(decodedV6)
        assertEquals(v6, decodedV6!!.sourceAddr)
        assertEquals(500, decodedV6.sourcePort)
        assertArrayEquals(payload, encodedV6.copyOfRange(decodedV6.payloadOffset, decodedV6.payloadOffset + decodedV6.payloadLength))

        val encodedDomain = Socks5Codec.encodeUdpRequestByDomain("epdg.example.org", 500, payload)
        val decodedDomain = Socks5Codec.decodeUdpResponse(encodedDomain, encodedDomain.size)
        assertNotNull(decodedDomain)
        assertNull(decodedDomain!!.sourceAddr)
        assertEquals("epdg.example.org", decodedDomain.sourceHost)
        assertEquals(500, decodedDomain.sourcePort)

        // FRAG != 0 must be dropped per RFC 1928 §7
        val fragmented = encodedV4.copyOf().also { it[2] = 0x01 }
        assertNull(Socks5Codec.decodeUdpResponse(fragmented, fragmented.size))
        // Truncated packet must be dropped
        assertNull(Socks5Codec.decodeUdpResponse(encodedV4, 9))
    }

    @Test
    fun resolveEffectiveRelaySubstitutesAnyAndRemoteLoopback() {
        val remoteProxy = InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 10))
        val anyV4 = InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0))
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val dedicatedRelay = InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 20))

        assertEquals(remoteProxy, Socks5Codec.resolveEffectiveRelayAddress(anyV4, remoteProxy))
        assertEquals(remoteProxy, Socks5Codec.resolveEffectiveRelayAddress(loopback, remoteProxy))
        assertEquals(loopback, Socks5Codec.resolveEffectiveRelayAddress(loopback, loopback))
        assertEquals(dedicatedRelay, Socks5Codec.resolveEffectiveRelayAddress(dedicatedRelay, remoteProxy))
    }

    @Test
    fun udpAssociateNoAuthRelaysPacketsAndSubstitutesAnyBindAddress() {
        MockSocks5Server(
            requireUser = null,
            requirePass = null,
            advertiseAnyBindAddr = true
        ).use { server ->
            val cfg = Socks5ProxyConfig(enabled = true, host = "127.0.0.1", port = server.tcpPort)
            Socks5UdpTransport.connect(cfg).use { transport ->
                assertTrue(transport.isProxied)
                assertEquals(InetAddress.getByName("127.0.0.1"), transport.relayAddress)
                assertEquals(server.udpPort, transport.relayPort)
                assertTrue(transport.routeSummary.contains("127.0.0.1:${server.tcpPort}"))

                transport.setSoTimeout(2_000)
                val target = InetAddress.getByAddress(byteArrayOf(88, 82, 11, 208.toByte()))
                val msg = "IKE_SA_INIT_TEST".toByteArray()
                transport.send(msg, msg.size, target, 500)

                val rx = ByteArray(1024)
                val received = transport.receive(rx)
                assertEquals(target, received.sourceAddr)
                assertEquals(500, received.sourcePort)
                assertArrayEquals("ECHO:".toByteArray() + msg, rx.copyOf(received.length))
            }
        }
    }

    @Test
    fun udpAssociateWithUserPassAuthSucceedsAndRejectsWrongPassword() {
        MockSocks5Server(requireUser = "uk-zone", requirePass = "pass123").use { server ->
            val badCfg = Socks5ProxyConfig(
                enabled = true,
                host = "127.0.0.1",
                port = server.tcpPort,
                username = "uk-zone",
                password = "wrong"
            )
            try {
                Socks5UdpTransport.connect(badCfg).close()
                fail("Expected authentication failure")
            } catch (e: Socks5ProtocolException) {
                assertTrue(e.message.orEmpty().contains("认证失败"))
                assertFalse(e.message.orEmpty().contains("wrong"))
            }

            val okCfg = badCfg.copy(password = "pass123")
            Socks5UdpTransport.connect(okCfg).use { transport ->
                assertTrue(transport.routeSummary.contains("认证=用户名密码"))
                assertFalse(transport.routeSummary.contains("uk-zone"))
                assertFalse(transport.routeSummary.contains("pass123"))

                transport.setSoTimeout(2_000)
                val target = InetAddress.getByAddress(byteArrayOf(131.toByte(), 226.toByte(), 72, 137.toByte()))
                val payload = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x11, 0x22)
                transport.send(payload, payload.size, target, 4500)
                val rx = ByteArray(256)
                val received = transport.receive(rx)
                assertEquals(4500, received.sourcePort)
                assertArrayEquals("ECHO:".toByteArray() + payload, rx.copyOf(received.length))
            }
        }
    }

    @Test
    fun udpAssociateRejectedCommandReportsClearError() {
        MockSocks5Server(udpReplyCode = 0x07).use { server ->
            val cfg = Socks5ProxyConfig(enabled = true, host = "127.0.0.1", port = server.tcpPort)
            try {
                Socks5UdpTransport.connect(cfg).close()
                fail("Expected UDP ASSOCIATE rejection")
            } catch (e: Socks5ProtocolException) {
                assertTrue(e.message.orEmpty().contains("0x07"))
            }
        }
    }

    @Test
    fun closingServerControlSocketTerminatesUdpTransport() {
        MockSocks5Server().use { server ->
            val cfg = Socks5ProxyConfig(enabled = true, host = "127.0.0.1", port = server.tcpPort)
            Socks5UdpTransport.connect(cfg).use { transport ->
                assertTrue(server.controlAccepted.await(2, TimeUnit.SECONDS))
                transport.setSoTimeout(3_000)
                server.dropControlConnection()

                val deadline = System.currentTimeMillis() + 2_000
                while (!transport.isClosed && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20)
                }
                assertTrue("Expected transport to close when control TCP closes", transport.isClosed)
                try {
                    transport.send(byteArrayOf(1, 2), 2, InetAddress.getLoopbackAddress(), 4500)
                    fail("Expected SocketException after control connection drop")
                } catch (_: SocketException) {
                    // expected
                }
            }
        }
    }

    @Test
    fun sendToHostUsesSocks5DomainAtypAndHandlesDomainResponse() {
        val observedDomains = mutableListOf<Pair<String, Int>>()
        MockSocks5Server(
            udpDomainHandler = { host, port, payload ->
                observedDomains.add(host to port)
                "DOMAIN_OK:".toByteArray() + payload
            }
        ).use { server ->
            val cfg = Socks5ProxyConfig(enabled = true, host = "127.0.0.1", port = server.tcpPort, remoteDns = true)
            Socks5UdpTransport.connect(cfg).use { transport ->
                assertTrue(transport.routeSummary.contains("域名直传"))
                transport.setSoTimeout(2_000)
                val targetDomain = "epdg.epc.mnc020.mcc234.pub.3gppnetwork.org"
                val payload = "IKE_INIT_DOMAIN".toByteArray()
                transport.sendToHost(payload, payload.size, targetDomain, 500)

                val rx = ByteArray(1024)
                val recv = transport.receive(rx)
                assertEquals(listOf(targetDomain to 500), observedDomains)
                assertEquals(targetDomain, recv.sourceHost)
                assertEquals(500, recv.sourcePort)
                assertArrayEquals("DOMAIN_OK:".toByteArray() + payload, rx.copyOf(recv.length))
            }
        }
    }

    internal class MockSocks5Server(
        private val requireUser: String? = null,
        private val requirePass: String? = null,
        private val advertiseAnyBindAddr: Boolean = false,
        private val udpReplyCode: Int = 0x00,
        private val udpHandler: ((targetAddr: InetAddress, targetPort: Int, payload: ByteArray) -> ByteArray?)? = null,
        private val udpDomainHandler: ((targetHost: String, targetPort: Int, payload: ByteArray) -> ByteArray?)? = null,
        private val tcpConnectHandler: ((targetAddr: InetAddress, targetPort: Int, socket: Socket) -> Unit)? = null
    ) : Closeable {

        private val serverSocket = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        private val udpRelay = DatagramSocket(0, InetAddress.getLoopbackAddress())
        @Volatile private var running = true
        private val lastControl = AtomicReference<Socket?>(null)
        val controlAccepted = CountDownLatch(1)

        val tcpPort: Int = serverSocket.localPort
        val udpPort: Int = udpRelay.localPort

        init {
            Thread({ acceptLoop() }, "MockSocks5-TCP").apply { isDaemon = true; start() }
            Thread({ udpLoop() }, "MockSocks5-UDP").apply { isDaemon = true; start() }
        }

        fun dropControlConnection() {
            runCatching { lastControl.get()?.close() }
        }

        private fun acceptLoop() {
            while (running) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Throwable) {
                    break
                }
                Thread({ handleClient(client) }, "MockSocks5-Client").apply { isDaemon = true; start() }
            }
        }

        private fun handleClient(client: Socket) {
            try {
                val input = client.getInputStream()
                val out = client.getOutputStream()

                val greeting = readExact(input, 2)
                if ((greeting[0].toInt() and 0xFF) != 5) return
                val nMethods = greeting[1].toInt() and 0xFF
                val methods = readExact(input, nMethods).map { it.toInt() and 0xFF }

                val needAuth = requireUser != null || requirePass != null
                val chosen = if (needAuth) {
                    if (methods.contains(2)) 2 else 0xFF
                } else {
                    if (methods.contains(0)) 0 else 0xFF
                }
                out.write(byteArrayOf(5, chosen.toByte()))
                out.flush()
                if (chosen == 0xFF) return

                if (chosen == 2) {
                    val ver = readExact(input, 1)[0].toInt() and 0xFF
                    if (ver != 1) return
                    val ulen = readExact(input, 1)[0].toInt() and 0xFF
                    val user = String(readExact(input, ulen), Charsets.UTF_8)
                    val plen = readExact(input, 1)[0].toInt() and 0xFF
                    val pass = String(readExact(input, plen), Charsets.UTF_8)
                    val ok = user == requireUser && pass == requirePass
                    out.write(byteArrayOf(1, if (ok) 0 else 1))
                    out.flush()
                    if (!ok) return
                }

                val reqHdr = readExact(input, 4)
                val cmd = reqHdr[1].toInt() and 0xFF
                val atyp = reqHdr[3].toInt() and 0xFF
                val dstAddr = when (atyp) {
                    1 -> InetAddress.getByAddress(readExact(input, 4))
                    4 -> InetAddress.getByAddress(readExact(input, 16))
                    3 -> {
                        val dlen = readExact(input, 1)[0].toInt() and 0xFF
                        InetAddress.getByName(String(readExact(input, dlen), Charsets.US_ASCII))
                    }
                    else -> return
                }
                val portBytes = readExact(input, 2)
                val dstPort = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)

                if (cmd == Socks5Codec.CMD_UDP_ASSOCIATE) {
                    val bndIp = if (advertiseAnyBindAddr) byteArrayOf(0, 0, 0, 0) else byteArrayOf(127, 0, 0, 1)
                    val portForReply = if (udpReplyCode == 0) udpPort else 0
                    out.write(
                        byteArrayOf(
                            5, udpReplyCode.toByte(), 0, 1,
                            bndIp[0], bndIp[1], bndIp[2], bndIp[3],
                            ((portForReply ushr 8) and 0xFF).toByte(),
                            (portForReply and 0xFF).toByte()
                        )
                    )
                    out.flush()
                    if (udpReplyCode != 0) return
                    lastControl.set(client)
                    controlAccepted.countDown()
                    // Keep TCP open until client closes or dropControlConnection() is called
                    while (running && input.read() >= 0) {
                        // wait for EOF
                    }
                } else if (cmd == Socks5Codec.CMD_CONNECT) {
                    out.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
                    out.flush()
                    tcpConnectHandler?.invoke(dstAddr, dstPort, client)
                }
            } catch (_: Throwable) {
                // ignore test teardown
            } finally {
                runCatching { client.close() }
            }
        }

        private fun udpLoop() {
            val buf = ByteArray(8192)
            while (running) {
                val dp = DatagramPacket(buf, buf.size)
                try {
                    udpRelay.receive(dp)
                } catch (_: Throwable) {
                    break
                }
                val decoded = Socks5Codec.decodeUdpResponse(buf, dp.length) ?: continue
                val payload = buf.copyOfRange(decoded.payloadOffset, decoded.payloadOffset + decoded.payloadLength)
                val targetAddr = decoded.sourceAddr
                val framed = if (targetAddr != null) {
                    val responsePayload = if (udpHandler != null) {
                        udpHandler.invoke(targetAddr, decoded.sourcePort, payload)
                    } else {
                        "ECHO:".toByteArray() + payload
                    } ?: continue
                    Socks5Codec.encodeUdpRequest(targetAddr, decoded.sourcePort, responsePayload)
                } else {
                    val targetHost = decoded.sourceHost ?: continue
                    val responsePayload = if (udpDomainHandler != null) {
                        udpDomainHandler.invoke(targetHost, decoded.sourcePort, payload)
                    } else {
                        "ECHO:".toByteArray() + payload
                    } ?: continue
                    Socks5Codec.encodeUdpRequestByDomain(targetHost, decoded.sourcePort, responsePayload)
                }
                udpRelay.send(DatagramPacket(framed, framed.size, dp.address, dp.port))
            }
        }

        override fun close() {
            running = false
            runCatching { lastControl.get()?.close() }
            runCatching { serverSocket.close() }
            runCatching { udpRelay.close() }
        }

        private fun readExact(input: InputStream, count: Int): ByteArray {
            val buf = ByteArray(count)
            var off = 0
            while (off < count) {
                val n = input.read(buf, off, count - off)
                if (n < 0) throw EOFException()
                off += n
            }
            return buf
        }
    }
}
