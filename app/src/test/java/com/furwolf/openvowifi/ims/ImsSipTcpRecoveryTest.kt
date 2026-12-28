package com.furwolf.openvowifi.ims

import com.furwolf.openvowifi.ike.IkeV2EpdgClient
import com.furwolf.openvowifi.sim.AkaAuthResult
import com.furwolf.openvowifi.sim.SimProfileInfo
import com.furwolf.openvowifi.sim.UsimClient
import com.furwolf.openvowifi.tunnel.EspTunnel
import com.furwolf.openvowifi.tunnel.FixtureSocket
import com.furwolf.openvowifi.tunnel.TunnelFixtures.checksum
import com.furwolf.openvowifi.tunnel.TunnelFixtures.informational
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
        private val ackRegisterBytes: Boolean = true,
        private val replyIkeDpd: Boolean = false
    ) : AutoCloseable {
        val synCount = AtomicInteger(0)
        val rstCount = AtomicInteger(0)
        val dpdCount = AtomicInteger(0)
        val receivedMessages = CopyOnWriteArrayList<ByteArray>()
        val receivedCallControl = CopyOnWriteArrayList<ByteArray>()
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
                if (live.useNonEspMarkerForIke && wire.size >= 4 && ByteBuffer.wrap(wire, 0, 4).int == 0) {
                    val ike = wire.copyOfRange(4, wire.size)
                    if (ike.size >= 32 && (ike[18].toInt() and 0xff) == 37 && (ike[19].toInt() and 0x28) == 0x08) {
                        dpdCount.incrementAndGet()
                        if (replyIkeDpd) {
                            val msgId = ByteBuffer.wrap(ike, 20, 4).int
                            socket.enqueue(informational(live, msgId, flags = 0x20))
                        }
                    }
                    continue
                }

                val innerIp = runCatching { unwrapOuterEspInnerIp(live, wire) }.getOrNull() ?: continue
                when (innerIp[9].toInt() and 0xff) {
                    1 -> handleIcmpPing(innerIp)
                    6 -> handleTcp(wire)
                }
            }
        }, "MockPcscfServer").apply { isDaemon = true; start() }

        fun sendPeerFin() {
            sendPeerTcp(flags = 0x11, ack = clientSeq)
            peerSeq = (peerSeq + 1L) and 0xffffffffL
        }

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
                firstLine.startsWith("BYE ") || firstLine.startsWith("ACK ") || firstLine.startsWith("CANCEL ") -> {
                    receivedCallControl.add(fullSip)
                    clientSeq = nextClientSeq
                    if (!firstLine.startsWith("ACK ")) {
                        val resp = buildSipReply(headerText, 200, "OK")
                        sendPeerTcp(flags = 0x18, ack = clientSeq, payload = resp)
                        peerSeq = (peerSeq + resp.size) and 0xffffffffL
                    }
                }
            }
        }

        fun sendPeerSipText(sipText: String) {
            val payload = sipText.toByteArray(Charsets.UTF_8)
            sendPeerTcp(flags = 0x18, ack = clientSeq, payload = payload)
            peerSeq = (peerSeq + payload.size) and 0xffffffffL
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
        replyIkeDpd: Boolean = false,
        onRegistrationLost: ((String) -> Unit)? = null,
        tcpResponseTimeoutMs: Long = 200L,
        tcpConnectTimeoutMs: Long = 800L,
        tcpStaleUnackedMs: Long = 10_000L,
        tcpKeepaliveIntervalMs: Long = 30_000L,
        dpdProbeTimeoutMs: Long = 300L,
        block: (ImsSipClient, MockPcscfServer, List<String>) -> Unit
    ) {
        val socket = FixtureSocket()
        val live = live(socket)
        val logs = CopyOnWriteArrayList<String>()
        val profile = SimProfileInfo("TestSIM", "234200123456789", "234", "20", 2, smscNumber = "+447782000800")

        EspTunnel(live) {}.use { tunnel ->
            tunnel.start()
            MockPcscfServer(socket, live, onSyn, onSipMessage, ackRegisterBytes, replyIkeDpd).use { server ->
                ImsSipClient(
                    tunnel = tunnel,
                    usimClient = StubUsimClient(),
                    profile = profile,
                    log = { logs.add(it) },
                    onSmsReceived = {},
                    onRegistrationLost = onRegistrationLost,
                    clockMs = { System.nanoTime() / 1_000_000L },
                    tcpResponseTimeoutMs = tcpResponseTimeoutMs,
                    tcpConnectTimeoutMs = tcpConnectTimeoutMs,
                    tcpStaleUnackedMs = tcpStaleUnackedMs,
                    tcpKeepaliveIntervalMs = tcpKeepaliveIntervalMs,
                    dpdProbeTimeoutMs = dpdProbeTimeoutMs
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

    @Test
    fun tcpKeepaliveLogsExplicitReconnectSuccessAfterIdlePeerFin() {
        val lost = AtomicBoolean(false)
        withRegisteredClient(
            onRegistrationLost = { lost.set(true) },
            tcpKeepaliveIntervalMs = 80L,
            tcpConnectTimeoutMs = 400L
        ) { client, server, logs ->
            server.sendPeerFin()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (logs.none { it.contains("空闲 TCP 重连成功") } && System.nanoTime() < deadline) {
                Thread.sleep(20L)
            }
            assertTrue("Expected explicit keepalive reconnect success log", logs.any { it.contains("空闲 TCP 重连成功") })
            assertTrue(client.hasActiveTcpConn())
            assertFalse(lost.get())
        }
    }

    @Test
    fun deadOuterTunnelTriggersAutoRecoveryViaDpdWithoutWaitingForLease() {
        val lostReason = java.util.concurrent.atomic.AtomicReference<String?>()
        val lostLatch = java.util.concurrent.CountDownLatch(1)
        withRegisteredClient(
            onSyn = { synIndex -> synIndex == 1 }, // accept initial register, reject reconnect SYNs
            replyIkeDpd = false, // outer ePDG tunnel is silently dead
            onRegistrationLost = { reason ->
                lostReason.set(reason)
                lostLatch.countDown()
            },
            tcpKeepaliveIntervalMs = 60L,
            tcpConnectTimeoutMs = 120L,
            dpdProbeTimeoutMs = 120L
        ) { client, server, logs ->
            server.sendPeerFin()
            assertTrue("Expected dead tunnel recovery callback", lostLatch.await(3, TimeUnit.SECONDS))
            assertEquals("ePDG 隧道已静默断开", lostReason.get())
            assertFalse(client.isRegistered)
            assertTrue(server.dpdCount.get() >= 1)
            assertTrue(logs.any { it.contains("自动重连失败") })
        }
    }

    @Test
    fun aliveOuterTunnelWithBrokenInnerPortWaitsForInnerSaThresholdBeforeRecovery() {
        val lostReason = java.util.concurrent.atomic.AtomicReference<String?>()
        val lostLatch = java.util.concurrent.CountDownLatch(1)
        withRegisteredClient(
            onSyn = { synIndex -> synIndex == 1 }, // inner port refuses reconnects
            replyIkeDpd = true, // outer ePDG tunnel is healthy
            onRegistrationLost = { reason ->
                lostReason.set(reason)
                lostLatch.countDown()
            },
            tcpKeepaliveIntervalMs = 60L,
            tcpConnectTimeoutMs = 120L,
            dpdProbeTimeoutMs = 200L
        ) { _, server, logs ->
            server.sendPeerFin()
            assertTrue("Expected inner SA recovery callback after threshold", lostLatch.await(4, TimeUnit.SECONDS))
            assertEquals("IMS 内层 SIP 通道失效", lostReason.get())
            assertTrue("Expected DPD probe to succeed before threshold recovery", server.dpdCount.get() >= 2)
            assertTrue(logs.any { it.contains("连续第 3 次") })
        }
    }

    @Test
    fun smsTcpConnectFailureTriggersAsyncDpdProbeAndRecoversDeadTunnel() {
        val lostReason = java.util.concurrent.atomic.AtomicReference<String?>()
        val lostLatch = java.util.concurrent.CountDownLatch(1)
        withRegisteredClient(
            onSyn = { synIndex -> synIndex == 1 },
            replyIkeDpd = false,
            onRegistrationLost = { reason ->
                lostReason.set(reason)
                lostLatch.countDown()
            },
            tcpKeepaliveIntervalMs = 60_000L, // keepalive won't fire during test
            tcpConnectTimeoutMs = 150L,
            dpdProbeTimeoutMs = 150L
        ) { client, server, _ ->
            server.sendPeerFin()
            val finDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (client.hasActiveTcpConn() && System.nanoTime() < finDeadline) {
                Thread.sleep(10L)
            }
            assertFalse(client.sendSms("+447700900123", "Trigger dead tunnel check", smscOverride = "+447782000800").accepted)
            assertTrue("Expected async DPD probe to trigger recovery", lostLatch.await(3, TimeUnit.SECONDS))
            assertEquals("ePDG 隧道已静默断开", lostReason.get())
            assertTrue(server.dpdCount.get() >= 1)
        }
    }

    @Test
    fun bestEffortCallRequestSendsByeOverActiveTcpEvenAfterClosedFlagSet() {
        withRegisteredClient(tcpKeepaliveIntervalMs = 60_000L) { client, server, _ ->
            val closedField = ImsSipClient::class.java.getDeclaredField("closed").apply { isAccessible = true }
            (closedField.get(client) as AtomicBoolean).set(true)

            val sendCallRequest = ImsSipClient::class.java.declaredMethods.first {
                it.name == "sendCallRequest" && it.parameterTypes.size == 4
            }.apply { isAccessible = true }

            val byeBytes = (
                "BYE sip:+447700900123@ims.mnc020.mcc234.3gppnetwork.org SIP/2.0\r\n" +
                    "Via: SIP/2.0/TCP 10.0.0.2:31000;branch=z9hG4bKclose1\r\n" +
                    "From: <sip:me@ims.mnc020.mcc234.3gppnetwork.org>;tag=loc1\r\n" +
                    "To: <sip:+447700900123@ims.mnc020.mcc234.3gppnetwork.org>;tag=rem1\r\n" +
                    "Call-ID: close-bye-call@10.0.0.2\r\n" +
                    "CSeq: 77 BYE\r\n" +
                    "Content-Length: 0\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)

            val normalResult = sendCallRequest.invoke(client, byeBytes, null, false, false) as Boolean
            assertFalse("Normal ensureActiveTcp path should refuse when closed", normalResult)

            val bestEffortResult = sendCallRequest.invoke(client, byeBytes, null, true, false) as Boolean
            assertTrue("Best-effort close path should send BYE on active TCP", bestEffortResult)

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (server.receivedCallControl.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10L)
            }
            assertEquals(1, server.receivedCallControl.size)
            assertTrue(String(server.receivedCallControl.first(), Charsets.UTF_8).startsWith("BYE "))
        }
    }

    @Test
    fun deferredCallRequestFromRxThreadReconnectsStaleTcpWithoutDeadlock() {
        withRegisteredClient(
            ackRegisterBytes = false, // keeps TCP unacked so it turns stale before RX callback
            tcpStaleUnackedMs = 50L,
            tcpConnectTimeoutMs = 1_500L,
            tcpKeepaliveIntervalMs = 60_000L
        ) { client, server, _ ->
            Thread.sleep(80L)

            val sendCallRequest = ImsSipClient::class.java.declaredMethods.first {
                it.name == "sendCallRequest" && it.parameterTypes.size == 4
            }.apply { isAccessible = true }
            val tunnelField = ImsSipClient::class.java.getDeclaredField("tunnel").apply { isAccessible = true }
            val tunnel = tunnelField.get(client) as EspTunnel

            val ackBytes = (
                "ACK sip:+447700900123@ims.mnc020.mcc234.3gppnetwork.org SIP/2.0\r\n" +
                    "Via: SIP/2.0/TCP 10.0.0.2:31000;branch=z9hG4bKack1\r\n" +
                    "From: <sip:me@ims.mnc020.mcc234.3gppnetwork.org>;tag=loc2\r\n" +
                    "To: <sip:+447700900123@ims.mnc020.mcc234.3gppnetwork.org>;tag=rem2\r\n" +
                    "Call-ID: rx-ack-call@10.0.0.2\r\n" +
                    "CSeq: 88 ACK\r\n" +
                    "Content-Length: 0\r\n\r\n"
                ).toByteArray(Charsets.UTF_8)

            val rxReturned = java.util.concurrent.CountDownLatch(1)
            val rxDurationMs = AtomicLong(-1L)
            val previousCallback = tunnel.onTcpStreamData
            tunnel.onTcpStreamData = { conn, chunk ->
                previousCallback?.invoke(conn, chunk)
                if (rxReturned.count > 0) {
                    val startNs = System.nanoTime()
                    assertTrue(sendCallRequest.invoke(client, ackBytes, null, false, true) as Boolean)
                    rxDurationMs.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs))
                    rxReturned.countDown()
                }
            }

            server.sendPeerSipText(
                "SIP/2.0 180 Ringing\r\n" +
                    "Via: SIP/2.0/TCP 10.0.0.2:31000;branch=z9hG4bKdummy\r\n" +
                    "From: <sip:me@ims.mnc020.mcc234.3gppnetwork.org>;tag=loc2\r\n" +
                    "To: <sip:+447700900123@ims.mnc020.mcc234.3gppnetwork.org>;tag=rem2\r\n" +
                    "Call-ID: rx-ack-call@10.0.0.2\r\n" +
                    "CSeq: 88 INVITE\r\n" +
                    "Content-Length: 0\r\n\r\n"
            )

            assertTrue("EspTunnel-RX should return immediately without deadlocking", rxReturned.await(1, TimeUnit.SECONDS))
            assertTrue("RX callback took too long (${rxDurationMs.get()}ms)", rxDurationMs.get() in 0..300)

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (server.receivedCallControl.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10L)
            }
            assertEquals(1, server.receivedCallControl.size)
            assertTrue(String(server.receivedCallControl.first(), Charsets.UTF_8).startsWith("ACK "))
            assertEquals(2, server.synCount.get())
        }
    }
}
