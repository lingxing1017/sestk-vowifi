package com.furwolf.openvowifi.ike

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * IKE SA 加解密与 Child SA 密钥派生的正确性/边界测试（RFC 7296 §2.14/§2.17/§3.14）。
 * 全部使用本地固定数据；SK 通道方向（出站 SK_ai/SK_ei，入站 SK_ar/SK_er）与
 * EspTunnel 的用法保持一致。不包含 PoC、不联网。
 */
class IkeCryptoTest {

    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "")
        return ByteArray(clean.length / 2) { i ->
            ((Character.digit(clean[i * 2], 16) shl 4) + Character.digit(clean[i * 2 + 1], 16)).toByte()
        }
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun cbcSuite() = IkeCrypto.NegotiatedIkeSuite(
        encrId = IkeCrypto.ENCR_AES_CBC,
        encrKeyBits = 256,
        prfId = IkeCrypto.PRF_HMAC_SHA2_256,
        integId = IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128,
        dhGroup = IkeCrypto.DH_GROUP_14
    )

    private fun gcmSuite() = IkeCrypto.NegotiatedIkeSuite(
        encrId = IkeCrypto.ENCR_AES_GCM_16,
        encrKeyBits = 256,
        prfId = IkeCrypto.PRF_HMAC_SHA2_256,
        integId = 0,
        dhGroup = IkeCrypto.DH_GROUP_19
    )

    private fun fixedKeys(suite: IkeCrypto.NegotiatedIkeSuite): IkeCrypto.IkeSaKeys {
        val encrLen = suite.encrKeyBytes + if (suite.isAead) 4 else 0
        val skEiBytes = ByteArray(encrLen) { ((it + 1) % 251).toByte() }
        val skErBytes = ByteArray(encrLen) { ((it + 101) % 251).toByte() }
        return IkeCrypto.IkeSaKeys(
            suite = suite,
            skD = hex("0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20"),
            skAi = hex("2122232425262728292a2b2c2d2e2f303132333435363738393a3b3c3d3e3f40"),
            skAr = hex("4142434445464748494a4b4c4d4e4f505152535455565758595a5b5c5d5e5f60"),
            skEi = skEiBytes,
            skEr = skErBytes,
            skPi = hex("6162636465666768696a6b6c6d6e6f707172737475767778797a7b7c7d7e7f80"),
            skPr = hex("8182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9fa0")
        )
    }

    /**
     * 构造“响应方视角”的密钥组：入站 SK_ar/SK_er 放置发起方的 SK_ai/SK_ei。
     * 与 EspTunnel 对 IkeCrypto 方向语义的用法一致。
     */
    private fun responderViewKeys(initiatorKeys: IkeCrypto.IkeSaKeys): IkeCrypto.IkeSaKeys =
        IkeCrypto.IkeSaKeys(
            suite = initiatorKeys.suite,
            skD = initiatorKeys.skD,
            skAi = initiatorKeys.skAr,
            skAr = initiatorKeys.skAi,
            skEi = initiatorKeys.skEr,
            skEr = initiatorKeys.skEi,
            skPi = initiatorKeys.skPr,
            skPr = initiatorKeys.skPi
        )

    // ===== AES-CBC + HMAC-SHA256-128 SK 通道 =====

    @Test
    fun `SK CBC encrypt decrypt round trip with initiator to responder direction`() {
        val keys = fixedKeys(cbcSuite())
        val spiI = hex("0102030405060708")
        val spiR = hex("1122334455667788")
        val inner = ByteArray(200) { (it % 251).toByte() }

        val packet = IkeCrypto.buildEncryptedIkeMessage(
            keys, spiI, spiR, 35, 0x08, 4, 48, inner
        )
        // 总长度字段与实际一致
        val declaredLen = ((packet[24].toInt() and 0xFF) shl 24) or ((packet[25].toInt() and 0xFF) shl 16) or
            ((packet[26].toInt() and 0xFF) shl 8) or (packet[27].toInt() and 0xFF)
        assertEquals(packet.size, declaredLen)

        val responderKeys = responderViewKeys(keys)
        val plain = IkeCrypto.decryptSkOrSkfPayload(responderKeys, packet, 32)
        assertArrayEquals(inner, plain)
    }

    @Test(expected = SecurityException::class)
    fun `SK CBC tampered ciphertext or ICV must fail integrity check`() {
        val keys = fixedKeys(cbcSuite())
        val spiI = hex("0102030405060708")
        val spiR = hex("1122334455667788")
        val inner = ByteArray(120) { 0x5A }
        val packet = IkeCrypto.buildEncryptedIkeMessage(keys, spiI, spiR, 35, 0x08, 5, 48, inner)

        // 篡改密文中间一字节 -> ICV 校验失败（恒时比较后抛 SecurityException）
        val tampered = packet.copyOf().also { it[80] = (it[80].toInt() xor 0x01).toByte() }
        IkeCrypto.decryptSkOrSkfPayload(responderViewKeys(keys), tampered, 32)
    }

    @Test(expected = SecurityException::class)
    fun `SK CBC tampered ICV must fail`() {
        val keys = fixedKeys(cbcSuite())
        val packet = IkeCrypto.buildEncryptedIkeMessage(
            keys, hex("0102030405060708"), hex("1122334455667788"), 35, 0x08, 6, 48, ByteArray(64)
        )
        val tampered = packet.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
        IkeCrypto.decryptSkOrSkfPayload(responderViewKeys(keys), tampered, 32)
    }

    // ===== AES-GCM-16 SK 通道 =====

    @Test
    fun `SK GCM encrypt decrypt round trip`() {
        val keys = fixedKeys(gcmSuite())
        val spiI = hex("0102030405060708")
        val spiR = hex("1122334455667788")
        val inner = ByteArray(333) { (it % 7).toByte() }

        val packet = IkeCrypto.buildEncryptedIkeMessage(
            keys, spiI, spiR, 35, 0x08, 7, 48, inner
        )
        val plain = IkeCrypto.decryptSkOrSkfPayload(responderViewKeys(keys), packet, 32)
        assertArrayEquals(inner, plain)
    }

    @Test(expected = Exception::class)
    fun `SK GCM tampered tag must fail`() {
        val keys = fixedKeys(gcmSuite())
        val packet = IkeCrypto.buildEncryptedIkeMessage(
            keys, hex("0102030405060708"), hex("1122334455667788"), 35, 0x08, 8, 48, ByteArray(90)
        )
        val tampered = packet.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
        IkeCrypto.decryptSkOrSkfPayload(responderViewKeys(keys), tampered, 32)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `SK CBC too short packet is rejected`() {
        val keys = fixedKeys(cbcSuite())
        val shorty = ByteArray(40) // 28 + 4 + 8，不足以容纳 IV+密文+ICV
        IkeCrypto.decryptSkOrSkfPayload(responderViewKeys(keys), shorty, 32)
    }

    // ===== Child SA 密钥派生（RFC 7296 §2.17）=====

    @Test
    fun `deriveChildSaKeys matches independent prfPlus recomputation`() {
        val suite = cbcSuite()
        val ikeKeys = fixedKeys(suite)
        val childSuite = IkeCrypto.NegotiatedChildSuite(
            encrId = IkeCrypto.ENCR_AES_CBC,
            encrKeyBits = 256,
            integId = IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128
        )
        val ni = hex("0101" + "0102030405060708090a0b0c0d0e0f10" + "1111")
        val nr = hex("0202" + "112233445566778899aabbccddeeff00" + "2222")
        val spiI = hex("aabbccdd")
        val spiR = hex("99887766")

        val childKeys = IkeCrypto.deriveChildSaKeys(ikeKeys, childSuite, ni, nr, spiI, spiR)

        // KEYMAT = prf+(SK_d, Ni | Nr)，顺序 all-i-then-all-r
        val total = (32 + 32) * 2
        var km = ByteArray(0)
        var prev = ByteArray(0)
        var counter = 1
        while (km.size < total) {
            prev = hmacSha256(ikeKeys.skD, prev + ni + nr + byteArrayOf(counter.toByte()))
            km += prev
            counter++
        }
        km = km.copyOfRange(0, total)
        assertArrayEquals("encrI(出站)", km.copyOfRange(0, 32), childKeys.encrI)
        assertArrayEquals("integI(出站)", km.copyOfRange(32, 64), childKeys.integI)
        assertArrayEquals("encrR(入站)", km.copyOfRange(64, 96), childKeys.encrR)
        assertArrayEquals("integR(入站)", km.copyOfRange(96, 128), childKeys.integR)
    }

    @Test
    fun `deriveChildSaKeys GCM includes 4 byte salt`() {
        val ikeKeys = fixedKeys(gcmSuite())
        val childSuite = IkeCrypto.NegotiatedChildSuite(
            encrId = IkeCrypto.ENCR_AES_GCM_16,
            encrKeyBits = 256,
            integId = 0
        )
        val childKeys = IkeCrypto.deriveChildSaKeys(
            ikeKeys, childSuite, ByteArray(32) { 1 }, ByteArray(32) { 2 },
            hex("aabbccdd"), hex("99887766")
        )
        assertEquals(36, childKeys.encrI.size) // 32B key + 4B salt
        assertEquals(36, childKeys.encrR.size)
        assertEquals(0, childKeys.integI.size) // AEAD 无独立 INTEG
        assertEquals(0, childKeys.integR.size)
    }

    // ===== DH 一致性（本地密钥对）=====

    @Test
    fun `DH group 19 shared secret is symmetric`() {
        val a = IkeCrypto.generateDhKeyPair(IkeCrypto.DH_GROUP_19)
        val b = IkeCrypto.generateDhKeyPair(IkeCrypto.DH_GROUP_19)
        val s1 = a.computeSharedSecret(b.publicKeyBytes)
        val s2 = b.computeSharedSecret(a.publicKeyBytes)
        assertArrayEquals(s1, s2)
        // ECP-256 (secp256r1)：X 坐标固定 32 字节
        assertEquals(32, s1.size)
        assertEquals(64, a.publicKeyBytes.size) // X||Y 各 32 字节
    }

    @Test
    fun `DH group 2 shared secret is symmetric and fixed length`() {
        val a = IkeCrypto.generateDhKeyPair(IkeCrypto.DH_GROUP_2)
        val b = IkeCrypto.generateDhKeyPair(IkeCrypto.DH_GROUP_2)
        val s1 = a.computeSharedSecret(b.publicKeyBytes)
        val s2 = b.computeSharedSecret(a.publicKeyBytes)
        assertArrayEquals(s1, s2)
        assertEquals(128, s1.size)
        assertEquals(128, a.publicKeyBytes.size)
    }

    // ===== 完整性 ICV 长度表 =====

    @Test
    fun `integrity ICV and key length tables match RFC 7296 transform ids`() {
        assertEquals(12, IkeCrypto.integIcvLength(IkeCrypto.INTEG_AUTH_HMAC_SHA1_96))
        assertEquals(16, IkeCrypto.integIcvLength(IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128))
        assertEquals(24, IkeCrypto.integIcvLength(IkeCrypto.INTEG_AUTH_HMAC_SHA2_384_192))
        assertEquals(32, IkeCrypto.integIcvLength(IkeCrypto.INTEG_AUTH_HMAC_SHA2_512_256))
        assertEquals(20, IkeCrypto.integKeyLength(IkeCrypto.INTEG_AUTH_HMAC_SHA1_96))
        assertEquals(32, IkeCrypto.integKeyLength(IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128))
        assertEquals(48, IkeCrypto.integKeyLength(IkeCrypto.INTEG_AUTH_HMAC_SHA2_384_192))
        assertEquals(64, IkeCrypto.integKeyLength(IkeCrypto.INTEG_AUTH_HMAC_SHA2_512_256))
        assertTrue(cbcSuite().toString().contains("AES-CBC-256"))
        assertTrue(gcmSuite().toString().contains("AES-GCM-16-256"))
    }

    @Test
    fun `computeIntegrityIcv truncates HMAC output to transform length`() {
        val key = ByteArray(32) { 0x33 }
        val data = ByteArray(100) { (it % 9).toByte() }
        val icv = IkeCrypto.computeIntegrityIcv(IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128, key, data)
        assertEquals(16, icv.size)
        assertArrayEquals(hmacSha256(key, data).copyOfRange(0, 16), icv)
    }

    @Test
    fun `DH computeSharedSecret rejects malformed peer key sizes`() {
        val ecp = IkeCrypto.generateDhKeyPair(IkeCrypto.DH_GROUP_19)
        assertThrowsIllegalArgument { ecp.computeSharedSecret(ByteArray(31)) }
        assertThrowsIllegalArgument { ecp.computeSharedSecret(ByteArray(65)) }

        val modp = IkeCrypto.generateDhKeyPair(IkeCrypto.DH_GROUP_2)
        assertThrowsIllegalArgument { modp.computeSharedSecret(ByteArray(0)) }
    }

    @Test
    fun `decryptSkOrSkfPayload rejects truncated AEAD packet`() {
        val keys = fixedKeys(gcmSuite())
        val truncated = ByteArray(32 + 8 + 15) // 1 byte short of IV(8) + GCM tag(16)
        assertThrowsIllegalArgument { IkeCrypto.decryptSkOrSkfPayload(keys, truncated, 32) }
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
