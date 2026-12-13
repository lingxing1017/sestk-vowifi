package com.furwolf.openvowifi.ims

import com.furwolf.openvowifi.util.HexUtils

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException

/**
 * 3GPP TS 24.011 (RP-DATA / RP-ACK / RP-ERROR) + 3GPP TS 23.040 (SMS-DELIVER / SMS-SUBMIT)
 * 完整支持：
 * - GSM 7-bit 英文/扩展字符 与 UCS-2 中文/Unicode
 * - 收发长短信 (Concatenated / Multipart SMS, UDH IEI 0x00 / 0x08)
 * - 验证码自动提取辅助
 */
object Sms3gppCodec {

    data class ConcatInfo(
        val refNum: Int,
        val totalParts: Int,
        val partSeq: Int // 1-based
    )

    sealed class DecodedRpMessage {
        data class MtSms(
            val rpMsgRef: Int,
            val smsc: String,
            val sender: String,
            val timestamp: String,
            val text: String,
            val dcs: Int,
            val concat: ConcatInfo? = null
        ) : DecodedRpMessage()

        data class MalformedMtSms(val rpMsgRef: Int, val reason: String) : DecodedRpMessage()
        data class RpAck(val rpMsgRef: Int) : DecodedRpMessage()
        data class RpError(val rpMsgRef: Int, val cause: Int) : DecodedRpMessage()
        data class Unknown(val mti: Int, val rawHex: String) : DecodedRpMessage()
    }

    fun decodeRpMessage(data: ByteArray): DecodedRpMessage {
        if (data.size < 2) return DecodedRpMessage.Unknown(-1, HexUtils.bytesToHex(data))
        val mti = data[0].toInt() and 0x07
        val rpMr = data[1].toInt() and 0xFF

        return when (mti) {
            1 -> decodeRpDataNetworkToMs(data, rpMr)
            3 -> DecodedRpMessage.RpAck(rpMr)
            5 -> {
                val causeLen = if (data.size > 2) data[2].toInt() and 0xFF else 0
                val cause = if (causeLen >= 1 && data.size > 3) data[3].toInt() and 0x7F else -1
                DecodedRpMessage.RpError(rpMr, cause)
            }
            else -> DecodedRpMessage.Unknown(mti, HexUtils.bytesToHex(data))
        }
    }

    fun buildRpAck(rpMsgRef: Int): ByteArray = byteArrayOf(
        0x02,
        rpMsgRef.toByte(),
        0x41,
        0x02,
        0x00,
        0x00
    )

    /** TS 24.011 §8.2: RP-ERROR (MS → network), cause LV with no diagnostic. */
    fun buildRpError(rpMsgRef: Int, cause: Int = 96): ByteArray {
        require(rpMsgRef in 0..255 && cause in 0..127)
        return byteArrayOf(0x04, rpMsgRef.toByte(), 0x01, cause.toByte())
    }

