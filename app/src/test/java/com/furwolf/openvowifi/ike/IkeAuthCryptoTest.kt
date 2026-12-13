package com.furwolf.openvowifi.ike

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * RFC 7296 §2.15/§2.16 + RFC 5998 AUTH 绑定与基础 PRF 测试 —— 仅公开标准向量与独立重算：
 *  - RFC 4231 Test Case 1/2（HMAC-SHA-256）
 *  - RFC 2202 Test Case 1（HMAC-SHA-1）
 *  - RFC 7296 §2.13/§2.14 的 prf+/SKEYSEED 独立参考实现重算
 *  - AUTH(Shared Key MIC=2) 构造/恒时校验、签名方法拒绝、篡改检测
 * 不包含 PoC、不联网。
 */
class IkeAuthCryptoTest {

    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "")
        return ByteArray(clean.length / 2) { i ->
            ((Character.digit(clean[i * 2], 16) shl 4) + Character.digit(clean[i * 2 + 1], 16)).toByte()
        }
    }

    private fun hmac(alg: String, key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance(alg)
        mac.init(SecretKeySpec(key, alg))
        return mac.doFinal(data)
    }

    // ===== 标准向量：IkeCrypto.prf 即协商 PRF =====

    @Test
    fun `prf HMAC-SHA256 matches RFC 4231 Test Case 1`() {
        val key = ByteArray(20) { 0x0b }
        val data = "Hi There".toByteArray(Charsets.US_ASCII)
        val expected = hex("b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7")
        assertArrayEquals(expected, IkeCrypto.prf(IkeCrypto.PRF_HMAC_SHA2_256, key, data))
    }

    @Test
    fun `prf HMAC-SHA256 matches RFC 4231 Test Case 2`() {
        val key = "Jefe".toByteArray(Charsets.US_ASCII)
        val data = "what do ya want for nothing?".toByteArray(Charsets.US_ASCII)
        val expected = hex("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843")
        assertArrayEquals(expected, IkeCrypto.prf(IkeCrypto.PRF_HMAC_SHA2_256, key, data))
    }

    @Test
    fun `prf HMAC-SHA1 matches RFC 2202 Test Case 1`() {
        val key = ByteArray(20) { 0x0b }
        val data = "Hi There".toByteArray(Charsets.US_ASCII)
        val expected = hex("b617318655057264e28bc0b6fb378c8ef146be00")
        assertArrayEquals(expected, IkeCrypto.prf(IkeCrypto.PRF_HMAC_SHA1, key, data))
    }

    // ===== prf+（RFC 7296 §2.13）独立重算 =====

    @Test
    fun `prfPlus first block equals prf of seed plus counter 1`() {
        val prfId = IkeCrypto.PRF_HMAC_SHA2_256
        val key = hex("0102030405060708090a0b0c0d0e0f10")
        val seed = hex("a1b2c3d4e5")
        val out = IkeCrypto.prfPlus(prfId, key, seed, 40)
        assertEquals(40, out.size)
        val t1 = hmac("HmacSHA256", key, seed + byteArrayOf(0x01))
        assertArrayEquals(t1, out.copyOfRange(0, 32))
    }

    @Test
    fun `prfPlus output length is exact for non block aligned requests`() {
        val key = ByteArray(32) { it.toByte() }
        val seed = ByteArray(7) { (it * 3).toByte() }
        for (len in intArrayOf(1, 15, 31, 32, 33, 64, 65)) {
            assertEquals(len, IkeCrypto.prfPlus(IkeCrypto.PRF_HMAC_SHA2_256, key, seed, len).size)
        }
    }

    // ===== IKE SA 密钥派生（RFC 7296 §2.14）独立重算 =====

    @Test
    fun `deriveIkeSaKeys matches independent SKEYSEED recomputation`() {
        val suite = IkeCrypto.NegotiatedIkeSuite(
            encrId = IkeCrypto.ENCR_AES_CBC,
            encrKeyBits = 256,
            prfId = IkeCrypto.PRF_HMAC_SHA2_256,
            integId = IkeCrypto.INTEG_AUTH_HMAC_SHA2_256_128,
            dhGroup = IkeCrypto.DH_GROUP_14
        )
        val ni = hex("1111111111111111111111111111111111111111111111111111111111111111")
        val nr = hex("2222222222222222222222222222222222222222222222222222222222222222")
        val ss = hex("3333333333333333333333333333333333333333333333333333333333333333")
        val spiI = hex("0102030405060708")
        val spiR = hex("1122334455667788")

        val keys = IkeCrypto.deriveIkeSaKeys(suite, ni, nr, ss, spiI, spiR)

        // 独立重算（RFC 7296 §2.14 公式）
        val skeyseed = hmac("HmacSHA256", ni + nr, ss)
        val seed = ni + nr + spiI + spiR
        val prfLen = 32
        val integLen = 32
        val encrLen = 32
        val total = prfLen + integLen * 2 + encrLen * 2 + prfLen * 2
        var km = ByteArray(0)
        var prev = ByteArray(0)
        var counter = 1
        while (km.size < total) {
            prev = hmac("HmacSHA256", skeyseed, prev + seed + byteArrayOf(counter.toByte()))
            km += prev
            counter++
        }
        km = km.copyOfRange(0, total)

        assertArrayEquals("SK_d", km.copyOfRange(0, 32), keys.skD)
        assertArrayEquals("SK_ai", km.copyOfRange(32, 64), keys.skAi)
        assertArrayEquals("SK_ar", km.copyOfRange(64, 96), keys.skAr)
        assertArrayEquals("SK_ei", km.copyOfRange(96, 128), keys.skEi)
        assertArrayEquals("SK_er", km.copyOfRange(128, 160), keys.skEr)
        assertArrayEquals("SK_pi", km.copyOfRange(160, 192), keys.skPi)
        assertArrayEquals("SK_pr", km.copyOfRange(192, 224), keys.skPr)
    }

    // ===== AUTH 绑定（RFC 7296 §2.15/§2.16 + RFC 5998）=====

    private val prfId = IkeCrypto.PRF_HMAC_SHA2_256
    private val msk = hex("aa112233445566778899001122334455aa112233445566778899001122334455")
    private val realMessage1 = ByteArray(64) { (it * 5 + 1).toByte() }
    private val realMessage2 = ByteArray(80) { (it * 7 + 3).toByte() }
    private val ni = hex("44444444444444444444444444444444")
    private val nr = hex("55555555555555555555555555555555")
    private val idiBody = byteArrayOf(3, 0, 0, 0) + "5555444333222111@nai.epc".toByteArray(Charsets.US_ASCII)
    private val idrBody = byteArrayOf(2, 0, 0, 0) + "ims".toByteArray(Charsets.US_ASCII)
    private val skPi = hex("6666666666666666666666666666666666666666666666666666666666666666")
    private val skPr = hex("7777777777777777777777777777777777777777777777777777777777777777")

    @Test
    fun `initiator AUTH equals independent RFC 7296 computation`() {
        val octets = IkeAuthCrypto.initiatorSignedOctets(realMessage1, nr, idiBody, prfId, skPi)
        // 独立计算: prf(SK_pi, IDi') 拼接
        val refOctets = realMessage1 + nr + hmac("HmacSHA256", skPi, idiBody)
        assertArrayEquals(refOctets, octets)

        val authKey = hmac("HmacSHA256", msk, "Key Pad for IKEv2".toByteArray(Charsets.US_ASCII))
        val expectedMac = hmac("HmacSHA256", authKey, refOctets)
        val body = IkeAuthCrypto.buildSharedKeyAuthBody(prfId, msk, octets)
        assertEquals(2, body[0].toInt() and 0xFF) // Auth Method = Shared Key MIC
        assertEquals(4 + expectedMac.size, body.size)
        assertArrayEquals(expectedMac, body.copyOfRange(4, body.size))
    }

    @Test
    fun `responder AUTH verification passes for genuine binding and fails on tampering`() {
        val octets = IkeAuthCrypto.responderSignedOctets(realMessage2, ni, idrBody, prfId, skPr)
        val body = IkeAuthCrypto.buildSharedKeyAuthBody(prfId, msk, octets)

        val ok = IkeAuthCrypto.verifyResponderSharedKeyAuth(
            body, prfId, msk, realMessage2, ni, idrBody, skPr
        )
        assertTrue(ok.verified)

        // 篡改 AUTH 数据任意一字节 -> 失败
        val tampered = body.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
        val bad = IkeAuthCrypto.verifyResponderSharedKeyAuth(
            tampered, prfId, msk, realMessage2, ni, idrBody, skPr
        )
        assertFalse(bad.verified)
        assertTrue(bad.failureReason.isNotEmpty())

        // 换 MSK（模拟中间人不掌握真实 MSK）-> 失败
        val wrongMsk = msk.copyOf().also { it[0] = (it[0].toInt() xor 0x80).toByte() }
        val wrong = IkeAuthCrypto.verifyResponderSharedKeyAuth(
            body, prfId, wrongMsk, realMessage2, ni, idrBody, skPr
        )
        assertFalse(wrong.verified)

        // 换 RealMessage2（SA_INIT 响应字节不一致）-> 失败
        val wrongMsg2 = realMessage2.copyOf().also { it[10] = (it[10].toInt() xor 0x01).toByte() }
        val wrong2 = IkeAuthCrypto.verifyResponderSharedKeyAuth(
            body, prfId, msk, wrongMsg2, ni, idrBody, skPr
        )
        assertFalse(wrong2.verified)

        // 换 IDr'（末轮 IDr 与首个响应不一致）-> 失败
        val wrongIdr = idrBody.copyOf().also { it[4] = 'X'.code.toByte() }
        val wrong3 = IkeAuthCrypto.verifyResponderSharedKeyAuth(
            body, prfId, msk, realMessage2, ni, wrongIdr, skPr
        )
        assertFalse(wrong3.verified)
    }

    @Test
    fun `responder AUTH with signature method must fail`() {
        val octets = IkeAuthCrypto.responderSignedOctets(realMessage2, ni, idrBody, prfId, skPr)
        val body = IkeAuthCrypto.buildSharedKeyAuthBody(prfId, msk, octets)
        // 篡改为签名类方法 12/13/14/1/9 —— 一律拒绝
        for (method in intArrayOf(1, 9, 10, 11, 12, 13, 14, 15)) {
            val sigBody = body.copyOf().also { it[0] = method.toByte() }
            val res = IkeAuthCrypto.verifyResponderSharedKeyAuth(
                sigBody, prfId, msk, realMessage2, ni, idrBody, skPr
            )
            assertFalse("method=$method must fail", res.verified)
            assertTrue(res.failureReason.contains(method.toString()))
        }
    }

    @Test
    fun `responder AUTH with wrong length must fail`() {
        val octets = IkeAuthCrypto.responderSignedOctets(realMessage2, ni, idrBody, prfId, skPr)
        val body = IkeAuthCrypto.buildSharedKeyAuthBody(prfId, msk, octets)
        val short = body.copyOfRange(0, 4 + 16) // 截断为 16B（与 PRF 32B 不符）
        val res = IkeAuthCrypto.verifyResponderSharedKeyAuth(
            short, prfId, msk, realMessage2, ni, idrBody, skPr
        )
        assertFalse(res.verified)

        val empty = ByteArray(0)
        val resEmpty = IkeAuthCrypto.verifyResponderSharedKeyAuth(
            empty, prfId, msk, realMessage2, ni, idrBody, skPr
        )
        assertFalse(resEmpty.verified)
    }

    @Test
    fun `keyPad matches RFC 7296 17 ASCII characters`() {
        assertEquals(17, IkeAuthCrypto.KEY_PAD_FOR_IKEV2.length)
        val authKey = IkeAuthCrypto.deriveAuthKey(prfId, msk)
        assertArrayEquals(
            hmac("HmacSHA256", msk, "Key Pad for IKEv2".toByteArray(Charsets.US_ASCII)),
            authKey
        )
    }

    @Test
    fun `constantTimeEquals handles equal unequal and length mismatched inputs`() {
        val a = hex("00112233445566778899aabbccddeeff")
        assertTrue(IkeAuthCrypto.constantTimeEquals(a, a.copyOf()))
        assertFalse(IkeAuthCrypto.constantTimeEquals(a, a.copyOf().also { b -> b[3] = 0x00 }))
        assertFalse(IkeAuthCrypto.constantTimeEquals(a, a.copyOfRange(0, 15)))
        assertFalse(IkeAuthCrypto.constantTimeEquals(a, ByteArray(16)))
        // 共同前缀但不同长度 -> false
        assertFalse(IkeAuthCrypto.constantTimeEquals(a, a + byteArrayOf(0x00)))
    }

    @Test
    fun `supported EAP types are exactly AKA and AKA prime`() {
        assertEquals(setOf(23, 50), IkeAuthCrypto.SUPPORTED_EAP_TYPES)
    }
}
