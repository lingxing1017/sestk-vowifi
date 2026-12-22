package com.furwolf.openvowifi.sim

import java.util.Locale

data class DiscoveredSlotAids(
    val slotIndex: Int,
    val operatorNumeric: String = "",
    val spn: String = "",
    val usimAid: String = "",
    val isimAid: String = ""
) {
    val displayLabel: String
        get() = buildString {
            append("卡槽 ${slotIndex + 1}")
            val name = spn.trim()
            val op = operatorNumeric.trim()
            when {
                name.isNotEmpty() && op.isNotEmpty() -> append(" · $name ($op)")
                name.isNotEmpty() -> append(" · $name")
                op.isNotEmpty() -> append(" · $op")
            }
        }
}

/**
 * 解析 `dumpsys activity service TelephonyDebugService`（及 `dumpsys phone`）中的
 * UiccSlot / UiccCardApplication 段落，提取各卡槽真实完整的 USIM / ISIM AID。
 * 仅保留卡槽号、运营商名称/PLMN 与应用 AID，绝不保留 IMSI/ICCID/号码。
 */
object TelephonyAidParser {

    private val slotHeaderRegex = Regex("""mUiccSlots\[(\d+)]\s*:""")
    private val appTypeRegex = Regex("""mAppType\s*=\s*([A-Z0-9_]+)""")
    private val aidRegex = Regex("""mAid\s*=\s*([0-9a-fA-F]+)""")
    private val opNumericRegex = Regex("""getOperatorNumeric\s*=\s*(\d{5,6})""")
    private val spnRegex = Regex("""\bspn=([^\r\n]+?)(?=\s+(?:[a-z][A-Za-z0-9_]*=|m[A-Z])|\s*$)""")

    private class MutableSlot(val slotIndex: Int) {
        var operatorNumeric: String = ""
        var spn: String = ""
        var usimAid: String = ""
        var isimAid: String = ""
    }

    fun parse(dumpText: String): List<DiscoveredSlotAids> {
        if (dumpText.isBlank()) return emptyList()

        val slots = LinkedHashMap<Int, MutableSlot>()
        var currentSlotIdx = 0
        var inUiccSlotsSection = false
        var currentAppType = ""

        fun slotFor(idx: Int): MutableSlot = slots.getOrPut(idx) { MutableSlot(idx) }

        for (rawLine in dumpText.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            slotHeaderRegex.find(line)?.let { m ->
                inUiccSlotsSection = true
                currentSlotIdx = m.groupValues[1].toIntOrNull() ?: 0
                currentAppType = ""
                continue
            }

            if (line.startsWith("UiccCardApplication:")) {
                currentAppType = ""
                continue
            }

            appTypeRegex.find(line)?.let { m ->
                currentAppType = m.groupValues[1].uppercase(Locale.ROOT)
            }

            aidRegex.find(line)?.let { m ->
                val aid = SimAidResolver.parseValidAidHex(m.groupValues[1])
                if (aid != null) {
                    val slot = slotFor(currentSlotIdx)
                    when {
                        currentAppType == "APPTYPE_USIM" ||
                            (currentAppType.isEmpty() && aid.startsWith(SimAidResolver.USIM_PREFIX_HEX)) -> {
                            if (slot.usimAid.isEmpty()) slot.usimAid = aid
                        }
                        currentAppType == "APPTYPE_ISIM" ||
                            (currentAppType.isEmpty() && aid.startsWith(SimAidResolver.ISIM_PREFIX_HEX)) -> {
                            if (slot.isimAid.isEmpty()) slot.isimAid = aid
                        }
                    }
                }
            }

            if (inUiccSlotsSection || slots.containsKey(currentSlotIdx)) {
                val slot = slots[currentSlotIdx]
                if (slot != null) {
                    if (slot.operatorNumeric.isEmpty()) {
                        opNumericRegex.find(line)?.let { m ->
                            slot.operatorNumeric = m.groupValues[1]
                        }
                    }
                    if (slot.spn.isEmpty()) {
                        spnRegex.find(line)?.let { m ->
                            val candidate = m.groupValues[1].trim()
                            if (candidate.isNotEmpty() && !candidate.equals("null", ignoreCase = true)) {
                                slot.spn = candidate
                            }
                        }
                    }
                }
            }
        }

        return slots.values
            .filter { it.usimAid.isNotEmpty() || it.isimAid.isNotEmpty() }
            .sortedBy { it.slotIndex }
            .map {
                DiscoveredSlotAids(
                    slotIndex = it.slotIndex,
                    operatorNumeric = it.operatorNumeric,
                    spn = it.spn,
                    usimAid = it.usimAid,
                    isimAid = it.isimAid
                )
            }
    }
}
