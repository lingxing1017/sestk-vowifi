package com.furwolf.openvowifi.sim

import com.furwolf.openvowifi.util.HexUtils

/**
 * 3GPP TS 31.102 / TS 31.103 / TS 24.008 USIM & ISIM 纯数据编解码与鉴权报文工具。
 * 供 OMAPI 与 USB CCID 两种读卡通道共享。
 */
object UsimApduCodec {

    val THREE_DIGIT_MNC_MCCS: Set<String> = setOf(
        "302", "310", "311", "312", "313", "316", "334", "338", "342", "344",
        "346", "348", "350", "352", "354", "356", "358", "360", "365", "366",
        "376", "708", "722", "732"
    )

    fun buildAuthenticateApdu(rand: ByteArray, autn: ByteArray): ByteArray {
        require(rand.size == 16 && autn.size == 16) {
            "RAND/AUTN must be 16 bytes each (got ${rand.size}/${autn.size})"
        }
        val apdu = ByteArray(5 + 34 + 1)
        apdu[0] = 0x00
        apdu[1] = 0x88.toByte()
        apdu[2] = 0x00
        apdu[3] = 0x81.toByte() // 3G/IMS AKA security context
        apdu[4] = 0x22
        apdu[5] = 0x10
        System.arraycopy(rand, 0, apdu, 6, 16)
        apdu[22] = 0x10
        System.arraycopy(autn, 0, apdu, 23, 16)
        apdu[39] = 0x00
        return apdu
    }

    fun parseAuthenticateResponse(
        resp: ByteArray,
        tagLabel: String,
        log: (String) -> Unit
    ): AkaAuthResult {
        val sw = HexUtils.getStatusWord(resp)
        if ((sw != "9000" && !sw.startsWith("91", ignoreCase = true)) || resp.size < 4) {
            return AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "$tagLabel AUTHENTICATE 返回非 9000: SW=$sw")
        }

