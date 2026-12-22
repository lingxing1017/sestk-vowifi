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
 * 1. 用户显式配置的完整 AID
 * 2. 本卡槽上次成功命中的缓存 AID（秒开）
 * 3. 从 EF_DIR 发现的真实 AID
 * 4. 3GPP 7 字节标准前缀
 * 5. 主流卡商 / SM-DP+ 完整 16 字节 USIM / ISIM AID 字典回退
 */
object SimAidResolver {

    const val USIM_PREFIX_HEX = "A0000000871002"
    const val ISIM_PREFIX_HEX = "A0000000871004"

    private const val MIN_AID_HEX_LEN = 10 // 5 bytes (ISO/IEC 7816-4 RID)
    private const val MAX_AID_HEX_LEN = 32 // 16 bytes (ISO/IEC 7816-4 max AID)

    val COMMON_FULL_USIM_AIDS: List<AidCandidate> = listOf(
        // 已实测/高频 SM-DP+ 完整 16B USIM AID（Thales/Gemalto, IDEMIA, G+D, Kigen, Valid 等）
        AidCandidate("内置 USIM (FF47/Singtel)", "A0000000871002FF47F00189000001FF"),
        AidCandidate("内置 USIM (FF47/通用)", "A0000000871002FF47FF018900000100"),
        AidCandidate("内置 USIM (FF33/通用)", "A0000000871002FF33FF018900000100"),
        AidCandidate("内置 USIM (FF33/FF)", "A0000000871002FF33FF0189000001FF"),
        AidCandidate("内置 USIM (FF33/IDEMIA)", "A0000000871002FF33FFFF8901010100"),
        AidCandidate("内置 USIM (FF33/IDEMIA-01)", "A0000000871002FF33FFFF8901010101"),
        // UK (Vodafone / Three / O2 / EE)
        AidCandidate("内置 USIM (FF44/UK)", "A0000000871002FF44FF018900000100"),
        AidCandidate("内置 USIM (FF44/UK-FF)", "A0000000871002FF44FF0189000001FF"),
        AidCandidate("内置 USIM (FF44/UK-F0)", "A0000000871002FF44F00189000001FF"),
        AidCandidate("内置 USIM (FF44/UK-12)", "A0000000871002FF44FF128900000100"),
        AidCandidate("内置 USIM (FF44/UK-02)", "A0000000871002FF44FF028900000100"),
        AidCandidate("内置 USIM (FF44/IDEMIA)", "A0000000871002FF44FFFF8901010100"),
        // HK (Three HK / CSL / CMHK / SmarTone)
        AidCandidate("内置 USIM (FF85/HK-F0)", "A0000000871002FF85F00189000001FF"),
        AidCandidate("内置 USIM (FF85/HK-00)", "A0000000871002FF85FF018900000100"),
        AidCandidate("内置 USIM (FF85/HK-FF)", "A0000000871002FF85FF0189000001FF"),
        AidCandidate("内置 USIM (FF85/IDEMIA)", "A0000000871002FF85FFFF8901010100"),
        // NL / EU (Vodafone NL / DITO / DE)
        AidCandidate("内置 USIM (FF31/NL)", "A0000000871002FF31FF018900000100"),
        AidCandidate("内置 USIM (FF31/NL-F0)", "A0000000871002FF31F00189000001FF"),
        AidCandidate("内置 USIM (FF31/IDEMIA)", "A0000000871002FF31FFFF8901010100"),
        AidCandidate("内置 USIM (FF49/DE)", "A0000000871002FF49FF018900000100"),
        AidCandidate("内置 USIM (FF49/DE-FF)", "A0000000871002FF49FF0189000001FF"),
        AidCandidate("内置 USIM (FF49/IDEMIA)", "A0000000871002FF49FFFF8901010100"),
        // US / North America
        AidCandidate("内置 USIM (FF01/US)", "A0000000871002FF01FF018900000100"),
        AidCandidate("内置 USIM (FF01/US-F0)", "A0000000871002FF01F00189000001FF"),
        AidCandidate("内置 USIM (FF10/US)", "A0000000871002FF10FF018900000100"),
        // APAC (CN / JP / TW / SG / AU)
        AidCandidate("内置 USIM (FF86/CN)", "A0000000871002FF86FF018900000100"),
        AidCandidate("内置 USIM (FF86/CN-FF)", "A0000000871002FF86FFFF89FFFFFFFF"),
        AidCandidate("内置 USIM (F310/CN)", "A0000000871002F310FFFF89080000FF"),
        AidCandidate("内置 USIM (FF81/JP)", "A0000000871002FF81FF018900000100"),
        AidCandidate("内置 USIM (FF88/TW)", "A0000000871002FF88FF018900000100"),
        AidCandidate("内置 USIM (FF65/SG)", "A0000000871002FF65FF018900000100"),
        AidCandidate("内置 USIM (FF61/AU)", "A0000000871002FF61FF018900000100"),
        // 3GPP / GSMA SGP.22 / TCA 标准通用模板
        AidCandidate("内置 USIM (3GPP/8907)", "A0000000871002FFFFFFFF8907090000"),
        AidCandidate("内置 USIM (SGP.22/8903)", "A0000000871002FFFFFFFF8903020001"),
        AidCandidate("内置 USIM (3GPP/8900)", "A0000000871002FFFFFFFF8900000100"),
        AidCandidate("内置 USIM (3GPP/8906-19)", "A0000000871002FFFFFFFF8906190000"),
        AidCandidate("内置 USIM (3GPP/8906-09)", "A0000000871002FFFFFFFF8906090000"),
        AidCandidate("内置 USIM (3GPP/8901)", "A0000000871002FFFFFFFF8901010100")
    )

    val COMMON_FULL_ISIM_AIDS: List<AidCandidate> = listOf(
        AidCandidate("内置 ISIM (3GPP/8907)", "A0000000871004FFFFFFFF8907090000"),
        AidCandidate("内置 ISIM (3GPP/8900)", "A0000000871004FFFFFFFF8900000100"),
        AidCandidate("内置 ISIM (3GPP/8901)", "A0000000871004FFFFFFFF8901010100")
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
        efDirAids: List<Pair<String, String>> = emptyList(),
        cachedAid: String = ""
    ): List<AidCandidate> {
        val dedup = LinkedHashMap<String, AidCandidate>()
        fun add(label: String, rawHex: String) {
            val hex = parseValidAidHex(rawHex) ?: return
            dedup.putIfAbsent(hex, AidCandidate(label, hex))
        }

        parseValidAidHex(customOverride)?.let { add("自定义 USIM AID", it) }
        parseValidAidHex(cachedAid)?.let { add("上次命中 USIM 缓存", it) }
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
        matchedUsimAid: String = "",
        cachedAid: String = ""
    ): List<AidCandidate> {
        val dedup = LinkedHashMap<String, AidCandidate>()
        fun add(label: String, rawHex: String) {
            val hex = parseValidAidHex(rawHex) ?: return
            dedup.putIfAbsent(hex, AidCandidate(label, hex))
        }

        parseValidAidHex(customOverride)?.let { add("自定义 ISIM AID", it) }
        parseValidAidHex(cachedAid)?.let { add("上次命中 ISIM 缓存", it) }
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
