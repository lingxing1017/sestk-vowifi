package com.furwolf.openvowifi.ims

internal data class SipStartLine(val end: Int, val statusCode: Int = 0, val method: String = "")

private val sipMethodToken = Regex("[a-zA-Z0-9.!%*_+`'~-]+")
private val absoluteRequestTarget = Regex("[a-zA-Z][a-zA-Z0-9+.-]*:[!-~]+")
private val sipLogMethods = setOf("REGISTER", "INVITE", "ACK", "PRACK", "CANCEL", "BYE", "MESSAGE", "UPDATE", "OPTIONS", "NOTIFY", "SUBSCRIBE", "REFER", "INFO", "PUBLISH")
private val creditWarning = Regex("""\bcredit\s+warning\b""", RegexOption.IGNORE_CASE)

/** Validate only the wire start-line. The remainder may contain arbitrary binary SMS bytes. */
internal fun parseSipStartLine(raw: ByteArray): SipStartLine? {
    var end = 0
    while (end < raw.size) {
        val b = raw[end].toInt() and 0xff
        if (b == 13 && end + 1 < raw.size && raw[end + 1] == 10.toByte()) break
        if ((b < 32 && b != 9) || b == 127) return null
        end++
    }
    if (end == raw.size || end == 0) return null
    val line = String(raw, 0, end, Charsets.ISO_8859_1)
    val first = line.indexOf(' ')
    if (first <= 0) return null
    val token = line.substring(0, first)
    if (token.equals("SIP/2.0", ignoreCase = true)) {
        val afterCode = first + 4
        if (line.length < afterCode || (line.length > afterCode && line[afterCode] != ' ')) return null
        val code = line.substring(first + 1, afterCode).toIntOrNull() ?: return null
        return if (code in 100..699) SipStartLine(end, statusCode = code) else null
    }
    if (!sipMethodToken.matches(token) || !line.endsWith(" SIP/2.0", ignoreCase = true)) return null
    val targetEnd = line.length - " SIP/2.0".length
    if (targetEnd <= first + 1) return null
    val target = line.substring(first + 1, targetEnd)
    if (target != "*" && !absoluteRequestTarget.matches(target)) return null
    return SipStartLine(end, method = token.uppercase())
}

internal fun isKnownSipUdpPort(
    srcPort: Int,
    dstPort: Int,
    clientPortC: Int,
    clientPortS: Int,
    targetPort: Int,
    serverPortC: Int?,
    serverPortS: Int?
): Boolean = dstPort == 5060 || dstPort == clientPortC || dstPort == clientPortS ||
    srcPort == 5060 || srcPort == targetPort || srcPort == serverPortC || srcPort == serverPortS

internal fun sipMethodForLog(method: String): String = if (method in sipLogMethods) method else "扩展方法"

/** Only allowlisted diagnostic text, never a peer-supplied reason phrase, header, or body. */
internal fun sipStatusForLog(code: Int, hasCreditWarning: Boolean = false): String = when {
    code == 403 && hasCreditWarning -> "SIP 403（信用提示，请核对账户余额或服务权限；并非费率信息）"
    else -> "SIP $code"
}

internal fun isSipCreditWarning(value: CharSequence): Boolean = creditWarning.containsMatchIn(value)
