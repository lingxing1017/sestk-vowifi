package com.furwolf.openvowifi.util

/** Last line of defense before entries enter the UI/copyable diagnostic ring buffer. */
internal object DiagnosticLog {
    private val sensitiveField = Regex(
        "(?im)^([ \\t]*(?:RAND|AUTN|AUTS|MSK|K_aut|EID|ICCID|nonce|Authorization|WWW-Authenticate|password|passwd|密码|代理密码|短信正文|内容)[ \\t]*[:=：][ \\t]*).*$"
    )
    private val rawApdu = Regex("(?i)(\\braw=)[0-9a-f]{12,}")
    private val sipUri = Regex("(?i)(\\b(?:sips?|tel):)[^\\s<>;]+")
    private val socksAuthUri = Regex("(?i)(\\bsocks5h?://)[^\\s/@]+@")
    private val identity = Regex("(?<![\\w*])\\+?[0-9]{7,}(?![\\w*])")

    fun forDisplay(line: String): String {
        // Certificate fingerprints are public and needed to configure ARA-M.
        if (line.trimStart().startsWith("当前App签名 SHA-")) return line
        val fields = sensitiveField.replace(line) { "${it.groupValues[1]}[已隐藏]" }
        val noRaw = rawApdu.replace(fields) { "${it.groupValues[1]}[已隐藏]" }
        val noUris = sipUri.replace(noRaw) { "${it.groupValues[1]}[已隐藏]" }
        val noSocksCreds = socksAuthUri.replace(noUris) { "${it.groupValues[1]}[已隐藏]@" }
        return identity.replace(noSocksCreds, "[号码已隐藏]")
    }
}
