package com.furwolf.openvowifi.sim

import com.furwolf.openvowifi.util.HexUtils
import java.util.Locale

data class AidCandidate(
    val label: String,
    val hex: String
) {
    fun toBytes(): ByteArray = HexUtils.hexToBytes(hex)
}

/**
 * 解析、校验并构造 USIM / ISIM OMAPI 选择候选 AID：
 * - 优先使用用户显式配置的完整 AID（兼容不支持 7 字节部分 AID 且禁用 EF_DIR 默认通道的卡片/机型）
 * - 其次使用从 EF_DIR 发现的真实 AID
 * - 接着尝试 3GPP 7 字节标准前缀，最后回退常见完整 16 字节 USIM / ISIM AID
 */
object SimAidResolver {

    const val USIM_PREFIX_HEX = "A0000000871002"
    const val ISIM_PREFIX_HEX = "A0000000871004"

    private const val MIN_AID_HEX_LEN = 10 // 5 bytes (ISO/IEC 7816-4 RID)
    private const val MAX_AID_HEX_LEN = 32 // 16 bytes (ISO/IEC 7816-4 max AID)

    val COMMON_FULL_USIM_AIDS: List<AidCandidate> = listOf(
        AidCandidate("内置 USIM (FF47/Singtel)", "A0000000871002FF47F00189000001FF"),
        AidCandidate("内置 USIM (FF33/通用)", "A0000000871002FF33FF018900000100"),
        AidCandidate("内置 USIM (FF44/UK)", "A0000000871002FF44FF018900000100"),
        AidCandidate("内置 USIM (FF44/UK-12)", "A0000000871002FF44FF128900000100"),
        AidCandidate("内置 USIM (FF31/NL)", "A0000000871002FF31FF018900000100"),
        AidCandidate("内置 USIM (FF85/HK)", "A0000000871002FF85F00189000001FF"),
        AidCandidate("内置 USIM (FF85/HK-00)", "A0000000871002FF85FF018900000100"),
        AidCandidate("内置 USIM (FF49/DE)", "A0000000871002FF49FF018900000100"),
        AidCandidate("内置 USIM (FF86)", "A0000000871002FF86FF018900000100"),
        AidCandidate("内置 USIM (FF33/IDEMIA)", "A0000000871002FF33FFFF8901010100"),
        AidCandidate("内置 USIM (3GPP/8907)", "A0000000871002FFFFFFFF8907090000"),
        AidCandidate("内置 USIM (SGP.22/8903)", "A0000000871002FFFFFFFF8903020001"),
        AidCandidate("内置 USIM (3GPP/8900)", "A0000000871002FFFFFFFF8900000100")
    )

    val COMMON_FULL_ISIM_AIDS: List<AidCandidate> = listOf(
        AidCandidate("内置 ISIM (3GPP/8907)", "A0000000871004FFFFFFFF8907090000"),
        AidCandidate("内置 ISIM (3GPP/8900)", "A0000000871004FFFFFFFF8900000100")
    )

    fun normalizeAidInput(raw: String): String =
        raw.filterNot { it.isWhitespace() || it == ':' || it == '-' }.uppercase(Locale.ROOT)

    fun parseValidAidHex(raw: String): String? {
        val clean = normalizeAidInput(raw)
        if (clean.length !in MIN_AID_HEX_LEN..MAX_AID_HEX_LEN || clean.length % 2 != 0) return null
        if (!clean.all { it in '0'..'9' || it in 'A'..'F' }) return null
        return clean
    }

    fun isValidOptionalAidInput(raw: String): Boolean =
        raw.isBlank() || parseValidAidHex(raw) != null

    /**
     * 多数 eSIM Profile 的 ISIM 完整 AID 与 USIM 仅差应用代码位（1002 -> 1004）。
     */
    fun deriveIsimAidFromUsim(usimAidHex: String): String? {
        val clean = parseValidAidHex(usimAidHex) ?: return null
        if (!clean.startsWith(USIM_PREFIX_HEX) || clean.length <= USIM_PREFIX_HEX.length) return null
        return ISIM_PREFIX_HEX + clean.substring(USIM_PREFIX_HEX.length)
    }

    fun buildUsimCandidates(
        customOverride: String = "",
        efDirAids: List<Pair<String, String>> = emptyList()
    ): List<AidCandidate> {
        val dedup = LinkedHashMap<String, AidCandidate>()
        fun add(label: String, rawHex: String) {
            val hex = parseValidAidHex(rawHex) ?: return
            dedup.putIfAbsent(hex, AidCandidate(label, hex))
        }

        parseValidAidHex(customOverride)?.let { add("自定义 USIM AID", it) }
        for ((label, hex) in efDirAids) {
            val clean = parseValidAidHex(hex) ?: continue
            if (clean.startsWith(USIM_PREFIX_HEX)) add(label, clean)
        }
        add("USIM前缀", USIM_PREFIX_HEX)
        for (c in COMMON_FULL_USIM_AIDS) add(c.label, c.hex)
        return dedup.values.toList()
    }

    fun buildIsimCandidates(
        customOverride: String = "",
        efDirAids: List<Pair<String, String>> = emptyList(),
        matchedUsimAid: String = ""
    ): List<AidCandidate> {
        val dedup = LinkedHashMap<String, AidCandidate>()
        fun add(label: String, rawHex: String) {
            val hex = parseValidAidHex(rawHex) ?: return
            dedup.putIfAbsent(hex, AidCandidate(label, hex))
        }

        parseValidAidHex(customOverride)?.let { add("自定义 ISIM AID", it) }
        for ((label, hex) in efDirAids) {
            val clean = parseValidAidHex(hex) ?: continue
            if (clean.startsWith(ISIM_PREFIX_HEX)) add(label, clean)
        }
        add("ISIM前缀", ISIM_PREFIX_HEX)
        deriveIsimAidFromUsim(matchedUsimAid)?.let { add("由 USIM 推导 ISIM", it) }
        for (c in COMMON_FULL_ISIM_AIDS) add(c.label, c.hex)
        return dedup.values.toList()
    }

    /**
     * 从 EF_DIR (2F00) 单条记录提取 TLV 61 <len> ... 4F <aidLen> <AID>。
     * 兼容纯记录数据与末尾附带 2 字节 SW 的响应。
     */
    fun extractAidFromEfDirRecord(record: ByteArray, includesStatusWord: Boolean = false): ByteArray? {
        val end = if (includesStatusWord) record.size - 2 else record.size
        if (end < 4) return null
        var i = 0
        while (i < end - 2) {
            if (record[i] == 0x61.toByte()) {
                val tplLen = record[i + 1].toInt() and 0xFF
                var j = i + 2
                val tplEnd = minOf(j + tplLen, end)
                while (j + 2 <= tplEnd) {
                    val tag = record[j].toInt() and 0xFF
                    val len = record[j + 1].toInt() and 0xFF
                    if (tag == 0x4F && len in 5..16 && j + 2 + len <= tplEnd) {
                        return record.copyOfRange(j + 2, j + 2 + len)
                    }
                    j += 2 + len
                }
                break
            }
            i++
        }
        return null
    }
}