    /**
     * 编码一条或多条（长短信自动拆分）MO SMS 的 RP-DATA 列表
     * 返回 List<Pair<rpMr, rpDataBytes>>
     */
    fun encodeMoSmsParts(
        nextRpMr: () -> Int,
        nextTpMr: () -> Int,
        concatRef: Int,
        smscNumber: String,
        destNumber: String,
        text: String
    ): List<Pair<Int, ByteArray>> {
        val gsm7 = tryEncodeGsm7Septets(text)
        val tpdus: List<ByteArray> = if (gsm7 != null) {
            if (gsm7.size <= 160) {
                listOf(encodeSingleGsm7SubmitTpdu(nextTpMr(), destNumber, gsm7, udh = null))
            } else {
                // 长短信每片最多 153 septets，尽量不把 0x1B 转义符拆断在边界
                val chunks = splitGsm7Septets(gsm7, 153)
                require(chunks.size <= 255) { "长短信超过 255 片上限，未提交" }
                val total = chunks.size
                chunks.mapIndexed { idx, part ->
                    val udh = byteArrayOf(0x05, 0x00, 0x03, (concatRef and 0xFF).toByte(), total.toByte(), (idx + 1).toByte())
                    encodeSingleGsm7SubmitTpdu(nextTpMr(), destNumber, part, udh = udh)
                }
            }
        } else {
            val ucs2 = encodeUtf16(text)
            if (ucs2.size <= 140) {
                listOf(encodeSingleUcs2SubmitTpdu(nextTpMr(), destNumber, ucs2, udh = null))
            } else {
                val chunks = splitUtf16(text, maxCodeUnits = 67)
                require(chunks.size <= 255) { "长短信超过 255 片上限，未提交" }
                val total = chunks.size
                chunks.mapIndexed { idx, part ->
                    val udh = byteArrayOf(0x05, 0x00, 0x03, (concatRef and 0xFF).toByte(), total.toByte(), (idx + 1).toByte())
                    encodeSingleUcs2SubmitTpdu(nextTpMr(), destNumber, encodeUtf16(part), udh = udh)
                }
            }
        }

        val smscEncoded = encodeSmscAddressValue(smscNumber)
        return tpdus.map { tpdu ->
            val rpMr = nextRpMr() and 0xFF
            val out = ByteArrayOutputStream()
            out.write(0x00) // RP-DATA (MS -> Network)
            out.write(rpMr)
            out.write(0x00) // RP-Originator-Address len = 0
            out.write(smscEncoded.size)
            out.write(smscEncoded)
            out.write(tpdu.size)
            out.write(tpdu)
            rpMr to out.toByteArray()
        }
    }

