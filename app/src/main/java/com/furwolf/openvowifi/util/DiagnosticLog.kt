package com.furwolf.openvowifi.util

/**
 * 三类分级诊断日志脱敏器：
 * 1. 绝密材料（鉴权密钥/RAND/AUTN/MSK/K_aut/原始 APDU/SOCKS5 密码/短信正文）：始终兜底剥离为 [已隐藏]
 * 2. 排障关键字段（运营商公共 SMSC、SIP/NAI 域名、MCC/MNC、ePDG、APN、状态码、SW、签名 SHA-1）：完整保留不误伤
 * 3. 身份标识（IMSI / NAI 用户段 / sip:user@domain 用户段 / tel: 号码）：结构化半脱敏或仅隐用户段，保留域名与排障上下文
 */
internal object DiagnosticLog {
    private val sensitiveField = Regex(
        "(?im)^([ \\t]*(?:RAND|AUTN|AUTS|MSK|K_aut|EID|ICCID|nonce|Proxy-Authorization|Proxy-Authenticate|Authorization|WWW-Authenticate|password|passwd|密码|代理密码|短信正文|内容)[ \\t]*[:=：][ \\t]*).*$"
    )
    private val inlineSensitiveField = Regex(
        "(?i)(\\b(?:RAND|AUTN|AUTS|MSK|K_aut|EID|ICCID|nonce|password|passwd)[ \\t]*[:=：][ \\t]*)(?!\\[已隐藏\\])[^\\s,;]+"
    )
    private val rawApdu = Regex("(?i)(\\braw=)[0-9a-f]{12,}")
    private val socksAuthUri = Regex("(?i)(\\bsocks5h?://)[^\\s/@]+@")

    // IMSI=... / IMSI: ... -> 保留前 6 位（MCC+MNC）+ 末 3 位
    private val imsiField = Regex("(?i)(\\bIMSI[ \\t]*[:=：][ \\t]*)([0-9]{10,16})\\b")

    // NAI (e.g. 0234150123456789@wlan.mnc015.mcc234.3gppnetwork.org) -> 保留前缀位 + 前 6 位 + 末 3 位 + 完整域名
    private val naiIdentity = Regex("(?i)(?<![\\w+])([01])([0-9]{14,15})(@[a-z0-9.-]+\\.[a-z]{2,})")

    // sip:user@domain / sips:user@domain -> 保留完整 @domain，仅隐藏含长数字或号码的用户段
    private val sipUserAtDomain = Regex("(?i)(\\bsips?:)([^\\s<>;@]+)(@[^\\s<>;]+)")

    // tel:+447700900123 -> 仅隐藏 tel: URI 号码，不误杀 SMSC 等公共号码
    private val telUri = Regex("(?i)(\\btel:)\\+?[0-9]{7,}")

    private fun maskImsi(imsi: String): String =
        if (imsi.length > 9) "${imsi.take(6)}******${imsi.takeLast(3)}" else "[已隐藏]"

    fun forDisplay(line: String): String {
        // Certificate fingerprints are public and needed to configure ARA-M.
        if (line.trimStart().startsWith("当前App签名 SHA-")) return line
        val fields = sensitiveField.replace(line) { "${it.groupValues[1]}[已隐藏]" }
        val inlineFields = inlineSensitiveField.replace(fields) { "${it.groupValues[1]}[已隐藏]" }
        val noRaw = rawApdu.replace(inlineFields) { "${it.groupValues[1]}[已隐藏]" }
        val noSocksCreds = socksAuthUri.replace(noRaw) { "${it.groupValues[1]}[已隐藏]@" }
        val maskedImsi = imsiField.replace(noSocksCreds) { "${it.groupValues[1]}${maskImsi(it.groupValues[2])}" }
        val maskedNai = naiIdentity.replace(maskedImsi) {
            "${it.groupValues[1]}${maskImsi(it.groupValues[2])}${it.groupValues[3]}"
        }
        val maskedSip = sipUserAtDomain.replace(maskedNai) { match ->
            val scheme = match.groupValues[1]
            val user = match.groupValues[2]
            val domain = match.groupValues[3]
            if (user.any { it.isDigit() } && user.count { it.isDigit() } >= 7) {
                "$scheme[已隐藏]$domain"
            } else {
                match.value
            }
        }
        return telUri.replace(maskedSip) { "${it.groupValues[1]}[号码已隐藏]" }
    }
}