        val data = resp.copyOfRange(0, resp.size - 2)
        val tag = data[0].toInt() and 0xFF
        return when (tag) {
            0xDB -> {
                var pos = 1
                if (pos >= data.size) {
                    return AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "解析 0xDB 响应失败: 缺少 RES 长度")
                }
                val resLen = data[pos++].toInt() and 0xFF
                val res = sliceChecked(data, pos, resLen)
                    ?: return AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "解析 0xDB 响应失败: RES 截断")
                pos += resLen
                if (pos >= data.size) {
                    return AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "解析 0xDB 响应失败: 缺少 CK 长度")
                }
                val ckLen = data[pos++].toInt() and 0xFF
                val ck = sliceChecked(data, pos, ckLen)
                    ?: return AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "解析 0xDB 响应失败: CK 截断")
                pos += ckLen
                if (pos >= data.size) {
                    return AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "解析 0xDB 响应失败: 缺少 IK 长度")
                }
                val ikLen = data[pos++].toInt() and 0xFF
                val ik = sliceChecked(data, pos, ikLen)
                    ?: return AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "解析 0xDB 响应失败: IK 截断")
                log("✅ $tagLabel AKA 鉴权成功 (0xDB): RES=${res.size}B, CK=${ck.size}B, IK=${ik.size}B")
                AkaAuthResult.Success(res, ck, ik)
            }
            0xDC -> {
                if (data.size < 2) {
                    return AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "解析 0xDC 响应失败: 缺少 AUTS 长度")
                }
                val autsLen = data[1].toInt() and 0xFF
                val auts = sliceChecked(data, 2, autsLen)
                    ?: return AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "解析 0xDC 响应失败: AUTS 截断")
                log("⚠️ $tagLabel 返回 SQN 同步失败 (0xDC): AUTS=${auts.size}B")
                AkaAuthResult.SyncFailure(auts)
            }
            else -> AkaAuthResult.Error(
                sw,
                HexUtils.bytesToHex(resp),
                "未知 $tagLabel 响应标签: 0x${String.format("%02X", tag)}"
            )
        }
    }

    fun decodeImsi(raw: ByteArray): String {
        if (raw.size < 2) return ""
        val byteLen = raw[0].toInt() and 0xFF
        val maxIdx = minOf(byteLen, raw.size - 1)
        val sb = StringBuilder()
        val firstDigit = (raw[1].toInt() ushr 4) and 0x0F
        if (firstDigit in 0..9) sb.append(firstDigit)
        for (i in 2..maxIdx) {
            val b = raw[i].toInt() and 0xFF
            val lo = b and 0x0F
            val hi = (b ushr 4) and 0x0F
            if (lo in 0..9) sb.append(lo)
            if (hi in 0..9) sb.append(hi)
        }
        return sb.toString()
    }

    fun decodeIccid(raw: ByteArray): String {
        val sb = StringBuilder()
        for (byteVal in raw) {
            val b = byteVal.toInt() and 0xFF
            val lo = b and 0x0F
            val hi = (b ushr 4) and 0x0F
            if (lo in 0..9) sb.append(lo)
            if (hi in 0..9) sb.append(hi)
        }
        return sb.toString()
    }

    fun resolveMncLength(mcc: String, adRaw: ByteArray?): Pair<Int, Boolean> {
        val fromAd = if (adRaw != null && adRaw.size >= 4) {
            val v = adRaw[3].toInt() and 0x0F
            if (v == 2 || v == 3) v else 0
        } else {
            0
        }
        return if (fromAd != 0) {
            fromAd to true
        } else {
            (if (mcc in THREE_DIGIT_MNC_MCCS) 3 else 2) to false
        }
    }

    fun decodeIsimTlvString(raw: ByteArray): String? {
        if (raw.size >= 3 && (raw[0].toInt() and 0xFF) == 0x80) {
            val len = raw[1].toInt() and 0xFF
            if (2 + len <= raw.size) {
                return String(raw.copyOfRange(2, 2 + len), Charsets.UTF_8).trim()
            }
        }
        return null
    }

    fun decodeSmscFromEfSmsp(rec: ByteArray): String? {
        if (rec.size < 28) return null
        val base = rec.size - 28
        val paramInd = rec[base].toInt() and 0xFF
        if ((paramInd and 0x02) != 0) return null
        val scStart = base + 13
        val scLen = rec[scStart].toInt() and 0xFF
        if (scLen < 2 || scLen > 11 || scStart + 1 + scLen > rec.size) return null
        val tonNpi = rec[scStart + 1].toInt() and 0xFF
        val digits = decodeSwappedBcd(rec, scStart + 2, scLen - 1)
        if (digits.isEmpty()) return null
        return if ((tonNpi and 0x70) == 0x10) "+$digits" else digits
    }

    fun decodeMsisdnFromEfMsisdn(rec: ByteArray): String? {
        if (rec.size < 14) return null
        val base = rec.size - 14
        val bcdLen = rec[base].toInt() and 0xFF
        if (bcdLen < 2 || bcdLen > 11 || base + 1 + bcdLen > rec.size) return null
        val tonNpi = rec[base + 1].toInt() and 0xFF
        val digits = decodeSwappedBcd(rec, base + 2, bcdLen - 1)
        if (digits.isEmpty()) return null
        return if ((tonNpi and 0x70) == 0x10) "+$digits" else digits
    }

    fun decodeSwappedBcd(data: ByteArray, offset: Int, len: Int): String {
        val sb = StringBuilder()
        for (i in 0 until len) {
            val b = data[offset + i].toInt() and 0xFF
            val lo = b and 0x0F
            val hiNibble = (b ushr 4) and 0x0F
            if (lo in 0..9) sb.append(lo) else if (lo == 0x0F) break
            if (hiNibble in 0..9) sb.append(hiNibble) else if (hiNibble == 0x0F) break
        }
        return sb.toString()
    }

    fun encodePlmnBcd(mcc: String, mnc: String): ByteArray {
        require(mcc.length == 3 && mcc.all { it in '0'..'9' }) { "MCC must be 3 digits" }
        require(mnc.length in 2..3 && mnc.all { it in '0'..'9' }) { "MNC must be 2 or 3 digits" }
        val mcc0 = mcc[0] - '0'
        val mcc1 = mcc[1] - '0'
        val mcc2 = mcc[2] - '0'
        val mnc0 = mnc[0] - '0'
        val mnc1 = mnc[1] - '0'
        val mnc2 = if (mnc.length >= 3) (mnc[2] - '0') else 0x0F
        return byteArrayOf(
            ((mcc1 shl 4) or mcc0).toByte(),
            ((mnc2 shl 4) or mcc2).toByte(),
            ((mnc1 shl 4) or mnc0).toByte()
        )
    }

    fun decodePlmnBcd(data: ByteArray, offset: Int): String {
        if (offset + 3 > data.size) return "?"
        val b0 = data[offset].toInt() and 0xFF
        val b1 = data[offset + 1].toInt() and 0xFF
        val b2 = data[offset + 2].toInt() and 0xFF
        if (b0 == 0xFF && b1 == 0xFF && b2 == 0xFF) return "(空/未驻网)"
        val mcc1 = b0 and 0x0F
        val mcc2 = (b0 ushr 4) and 0x0F
        val mcc3 = b1 and 0x0F
        val mnc3 = (b1 ushr 4) and 0x0F
        val mnc1 = b2 and 0x0F
        val mnc2 = (b2 ushr 4) and 0x0F
        return if (mnc3 == 0x0F) {
            "$mcc1$mcc2$mcc3-$mnc1$mnc2"
        } else {
            "$mcc1$mcc2$mcc3-$mnc1$mnc2$mnc3"
        }
    }

    fun maskImsiForLog(imsi: String): String {
        if (imsi.length <= 9) return "[已隐藏]"
        return "${imsi.take(6)}******${imsi.takeLast(3)}"
    }

    fun maskIccidForLog(iccid: String): String {
        if (iccid.length <= 10) return "[已隐藏]"
        return "${iccid.take(6)}**********${iccid.takeLast(2)}"
    }

    fun isSuccessSw(sw: String, allowProactive91: Boolean = true): Boolean {
        if (sw.equals("9000", ignoreCase = true)) return true
        return allowProactive91 && sw.length == 4 && sw.startsWith("91", ignoreCase = true)
    }

    private fun sliceChecked(data: ByteArray, start: Int, len: Int): ByteArray? {
        if (start < 0 || len < 0 || start > data.size - len) return null
        return data.copyOfRange(start, start + len)
    }
}
