package com.furwolf.openvowifi.ims

import com.furwolf.openvowifi.sim.SimProfileInfo

/**
 * 从 IMS 注册返回的 P-Associated-URI 与 SIM Profile 中提取最适合展示的本机号码标签：
 * 1. `tel:` URI（如 `tel:+639123456789`）
 * 2. `sip:` / `sips:` URI 中以 `+` 开头的国际号码（如 `sip:+639123456789@ims...`）
 * 3. `sip:` / `sips:` URI 中带 `;user=phone` 且非原始 IMSI 的号码
 * 4. 卡内 `EF_MSISDN (6F40)` 预置本机号码
 * 5. 回退 `MCC-MNC`（绝不把原始 IMSI 当手机号暴露）
 */
object ImsPhoneLabelResolver {

    fun resolve(associatedUris: List<String>, profile: SimProfileInfo): String {
        val imsi = profile.imsi.filter { it.isDigit() }
        val normalizedUris = associatedUris.mapNotNull { extractRawUri(it) }

        // 1. 优先 tel: URI
        for (uri in normalizedUris) {
            if (uri.startsWith("tel:", ignoreCase = true)) {
                val number = uri.substring(4).substringBefore(';').trim()
                if (isUsablePhoneNumber(number, imsi)) return number
            }
        }

        // 2. 其次 sip:/sips: URI 中以 '+' 开头的国际号码
        for (uri in normalizedUris) {
            val user = extractSipUser(uri) ?: continue
            if (user.startsWith("+") && isUsablePhoneNumber(user, imsi)) {
                return user
            }
        }

        // 3. 再次 sip:/sips: URI 中明确带 user=phone 的非 IMSI 号码
        for (uri in normalizedUris) {
            if (!uri.contains("user=phone", ignoreCase = true)) continue
            val user = extractSipUser(uri) ?: continue
            if (isUsablePhoneNumber(user, imsi)) {
                return user
            }
        }

        // 4. 回退卡内 EF_MSISDN (6F40)
        val efMsisdn = profile.msisdn?.trim().orEmpty()
        if (isUsablePhoneNumber(efMsisdn, imsi)) {
            return efMsisdn
        }

        // 5. 最终回退 MCC-MNC
        return "${profile.mcc}-${profile.mnc}"
    }

    private fun extractRawUri(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val lt = trimmed.indexOf('<')
        val gt = trimmed.indexOf('>')
        val inner = if (lt in 0 until gt) trimmed.substring(lt + 1, gt).trim() else trimmed
        return inner.ifEmpty { null }
    }

    private fun extractSipUser(uri: String): String? {
        val body = when {
            uri.startsWith("sip:", ignoreCase = true) -> uri.substring(4)
            uri.startsWith("sips:", ignoreCase = true) -> uri.substring(5)
            else -> return null
        }
        val at = body.indexOf('@')
        if (at <= 0) return null
        return body.substring(0, at).substringBefore(';').trim().ifEmpty { null }
    }

    private fun isUsablePhoneNumber(candidate: String, imsiDigits: String): Boolean {
        if (candidate.isBlank()) return false
        val digits = candidate.filter { it.isDigit() }
        if (digits.length < 5) return false
        if (imsiDigits.isNotEmpty() && digits == imsiDigits) return false
        // 允许可选前导 '+' 以及数字/连字符
        val allowed = candidate.all { it in '0'..'9' || it == '+' || it == '-' }
        if (!allowed) return false
        if (candidate.count { it == '+' } > 1 || ('+' in candidate && !candidate.startsWith('+'))) return false
        return true
    }
}
