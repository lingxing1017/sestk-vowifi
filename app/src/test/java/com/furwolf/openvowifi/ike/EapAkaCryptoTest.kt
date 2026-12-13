package com.furwolf.openvowifi.ike

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * EAP-AKA / EAP-AKA' 密码学单元测试 —— 仅使用公开标准测试向量与边界值：
 *  - RFC 4186 Appendix A.5 (NIST FIPS 186-2 PRF 向量，与 EAP-AKA 同一 PRF)
 *  - RFC 5448 Appendix C (EAP-AKA' 密钥派生向量 Case 1/3/4)
 *  - RFC 4187 §10.15 AT_MAC 构造/校验规则（独立 HMAC 计算参考）
 * 不包含 PoC、不联网。
 */
class EapAkaCryptoTest {

    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "").replace("\n", "")
        require(clean.length % 2 == 0) { "odd hex length" }
        return ByteArray(clean.length / 2) { i ->
            ((Character.digit(clean[i * 2], 16) shl 4) + Character.digit(clean[i * 2 + 1], 16)).toByte()
        }
    }

    // ===== RFC 4186 Appendix A.5: FIPS 186-2 PRF 标准向量 =====

    @Test
    fun `fips1862Prf matches RFC 4186 A_5 vector`() {
        val mk = hex("e576d5ca332e9930018bf1baee2763c795b3c712")
        val out = EapAkaCrypto.fips1862Prf(mk, 160)

        val expected = hex(
            "536e5ebc4465582aa6a8ec9986ebb620" + // K_encr
                "25af1942efcbf4bc72b3943421f2a974" + // K_aut
                "39d45aeaf4e30601983e972b6cfd46d1c363773365690d09cd44976b525f47d3" +
                "a60a985e955c53b090b2e4b73719196a402542968fd14a888f46b9a7886e4488" + // MSK
                "5949eab0fff69d52315c6c634fd14a7f0d52023d56f79698fa6596abeed4f93f" +
                "bb48eb534d985414ceed0d9a8ed33c387c9dfdab92ffbdf240fcecf65a2c93b9" // EMSK
        )
        assertArrayEquals(expected, out)
    }

    // ===== EAP-AKA MK 派生与密钥切分（RFC 4187 §7：MK = SHA1(Identity|IK|CK)）=====

    @Test
    fun `deriveEapAkaKeys matches independent SHA1 MK and split offsets`() {
        val identity = "5555444333222111@nai.epc"
        val ik = hex("9744871ad32bf9bbd1dd5ce54e3e2e5a")
        val ck = hex("5349fbe098649f948f5d2e973a81c00f")

        // 独立计算 MK（标准 SHA-1）
        val md = MessageDigest.getInstance("SHA-1")
        md.update(identity.toByteArray(Charsets.US_ASCII))
        md.update(ik)
        md.update(ck)
        val mk = md.digest()

        val keys = EapAkaCrypto.deriveEapAkaKeys(identity, ck, ik)

        // 切分顺序: K_encr[0..16) K_aut[16..32) MSK[32..96) EMSK[96..160)
        assertEquals(16, keys.kEncr.size)
        assertEquals(16, keys.kAut.size)
        assertEquals(64, keys.msk.size)
        assertEquals(64, keys.emsk.size)
        assertFalse(keys.isPrime)
        val prfOut = EapAkaCrypto.fips1862Prf(mk, 160)
        assertArrayEquals(prfOut.copyOfRange(0, 16), keys.kEncr)
        assertArrayEquals(prfOut.copyOfRange(16, 32), keys.kAut)
        assertArrayEquals(prfOut.copyOfRange(32, 96), keys.msk)
        assertArrayEquals(prfOut.copyOfRange(96, 160), keys.emsk)
    }

    // ===== RFC 5448 Appendix C: EAP-AKA' 密钥派生标准向量 =====

    private fun assertAkaPrimeVector(
        case: String,
        networkName: String,
        rand: String,
        autn: String,
        ik: String,
        ck: String,
        ckPrime: String,
        ikPrime: String,
        kEncr: String,
        kAut: String,
        msk: String,
        emsk: String
    ) {
        val identity = "0555444333222111"
        val keys = EapAkaCrypto.deriveEapAkaPrimeKeys(
            identity = identity,
            ck = hex(ck),
            ik = hex(ik),
            autn = hex(autn),
            networkName = networkName.toByteArray(Charsets.US_ASCII)
        )
        assertTrue(keys.isPrime)
        // 直接按字段断言（CK'/IK' 由测试内独立 HMAC-SHA-256 参考实现重算）
        assertArrayEquals("Case $case CK'", hex(ckPrime), derivedCkPrime(hex(ck), hex(ik), hex(autn), networkName))
        assertArrayEquals("Case $case IK'", hex(ikPrime), derivedIkPrime(hex(ck), hex(ik), hex(autn), networkName))
        assertArrayEquals("Case $case K_encr", hex(kEncr), keys.kEncr)
        assertArrayEquals("Case $case K_aut", hex(kAut), keys.kAut)
        assertArrayEquals("Case $case MSK", hex(msk), keys.msk)
        assertArrayEquals("Case $case EMSK", hex(emsk), keys.emsk)
    }

    // TS 33.402 Annex A.2 独立参考实现（HMAC-SHA-256）
    private fun derivedCkPrime(ck: ByteArray, ik: ByteArray, autn: ByteArray, networkName: String): ByteArray {
        val s = ByteArrayOutputStream()
        s.write(0x20)
        s.write(networkName.toByteArray(Charsets.US_ASCII))
        s.write((networkName.length ushr 8) and 0xFF)
        s.write(networkName.length and 0xFF)
        s.write(autn.copyOfRange(0, 6))
        s.write(0x00)
        s.write(0x06)
        val ckIk = ck + ik
        return hmacSha256(ckIk, s.toByteArray()).copyOfRange(0, 16)
    }

    private fun derivedIkPrime(ck: ByteArray, ik: ByteArray, autn: ByteArray, networkName: String): ByteArray {
        val s = ByteArrayOutputStream()
        s.write(0x20)
        s.write(networkName.toByteArray(Charsets.US_ASCII))
        s.write((networkName.length ushr 8) and 0xFF)
        s.write(networkName.length and 0xFF)
        s.write(autn.copyOfRange(0, 6))
        s.write(0x00)
        s.write(0x06)
        val ckIk = ck + ik
        return hmacSha256(ckIk, s.toByteArray()).copyOfRange(16, 32)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    @Test
    fun `deriveEapAkaPrimeKeys matches RFC 5448 Case 1 (WLAN, Milenage)`() {
        assertAkaPrimeVector(
            case = "1",
            networkName = "WLAN",
            rand = "81e92b6c0ee0e12ebceba8d92a99dfa5",
            autn = "bb52e91c747ac3ab2a5c23d15ee351d5",
            ik = "9744871ad32bf9bbd1dd5ce54e3e2e5a",
            ck = "5349fbe098649f948f5d2e973a81c00f",
            ckPrime = "0093962d0dd84aa5684b045c9edffa04",
            ikPrime = "ccfc230ca74fcc96c0a5d61164f5a76c",
            kEncr = "766fa0a6c317174b812d52fbcd11a179",
            kAut = "0842ea722ff6835bfa2032499fc3ec23c2f0e388b4f07543ffc677f1696d71ea",
            msk = "67c42d9aa56c1b79e295e3459fc3d187d42be0bf818d3070e362c5e967a4d544" +
                "e8ecfe19358ab3039aff03b7c930588c055babee58a02650b067ec4e9347c75a",
            emsk = "f861703cd775590e16c7679ea3874ada866311de290764d760cf76df647ea01c" +
                "313f69924bdd7650ca9bac141ea075c4ef9e8029c0e290cdbad5638b63bc23fb"
        )
    }

    @Test
    fun `deriveEapAkaPrimeKeys matches RFC 5448 Case 3 (WLAN, artificial)`() {
        assertAkaPrimeVector(
            case = "3",
            networkName = "WLAN",
            rand = "e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0",
            autn = "a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0",
            ik = "b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0",
            ck = "c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0",
            ckPrime = "cd4c8e5c68f57dd1d7d7dfd0c538e577",
            ikPrime = "3ece6b705dbbf7dfc459a11280c65524",
            kEncr = "897d302fa2847416488c28e20dcb7be4",
            kAut = "c40700e7722483ae3dc7139eb0b88bb558cb3081eccd057f9207d1286ee7dd53",
            msk = "9f7dca9e37bb22029ed986e7cd09d4a70d1ac76d95535c5cac40a7504699bb89" +
                "61a29ef6f3e90f183de5861ad1bedc81ce9916391b401aa006c98785a5756df7",
            emsk = "724de00bdb9e568187be3fe746114557d5018779537ee37f4d3c6c738cb97b9d" +
                "c651bc19bfadc344ffe2b52ca78bd8316b51dacc5f2b1440cb9515521cc7ba23"
        )
    }

    @Test
    fun `deriveEapAkaPrimeKeys matches RFC 5448 Case 4 (HRPD, artificial)`() {
        assertAkaPrimeVector(
            case = "4",
            networkName = "HRPD",
            rand = "e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0",
            autn = "a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0",
            ik = "b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0",
            ck = "c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0c0",
            ckPrime = "8310a71ce6f754889613da8f64d5fb46",
            ikPrime = "5adf14360ae838192db23f6fcb7f8c76",
            kEncr = "745e7439ba238f50fcac4d15d47cd1d9",
            kAut = "3e1d2aa4e677025cfd862a4be18361a13a645765571463df833a9759e8099879",
            msk = "c6d3a6e0ceea951eb20d74f32c3061d0680a04b0b086ee8700ace3e0b95fa026" +
                "83c287beee44432294ff98af26d2cc783bace75c4b0af7fdfeb5511ba8e4cbd0",
            emsk = "7fb56813838adafa99d140c2f198f6dacebfb6afee444961105402b508c7f363" +
                "352cb2919644b50463e6a69354150147ae09cbc54b8a651d8787a6893ed8536d"
        )
    }

    // ===== AT_MAC（RFC 4187 §10.15）：存在性、恒时校验、篡改检测 =====

    /** 构造 EAP-Request/AKA-Challenge，AT_MAC 用测试内独立 HMAC 计算后填入 */
    private fun buildChallengePacket(
        identifier: Int,
        rand: ByteArray,
        autn: ByteArray,
        kAut: ByteArray,
        useHmacSha256: Boolean,
        corruptMac: Boolean = false,
        omitMac: Boolean = false
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(1) // Code: Request
        out.write(identifier)
        out.write(0) // len hi (patch later)
        out.write(0) // len lo
        out.write(23) // Type: EAP-AKA
        out.write(1) // Subtype: AKA-Challenge
        out.write(0); out.write(0) // reserved
        // AT_RAND
        out.write(1); out.write(5); out.write(0); out.write(0)
        out.write(rand)
        // AT_AUTN
        out.write(2); out.write(5); out.write(0); out.write(0)
        out.write(autn)
        // AT_MAC（占位全零）
        if (!omitMac) {
            out.write(11); out.write(5); out.write(0); out.write(0)
            out.write(ByteArray(16))
        }
        var packet = out.toByteArray()
        val totalLen = packet.size
        packet[2] = ((totalLen ushr 8) and 0xFF).toByte()
        packet[3] = (totalLen and 0xFF).toByte()
        if (omitMac) return packet

        val macOffset = totalLen - 16
        val alg = if (useHmacSha256) "HmacSHA256" else "HmacSHA1"
        val mac = Mac.getInstance(alg)
        mac.init(SecretKeySpec(kAut, alg))
        var value = mac.doFinal(packet).copyOfRange(0, 16)
        if (corruptMac) value[0] = (value[0].toInt() xor 0x01).toByte()
        System.arraycopy(value, 0, packet, macOffset, 16)
        return packet
    }

    @Test
    fun `verifyAtMac accepts correctly MACed AKA-Challenge and rejects tampering`() {
        val identity = "5555444333222111@nai.epc"
        val ik = hex("9744871ad32bf9bbd1dd5ce54e3e2e5a")
        val ck = hex("5349fbe098649f948f5d2e973a81c00f")
        val keys = EapAkaCrypto.deriveEapAkaKeys(identity, ck, ik)
        val rand = hex("81e92b6c0ee0e12ebceba8d92a99dfa5")
        val autn = hex("bb52e91c747ac3ab2a5c23d15ee351d5")

        val good = EapAkaCrypto.parseEap(buildChallengePacket(7, rand, autn, keys.kAut, useHmacSha256 = false))
        assertTrue(EapAkaCrypto.hasValidAtMac(good))
        assertTrue(EapAkaCrypto.verifyAtMac(good, keys))

        val corrupted = EapAkaCrypto.parseEap(buildChallengePacket(7, rand, autn, keys.kAut, false, corruptMac = true))
        assertFalse(EapAkaCrypto.verifyAtMac(corrupted, keys))

        val noMac = EapAkaCrypto.parseEap(buildChallengePacket(7, rand, autn, keys.kAut, false, omitMac = true))
        assertFalse(EapAkaCrypto.hasValidAtMac(noMac))
        assertFalse(EapAkaCrypto.verifyAtMac(noMac, keys))
    }

    @Test
    fun `verifyAtMac accepts AKA prime challenge MAC and detects wrong key`() {
        // 使用 RFC 5448 Case 3 的 K_aut（标准向量密钥）
        val kAut = hex("c40700e7722483ae3dc7139eb0b88bb558cb3081eccd057f9207d1286ee7dd53")
        val rand = hex("e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0e0")
        val autn = hex("a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0a0")

        val good = EapAkaCrypto.parseEap(buildChallengePacket(9, rand, autn, kAut, useHmacSha256 = true))
        val goodKeys = EapAkaCrypto.EapAkaKeys(
            kEncr = ByteArray(16), kAut = kAut, msk = ByteArray(64), emsk = ByteArray(64), isPrime = true
        )
        assertTrue(EapAkaCrypto.verifyAtMac(good, goodKeys))

        // 用错误的 K_aut（翻转一位）校验同一报文 -> 必须失败
        val badKAut = kAut.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        val badKeys = EapAkaCrypto.EapAkaKeys(
            kEncr = ByteArray(16), kAut = badKAut, msk = ByteArray(64), emsk = ByteArray(64), isPrime = true
        )
        assertFalse(EapAkaCrypto.verifyAtMac(good, badKeys))
    }

    @Test
    fun `buildAkaChallengeResponse round trip produces self consistent AT_MAC`() {
        val identity = "5555444333222111@nai.epc"
        val ik = hex("9744871ad32bf9bbd1dd5ce54e3e2e5a")
        val ck = hex("5349fbe098649f948f5d2e973a81c00f")
        val keys = EapAkaCrypto.deriveEapAkaKeys(identity, ck, ik)
        val res = hex("28d7b0f2a2ec3de5")

        val response = EapAkaCrypto.buildAkaChallengeResponse(11, EapAkaCrypto.EAP_TYPE_AKA, res, keys)
        assertEquals(2, response[0].toInt() and 0xFF) // Code: Response
        assertEquals(11, response[1].toInt() and 0xFF)
        val parsed = EapAkaCrypto.parseEap(response)
        assertEquals(EapAkaCrypto.EAP_TYPE_AKA, parsed.type)
        assertEquals(EapAkaCrypto.SUBTYPE_AKA_CHALLENGE, parsed.subtype)
        assertTrue(EapAkaCrypto.verifyAtMac(parsed, keys))
        // 篡改一个密文字节后 MAC 必须失配
        val tampered = response.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertFalse(EapAkaCrypto.verifyAtMac(EapAkaCrypto.parseEap(tampered), keys))
    }

    // ===== parseEap 边界行为 =====

    @Test(expected = IllegalArgumentException::class)
    fun `parseEap rejects packets shorter than 4 bytes`() {
        EapAkaCrypto.parseEap(byteArrayOf(1, 2, 3))
    }

    @Test
    fun `parseEap handles success failure identity and unknown types`() {
        val success = byteArrayOf(3, 5, 0, 4)
        val parsed = EapAkaCrypto.parseEap(success)
        assertEquals(EapAkaCrypto.EAP_CODE_SUCCESS, parsed.code)
        assertEquals(5, parsed.identifier)
        assertEquals(0, parsed.type)

        val identityReq = byteArrayOf(1, 0, 0, 5, 1)
        assertEquals(EapAkaCrypto.EAP_TYPE_IDENTITY, EapAkaCrypto.parseEap(identityReq).type)

        val unknown = byteArrayOf(1, 0, 0, 6, 21, 0)
        assertEquals(21, EapAkaCrypto.parseEap(unknown).type)

        val failure = byteArrayOf(4, 9, 0, 4)
        assertEquals(EapAkaCrypto.EAP_CODE_FAILURE, EapAkaCrypto.parseEap(failure).code)
    }

    @Test
    fun `parseEap stops on malformed attribute length`() {
        // AKA 报文但属性长度字段越界 -> 属性解析安全终止
        val pkt = byteArrayOf(
            1, 0, 0, 12, 23, 1, 0, 0,
            1, 9, 0, 0 // AT_RAND 声明 36B 但报文不足
        )
        val parsed = EapAkaCrypto.parseEap(pkt)
        assertTrue(parsed.attributes.isEmpty())
    }

    @Test
    fun `extractors reject short attributes`() {
        // AT_RAND 存在但 value 不足 18B（2B 保留 + 16B RAND）
        val pkt = byteArrayOf(
            1, 0, 0, 16, 23, 1, 0, 0,
            1, 2, 0, 0, 1, 2, 3, 4
        )
        val parsed = EapAkaCrypto.parseEap(pkt)
        assertTrue(parsed.attributes.containsKey(EapAkaCrypto.AT_RAND))
        assertNull(EapAkaCrypto.extractRand(parsed))
        assertNull(EapAkaCrypto.extractAutn(parsed))
        assertNull(EapAkaCrypto.extractMac(parsed))
    }

    @Test
    fun `buildAkaSyncFailureResponse layout follows RFC 4187 10_9`() {
        val auts = ByteArray(14) { (it + 1).toByte() }
        val pkt = EapAkaCrypto.buildAkaSyncFailureResponse(3, EapAkaCrypto.EAP_TYPE_AKA, auts)
        assertEquals(24, pkt.size) // 8B 头 + 16B AT_AUTS(2+14)
        assertEquals(4, pkt[8].toInt() and 0xFF) // Type=4 AT_AUTS
        assertEquals(4, pkt[9].toInt() and 0xFF) // 长度=4 字(16B)，无保留字段
        assertArrayEquals(auts, pkt.copyOfRange(10, 24))
    }
}
