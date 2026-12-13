package com.furwolf.openvowifi.ike

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/**
 * IKE 响应关联性门卫（RFC 7296 §2.2/§2.6/§3.1）与 198.18.0.0/15 fake-ip 策略的
 * 边界验证。仅本地内存数据，无 PoC、无网络。
 */
class IkeMessageGuardTest {

    private val spiI = ByteArray(8) { (it + 1).toByte() }
    private val spiR = ByteArray(8) { (it + 0x11).toByte() }
    private val otherSpi = ByteArray(8) { (it + 0x55).toByte() }

    /** 构造一个最小 IKE 报文头（28B）+ 指定数量的填充字节 */
    private fun buildIkePacket(
        nextPayload: Int,
        exchangeType: Int,
        flags: Int,
        messageId: Int,
        bodyLen: Int,
        spiInitiator: ByteArray = spiI,
        spiResponder: ByteArray = spiR
    ): ByteArray {
        val totalLen = IkeMessageGuard.HEADER_LEN + bodyLen
        val buf = ByteArray(totalLen)
        IkeCrypto.writeIkeHeader(buf, spiInitiator, spiResponder, nextPayload, exchangeType, flags, messageId, totalLen)
        for (i in IkeMessageGuard.HEADER_LEN until totalLen) {
            buf[i] = (i and 0xFF).toByte()
        }
        return buf
    }

    // ===== trimToIkeLength =====

    @Test
    fun `trimToIkeLength accepts exact and trailing garbage packets`() {
        val pkt = buildIkePacket(41, 34, 0x20, 0, 16)
        val exact = IkeMessageGuard.trimToIkeLength(pkt)
        assertTrue(exact != null)
        assertArrayEquals(pkt, exact)

        val padded = pkt + ByteArray(13) { 0xEE.toByte() } // UDP 尾随垃圾
        val trimmed = IkeMessageGuard.trimToIkeLength(padded)
        assertTrue(trimmed != null)
        assertArrayEquals(pkt, trimmed)
    }

    @Test
    fun `trimToIkeLength rejects short and inconsistent length fields`() {
        assertNull(IkeMessageGuard.trimToIkeLength(ByteArray(27)))
        assertNull(IkeMessageGuard.trimToIkeLength(ByteArray(4)))

        // 声明长度超出实际接收（截断报文）
        val truncated = buildIkePacket(41, 34, 0x20, 0, 32).copyOfRange(0, 40)
        assertNull(IkeMessageGuard.trimToIkeLength(truncated))

        // 声明长度 < 28
        val bogus = buildIkePacket(41, 34, 0x20, 0, 8)
        bogus[24] = 0; bogus[25] = 0; bogus[26] = 0; bogus[27] = 10
        assertNull(IkeMessageGuard.trimToIkeLength(bogus))
    }

    // ===== isAssociatedResponse =====

    @Test
    fun `valid SA INIT response passes with null expected SPIr`() {
        val resp = buildIkePacket(33, 34, 0x20, 0, 40, spiResponder = otherSpi) // 新分配 SPIr
        assertTrue(
            IkeMessageGuard.isAssociatedResponse(resp, spiI, null, 34, 0)
        )
        val zeroSpiR = buildIkePacket(41, 34, 0x20, 0, 8, spiResponder = ByteArray(8)) // COOKIE 响应
        assertTrue(
            IkeMessageGuard.isAssociatedResponse(zeroSpiR, spiI, null, 34, 0)
        )
    }

    @Test
    fun `valid IKE AUTH response passes with exact SPI pair`() {
        val resp = buildIkePacket(46, 35, 0x20, 3, 64)
        assertTrue(IkeMessageGuard.isAssociatedResponse(resp, spiI, spiR, 35, 3))
    }

    @Test
    fun `responses with initiator flag or missing response flag are rejected`() {
        val asInitiator = buildIkePacket(46, 35, 0x28, 3, 64) // I=1,R=1
        assertFalse(IkeMessageGuard.isAssociatedResponse(asInitiator, spiI, spiR, 35, 3))

        val notResponse = buildIkePacket(46, 35, 0x00, 3, 64) // R=0
        assertFalse(IkeMessageGuard.isAssociatedResponse(notResponse, spiI, spiR, 35, 3))
    }

    @Test
    fun `wrong version exchange type message id or SPI are rejected`() {
        val base = buildIkePacket(46, 35, 0x20, 3, 64)

        val wrongVersion = base.copyOf().also { it[17] = 0x21 } // 2.1
        assertFalse(IkeMessageGuard.isAssociatedResponse(wrongVersion, spiI, spiR, 35, 3))

        val wrongExchange = base.copyOf().also { it[18] = 37 }
        assertFalse(IkeMessageGuard.isAssociatedResponse(wrongExchange, spiI, spiR, 35, 3))

        val wrongMsgId = base.copyOf().also { it[23] = 4 }
        assertFalse(IkeMessageGuard.isAssociatedResponse(wrongMsgId, spiI, spiR, 35, 3))

        val wrongSpiI = base.copyOf().also { it[0] = 0x7F }
        assertFalse(IkeMessageGuard.isAssociatedResponse(wrongSpiI, spiI, spiR, 35, 3))

        val wrongSpiR = base.copyOf().also { it[8] = 0x7F }
        assertFalse(IkeMessageGuard.isAssociatedResponse(wrongSpiR, spiI, spiR, 35, 3))

        // SA_INIT 阶段 SPIi 不匹配同样拒绝
        assertFalse(IkeMessageGuard.isAssociatedResponse(wrongSpiI, spiI, null, 34, 0))

        // 短报文拒绝
        assertFalse(IkeMessageGuard.isAssociatedResponse(ByteArray(28), spiI, spiR, 35, 3))
    }

