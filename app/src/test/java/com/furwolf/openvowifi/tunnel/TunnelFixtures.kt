package com.furwolf.openvowifi.tunnel

import com.furwolf.openvowifi.ike.DirectUdpTransport
import com.furwolf.openvowifi.ike.IkeCrypto
import com.furwolf.openvowifi.ike.IkeV2EpdgClient
import com.furwolf.openvowifi.ike.UdpTransport
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// Unbound, in-memory UDP fixture. send() and receive() never transmit any network traffic.
internal class FixtureSocket : DatagramSocket(null as SocketAddress?) {
    val sent = LinkedBlockingQueue<ByteArray>()
    val receiveCalls = AtomicInteger()
    val receiving = CountDownLatch(1)
    private val incoming = LinkedBlockingQueue<Any>()

    fun enqueue(packet: ByteArray) { incoming.add(packet) }
    fun enqueue(error: IOException) { incoming.add(error) }

    override fun receive(p: DatagramPacket) {
        receiveCalls.incrementAndGet()
        receiving.countDown()
        when (val input = incoming.poll(3, TimeUnit.SECONDS) ?: SocketTimeoutException()) {
            is IOException -> throw input
            is ByteArray -> {
                check(input.size <= p.length)
                input.copyInto(p.data, p.offset)
                p.length = input.size
                p.address = InetAddress.getLoopbackAddress()
                p.port = 4500
            }
        }
    }

    override fun send(p: DatagramPacket) {
        if (isClosed) throw SocketException("Socket closed")
        sent.add(p.data.copyOfRange(p.offset, p.offset + p.length))
    }

    override fun close() {
        super.close()
        enqueue(SocketException("Socket closed"))
    }
}

internal fun <T : Any> BlockingQueue<T>.nextFixture(): T = poll(5, TimeUnit.SECONDS)
    ?: throw AssertionError("Timed out waiting for fixture")

internal object TunnelFixtures {
    private val v4Source = InetAddress.getByName("10.0.0.2").address
    private val v4Target = InetAddress.getByName("10.0.0.1").address
    private val v6Source = InetAddress.getByName("2001:db8::2").address
    private val v6Target = InetAddress.getByName("2001:db8::1").address

    fun live(socket: FixtureSocket, marker: Boolean = true, ipv6: Boolean = false): IkeV2EpdgClient.LiveEpdgTunnel =
        live(DirectUdpTransport(socket), marker = marker, ipv6 = ipv6)

    fun live(
        transport: UdpTransport,
        marker: Boolean = true,
        ipv6: Boolean = false,
        remoteAddr: InetAddress = InetAddress.getLoopbackAddress(),
        remoteHost: String? = null
    ): IkeV2EpdgClient.LiveEpdgTunnel {
        val ike = IkeCrypto.NegotiatedIkeSuite(20, 128, 5, 0, 14)
        val child = IkeCrypto.NegotiatedChildSuite(20, 128, 0)
        return IkeV2EpdgClient.LiveEpdgTunnel(
            transport, remoteAddr, if (marker) 4500 else 500, marker,
            key(8, 9), key(8, 19),
            IkeCrypto.IkeSaKeys(ike, key(32, 29), ByteArray(0), ByteArray(0), key(20, 39), key(20, 59), key(32, 69), key(32, 79)),
            IkeCrypto.ChildSaKeys(child, key(4, 89), key(4, 99), key(20, 109), ByteArray(0), key(20, 129), ByteArray(0)),
            1, if (ipv6) emptyList() else listOf("10.0.0.1/32"), if (ipv6) listOf("2001:db8::1/128") else emptyList(),
            if (ipv6) emptyList() else listOf("10.0.0.2"), if (ipv6) listOf("2001:db8::2") else emptyList(),
            remoteHost = remoteHost
        )
    }

    fun innerSa(seed: Int, spi: Long = 0xf100_0001L, ealg: String = "null", ckSeed: Int = seed + 10) =
        EspTunnel.InnerSipIpsecSa("hmac-sha-1-96", ealg, key(16, seed), key(16, ckSeed), spi, spi + 1,
            0xf200_0001L, 0xf200_0002L, 31000, 31001, 32000, 32001)

    fun sip(label: String, body: ByteArray = ByteArray(0)): ByteArray = (
        "SIP/2.0 200 OK\r\nVia: SIP/2.0/UDP 10.0.0.1:31000;branch=z9hG4bK-offline\r\n" +
            "From: <sip:a@ims.invalid>;tag=a\r\nTo: <sip:b@ims.invalid>;tag=b\r\nCall-ID: $label\r\n" +
            "CSeq: 1 OPTIONS\r\nContent-Type: application/octet-stream\r\nContent-Length: ${body.size}\r\n\r\n"
        ).toByteArray() + body

