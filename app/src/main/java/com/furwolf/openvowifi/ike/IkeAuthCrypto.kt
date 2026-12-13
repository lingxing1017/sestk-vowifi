package com.furwolf.openvowifi.ike

import java.security.MessageDigest

/**
 * RFC 7296 §2.15/§2.16 + RFC 5998（EAP-only Authentication）AUTH 绑定的计算与校验。
 *
 * 关键约定（与 RFC 7296 §2.15 逐字对齐）：
 *  - IDi'/IDr' 是“整个 ID 载荷去掉固定通用头”的部分，即 IDType|RESERVED|IDData；
 *  - InitiatorSignedOctets = RealMessage1 | Nr | prf(SK_pi, IDi')
 *    （RealMessage1 = 我方最后一次实际发出的 IKE_SA_INIT 请求字节，含 28B 头）；
 *  - ResponderSignedOctets = RealMessage2 | Ni | prf(SK_pr, IDr')
 *    （RealMessage2 = 服务端 IKE_SA_INIT 响应的原始字节，不含 UDP 4500 的 4B Non-ESP 标记）；
 *  - EAP 密钥生成方法（EAP-AKA 23 / EAP-AKA' 50）末轮 AUTH：
 *    AUTH = prf( prf(MSK, "Key Pad for IKEv2"), SignedOctets )，Auth Method = 2
 *    （Shared Key Message Integrity Code）。
 *
 * 所有比较均使用恒时比较（MessageDigest.isEqual），不泄露匹配字节数量。
 */
object IkeAuthCrypto {

    /** RFC 7296 §3.8 Auth Method: Shared Key Message Integrity Code */
    const val AUTH_METHOD_SHARED_KEY_MIC = 2

    /** RFC 7296 §2.15: 17 个 ASCII 字符，无 NUL 终止 */
    const val KEY_PAD_FOR_IKEV2 = "Key Pad for IKEv2"

    /** 本端实现的 EAP 方法（EAP-AKA / EAP-AKA'），均满足 RFC 5998 §4 的互鉴权 + 密钥生成要求 */
    val SUPPORTED_EAP_TYPES = setOf(EapAkaCrypto.EAP_TYPE_AKA, EapAkaCrypto.EAP_TYPE_AKA_PRIME)

    data class AuthVerifyResult(val verified: Boolean, val failureReason: String = "")

    /**
     * 恒时字节比较。长度不同直接返回 false（长度本身不是秘密）。
     */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    /** 解析 AUTH 载荷中的 Auth Method（载荷过短返回 null） */
    fun authMethod(authBody: ByteArray): Int? =
        if (authBody.size >= 1) authBody[0].toInt() and 0xFF else null

    /**
     * AUTH 密钥: prf(MSK, "Key Pad for IKEv2")
     * RFC 7296 §2.15 —— EAP 密钥生成方法以 MSK 作为 Shared Secret 代入。
     */
    fun deriveAuthKey(prfId: Int, msk: ByteArray): ByteArray =
        IkeCrypto.prf(prfId, msk, KEY_PAD_FOR_IKEV2.toByteArray(Charsets.US_ASCII))

    /**
     * InitiatorSignedOctets = RealMessage1 | Nr | prf(SK_pi, IDi')
     */
    fun initiatorSignedOctets(
        realMessage1: ByteArray,
        nr: ByteArray,
        idiBody: ByteArray,
        prfId: Int,
        skPi: ByteArray
    ): ByteArray {
        val prfIdi = IkeCrypto.prf(prfId, skPi, idiBody)
        val out = ByteArray(realMessage1.size + nr.size + prfIdi.size)
        System.arraycopy(realMessage1, 0, out, 0, realMessage1.size)
        System.arraycopy(nr, 0, out, realMessage1.size, nr.size)
        System.arraycopy(prfIdi, 0, out, realMessage1.size + nr.size, prfIdi.size)
        return out
    }

    /**
     * ResponderSignedOctets = RealMessage2 | Ni | prf(SK_pr, IDr')
     */
    fun responderSignedOctets(
        realMessage2: ByteArray,
        ni: ByteArray,
        idrBody: ByteArray,
        prfId: Int,
        skPr: ByteArray
    ): ByteArray {
        val prfIdr = IkeCrypto.prf(prfId, skPr, idrBody)
        val out = ByteArray(realMessage2.size + ni.size + prfIdr.size)
        System.arraycopy(realMessage2, 0, out, 0, realMessage2.size)
        System.arraycopy(ni, 0, out, realMessage2.size, ni.size)
        System.arraycopy(prfIdr, 0, out, realMessage2.size + ni.size, prfIdr.size)
        return out
    }

    /**
     * 构造方法 2（Shared Key MIC）的 AUTH 载荷体：
     * [0]=2, [1..3]=0, [4..]=prf(prf(MSK, Key Pad), signedOctets)
     */
    fun buildSharedKeyAuthBody(
        prfId: Int,
        msk: ByteArray,
        signedOctets: ByteArray
    ): ByteArray {
        val authKey = deriveAuthKey(prfId, msk)
        val mac = IkeCrypto.prf(prfId, authKey, signedOctets)
        val out = ByteArray(4 + mac.size)
        out[0] = AUTH_METHOD_SHARED_KEY_MIC.toByte()
        // [1..3] 保留位保持 0
        System.arraycopy(mac, 0, out, 4, mac.size)
        return out
    }

    /**
     * 校验服务端末轮 AUTH（EAP-only / EAP-MSK 绑定，RFC 7296 §2.16 + RFC 5998 §3）。
     *
     * 通过条件（全部满足）：
     *  1. Auth Method == 2（Shared Key MIC）；其他方法（1/9..15 签名类等）一律判失败，
     *     本端没有 PKI 信任锚，签名 AUTH 无法验证，绝不能静默放行；
     *  2. AUTH 数据长度等于协商 PRF 输出长度；
     *  3. prf(prf(MSK, Key Pad), ResponderSignedOctets) 与收到的 AUTH 数据恒时相等。
     */
    fun verifyResponderSharedKeyAuth(
        authBody: ByteArray,
        prfId: Int,
        msk: ByteArray,
        realMessage2: ByteArray,
        ni: ByteArray,
        idrBody: ByteArray,
        skPr: ByteArray
    ): AuthVerifyResult {
        val method = authMethod(authBody)
            ?: return AuthVerifyResult(false, "AUTH 载荷过短 (${authBody.size}B)")
        if (method != AUTH_METHOD_SHARED_KEY_MIC) {
            return AuthVerifyResult(
                false,
                "非预期的 AUTH 方法 $method（EAP-MSK 绑定要求 Shared Key MIC=2；签名类方法本端无 PKI 无法验证）"
            )
        }
        val expectedLen = IkeCrypto.prfLength(prfId)
        if (authBody.size != 4 + expectedLen) {
            return AuthVerifyResult(
                false,
                "AUTH 数据长度异常: ${authBody.size - 4}B，期望 $expectedLen B (PRF=$prfId)"
            )
        }
        val signedOctets = responderSignedOctets(realMessage2, ni, idrBody, prfId, skPr)
        val expected = IkeCrypto.prf(prfId, deriveAuthKey(prfId, msk), signedOctets)
        val actual = authBody.copyOfRange(4, authBody.size)
        return if (constantTimeEquals(expected, actual)) {
            AuthVerifyResult(true)
        } else {
            AuthVerifyResult(false, "服务端 AUTH 与 MSK 绑定不匹配（ResponderSignedOctets 校验失败）")
        }
    }
}