    /**
     * 从短信正文中提取常见 4~8 位数字验证码（用于通知栏/聊天气泡快捷复制）
     */
    fun extractOtpCode(text: String): String? {
        val keywords = Regex("""(验证码|校验码|动态码|动态密码|确认码|code|otp|pin|passcode|verification|security)""", RegexOption.IGNORE_CASE)
        if (!keywords.containsMatchIn(text)) return null
        // 优先匹配紧跟在关键词后的 4-8 位数字，或独立 4-8 位数字
        val near = Regex("""(?:验证码|校验码|动态码|code|otp|pin|passcode)[：:\s是为is]*?(\d{4,8})\b""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)
        if (near != null) return near
        val standalone = Regex("""(?<!\d)(\d{4,8})(?!\d)""").find(text)?.groupValues?.get(1)
        return standalone
    }

    private class Octets(private val data: ByteArray, private var pos: Int = 0) {
        val remaining: Int get() = data.size - pos

        fun next(field: String): Int {
            require(remaining > 0) { "$field 缺失" }
            return data[pos++].toInt() and 0xFF
        }

        fun take(size: Int, field: String): ByteArray {
            require(size in 0..remaining) { "$field 已截短" }
            val bytes = data.copyOfRange(pos, pos + size)
            pos += size
            return bytes
        }
    }

    private fun decodeRpDataNetworkToMs(data: ByteArray, rpMr: Int): DecodedRpMessage = try {
        val input = Octets(data, 2)
        val oaLen = input.next("RP-OA 长度")
        require(oaLen in 2..11) { "RP-OA 长度非法" }
        val oa = input.take(oaLen, "RP-OA")
        val smscDigits = decodeSwappedBcd(oa, 1, oa.size - 1)
        require(smscDigits.isNotEmpty()) { "RP-OA 号码为空" }
        val smsc = if ((oa[0].toInt() and 0x70) == 0x10) "+$smscDigits" else smscDigits
        require(input.next("RP-DA 长度") == 0) { "下行 RP-DA 应为空" }
        val tpduLen = input.next("RP-UD 长度")
        require(tpduLen in 1..232 && tpduLen == input.remaining) { "RP-UD 长度与实收不符" }
        decodeSmsDeliverTpdu(rpMr, smsc, input.take(tpduLen, "RP-UD"))
    } catch (_: CharacterCodingException) {
        DecodedRpMessage.MalformedMtSms(rpMr, "短信正文的 UTF-16BE 编码无效")
    } catch (e: IllegalArgumentException) {
        DecodedRpMessage.MalformedMtSms(rpMr, e.message ?: "短信格式无效")
    }

    private fun decodeSmsDeliverTpdu(rpMr: Int, smsc: String, tpdu: ByteArray): DecodedRpMessage.MtSms {
        val input = Octets(tpdu)
        val flags = input.next("TPDU 首字节")
        require((flags and 0x03) == 0) { "不是 SMS-DELIVER" }
        val hasUdh = (flags and 0x40) != 0

        val oaDigitsLen = input.next("TP-OA 长度")
        require(oaDigitsLen in 1..20) { "TP-OA 长度非法" }
        val tonNpi = input.next("TP-OA 地址类型")
        val address = input.take((oaDigitsLen + 1) / 2, "TP-OA")
        val sender = if ((tonNpi and 0x70) == 0x50) {
            decodeGsm7Bit(address, 0, (oaDigitsLen * 4) / 7, 0)
        } else {
            val digits = decodeSwappedBcd(address, 0, address.size).take(oaDigitsLen)
            if ((tonNpi and 0x70) == 0x10) "+$digits" else digits
        }
        require(sender.isNotBlank() && sender != "+") { "TP-OA 无可用地址" }

        input.next("TP-PID")
        val dcs = input.next("TP-DCS")
        val timestamp = decodeScts(input.take(7, "TP-SCTS"), 0)
        val udl = input.next("TP-UDL")
        val alphabet = userDataAlphabet(dcs)
        val expectedOctets = if (alphabet == 0) (udl * 7 + 7) / 8 else udl
        require(expectedOctets <= 140 && expectedOctets == input.remaining) { "TP-UDL 与实收正文长度不符" }
        val ud = input.take(expectedOctets, "TP-UD")
        val headerBytes = if (hasUdh) {
            require(ud.isNotEmpty()) { "UDH 缺失" }
            val headerLen = 1 + (ud[0].toInt() and 0xFF)
            require(headerLen <= ud.size) { "UDH 已截短" }
            headerLen
        } else 0

        val concat = if (hasUdh) parseConcatFromUdh(ud, headerBytes) else null
        val text = when (alphabet) {
            2 -> {
                require((ud.size - headerBytes) % 2 == 0) { "UTF-16BE 正文为奇数字节" }
                Charsets.UTF_16BE.newDecoder().decode(ByteBuffer.wrap(ud, headerBytes, ud.size - headerBytes)).toString()
            }
            1 -> String(ud, headerBytes, ud.size - headerBytes, Charsets.UTF_8)
            else -> {
                val skipSeptets = (headerBytes * 8 + 6) / 7
                require(skipSeptets <= udl) { "UDH 超出 TP-UDL" }
                decodeGsm7Bit(ud, 0, udl, skipSeptets)
            }
        }
        return DecodedRpMessage.MtSms(rpMr, smsc, sender, timestamp, text, dcs, concat)
    }

    private fun parseConcatFromUdh(ud: ByteArray, end: Int): ConcatInfo? {
        var concat: ConcatInfo? = null
        var i = 1
        while (i < end) {
            require(end - i >= 2) { "UDH 元素头已截短" }
            val iei = ud[i].toInt() and 0xFF
            val len = ud[i + 1].toInt() and 0xFF
            require(len <= end - i - 2) { "UDH 元素已截短" }
            if (iei == 0x00 || iei == 0x08) {
                val refBytes = if (iei == 0x00) 1 else 2
                require(len == refBytes + 2 && concat == null) { "长短信 UDH 格式无效" }
                var ref = 0
                for (j in 0 until refBytes) ref = (ref shl 8) or (ud[i + 2 + j].toInt() and 0xFF)
                val total = ud[i + 2 + refBytes].toInt() and 0xFF
                val seq = ud[i + 3 + refBytes].toInt() and 0xFF
                require(total > 0 && seq in 1..total) { "长短信分片序号无效" }
                concat = ConcatInfo(ref, total, seq)
            }
            i += 2 + len
        }
        return concat
    }

    private fun userDataAlphabet(dcs: Int): Int {
        val group = (dcs ushr 4) and 0x0F
        return when (group) {
            in 0..7 -> {
                require((dcs and 0x20) == 0) { "不支持压缩短信正文" }
                ((dcs ushr 2) and 0x03).also { require(it < 3) { "TP-DCS 字母表无效" } }
            }
            0x0E -> 2
            0x0F -> (dcs ushr 2) and 0x01
            else -> 0
        }
    }

    private fun encodeUtf16(text: String): ByteArray = try {
        val buf = Charsets.UTF_16BE.newEncoder().encode(CharBuffer.wrap(text))
        ByteArray(buf.remaining()).also { buf.get(it) }
    } catch (e: CharacterCodingException) {
        throw IllegalArgumentException("短信包含无效的 Unicode 字符，未提交", e)
    }

    private fun splitUtf16(text: String, maxCodeUnits: Int): List<String> {
        val parts = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + maxCodeUnits, text.length)
            if (end < text.length && Character.isSurrogatePair(text[end - 1], text[end])) end--
            parts.add(text.substring(start, end))
            start = end
        }
        return parts
    }

    private fun writeSubmitHeader(out: ByteArrayOutputStream, hasUdh: Boolean, tpMr: Int, destNumber: String) {
        out.write(if (hasUdh) 0x51 else 0x11) // UDHI | VPF=Rel | SMS-SUBMIT
        out.write(tpMr and 0xFF)
        val isIntl = destNumber.trim().startsWith("+")
        val cleanDigits = destNumber.filter { it.isDigit() }
        out.write(cleanDigits.length)
        out.write(if (isIntl) 0x91 else 0x81)
        out.write(encodeSwappedBcd(cleanDigits))
        out.write(0x00) // TP-PID
    }

    private fun encodeSingleGsm7SubmitTpdu(tpMr: Int, destNumber: String, septets: IntArray, udh: ByteArray?): ByteArray {
        val out = ByteArrayOutputStream()
        writeSubmitHeader(out, hasUdh = udh != null, tpMr = tpMr, destNumber = destNumber)
        out.write(0x00) // TP-DCS = GSM-7
        out.write(0xA7) // TP-VP = 24h
        if (udh == null) {
            out.write(septets.size)
            out.write(packGsm7Septets(septets, startBitOffset = 0))
        } else {
            val udhSeptets = ((udh.size * 8) + 6) / 7
            val startBit = udhSeptets * 7
            out.write(udhSeptets + septets.size)
            val packed = packGsm7Septets(septets, startBitOffset = startBit)
            System.arraycopy(udh, 0, packed, 0, udh.size)
            out.write(packed)
        }
        return out.toByteArray()
    }

    private fun encodeSingleUcs2SubmitTpdu(tpMr: Int, destNumber: String, ucs2Bytes: ByteArray, udh: ByteArray?): ByteArray {
        val out = ByteArrayOutputStream()
        writeSubmitHeader(out, hasUdh = udh != null, tpMr = tpMr, destNumber = destNumber)
        out.write(0x08) // TP-DCS = UCS-2
        out.write(0xA7) // TP-VP = 24h
        if (udh == null) {
            out.write(ucs2Bytes.size)
            out.write(ucs2Bytes)
        } else {
            out.write(udh.size + ucs2Bytes.size)
            out.write(udh)
            out.write(ucs2Bytes)
        }
        return out.toByteArray()
    }

    private fun splitGsm7Septets(septets: IntArray, maxPerPart: Int): List<IntArray> {
        val parts = mutableListOf<IntArray>()
        var i = 0
        while (i < septets.size) {
            var len = minOf(maxPerPart, septets.size - i)
            // 避免把 0x1B 转义前导码单独留在片尾
            if (i + len < septets.size && len > 1 && septets[i + len - 1] == 0x1B) {
                len--
            }
            parts.add(septets.copyOfRange(i, i + len))
            i += len
        }
        return parts
    }

    private fun encodeSmscAddressValue(smsc: String): ByteArray {
        val isIntl = smsc.trim().startsWith("+")
        val clean = smsc.filter { it.isDigit() }
        if (clean.isEmpty()) return ByteArray(0)
        val bcd = encodeSwappedBcd(clean)
        val out = ByteArray(1 + bcd.size)
        out[0] = (if (isIntl) 0x91 else 0x81).toByte()
        System.arraycopy(bcd, 0, out, 1, bcd.size)
        return out
    }

    private fun encodeSwappedBcd(digits: String): ByteArray {
        val len = (digits.length + 1) / 2
        val out = ByteArray(len)
        for (i in 0 until len) {
            val d1 = digits[i * 2] - '0'
            val d2 = if (i * 2 + 1 < digits.length) digits[i * 2 + 1] - '0' else 0x0F
            out[i] = ((d2 shl 4) or (d1 and 0x0F)).toByte()
        }
        return out
    }

    private fun decodeSwappedBcd(data: ByteArray, offset: Int, byteLen: Int): String {
        val sb = StringBuilder()
        val end = minOf(offset + byteLen, data.size)
        for (i in offset until end) {
            val b = data[i].toInt() and 0xFF
            val lo = b and 0x0F
            val hi = (b ushr 4) and 0x0F
            if (lo in 0..9) sb.append(lo) else if (lo == 0x0F) break
            if (hi in 0..9) sb.append(hi) else if (hi == 0x0F) break
        }
        return sb.toString()
    }

    private fun decodeScts(data: ByteArray, o: Int): String {
        fun bcd2(b: Byte): String {
            val v = b.toInt() and 0xFF
            return "${v and 0x0F}${(v ushr 4) and 0x0F}"
        }
        return "20${bcd2(data[o])}-${bcd2(data[o + 1])}-${bcd2(data[o + 2])} ${bcd2(data[o + 3])}:${bcd2(data[o + 4])}:${bcd2(data[o + 5])}"
    }

    private const val GSM7_BASIC =
        "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞ\u001BÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?" +
        "¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"

    private val GSM7_EXT_DECODE = mapOf(
        0x0A to '\u000C', 0x14 to '^', 0x28 to '{', 0x29 to '}', 0x2F to '\\',
        0x3C to '[', 0x3D to '~', 0x3E to ']', 0x40 to '|', 0x65 to '€'
    )

    private val GSM7_EXT_ENCODE = GSM7_EXT_DECODE.entries.associate { (k, v) -> v to k }

    private fun decodeGsm7Bit(data: ByteArray, offset: Int, totalSeptets: Int, skipSeptets: Int): String {
        val sb = StringBuilder()
        var escaped = false
        for (i in skipSeptets until totalSeptets) {
            val bitPos = i * 7
            val byteIdx = offset + (bitPos / 8)
            val bitOffset = bitPos % 8
            if (byteIdx >= data.size) break

            var septet = (data[byteIdx].toInt() and 0xFF) ushr bitOffset
            if (bitOffset > 1 && byteIdx + 1 < data.size) {
                septet = septet or ((data[byteIdx + 1].toInt() and 0xFF) shl (8 - bitOffset))
            }
            septet = septet and 0x7F

            if (escaped) {
                sb.append(GSM7_EXT_DECODE[septet] ?: ' ')
                escaped = false
            } else if (septet == 0x1B) {
                escaped = true
            } else if (septet < GSM7_BASIC.length) {
                sb.append(GSM7_BASIC[septet])
            }
        }
        return sb.toString()
    }

    private fun tryEncodeGsm7Septets(text: String): IntArray? {
        val list = ArrayList<Int>(text.length)
        for (ch in text) {
            val idx = GSM7_BASIC.indexOf(ch)
            if (idx >= 0 && idx != 0x1B) {
                list.add(idx)
            } else {
                val ext = GSM7_EXT_ENCODE[ch] ?: return null
                list.add(0x1B)
                list.add(ext)
            }
        }
        return list.toIntArray()
    }

    private fun packGsm7Septets(septets: IntArray, startBitOffset: Int): ByteArray {
        val totalBits = startBitOffset + septets.size * 7
        val outLen = (totalBits + 7) / 8
        val out = ByteArray(outLen)
        for (i in septets.indices) {
            val bitPos = startBitOffset + i * 7
            val byteIdx = bitPos / 8
            val bitOffset = bitPos % 8
            val v = septets[i] and 0x7F
            out[byteIdx] = (out[byteIdx].toInt() or ((v shl bitOffset) and 0xFF)).toByte()
            if (bitOffset > 1 && byteIdx + 1 < outLen) {
                out[byteIdx + 1] = (out[byteIdx + 1].toInt() or (v ushr (8 - bitOffset))).toByte()
            }
        }
        return out
    }
}