    fun udp(payload: ByteArray, dstPort: Int = 31000, srcPort: Int = 32000, ipv6: Boolean = false): ByteArray {
        val udp = ByteBuffer.allocate(8 + payload.size).putShort(srcPort.toShort()).putShort(dstPort.toShort())
            .putShort((8 + payload.size).toShort()).putShort(0).put(payload).array()
        if (ipv6) {
            val pseudo = ByteBuffer.allocate(40).put(v6Source).put(v6Target).putInt(udp.size).putInt(17).array()
            val checksum = checksum(pseudo + udp)
            ByteBuffer.wrap(udp).putShort(6, (if (checksum == 0) 0xffff else checksum).toShort())
        }
        return udp
    }

    fun ipv4(payload: ByteArray, id: Int, protocol: Int = 17, offset: Int = 0, more: Boolean = false,
             options: ByteArray = ByteArray(0)): ByteArray {
        val size = 20 + options.size
        val header = ByteBuffer.allocate(size).put((0x40 + size / 4).toByte()).put(0)
            .putShort((size + payload.size).toShort()).putShort(id.toShort())
            .putShort((offset / 8 + if (more) 0x2000 else 0).toShort()).put(64).put(protocol.toByte())
            .putShort(0).put(v4Source).put(v4Target).put(options).array()
        ByteBuffer.wrap(header).putShort(10, checksum(header).toShort())
        return header + payload
    }

    fun ipv6Fragment(payload: ByteArray, id: Int, nextHeader: Int, offset: Int = 0, more: Boolean = false): ByteArray {
        val hopByHop = byteArrayOf(44, 0, 1, 4, 0, 0, 0, 0) // Hop-by-Hop with PadN
        val fragment = ByteBuffer.allocate(8).put(nextHeader.toByte()).put(0)
            .putShort((offset + if (more) 1 else 0).toShort()).putInt(id).array()
        val headers = hopByHop + fragment
        val ip = ByteBuffer.allocate(40).putInt(0x6000_0000).putShort((headers.size + payload.size).toShort())
            .put(0).put(64).put(v6Source).put(v6Target).array()
        return ip + headers + payload
    }

    data class OutboundInnerTcp(
        val innerSpi: Long,
        val innerSeq: Int,
        val srcPort: Int,
        val dstPort: Int,
        val seq: Long,
        val ack: Long,
        val flags: Int,
        val payload: ByteArray
    )

    fun tcp(
        srcPort: Int,
        dstPort: Int,
        seq: Long,
        ack: Long,
        flags: Int,
        payload: ByteArray = ByteArray(0)
    ): ByteArray {
        val seg = ByteBuffer.allocate(20 + payload.size)
            .putShort(srcPort.toShort())
            .putShort(dstPort.toShort())
            .putInt(seq.toInt())
            .putInt(ack.toInt())
            .put((5 shl 4).toByte())
            .put(flags.toByte())
            .putShort(32768.toShort())
            .putShort(0)
            .putShort(0)
            .put(payload)
            .array()
        val pseudo = ByteBuffer.allocate(12).put(v4Source).put(v4Target).put(0).put(6).putShort(seg.size.toShort()).array()
        ByteBuffer.wrap(seg).putShort(16, checksum(pseudo + seg).toShort())
        return seg
    }

