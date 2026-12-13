package com.furwolf.openvowifi.tunnel

// Recognize only the start line; SIP can carry arbitrary binary bodies (e.g. SMS over IMS).
internal fun looksLikeSipDatagram(bytes: ByteArray, start: Int = 0, end: Int = bytes.size): Boolean {
    if (start < 0 || end > bytes.size || start >= end) return false
    fun octet(i: Int): Int = bytes[i].toInt() and 0xff
    fun space(i: Int): Boolean = octet(i) == 32 || octet(i) == 9
    fun lineBreak(i: Int): Boolean = octet(i) == 10 || octet(i) == 13
    fun versionAt(i: Int): Boolean {
        val version = "SIP/2.0"
        return end - i >= version.length && version.indices.all { j ->
            val c = octet(i + j).toChar()
            c == version[j] || c in 'a'..'z' && c.uppercaseChar() == version[j]
        }
    }

    var i = start
    while (i + 1 < end && octet(i) == 13 && octet(i + 1) == 10) i += 2
    if (i >= end) return false
    if (versionAt(i)) {
        i += 7
        if (i >= end || !space(i)) return false
        while (i < end && space(i)) i++
        if (end - i < 4 || octet(i) !in '1'.code..'6'.code) return false
        repeat(3) { if (octet(i++) !in '0'.code..'9'.code) return false }
        if (!space(i) && !lineBreak(i)) return false
        while (i < end && !lineBreak(i)) i++ // reason phrase may be empty or UTF-8
    } else {
        val methodStart = i
        while (i < end && sipToken(octet(i))) i++
        if (i == methodStart || i >= end || !space(i)) return false
        while (i < end && space(i)) i++
        val targetStart = i
        while (i < end && !space(i) && !lineBreak(i)) {
            if (octet(i) < 32 || octet(i) == 127) return false
            i++
        }
        if (i == targetStart || i == end || !space(i)) return false
        while (i < end && space(i)) i++
        if (!versionAt(i)) return false
        i += 7
    }
    return i < end && (octet(i) == 10 || octet(i) == 13 && i + 1 < end && octet(i + 1) == 10)
}

private fun sipToken(c: Int): Boolean = c in '0'.code..'9'.code || c in 'A'.code..'Z'.code ||
    c in 'a'.code..'z'.code || c.toChar() in "-.!%*_+`'~"