    // ===== SK/SKF 载荷长度一致性 =====

    @Test
    fun `skPayloadLengthMatches detects length field inconsistency`() {
        // nextPayload=46 (SK)，载荷头 4B：NextPayload=0, Reserved, Len
        val body = 60
        val pkt = buildIkePacket(46, 35, 0x20, 3, 4 + body)
        pkt[28] = 0 // SK 内层 NextPayload
        pkt[29] = 0
        pkt[30] = ((4 + body) ushr 8).toByte()
        pkt[31] = ((4 + body) and 0xFF).toByte()
        assertTrue(IkeMessageGuard.skPayloadLengthMatches(pkt))

        val tampered = pkt.copyOf().also { it[31] = (it[31] + 1).toByte() }
        assertFalse(IkeMessageGuard.skPayloadLengthMatches(tampered))

        val short = buildIkePacket(46, 35, 0x20, 3, 0) // 28B，不足 SK 头
        assertFalse(IkeMessageGuard.skPayloadLengthMatches(short))
    }

    // ===== SKF 分片头（RFC 7383）=====

    @Test
    fun `parseSkfFragmentHeader validates fragment numbering`() {
        fun skf(frag: Int, total: Int, bodyLen: Int): ByteArray {
            val pkt = buildIkePacket(53, 35, 0x20, 3, 8 + bodyLen)
            pkt[28] = 0
            pkt[29] = 0
            pkt[30] = ((8 + bodyLen) ushr 8).toByte()
            pkt[31] = ((8 + bodyLen) and 0xFF).toByte()
            pkt[32] = (frag ushr 8).toByte()
            pkt[33] = (frag and 0xFF).toByte()
            pkt[34] = (total ushr 8).toByte()
            pkt[35] = (total and 0xFF).toByte()
            return pkt
        }
        assertEquals(1 to 3, IkeMessageGuard.parseSkfFragmentHeader(skf(1, 3, 16)))
        assertEquals(3 to 3, IkeMessageGuard.parseSkfFragmentHeader(skf(3, 3, 16)))
        assertNull(IkeMessageGuard.parseSkfFragmentHeader(skf(0, 3, 16))) // 编号从 1 开始
        assertNull(IkeMessageGuard.parseSkfFragmentHeader(skf(4, 3, 16))) // 编号超出总数
        assertNull(IkeMessageGuard.parseSkfFragmentHeader(skf(1, 0, 16))) // 总数为 0
        assertNull(IkeMessageGuard.parseSkfFragmentHeader(skf(1, 65, 16))) // 超过内存上限
        assertNull(IkeMessageGuard.parseSkfFragmentHeader(skf(1, 2, 4).copyOfRange(0, 32))) // 头部截断
    }

    // ===== 198.18.0.0/15 fake-ip 策略 =====

    @Test
    fun `fake-ip classification covers exactly 198_18_0_0_15`() {
        fun v4(a: Int, b: Int, c: Int, d: Int) = InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()))

        assertTrue(IkeAddressPolicy.isFakeIp19818(v4(198, 18, 0, 0)))
        assertTrue(IkeAddressPolicy.isFakeIp19818(v4(198, 18, 255, 255)))
        assertTrue(IkeAddressPolicy.isFakeIp19818(v4(198, 19, 0, 1)))
        assertTrue(IkeAddressPolicy.isFakeIp19818(v4(198, 19, 255, 254)))
        // 边界外
        assertFalse(IkeAddressPolicy.isFakeIp19818(v4(198, 17, 255, 255)))
        assertFalse(IkeAddressPolicy.isFakeIp19818(v4(198, 20, 0, 0)))
        assertFalse(IkeAddressPolicy.isFakeIp19818(v4(197, 18, 0, 1)))
        assertFalse(IkeAddressPolicy.isFakeIp19818(v4(199, 18, 0, 1)))
        // IPv6 不属于该段
        assertFalse(
            IkeAddressPolicy.isFakeIp19818(
                InetAddress.getByAddress(ByteArray(16) { 0x20.toByte() })
            )
        )
    }

    @Test
    fun `preferRealAddresses keeps relative order and moves fake-ip last`() {
        fun v4(a: Int, b: Int, c: Int, d: Int) = InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte())
        )
        val realA = v4(10, 1, 2, 3)
        val fakeA = v4(198, 18, 5, 5)
        val realB = v4(100, 64, 0, 1)
        val fakeB = v4(198, 19, 7, 7)

        val ordered = IkeAddressPolicy.preferRealAddresses(listOf(fakeA, realA, fakeB, realB))
        assertEquals(listOf(realA, realB, fakeA, fakeB), ordered)

        // 全 fake-ip 时保持原序（不硬失败）
        val onlyFake = IkeAddressPolicy.preferRealAddresses(listOf(fakeA, fakeB))
        assertEquals(listOf(fakeA, fakeB), onlyFake)

        // 空列表
        assertTrue(IkeAddressPolicy.preferRealAddresses(emptyList()).isEmpty())
        assertTrue(IkeAddressPolicy.fakeIpAddresses(listOf(realA, realB)).isEmpty())
        assertEquals(1, IkeAddressPolicy.fakeIpAddresses(listOf(realA, fakeA)).size)
    }
}