    fun innerEsp(
        sa: EspTunnel.InnerSipIpsecSa,
        transport: ByteArray,
        seq: Int,
        spi: Long = sa.clientSpiC,
        nextHeader: Int = 17
    ): ByteArray {
        val header = ByteBuffer.allocate(8).putInt(spi.toInt()).putInt(seq).array()
        val encrypted = if (sa.ealg == "null") {
            espPlain(transport, nextHeader, 4)
        } else {
            val iv = ByteBuffer.allocate(16).putInt(0x9a02_f305.toInt()).putInt(seq).putLong(0x92L).array()
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sa.ck, "AES"), IvParameterSpec(iv))
            iv + cipher.doFinal(espPlain(transport, nextHeader, 16))
        }
        val body = header + encrypted
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(sa.ik.copyOf(20), "HmacSHA1"))
        return body + mac.doFinal(body).copyOf(12)
    }

    fun unwrapOutboundInnerTcp(
        live: IkeV2EpdgClient.LiveEpdgTunnel,
        sa: EspTunnel.InnerSipIpsecSa,
        wire: ByteArray
    ): OutboundInnerTcp {
        // Outer ESP GCM uses childKeys.encrI (client outbound)
        val outerHdr = wire.copyOfRange(0, 8)
        val iv = wire.copyOfRange(8, 16)
        val key = live.childKeys.encrI.copyOf(16)
        val nonce = live.childKeys.encrI.copyOfRange(16, 20) + iv
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(outerHdr)
        val outerPlain = cipher.doFinal(wire.copyOfRange(16, wire.size))
        val outerPad = outerPlain[outerPlain.size - 2].toInt() and 0xff
        val innerIp = outerPlain.copyOfRange(0, outerPlain.size - 2 - outerPad)
        val ipHdrLen = (innerIp[0].toInt() and 0x0f) * 4
        check((innerIp[9].toInt() and 0xff) == 50) { "Expected inner ESP (proto=50)" }
        val innerEsp = innerIp.copyOfRange(ipHdrLen, innerIp.size)
        val bodyLen = innerEsp.size - 12
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(sa.ik.copyOf(20), "HmacSHA1"))
        val expectedIcv = mac.doFinal(innerEsp.copyOfRange(0, bodyLen)).copyOf(12)
        check(expectedIcv.contentEquals(innerEsp.copyOfRange(bodyLen, innerEsp.size))) { "Inner ESP ICV mismatch" }
        val innerSpi = ByteBuffer.wrap(innerEsp, 0, 4).int.toLong() and 0xffffffffL
        val innerSeq = ByteBuffer.wrap(innerEsp, 4, 4).int
        val innerPlain = innerEsp.copyOfRange(8, bodyLen)
        val innerPad = innerPlain[innerPlain.size - 2].toInt() and 0xff
        check((innerPlain[innerPlain.size - 1].toInt() and 0xff) == 6) { "Expected TCP (nextHeader=6)" }
        val tcp = innerPlain.copyOfRange(0, innerPlain.size - 2 - innerPad)
        val bb = ByteBuffer.wrap(tcp)
        val srcPort = bb.short.toInt() and 0xffff
        val dstPort = bb.short.toInt() and 0xffff
        val seq = bb.int.toLong() and 0xffffffffL
        val ack = bb.int.toLong() and 0xffffffffL
        val dataOffset = ((tcp[12].toInt() ushr 4) and 0x0f) * 4
        val flags = tcp[13].toInt() and 0xff
        val payload = tcp.copyOfRange(dataOffset, tcp.size)
        return OutboundInnerTcp(innerSpi, innerSeq, srcPort, dstPort, seq, ack, flags, payload)
    }

    fun outerEsp(live: IkeV2EpdgClient.LiveEpdgTunnel, ip: ByteArray, seq: Int, next: Int = 4): ByteArray {
        val header = ByteBuffer.allocate(8).put(live.childKeys.spiI).putInt(seq).array()
        val iv = ByteBuffer.allocate(8).putLong(seq.toLong()).array()
        val key = live.childKeys.encrR.copyOf(16)
        val nonce = live.childKeys.encrR.copyOfRange(16, 20) + iv
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(header)
        return header + iv + cipher.doFinal(espPlain(ip, next, 4))
    }

    fun informational(live: IkeV2EpdgClient.LiveEpdgTunnel, msgId: Int, type: Int = 0,
                      payload: ByteArray = ByteArray(0), peerKey: ByteArray = live.ikeKeys.skEr): ByteArray {
        val peer = live.ikeKeys.copy(skEi = peerKey, skAi = live.ikeKeys.skAr)
        val packet = IkeCrypto.buildEncryptedIkeMessage(peer, live.spiI, live.spiR, 37, 0, msgId, type, payload)
        return if (live.useNonEspMarkerForIke) ByteArray(4) + packet else packet
    }

    fun decryptReply(live: IkeV2EpdgClient.LiveEpdgTunnel, wire: ByteArray): ByteArray {
        val packet = if (live.useNonEspMarkerForIke) wire.copyOfRange(4, wire.size) else wire
        return IkeCrypto.decryptSkOrSkfPayload(live.ikeKeys.copy(skEr = live.ikeKeys.skEi, skAr = live.ikeKeys.skAi), packet, 32)
    }

    fun ikeDelete() = byteArrayOf(0, 0, 0, 8, 1, 0, 0, 0)
    fun espDelete(spi: ByteArray) = byteArrayOf(0, 0, 0, 12, 3, 4, 0, 1) + spi
    fun key(size: Int, seed: Int) = ByteArray(size) { (it + seed).toByte() }

    private fun espPlain(payload: ByteArray, next: Int, align: Int): ByteArray {
        val pad = (align - (payload.size + 2) % align) % align
        return payload + ByteArray(pad) { (it + 1).toByte() } + byteArrayOf(pad.toByte(), next.toByte())
    }

    private fun checksum(bytes: ByteArray): Int {
        var sum = 0
        for (i in bytes.indices step 2) {
            sum += ((bytes[i].toInt() and 0xff) shl 8) or (bytes.getOrElse(i + 1) { 0 }.toInt() and 0xff)
            sum = (sum and 0xffff) + (sum ushr 16)
        }
        return sum.inv() and 0xffff
    }
}
