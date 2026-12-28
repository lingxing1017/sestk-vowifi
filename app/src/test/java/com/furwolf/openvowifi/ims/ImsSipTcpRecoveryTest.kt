package com.furwolf.openvowifi.ims

import com.furwolf.openvowifi.ike.IkeV2EpdgClient
import com.furwolf.openvowifi.sim.AkaAuthResult
import com.furwolf.openvowifi.sim.SimProfileInfo
import com.furwolf.openvowifi.sim.UsimClient
import com.furwolf.openvowifi.tunnel.EspTunnel
import com.furwolf.openvowifi.tunnel.FixtureSocket
import com.furwolf.openvowifi.tunnel.TunnelFixtures.checksum
import com.furwolf.openvowifi.tunnel.TunnelFixtures.ipv4
import com.furwolf.openvowifi.tunnel.TunnelFixtures.live
import com.furwolf.openvowifi.tunnel.TunnelFixtures.outerEsp
import com.furwolf.openvowifi.tunnel.TunnelFixtures.tcp
import com.furwolf.openvowifi.tunnel.TunnelFixtures.unwrapOutboundTcp
import com.furwolf.openvowifi.tunnel.TunnelFixtures.unwrapOuterEspInnerIp
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImsSipTcpRecoveryTest {

    private class StubUsimClient : UsimClient {
        override val activeReaderName = "TestSIM"
        override val matchedUsimAid = ""
        override val matchedIsimAid = ""
        override fun connect(preferredReader: String?, usimAidOverride: String, isimAidOverride: String, log: (String) -> Unit) = true
        override fun readProfileInfo(log: (String) -> Unit): SimProfileInfo? = null
        override fun authenticateAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit) = AkaAuthResult.Error("6F00", "", "unused")
        override fun authenticateImsAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit) = AkaAuthResult.Error("6F00", "", "unused")
        override fun testSendLocationEnvelope(plmnDigits: String, log: (String) -> Unit) = Unit
        override fun close() = Unit
    }

    private class MockPcscfServer(
        private val socket: FixtureSocket,
        private val live: IkeV2EpdgClient.LiveEpdgTunnel,
        private val onSyn: (synCount: Int) -> Boolean = { true },
        private val onSipMessage: (attempt: Int, raw: ByteArray) -> Int? = { _, _ -> 202 },
        private val ackRegisterBytes: Boolean = true
    ) : AutoCloseable {
        val synCount = AtomicInteger(0)
        val rstCount = AtomicInteger(0)
        val receivedMessages = CopyOnWriteArrayList<ByteArray>()
        private val running = AtomicBoolean(true)
        private val outerSeq = AtomicInteger(1)
        private val peerIsnBase = AtomicLong(10_000L)
        private var peerSeq = 10_000L
        private var clientSeq = 0L
        private var clientPort = 0
        private var serverPort = 5060
        private val rxStream = ByteArrayOutputStream()
        private var messageAttempts = 0

        private val worker = Thread({
            while (running.get()) {
                val wire = socket.sent.poll(50, TimeUnit.MILLISECONDS) ?: continue
                if (wire.size <= 1) continue
                if (live.useNonEspMarkerForIke && wire.size >= 4 && ByteBuffer.wrap(wire, 0, 4).int == 0) continue

                val innerIp = runCatching { unwrapOuterEspInnerIp(live, wire) }.getOrNull() ?: continue
                when (innerIp[9].toInt() and 0xff) {
                    1 -> handleIcmpPing(innerIp)
                    6 -> handleTcp(wire)
                }
            }
        }, "MockPcscfServer").apply { isDaemon = true; start() }

        private fun handleIcmpPing(innerIp: ByteArray) {
            val hdrLen = (innerIp[0].toInt() and 0x0f) * 4
            val req = innerIp.copyOfRange(hdrLen, innerIp.size)
            if (req.size < 8 || (req[0].toInt() and 0xff) != 8) return
            val reply = req.copyOf().apply { this[0] = 0; this[2] = 0; this[3] = 0 }
            val csum = checksum(reply)
            reply[2] = ((csum ushr 8) and 0xff).toByte()
            reply[3] = (csum and 0xff).toByte()
            enqueueInnerIp(ipv4(reply, outerSeq.get(), protocol = 1))
        }

        private fun handleTcp(wire: ByteArray) {
            val seg = unwrapOutboundTcp(live, wire)
            if ((seg.flags and 0x04) != 0) {
                rstCount.incrementAndGet()
                rxStream.reset()
                return
            }
            if ((seg.flags and 0x02) != 0 && (seg.flags and 0x10) == 0) {
                if (!onSyn(synCount.incrementAndGet())) return
                clientPort = seg.srcPort
                serverPort = seg.dstPort
                peerSeq = peerIsnBase.addAndGet(10_000L)
                clientSeq = (seg.seq + 1L) and 0xffffffffL
                rxStream.reset()
                sendPeerTcp(flags = 0x12, ack = clientSeq)
                peerSeq = (peerSeq + 1L) and 0xffffffffL
                return
            }
            if (seg.payload.isEmpty()) return

            rxStream.write(seg.payload)
            val raw = rxStream.toByteArray()
            val text = String(raw, Charsets.ISO_8859_1)
            val headerEnd = text.indexOf("\r\n\r\n")
            if (headerEnd < 0) return
            val headerText = text.substring(0, headerEnd)
            val contentLen = Regex("""(?im)^Content-Length\s*:\s*(\d+)""").find(headerText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val totalLen = headerEnd + 4 + contentLen
            if (raw.size < totalLen) return

            val fullSip = raw.copyOfRange(0, totalLen)
            rxStream.reset()
            if (raw.size > totalLen) rxStream.write(raw, totalLen, raw.size - totalLen)

            val nextClientSeq = (seg.seq + seg.payload.size) and 0xffffffffL
            val firstLine = headerText.substringBefore("\r\n")
            when {
                firstLine.startsWith("REGISTER ") -> {
                    if (ackRegisterBytes) clientSeq = nextClientSeq
                    val resp = buildSipReply(
                        headerText, 200, "OK",
                        listOf("Service-Route: <sip:orig@scscf.ims.mnc020.mcc234.3gppnetwork.org:5060;lr>", "Expires: 3600")
                    )
                    sendPeerTcp(flags = 0x18, ack = clientSeq, payload = resp)
                    peerSeq = (peerSeq + resp.size) and 0xffffffffL
                }
                firstLine.startsWith("MESSAGE ") -> {
                    receivedMessages.add(fullSip)
                    val code = onSipMessage(++messageAttempts, fullSip) ?: return
                    clientSeq = nextClientSeq
                    val resp = buildSipReply(headerText, code, if (code == 202) "Accepted" else "OK")
                    sendPeerTcp(flags = 0x18, ack = clientSeq, payload = resp)
                    peerSeq = (peerSeq + resp.size) and 0xffffffffL
                }
            }
        }

        private fun sendPeerTcp(flags: Int, ack: Long, payload: ByteArray = ByteArray(0)) {
            enqueueInnerIp(ipv4(tcp(serverPort, clientPort, peerSeq, ack, flags, payload), outerSeq.get(), protocol = 6))
        }

        private fun enqueueInnerIp(ipBytes: ByteArray) {
            socket.enqueue(outerEsp(live, ipBytes, outerSeq.getAndIncrement(), next = 4))
        }

        private fun buildSipReply(headers: String, code: Int, reason: String, extra: List<String> = emptyList()): ByteArray {
            val lines = headers.split("\r\n").drop(1)
            val echoed = listOf("Via", "From", "To", "Call-ID", "CSeq").mapNotNull { name ->
                lines.firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.let { line ->
                    if (name == "To" && !line.contains(";tag=", ignoreCase = true)) "$line;tag=pcscf" else line
                }
            }
            return (listOf("SIP/2.0 $code $reason") + echoed + extra + "Content-Length: 0")
                .joinToString("\r\n", postfix = "\r\n\r\n")
                .toByteArray(Charsets.UTF_8)
        }

        override fun close() {
            running.set(false)
            worker.interrupt()
            worker.join(1000)
        }
    }

    private fun withRegisteredClient(
        onSyn: (synCount: Int) -> Boolean = { true },
        onSipMessage: (attempt: Int, raw: ByteArray) -> Int? = { _, _ -> 202 },
        ackRegisterBytes: Boolean = true,
        tcpResponseTimeoutMs: Long = 200L,
        tcpConnectTimeoutMs: Long = 800L,
        tcpStaleUnackedMs: Long = 10_000L,
        block: (ImsSipClient, MockPcscfServer, List<String>) -> Unit
    ) {
        val socket = FixtureSocket()
        val live = live(socket)
        val logs = CopyOnWriteArrayList<String>()
        val profile = SimProfileInfo("TestSIM", "234200123456789", "234", "20", 2, smscNumber = "+447782000800")

        EspTunnel(live) {}.use { tunnel ->
            tunnel.start()
            MockPcscfServer(socket, live, onSyn, onSipMessage, ackRegisterBytes).use { server ->
                ImsSipClient(
                    tunnel = tunnel,
                    usimClient = StubUsimClient(),
                    profile = profile,
                    log = { logs.add(it) },
                    onSmsReceived = {},
                    clockMs = { System.nanoTime() / 1_000_000L },
                    tcpResponseTimeoutMs = tcpResponseTimeoutMs,
                    tcpConnectTimeoutMs = tcpConnectTimeoutMs,
                    tcpStaleUnackedMs = tcpStaleUnackedMs
                ).use { client ->
                    assertTrue(client.register())
                    block(client, server, logs)
                }
            }
        }
    }

    @Test
    fun sendSmsRetriesIdenticalTransactionAfterTcpTimeoutReconnect() = withRegisteredClient(
        onSipMessage = { attempt, _ -> if (attempt == 1) null else 202 }
    ) { client, server, logs ->
        val result = client.sendSms("+447700900123", "Hello Three UK", smscOverride = "+447782000800")
        assertTrue("Expected SMS retry to succeed: $result", result.accepted)
        assertEquals(2, server.receivedMessages.size)
        // RFC 3261 transaction idempotency: identical Call-ID, CSeq, Via branch, and RP-DATA body.
        assertArrayEquals(server.receivedMessages[0], server.receivedMessages[1])
        assertEquals(2, server.synCount.get())
        assertTrue("Expected RST before reconnect", server.rstCount.get() >= 1)
        assertTrue(logs.any { it.contains("重建连接并重试") })
    }

    @Test
    fun doubleTimeoutCleansUpActiveTcpSoNextSmsOpensFreshConnection() {
        val acceptMessages = AtomicBoolean(false)
        withRegisteredClient(
            onSipMessage = { _, _ -> if (acceptMessages.get()) 202 else null },
            tcpResponseTimeoutMs = 150L
        ) { client, server, _ ->
            assertFalse(client.sendSms("+447700900123", "First attempt", smscOverride = "+447782000800").accepted)
            assertFalse("Broken activeTcpConn must be cleared after double timeout", client.hasActiveTcpConn())
            assertEquals(2, server.receivedMessages.size)
            assertEquals(2, server.synCount.get())

            acceptMessages.set(true)
            assertTrue(client.sendSms("+447700900123", "Second attempt", smscOverride = "+447782000800").accepted)
            assertEquals(3, server.synCount.get())
            assertEquals(3, server.receivedMessages.size)
        }
    }

    @Test
    fun reconnectFailureCleansUpActiveTcpConn() = withRegisteredClient(
        onSyn = { synIndex -> synIndex == 1 }, // reject reconnect SYN
        onSipMessage = { _, _ -> null },
        tcpResponseTimeoutMs = 150L,
        tcpConnectTimeoutMs = 200L
    ) { client, server, logs ->
        assertFalse(client.sendSms("+447700900123", "Unreachable peer", smscOverride = "+447782000800").accepted)
        assertFalse(client.hasActiveTcpConn())
        assertEquals(1, server.receivedMessages.size)
        assertTrue(server.synCount.get() >= 2)
        assertTrue(logs.any { it.contains("SIP/TCP 连接未建立") })
    }

    @Test
    fun staleUnackedTcpConnIsProactivelyResetBeforeNextSms() = withRegisteredClient(
        ackRegisterBytes = false, // leaves REGISTER bytes unacked so connection ages into stale state
        tcpResponseTimeoutMs = 1_500L,
        tcpStaleUnackedMs = 60L
    ) { client, server, logs ->
        Thread.sleep(90L)
        assertTrue(client.sendSms("+447700900123", "After stale connection", smscOverride = "+447782000800").accepted)
        // Proactively reset and reconnected before sending: only 1 MESSAGE transmitted, 2 SYNs total.
        assertEquals(1, server.receivedMessages.size)
        assertEquals(2, server.synCount.get())
        assertTrue(server.rstCount.get() >= 1)
        assertTrue(logs.any { it.contains("长期未确认数据") })
    }
}
