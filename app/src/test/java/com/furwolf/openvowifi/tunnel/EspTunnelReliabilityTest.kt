package com.furwolf.openvowifi.tunnel

import com.furwolf.openvowifi.ike.DirectUdpTransport
import com.furwolf.openvowifi.ike.IkeCrypto
import com.furwolf.openvowifi.ike.ReceivedDatagram
import com.furwolf.openvowifi.ike.Socks5ProxyConfig
import com.furwolf.openvowifi.ike.Socks5UdpTransport
import com.furwolf.openvowifi.ike.Socks5UdpTransportTest
import com.furwolf.openvowifi.ike.UdpTransport
import com.furwolf.openvowifi.tunnel.TunnelFixtures.decryptReply
import com.furwolf.openvowifi.tunnel.TunnelFixtures.espDelete
import com.furwolf.openvowifi.tunnel.TunnelFixtures.ikeDelete
import com.furwolf.openvowifi.tunnel.TunnelFixtures.informational
import com.furwolf.openvowifi.tunnel.TunnelFixtures.innerEsp
import com.furwolf.openvowifi.tunnel.TunnelFixtures.innerSa
import com.furwolf.openvowifi.tunnel.TunnelFixtures.ipv4
import com.furwolf.openvowifi.tunnel.TunnelFixtures.ipv6
import com.furwolf.openvowifi.tunnel.TunnelFixtures.ipv6Fragment
import com.furwolf.openvowifi.tunnel.TunnelFixtures.key
import com.furwolf.openvowifi.tunnel.TunnelFixtures.live
import com.furwolf.openvowifi.tunnel.TunnelFixtures.outerEsp
import com.furwolf.openvowifi.tunnel.TunnelFixtures.sip
import com.furwolf.openvowifi.tunnel.TunnelFixtures.tcp
import com.furwolf.openvowifi.tunnel.TunnelFixtures.udp
import com.furwolf.openvowifi.tunnel.TunnelFixtures.unwrapOutboundInnerTcp
import com.furwolf.openvowifi.tunnel.TunnelFixtures.unwrapOutboundTcp
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EspTunnelReliabilityTest {
    @Test
    fun reassembledInnerEspAuthenticatesAndDeliversSipOnBothIpFamilies() {
        for (v6 in listOf(false, true)) {
            val socket = FixtureSocket()
            val live = live(socket, ipv6 = v6)
            EspTunnel(live) {}.use { tunnel ->
                val sipRx = LinkedBlockingQueue<Pair<Boolean, ByteArray>>()
                tunnel.onUdpReceived = { _, _, data, viaIpsec -> sipRx.add(viaIpsec to data) }
                val sa = innerSa(1)
                tunnel.innerSipSa = sa
                val message = sip("complete", key(2500, 15))
                val esp = innerEsp(sa, udp(message, ipv6 = v6), 1)
                fun fragment(start: Int, end: Int): ByteArray {
                    val piece = esp.copyOfRange(start, end)
                    return if (v6) ipv6Fragment(piece, 42, 50, start, end != esp.size)
                    else ipv4(piece, 42, 50, start, end != esp.size)
                }
                val tail = fragment(1600, esp.size)
                socket.enqueue(outerEsp(live, tail, 1, if (v6) 41 else 4))
                socket.enqueue(outerEsp(live, tail, 2, if (v6) 41 else 4))
                socket.enqueue(outerEsp(live, fragment(0, 800), 3, if (v6) 41 else 4))
                socket.enqueue(informational(live, 0))
                tunnel.start()
                assertArrayEquals(ByteArray(0), decryptReply(live, socket.sent.nextFixture()))
                assertTrue(sipRx.isEmpty())
                socket.enqueue(outerEsp(live, fragment(800, 1600), 4, if (v6) 41 else 4))
                val (viaIpsec, received) = sipRx.nextFixture()
                assertTrue(viaIpsec)
                assertArrayEquals(message, received)
            }
        }
    }

    @Test
    fun sameSpiRekeyKeepsOldAndNewReceiveSequencesSeparate() {
        val socket = FixtureSocket()
        val live = live(socket)
        EspTunnel(live) {}.use { tunnel ->
            val sipRx = LinkedBlockingQueue<ByteArray>()
            tunnel.onUdpReceived = { _, _, data, _ -> sipRx.add(data) }
            val old = innerSa(3, ealg = "aes-cbc", ckSeed = 5)
            val new = innerSa(3, ealg = "aes-cbc", ckSeed = 23) // same SPI and IK, different CK
            var seq = 1
            fun enqueue(sa: EspTunnel.InnerSipIpsecSa, innerSeq: Int, message: ByteArray) {
                socket.enqueue(outerEsp(live, ipv4(innerEsp(sa, udp(message), innerSeq), seq, protocol = 50), seq++))
            }
            tunnel.innerSipSa = old
            tunnel.start()
            val before = sip("old-initial")
            enqueue(old, 200, before)
            assertArrayEquals(before, sipRx.nextFixture())

            tunnel.innerSipSa = new
            val newest = sip("new-initial")
            val late = sip("old-late")
            val reordered = sip("old-reordered")
            val finish = sip("new-second")
            enqueue(new, 1, newest)
            enqueue(old, 201, late)
            enqueue(new, 1, newest) // inner replay in a fresh outer ESP packet
            enqueue(old, 200, before)
            enqueue(old, 199, reordered)
            enqueue(new, 2, finish)
            for (expected in listOf(newest, late, reordered, finish)) assertArrayEquals(expected, sipRx.nextFixture())
            assertTrue(sipRx.isEmpty())
        }
    }

    @Test
    fun registeredMediaAndLateRtpRtcpNeverFallThroughToSip() {
        val socket = FixtureSocket()
        val live = live(socket)
        EspTunnel(live) {}.use { tunnel ->
            val media = LinkedBlockingQueue<ByteArray>()
            val sipRx = LinkedBlockingQueue<ByteArray>()
            val rtp = byteArrayOf(0x80.toByte(), 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, 1) + ByteArray(160)
            val rtcp = byteArrayOf(0x80.toByte(), 201.toByte(), 0, 1, 0, 0, 0, 1,
                0x81.toByte(), 202.toByte(), 0, 2, 0, 0, 0, 1, 1, 1, 'x'.code.toByte(), 0)
            tunnel.onUdpReceived = { _, _, data, _ -> sipRx.add(data) }
            tunnel.registerMediaUdpPort(40000) { _, _, payload -> media.add(payload) }
            tunnel.registerMediaUdpPort(40001) { _, _, payload -> media.add(payload) }
            var seq = 1
            fun enqueue(payload: ByteArray, port: Int) = socket.enqueue(outerEsp(live, ipv4(udp(payload, dstPort = port), seq), seq++))
            tunnel.start()
            enqueue(rtp, 40000)
            enqueue(rtcp, 40001)
            assertArrayEquals(rtp, media.nextFixture())
            assertArrayEquals(rtcp, media.nextFixture())
            assertTrue(sipRx.isEmpty())
            tunnel.unregisterMediaUdpPort(40000)
            tunnel.unregisterMediaUdpPort(40001)
            enqueue(rtp, 40000)
            enqueue(rtcp, 40001)
            val message = sip("binary-body", byteArrayOf(0, 0xff.toByte(), 0, 1))
            enqueue(message, 37018) // no hard-coded SIP destination port
            assertArrayEquals(message, sipRx.nextFixture())
            assertTrue(media.isEmpty())
            assertTrue(sipRx.isEmpty())
        }
    }

    @Test
    fun fatalReceiveAbortsImmediatelyAndNotifiesOnce() {
        val socket = FixtureSocket()
        EspTunnel(live(socket)) {}.use { tunnel ->
            val broken = LinkedBlockingQueue<String>()
            tunnel.onTunnelBroken = { broken.add(it) }
            socket.enqueue(SocketException("recvfrom failed: ECONNABORTED"))
            tunnel.start()
            assertTrue(broken.nextFixture().contains("ECONNABORTED"))
            assertTrue(socket.isClosed)
            assertEquals(1, socket.receiveCalls.get())
            tunnel.close()
            assertTrue(broken.isEmpty())
        }
    }

    @Test
    fun receiveIoErrorsMustBeConsecutiveAndIdleTimeoutIsNormal() {
        val socket = FixtureSocket()
        val live = live(socket)
        EspTunnel(live) {}.use { tunnel ->
            val broken = LinkedBlockingQueue<String>()
            tunnel.onTunnelBroken = { broken.add(it) }
            repeat(2) { socket.enqueue(IOException("temporary receive error")) }
            socket.enqueue(SocketTimeoutException())
            socket.enqueue(IOException("recovered receive error"))
            socket.enqueue(informational(live, 0))
            tunnel.start()
            assertArrayEquals(ByteArray(0), decryptReply(live, socket.sent.nextFixture()))
            assertFalse(socket.isClosed)
            assertTrue(broken.isEmpty())

            repeat(3) { socket.enqueue(IOException("receive attempt ${it + 1}")) }
            assertTrue(broken.nextFixture().contains("receive attempt 3"))
            assertTrue(socket.isClosed)
            assertEquals(8, socket.receiveCalls.get())
        }
    }

    @Test
    fun authenticatedCurrentIkeDeleteNotifiesButOtherSessionsAndDpdDoNot() {
        val socket = FixtureSocket()
        val live = live(socket)
        EspTunnel(live) {}.use { tunnel ->
            val broken = LinkedBlockingQueue<String>()
            tunnel.onTunnelBroken = { broken.add(it) }
            // Valid encrypted packets for other SPI/key contexts, neither is accepted by this IKE SA.
            socket.enqueue(informational(live.copy(spiR = key(8, 82)), 0, 42, ikeDelete()))
            socket.enqueue(informational(live, 0, 42, ikeDelete(), peerKey = key(20, 151)))
            socket.enqueue(informational(live, 1))
            tunnel.start()
            val dpd = socket.sent.nextFixture()
            assertEquals(1, ByteBuffer.wrap(dpd).getInt(4 + 20))
            assertArrayEquals(ByteArray(0), decryptReply(live, dpd))
            socket.enqueue(informational(live, 2, 42, espDelete(key(4, 89)))) // not peer's current inbound SPI
            assertArrayEquals(ByteArray(0), decryptReply(live, socket.sent.nextFixture()))
            assertFalse(socket.isClosed)
            assertTrue(broken.isEmpty())

            val delete = informational(live, 3, 42, ikeDelete())
            socket.enqueue(delete)
            socket.enqueue(delete.copyOf())
            assertArrayEquals(ByteArray(0), decryptReply(live, socket.sent.nextFixture()))
            assertTrue(broken.nextFixture().contains("IKE SA"))
            assertTrue(socket.isClosed)
            assertTrue(broken.isEmpty())
        }
    }

    @Test
    fun currentChildDeleteOnUnmarkedIkeRepliesWithMatchingSpiThenCloses() {
        val socket = FixtureSocket()
        val live = live(socket, marker = false)
        EspTunnel(live) {}.use { tunnel ->
            val broken = LinkedBlockingQueue<String>()
            tunnel.onTunnelBroken = { broken.add(it) }
            socket.enqueue(informational(live, 0, 42, espDelete(live.childKeys.spiR)))
            tunnel.start()
            assertArrayEquals(espDelete(live.childKeys.spiI), decryptReply(live, socket.sent.nextFixture()))
            assertTrue(broken.nextFixture().contains("ESP Child SA"))
            assertTrue(socket.isClosed)
        }
    }

    @Test
    fun intentionalCloseIsIdempotentAndSendsNoFailureCallback() {
        val socket = FixtureSocket()
        val live = live(socket)
        EspTunnel(live) {}.use { tunnel ->
            val broken = LinkedBlockingQueue<String>()
            tunnel.onTunnelBroken = { broken.add(it) }
            tunnel.start()
            assertTrue(socket.receiving.await(5, TimeUnit.SECONDS))
            tunnel.close()
            tunnel.close()
            assertArrayEquals(ikeDelete(), decryptReply(live, socket.sent.nextFixture()))
            assertTrue(socket.isClosed)
            assertNull(broken.poll(200, TimeUnit.MILLISECONDS))
            assertTrue(socket.sent.isEmpty())
        }
    }

    @Test
    fun passiveIncomingTcpResendsSynAckOnRetransmittedSynAndDeliversData() {
        val socket = FixtureSocket()
        val live = live(socket)
        EspTunnel(live) {}.use { tunnel ->
            val sa = innerSa(31).copy(serverPortC = 9950, serverPortS = 9900)
            tunnel.innerSipSa = sa
            val received = LinkedBlockingQueue<ByteArray>()
            tunnel.onTcpStreamData = { _, data -> received.add(data) }
            var outerSeq = 1
            var innerSeq = 1
            fun enqueuePeerTcp(seq: Long, ack: Long, flags: Int, payload: ByteArray = ByteArray(0)) {
                val seg = tcp(srcPort = 9950, dstPort = sa.clientPortS, seq = seq, ack = ack, flags = flags, payload = payload)
                val esp = innerEsp(sa, seg, innerSeq++, spi = sa.clientSpiS, nextHeader = 6)
                socket.enqueue(outerEsp(live, ipv4(esp, outerSeq, protocol = 50), outerSeq++))
            }

            tunnel.start()
            enqueuePeerTcp(seq = 1000L, ack = 0L, flags = 0x02) // initial SYN
            val synAck1 = unwrapOutboundInnerTcp(live, sa, socket.sent.nextFixture())
            assertEquals(sa.serverSpiC, synAck1.innerSpi)
            assertEquals(sa.clientPortS, synAck1.srcPort)
            assertEquals(9950, synAck1.dstPort)
            assertEquals(0x12, synAck1.flags)
            assertEquals(1001L, synAck1.ack)

            // Simulate first SYN-ACK lost in transit: peer retransmits SYN with same ISN
            enqueuePeerTcp(seq = 1000L, ack = 0L, flags = 0x02)
            val synAck2 = unwrapOutboundInnerTcp(live, sa, socket.sent.nextFixture())
            assertEquals(sa.serverSpiC, synAck2.innerSpi)
            assertEquals(0x12, synAck2.flags)
            assertEquals(synAck1.seq, synAck2.seq)
            assertEquals(1001L, synAck2.ack)

            val smsMsg = "MESSAGE sip:user@10.0.0.1:31001;transport=tcp SIP/2.0\r\nContent-Length: 2\r\n\r\nOK".toByteArray()
            enqueuePeerTcp(seq = 1001L, ack = synAck1.seq + 1L, flags = 0x10) // handshake ACK
            enqueuePeerTcp(seq = 1001L, ack = synAck1.seq + 1L, flags = 0x18, payload = smsMsg)
            assertArrayEquals(smsMsg, received.nextFixture())
            val dataAck = unwrapOutboundInnerTcp(live, sa, socket.sent.nextFixture())
            assertEquals(0x10, dataAck.flags)
            assertEquals(1001L + smsMsg.size, dataAck.ack)
        }
    }

    @Test
    fun passiveIncomingTcpReplacesStaleConnectionOnFreshSynAndRepliesFinAck() {
        val socket = FixtureSocket()
        val live = live(socket)
        EspTunnel(live) {}.use { tunnel ->
            val sa = innerSa(41).copy(serverPortC = 9950, serverPortS = 9900)
            tunnel.innerSipSa = sa
            val received = LinkedBlockingQueue<ByteArray>()
            val closedConns = LinkedBlockingQueue<EspTunnel.TcpConn>()
            tunnel.onTcpStreamData = { _, data -> received.add(data) }
            tunnel.onTcpConnClosed = { closedConns.add(it) }
            var outerSeq = 1
            var innerSeq = 1
            fun enqueuePeerTcp(seq: Long, ack: Long, flags: Int, payload: ByteArray = ByteArray(0)) {
                val seg = tcp(srcPort = 9950, dstPort = sa.clientPortS, seq = seq, ack = ack, flags = flags, payload = payload)
                val esp = innerEsp(sa, seg, innerSeq++, spi = sa.clientSpiS, nextHeader = 6)
                socket.enqueue(outerEsp(live, ipv4(esp, outerSeq, protocol = 50), outerSeq++))
            }

            tunnel.start()
            // Session 1: SMS #1 delivered, then peer disappears without FIN/RST
            enqueuePeerTcp(seq = 2000L, ack = 0L, flags = 0x02)
            val synAck1 = unwrapOutboundInnerTcp(live, sa, socket.sent.nextFixture())
            val msg1 = "SMS-1".toByteArray()
            enqueuePeerTcp(seq = 2001L, ack = synAck1.seq + 1L, flags = 0x18, payload = msg1)
            assertArrayEquals(msg1, received.nextFixture())
            unwrapOutboundInnerTcp(live, sa, socket.sent.nextFixture()) // ACK for msg1

            // Session 2: Peer opens a brand-new TCP connection on the same 9950 -> clientPortS port pair
            enqueuePeerTcp(seq = 9000L, ack = 0L, flags = 0x02)
            val replaced = closedConns.nextFixture()
            assertTrue(replaced.resetOrClosed)
            val synAck2 = unwrapOutboundInnerTcp(live, sa, socket.sent.nextFixture())
            assertEquals(0x12, synAck2.flags)
            assertEquals(9001L, synAck2.ack)

            val msg2 = "SMS-2".toByteArray()
            enqueuePeerTcp(seq = 9001L, ack = synAck2.seq + 1L, flags = 0x18, payload = msg2)
            assertArrayEquals(msg2, received.nextFixture())
            unwrapOutboundInnerTcp(live, sa, socket.sent.nextFixture()) // ACK for msg2

            // Peer sends FIN -> must reply with FIN+ACK (0x11)
            enqueuePeerTcp(seq = 9001L + msg2.size, ack = synAck2.seq + 1L, flags = 0x11)
            val finAck = unwrapOutboundInnerTcp(live, sa, socket.sent.nextFixture())
            assertEquals(0x11, finAck.flags)
            assertEquals(9001L + msg2.size + 1L, finAck.ack)
            assertTrue(closedConns.nextFixture().resetOrClosed)
        }
    }

    @Test
    fun passiveIncomingTcpReassemblesOutOfOrderPayloadBeforeDeferredFin() {
        val socket = FixtureSocket()
        val live = live(socket)
        EspTunnel(live) {}.use { tunnel ->
            val sa = innerSa(51).copy(serverPortC = 9950, serverPortS = 9900)
            tunnel.innerSipSa = sa
            val received = LinkedBlockingQueue<ByteArray>()
            tunnel.onTcpStreamData = { _, data -> received.add(data) }
            var outerSeq = 1
            var innerSeq = 1
            fun enqueuePeerTcp(seq: Long, ack: Long, flags: Int, payload: ByteArray = ByteArray(0)) {
                val seg = tcp(srcPort = 9950, dstPort = sa.clientPortS, seq = seq, ack = ack, flags = flags, payload = payload)
                val esp = innerEsp(sa, seg, innerSeq++, spi = sa.clientSpiS, nextHeader = 6)
                socket.enqueue(outerEsp(live, ipv4(esp, outerSeq, protocol = 50), outerSeq++))
            }

            tunnel.start()
            enqueuePeerTcp(seq = 5000L, ack = 0L, flags = 0x02)
            val synAck = unwrapOutboundInnerTcp(live, sa, socket.sent.nextFixture())
            val part1 = "MESSAGE sip:u@10.0.0.1 SIP/2.0\r\n".toByteArray()
            val part2 = "Content-Length: 4\r\n\r\nTEST".toByteArray()

            // Deliver segment 2 (with FIN!) BEFORE segment 1
            enqueuePeerTcp(seq = 5001L + part1.size, ack = synAck.seq + 1L, flags = 0x19, payload = part2)
            val dupAck = unwrapOutboundInnerTcp(live, sa, socket.sent.nextFixture())
            assertEquals(0x10, dupAck.flags)
            assertEquals(5001L, dupAck.ack)
            assertTrue(received.isEmpty())

            // Now deliver segment 1 -> must reassemble part1+part2, ACK data, deliver stream, then FIN+ACK
            enqueuePeerTcp(seq = 5001L, ack = synAck.seq + 1L, flags = 0x18, payload = part1)
            assertArrayEquals(part1 + part2, received.nextFixture())
            val dataAck = unwrapOutboundInnerTcp(live, sa, socket.sent.nextFixture())
            assertEquals(0x10, dataAck.flags)
            assertEquals(5001L + part1.size + part2.size, dataAck.ack)
            val finAck = unwrapOutboundInnerTcp(live, sa, socket.sent.nextFixture())
            assertEquals(0x11, finAck.flags)
            assertEquals(5001L + part1.size + part2.size + 1L, finAck.ack)
        }
    }

    @Test
    fun espTunnelRelaysTrafficOverSocks5AndBreaksOnControlDrop() {
        val epdgAddr = java.net.InetAddress.getByAddress(byteArrayOf(178.toByte(), 250.toByte(), 12, 34))
        val observedTargets = LinkedBlockingQueue<Pair<String, Int>>()
        val liveRef = java.util.concurrent.atomic.AtomicReference<com.furwolf.openvowifi.ike.IkeV2EpdgClient.LiveEpdgTunnel>()
        val sipPayload = sip("via-socks5")

        Socks5UdpTransportTest.MockSocks5Server(
            requireUser = "uk",
            requirePass = "secret",
            udpHandler = { targetAddr, targetPort, _ ->
                observedTargets.add(targetAddr.hostAddress.orEmpty() to targetPort)
                val currentLive = liveRef.get() ?: return@MockSocks5Server null
                outerEsp(currentLive, ipv4(udp(sipPayload), 77), 1)
            }
        ).use { server ->
            val transport = Socks5UdpTransport.connect(
                Socks5ProxyConfig(
                    enabled = true,
                    host = "127.0.0.1",
                    port = server.tcpPort,
                    username = "uk",
                    password = "secret"
                )
            )
            val live = live(transport, remoteAddr = epdgAddr)
            liveRef.set(live)
            val brokenReason = LinkedBlockingQueue<String>()
            val sipRx = LinkedBlockingQueue<ByteArray>()

            EspTunnel(live) {}.use { tunnel ->
                tunnel.onUdpReceived = { _, _, data, _ -> sipRx.add(data) }
                tunnel.onTunnelBroken = { reason -> brokenReason.add(reason) }
                tunnel.start()

                tunnel.sendUdp(31000, 5060, "OPTIONS sip:ims.invalid SIP/2.0\r\n\r\n".toByteArray(), useInnerIpsec = false)
                val (targetIp, targetPort) = observedTargets.nextFixture()
                assertEquals("178.250.12.34", targetIp)
                assertEquals(4500, targetPort)
                assertArrayEquals(sipPayload, sipRx.nextFixture())

                // Dropping the SOCKS5 TCP control socket must break the ESP tunnel immediately
                server.dropControlConnection()
                val reason = brokenReason.nextFixture()
                assertTrue(reason.contains("ESP socket 接收失败"))
            }
        }
    }

    @Test
    fun espTunnelRelaysDomainAddressedPacketsWhenSocks5RemoteDnsEnabled() {
        val epdgDomain = "epdg.epc.mnc020.mcc234.pub.3gppnetwork.org"
        val observedDomains = LinkedBlockingQueue<Pair<String, Int>>()
        val liveRef = java.util.concurrent.atomic.AtomicReference<com.furwolf.openvowifi.ike.IkeV2EpdgClient.LiveEpdgTunnel>()
        val sipPayload = sip("via-socks5-domain")

        Socks5UdpTransportTest.MockSocks5Server(
            udpDomainHandler = { targetHost, targetPort, _ ->
                observedDomains.add(targetHost to targetPort)
                val currentLive = liveRef.get() ?: return@MockSocks5Server null
                outerEsp(currentLive, ipv4(udp(sipPayload), 78), 1)
            }
        ).use { server ->
            val transport = Socks5UdpTransport.connect(
                Socks5ProxyConfig(
                    enabled = true,
                    host = "127.0.0.1",
                    port = server.tcpPort,
                    remoteDns = true
                )
            )
            val live = live(
                transport = transport,
                remoteAddr = java.net.InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)),
                remoteHost = epdgDomain
            )
            liveRef.set(live)
            val sipRx = LinkedBlockingQueue<ByteArray>()

            EspTunnel(live) {}.use { tunnel ->
                tunnel.onUdpReceived = { _, _, data, _ -> sipRx.add(data) }
                tunnel.start()

                tunnel.sendUdp(31000, 5060, "OPTIONS sip:ims.invalid SIP/2.0\r\n\r\n".toByteArray(), useInnerIpsec = false)
                val (targetHost, targetPort) = observedDomains.nextFixture()
                assertEquals(epdgDomain, targetHost)
                assertEquals(4500, targetPort)
                assertArrayEquals(sipPayload, sipRx.nextFixture())
            }
        }
    }

    @Test
    fun computeTcpMssAdaptsToIpv6InnerIpsecOuterSuiteAndSocks5Overhead() {
        val gcm = IkeCrypto.NegotiatedChildSuite(encrId = 20, encrKeyBits = 128, integId = 0)
        val cbc256 = IkeCrypto.NegotiatedChildSuite(encrId = 12, encrKeyBits = 128, integId = 12)
        val domainHdr = 7 + "epdg.epc.mnc020.mcc234.pub.3gppnetwork.org".length // 49B

        data class Case(val v6: Boolean, val inner: Boolean, val ealg: String?, val suite: IkeCrypto.NegotiatedChildSuite, val proxied: Boolean, val socks5: Int, val expected: Int)
        val cases = listOf(
            Case(false, false, null, gcm, false, 0, 1120),
            Case(true, true, "aes-cbc", cbc256, false, 0, 1028),
            Case(true, true, "null", cbc256, true, domainHdr, 928),
            Case(true, true, "aes-cbc", cbc256, true, domainHdr, 900),
            Case(true, true, "null", gcm, true, domainHdr, 948),
            Case(true, true, "des-ede3-cbc", gcm, true, domainHdr, 936),
            Case(true, true, "aes-cbc", cbc256, true, 500, 536) // RFC floor clamp
        )
        for (c in cases) {
            assertEquals(c.expected, EspTunnel.computeTcpMss(c.v6, c.inner, c.ealg, c.suite, c.proxied, c.socks5))
        }
    }

    @Test
    fun proxiedIpv6InnerIpsecTcpSegmentsLargeSipPayloadWithinOuterUdpBudget() {
        val epdgDomain = "epdg.epc.mnc020.mcc234.pub.3gppnetwork.org"
        val socks5HeaderBytes = 7 + epdgDomain.length
        val socket = FixtureSocket()
        val proxiedTransport = object : UdpTransport by DirectUdpTransport(socket) {
            override val isProxied: Boolean = true
            override val routeSummary: String = "socks5://127.0.0.1:7890"
            override fun sendToHost(data: ByteArray, length: Int, targetHost: String, targetPort: Int) {
                send(data, length, java.net.InetAddress.getLoopbackAddress(), targetPort)
            }
        }
        val live = live(
            transport = proxiedTransport,
            ipv6 = true,
            remoteAddr = java.net.InetAddress.getByAddress(byteArrayOf(0, 0, 0, 0)),
            remoteHost = epdgDomain
        )
        EspTunnel(live) {}.use { tunnel ->
            val sa = innerSa(61, ealg = "null").copy(serverPortC = 7001, serverPortS = 7000)
            tunnel.innerSipSa = sa
            val expectedMss = tunnel.effectiveTcpMss(useInnerIpsec = true)
            assertEquals(948, expectedMss)
            tunnel.start()

            var outerSeq = 1
            var innerSeq = 1
            val openThread = java.util.concurrent.atomic.AtomicReference<EspTunnel.TcpConn?>()
            val opener = Thread {
                openThread.set(tunnel.openTcp(sa.clientPortC, sa.serverPortS, useInnerIpsec = true, timeoutMs = 3000))
            }.apply { start() }

            val synWire = socket.sent.nextFixture()
            val syn = unwrapOutboundTcp(live, synWire, sa)
            assertEquals(0x02, syn.flags)
            assertEquals(expectedMss, syn.mssOption)

            val synAckSeg = tcp(
                srcPort = sa.serverPortS,
                dstPort = sa.clientPortC,
                seq = 5000L,
                ack = syn.seq + 1L,
                flags = 0x12,
                ipv6 = true
            )
            socket.enqueue(outerEsp(live, ipv6(innerEsp(sa, synAckSeg, innerSeq++, spi = sa.clientSpiC, nextHeader = 6), nextHeader = 50), outerSeq++, next = 41))
            val handshakeAck = unwrapOutboundTcp(live, socket.sent.nextFixture(), sa)
            assertEquals(0x10, handshakeAck.flags)
            opener.join(3000)
            val conn = openThread.get() ?: throw AssertionError("TCP handshake did not complete")

            val largeSip = ByteArray(1250) { ('A'.code + (it % 26)).toByte() }
            conn.sendData(largeSip)

            val wire1 = socket.sent.nextFixture()
            val wire2 = socket.sent.nextFixture()
            assertTrue("Expected segment 1 outer UDP <= 1120B, got ${wire1.size + socks5HeaderBytes}", wire1.size + socks5HeaderBytes <= 1120)
            assertTrue("Expected segment 2 outer UDP <= 1120B, got ${wire2.size + socks5HeaderBytes}", wire2.size + socks5HeaderBytes <= 1120)
            val seg1 = unwrapOutboundTcp(live, wire1, sa)
            val seg2 = unwrapOutboundTcp(live, wire2, sa)
            assertEquals(expectedMss, seg1.payload.size)
            assertEquals(largeSip.size - expectedMss, seg2.payload.size)
            assertArrayEquals(largeSip, seg1.payload + seg2.payload)

            // Passive incoming SYN-ACK must also advertise the adaptive MSS option.
            val incomingSyn = tcp(srcPort = sa.serverPortC, dstPort = sa.clientPortS, seq = 8000L, ack = 0L, flags = 0x02, ipv6 = true)
            socket.enqueue(outerEsp(live, ipv6(innerEsp(sa, incomingSyn, innerSeq++, spi = sa.clientSpiS, nextHeader = 6), nextHeader = 50), outerSeq++, next = 41))
            val passiveSynAck = unwrapOutboundTcp(live, socket.sent.nextFixture(), sa)
            assertEquals(0x12, passiveSynAck.flags)
            assertEquals(expectedMss, passiveSynAck.mssOption)
        }
    }

    @Test
    fun tcpConnTracksPeerAcksAndResetSendsRstAtLastPeerAckAndLocalSeq() {
        val socket = FixtureSocket()
        val live = live(socket)
        EspTunnel(live) {}.use { tunnel ->
            val sa = innerSa(71, ealg = "null").copy(serverPortC = 7001, serverPortS = 7000)
            tunnel.innerSipSa = sa
            tunnel.start()

            var outerSeq = 1
            var innerSeq = 1
            fun enqueuePeerTcp(seq: Long, ack: Long, flags: Int) {
                val seg = tcp(srcPort = sa.serverPortS, dstPort = sa.clientPortC, seq = seq, ack = ack, flags = flags)
                socket.enqueue(outerEsp(live, ipv4(innerEsp(sa, seg, innerSeq++, spi = sa.clientSpiC, nextHeader = 6), outerSeq, protocol = 50), outerSeq++))
            }

            val connRef = java.util.concurrent.atomic.AtomicReference<EspTunnel.TcpConn?>()
            val opener = Thread {
                connRef.set(tunnel.openTcp(sa.clientPortC, sa.serverPortS, useInnerIpsec = true, timeoutMs = 3000))
            }.apply { start() }

            val syn = unwrapOutboundTcp(live, socket.sent.nextFixture(), sa)
            enqueuePeerTcp(seq = 2000L, ack = syn.seq + 1L, flags = 0x12)
            unwrapOutboundTcp(live, socket.sent.nextFixture(), sa) // handshake ACK
            opener.join(3000)
            val conn = connRef.get() ?: throw AssertionError("TCP handshake did not complete")

            val baseSeq = syn.seq + 1L
            assertEquals(baseSeq, conn.lastPeerAck)
            assertEquals(0L, conn.unackedAgeMs())

            // Send first payload and wait without peer ACK -> unackedAgeMs grows.
            val part1 = "REGISTER-PART-1".toByteArray()
            conn.sendData(part1)
            val seg1 = unwrapOutboundTcp(live, socket.sent.nextFixture(), sa)
            assertEquals(baseSeq, seg1.seq)
            assertEquals(baseSeq, conn.lastPeerAck)
            assertTrue(conn.unackedAgeMs(System.nanoTime() + 12_000_000_000L) >= 12_000L)

            // Peer ACKs part1 -> lastPeerAck advances and unackedAgeMs clears.
            val seqAfterPart1 = baseSeq + part1.size
            enqueuePeerTcp(seq = 2001L, ack = seqAfterPart1, flags = 0x10)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (conn.lastPeerAck != seqAfterPart1 && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
            assertEquals(seqAfterPart1, conn.lastPeerAck)
            assertEquals(0L, conn.unackedAgeMs())

            // Send second payload that is silently dropped (no peer ACK), then reset().
            val part2 = ByteArray(100) { 'X'.code.toByte() }
            conn.sendData(part2)
            unwrapOutboundTcp(live, socket.sent.nextFixture(), sa)
            assertEquals(seqAfterPart1, conn.lastPeerAck)

            conn.reset()
            assertFalse(conn.connected)
            assertTrue(conn.resetOrClosed)

            val rst1 = unwrapOutboundTcp(live, socket.sent.nextFixture(), sa)
            val rst2 = unwrapOutboundTcp(live, socket.sent.nextFixture(), sa)
            assertEquals(0x04, rst1.flags)
            assertEquals(seqAfterPart1, rst1.seq)
            assertEquals(0x04, rst2.flags)
            assertEquals(seqAfterPart1 + part2.size, rst2.seq)
            assertTrue(socket.sent.isEmpty())
        }
    }

    @Test
    fun probeIkeDpdAuthenticatesResponderReplyAndTimesOutWhenUnanswered() {
        val socket = FixtureSocket()
        val live = live(socket)
        EspTunnel(live) {}.use { tunnel ->
            tunnel.start()

            val probeResult = java.util.concurrent.atomic.AtomicReference<Boolean?>()
            val worker = Thread {
                probeResult.set(tunnel.probeIkeDpd(timeoutMs = 2_000L))
            }.apply { start() }

            val dpdReqWire = socket.sent.nextFixture()
            val dpdReq = dpdReqWire.copyOfRange(4, dpdReqWire.size)
            assertEquals(37, dpdReq[18].toInt() and 0xff)
            assertEquals(0x08, dpdReq[19].toInt() and 0xff) // Initiator request
            val msgId = ByteBuffer.wrap(dpdReq, 20, 4).int
            assertArrayEquals(ByteArray(0), decryptReply(live, dpdReqWire))

            // Forged key and mismatched msgId responses must be ignored.
            socket.enqueue(informational(live, msgId, peerKey = key(20, 199), flags = 0x20))
            socket.enqueue(informational(live, msgId + 1, flags = 0x20))
            Thread.sleep(40L)
            assertNull(probeResult.get())

            // Authentic responder reply with matching msgId unblocks probeIkeDpd -> true.
            socket.enqueue(informational(live, msgId, flags = 0x20))
            worker.join(3_000L)
            assertEquals(true, probeResult.get())

            // Unanswered probe times out cleanly -> false.
            assertFalse(tunnel.probeIkeDpd(timeoutMs = 120L))
        }
    }

    @Test
    fun fixedFourTupleReconnectAdvancesIsnAndClearsChallengeAckWithRst() {
        val socket = FixtureSocket()
        val live = live(socket)
        EspTunnel(live) {}.use { tunnel ->
            val sa = innerSa(73, ealg = "null").copy(serverPortC = 7001, serverPortS = 7000)
            tunnel.innerSipSa = sa
            tunnel.start()

            var outerSeq = 1
            var innerSeq = 1
            fun enqueuePeerTcp(seq: Long, ack: Long, flags: Int) {
                val seg = tcp(srcPort = sa.serverPortS, dstPort = sa.clientPortC, seq = seq, ack = ack, flags = flags)
                socket.enqueue(outerEsp(live, ipv4(innerEsp(sa, seg, innerSeq++, spi = sa.clientSpiC, nextHeader = 6), outerSeq, protocol = 50), outerSeq++))
            }

            // First connection on fixed 4-tuple (clientPortC -> 7000).
            val firstRef = java.util.concurrent.atomic.AtomicReference<EspTunnel.TcpConn?>()
            val opener1 = Thread {
                firstRef.set(tunnel.openTcp(sa.clientPortC, sa.serverPortS, useInnerIpsec = true, timeoutMs = 2_000L))
            }.apply { start() }
            val syn1 = unwrapOutboundTcp(live, socket.sent.nextFixture(), sa)
            enqueuePeerTcp(seq = 3000L, ack = syn1.seq + 1L, flags = 0x12)
            unwrapOutboundTcp(live, socket.sent.nextFixture(), sa) // handshake ACK
            opener1.join(2_000L)
            val firstConn = firstRef.get() ?: throw AssertionError("First handshake failed")
            firstConn.reset()
            unwrapOutboundTcp(live, socket.sent.nextFixture(), sa) // RST

            // Reconnect on the exact same 4-tuple: ISN must jump ahead by >= 65536, and Challenge ACK triggers RFC 5961 RST.
            val secondRef = java.util.concurrent.atomic.AtomicReference<EspTunnel.TcpConn?>()
            val opener2 = Thread {
                secondRef.set(tunnel.openTcp(sa.clientPortC, sa.serverPortS, useInnerIpsec = true, timeoutMs = 1_200L))
            }.apply { start() }
            val syn2Attempt1 = unwrapOutboundTcp(live, socket.sent.nextFixture(), sa)
            val isnAdvance = ((syn2Attempt1.seq - (syn1.seq + 1L)).toInt())
            assertTrue("Expected monotonic ISN jump >= 65536, got $isnAdvance", isnAdvance >= 65_536)

            // Peer replies with a Challenge ACK instead of SYN+ACK.
            val challengeAckNum = 777_777L
            enqueuePeerTcp(seq = 4000L, ack = challengeAckNum, flags = 0x10)
            val rfc5961Rst = unwrapOutboundTcp(live, socket.sent.nextFixture(), sa)
            assertEquals(0x04, rfc5961Rst.flags)
            assertEquals(challengeAckNum, rfc5961Rst.seq)

            // Second SYN attempt now receives SYN+ACK and connects cleanly.
            val syn2Attempt2 = unwrapOutboundTcp(live, socket.sent.nextFixture(), sa)
            assertEquals(0x02, syn2Attempt2.flags)
            enqueuePeerTcp(seq = 5000L, ack = syn2Attempt2.seq + 1L, flags = 0x12)
            unwrapOutboundTcp(live, socket.sent.nextFixture(), sa) // handshake ACK
            opener2.join(2_000L)
            assertTrue(secondRef.get()?.connected == true)
        }
    }
}
