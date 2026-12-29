package com.furwolf.openvowifi.sim

import java.util.Locale

enum class UsimConnectFailure {
    NONE,
    READER_UNAVAILABLE,
    PREFERRED_SLOT_ABSENT,
    CHANNEL_OPEN_FAILED
}

data class AvailableOmapiSlot(
    val readerName: String,
    val cachedHint: String = ""
) {
    val displayLabel: String
        get() = OmapiSlotSelector.slotDisplayLabel(readerName)
}

/**
 * OMAPI 卡槽选择与展示辅助（纯逻辑，便于 JVM 单元测试）：
 * - 未指定卡槽时，按系统返回顺序自动尝试所有在位 SIM / UICC Reader；
 * - 显式指定卡槽（如 SIM2）时，严格只尝试该卡槽，绝不静默回退到其他卡槽。
 */
object OmapiSlotSelector {

    data class SelectionResult(
        val readersToTry: List<String>,
        val strictLocked: Boolean,
        val missingPreferred: Boolean
    )

    fun normalizeReaderName(raw: String?): String =
        raw?.trim()?.uppercase(Locale.ROOT).orEmpty()

    fun isSimReaderName(name: String): Boolean =
        name.startsWith("SIM", ignoreCase = true) || name.startsWith("UICC", ignoreCase = true)

    fun slotNumberForReader(readerName: String?): Int? {
        val norm = normalizeReaderName(readerName)
        if (norm.isEmpty()) return null
        val digits = norm.takeLastWhile { it.isDigit() }
        return digits.toIntOrNull()?.takeIf { it > 0 }
    }

    fun slotDisplayLabel(readerName: String?): String {
        val norm = normalizeReaderName(readerName)
        if (norm.isEmpty()) return "卡槽"
        val slotNum = slotNumberForReader(norm)
        return if (slotNum != null) "卡槽 $slotNum" else norm
    }

    fun formatSlotWithReader(readerName: String?): String {
        val norm = normalizeReaderName(readerName)
        if (norm.isEmpty()) return "手机卡槽"
        val slotNum = slotNumberForReader(norm)
        return if (slotNum != null) "卡槽 $slotNum（$norm）" else norm
    }

    fun formatOnlineChannelLabel(isUsbMode: Boolean, activeOrPreferredReader: String?): String {
        if (isUsbMode) return "USB"
        return slotDisplayLabel(activeOrPreferredReader)
    }

    fun readerNameForSlotIndex(slotIndex: Int, availableReaders: List<String> = emptyList()): String {
        val targetSlotNum = (slotIndex + 1).coerceAtLeast(1)
        val matched = availableReaders.firstOrNull { slotNumberForReader(it) == targetSlotNum }
        return normalizeReaderName(matched).ifEmpty { "SIM$targetSlotNum" }
    }

    fun selectCandidateReaders(
        presentReaders: List<String>,
        preferredReader: String?
    ): SelectionResult {
        val preferred = normalizeReaderName(preferredReader)
        if (preferred.isEmpty()) {
            return SelectionResult(
                readersToTry = presentReaders,
                strictLocked = false,
                missingPreferred = false
            )
        }
        val matched = presentReaders.firstOrNull { it.equals(preferred, ignoreCase = true) }
        return if (matched != null) {
            SelectionResult(
                readersToTry = listOf(matched),
                strictLocked = true,
                missingPreferred = false
            )
        } else {
            SelectionResult(
                readersToTry = emptyList(),
                strictLocked = true,
                missingPreferred = true
            )
        }
    }

    fun formatSlotHint(carrierName: String?, mcc: String?, mnc: String?): String {
        val carrier = carrierName?.trim().orEmpty()
        val plmn = if (!mcc.isNullOrBlank() && !mnc.isNullOrBlank()) {
            "${mcc.trim()}-${mnc.trim()}"
        } else {
            ""
        }
        return when {
            carrier.isNotEmpty() && plmn.isNotEmpty() -> "$carrier · $plmn"
            carrier.isNotEmpty() -> carrier
            plmn.isNotEmpty() -> plmn
            else -> ""
        }
    }

    fun formatSlotHintFromNumeric(carrierName: String?, operatorNumeric: String?): String {
        val op = operatorNumeric?.filter { it.isDigit() }.orEmpty()
        return if (op.length in 5..6) {
            formatSlotHint(carrierName, op.substring(0, 3), op.substring(3))
        } else {
            formatSlotHint(carrierName, null, null)
        }
    }
}
