package com.furwolf.openvowifi.sim

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 标准 USB Smart Card Class (CCID Rev 1.1, Interface Class 0x0B) 协议栈：
 * - 解析 CCID Functional Descriptor (0x21) 与 ISO/IEC 7816-3 ATR
 * - 支持任意符合 CCID 规范的读卡器（ESTKme-RED、Alcor、ACS、Gemalto 等）
 * - 自适应 TPDU / Short APDU / Extended APDU 交换级别以及 T=0 / T=1 协议
 * - 完整处理 CCID Time Extension、T=0 Case 1~4 (含 Case 4 去 Le + 61XX/6CXX) 与 T=1 分片/WTX
 */
object CcidProtocol {

    const val USB_CLASS_SMART_CARD = 0x0B
    const val DESCRIPTOR_TYPE_INTERFACE = 0x04
    const val DESCRIPTOR_TYPE_CCID = 0x21

    const val PC_TO_RDR_SET_PARAMETERS = 0x61
    const val PC_TO_RDR_ICC_POWER_ON = 0x62
    const val PC_TO_RDR_ICC_POWER_OFF = 0x63
    const val PC_TO_RDR_GET_SLOT_STATUS = 0x65
    const val PC_TO_RDR_XFR_BLOCK = 0x6F

    const val RDR_TO_PC_DATA_BLOCK = 0x80
    const val RDR_TO_PC_SLOT_STATUS = 0x81
    const val RDR_TO_PC_PARAMETERS = 0x82

    const val FEATURE_AUTO_PARAM_CONFIG = 0x00000002
    const val FEATURE_AUTO_VOLTAGE = 0x00000008
    const val FEATURE_AUTO_PARAM_NEGOTIATION = 0x00000040
    const val FEATURE_AUTO_PPS = 0x00000080
    const val FEATURE_EXCHANGE_TPDU = 0x00010000
    const val FEATURE_EXCHANGE_SHORT_APDU = 0x00020000
    const val FEATURE_EXCHANGE_EXTENDED_APDU = 0x00040000
    const val FEATURE_EXCHANGE_MASK = 0x00070000

    enum class ExchangeLevel {
        TPDU,
        SHORT_APDU,
        EXTENDED_APDU
    }

    data class CcidDescriptor(
        val bcdCcid: Int,
        val maxSlotIndex: Int,
        val voltageSupport: Int,
        val protocols: Int,
        val features: Int,
        val maxMessageLength: Int
    ) {
        val supportsT0: Boolean get() = (protocols and 0x01) != 0
        val supportsT1: Boolean get() = (protocols and 0x02) != 0
        val autoParamConfig: Boolean get() = (features and FEATURE_AUTO_PARAM_CONFIG) != 0
        val autoVoltage: Boolean get() = (features and FEATURE_AUTO_VOLTAGE) != 0
        val autoParamNegotiation: Boolean get() = (features and FEATURE_AUTO_PARAM_NEGOTIATION) != 0
        val autoPps: Boolean get() = (features and FEATURE_AUTO_PPS) != 0

        val exchangeLevel: ExchangeLevel
            get() = when (features and FEATURE_EXCHANGE_MASK) {
                FEATURE_EXCHANGE_EXTENDED_APDU -> ExchangeLevel.EXTENDED_APDU
                FEATURE_EXCHANGE_SHORT_APDU -> ExchangeLevel.SHORT_APDU
                else -> ExchangeLevel.TPDU
            }

        fun preferredVoltages(): List<Int> = buildList {
            if (autoVoltage) add(0x00) // Auto
            if ((voltageSupport and 0x02) != 0) add(0x02) // 3.0V
            if ((voltageSupport and 0x04) != 0) add(0x03) // 1.8V
            if ((voltageSupport and 0x01) != 0) add(0x01) // 5.0V
            if (isEmpty()) {
                add(0x00)
                add(0x02)
                add(0x03)
                add(0x01)
            }
        }

        companion object {
            val FALLBACK = CcidDescriptor(
                bcdCcid = 0x0110,
                maxSlotIndex = 0,
                voltageSupport = 0x07,
                protocols = 0x03,
                features = FEATURE_AUTO_PARAM_CONFIG or FEATURE_AUTO_VOLTAGE or FEATURE_EXCHANGE_TPDU,
                maxMessageLength = 271
            )
        }
    }

    data class AtrInfo(
        val raw: ByteArray,
        val protocols: Set<Int>,
        val specificModeProtocol: Int?,
        val fiDi: Int,
        val extraGuardTime: Int,
        val wi: Int,
        val ifsc: Int,
        val bwiCwi: Int,
        val t1UseCrc: Boolean
    ) {
        val primaryProtocol: Int
            get() = specificModeProtocol ?: (if (0 in protocols) 0 else protocols.firstOrNull() ?: 0)
    }

    data class CcidResponse(
        val messageType: Int,
        val slot: Int,
        val seq: Int,
        val status: Int,
        val error: Int,
        val chainOrParam: Int,
        val data: ByteArray
    ) {
        val iccStatus: Int get() = status and 0x03
        val commandStatus: Int get() = (status ushr 6) and 0x03
    }

    class CcidException(
        val status: Int,
        val error: Int,
        message: String
    ) : IOException(message)

    interface BulkPipe {
        val maxPacketSizeIn: Int
        fun write(data: ByteArray, timeoutMs: Int): Int
        fun read(buffer: ByteArray, timeoutMs: Int): Int
    }

    fun parseCcidDescriptor(rawDescriptors: ByteArray?, targetInterfaceNumber: Int = -1): CcidDescriptor {
        if (rawDescriptors == null || rawDescriptors.size < 2) return CcidDescriptor.FALLBACK
        var offset = 0
        var currentIface = -1
        var anyCcid: CcidDescriptor? = null

        while (offset + 2 <= rawDescriptors.size) {
            val len = rawDescriptors[offset].toInt() and 0xFF
            val type = rawDescriptors[offset + 1].toInt() and 0xFF
            if (len < 2 || offset + len > rawDescriptors.size) break

            if (type == DESCRIPTOR_TYPE_INTERFACE && len >= 9) {
                currentIface = rawDescriptors[offset + 2].toInt() and 0xFF
            } else if (type == DESCRIPTOR_TYPE_CCID && len >= 54) {
                val parsed = CcidDescriptor(
                    bcdCcid = readU16Le(rawDescriptors, offset + 2),
                    maxSlotIndex = rawDescriptors[offset + 4].toInt() and 0xFF,
                    voltageSupport = rawDescriptors[offset + 5].toInt() and 0xFF,
                    protocols = readU32Le(rawDescriptors, offset + 6),
                    features = readU32Le(rawDescriptors, offset + 40),
                    maxMessageLength = readU32Le(rawDescriptors, offset + 44).coerceIn(64, 65536)
                )
                if (targetInterfaceNumber < 0 || currentIface == targetInterfaceNumber) {
                    return parsed
                }
                if (anyCcid == null) anyCcid = parsed
            }
            offset += len
        }
        return anyCcid ?: CcidDescriptor.FALLBACK
    }

    fun parseAtr(atr: ByteArray): AtrInfo {
        if (atr.size < 2) {
            return AtrInfo(atr, setOf(0), null, 0x11, 0x00, 0x0A, 32, 0x4D, false)
        }
        var idx = 1 // skip TS
        val t0 = atr[idx++].toInt() and 0xFF
        var y = (t0 ushr 4) and 0x0F
        var i = 1
        var prevTdProtocol = 0

        val protocols = linkedSetOf<Int>()
        var specificModeProtocol: Int? = null
        var fiDi = 0x11
        var extraGuardTime = 0x00
        var wi = 0x0A
        var ifsc = 32
        var bwiCwi = 0x4D
        var t1UseCrc = false
        var seenT1Ifsc = false
        var seenT1Bwi = false
        var seenT1Edc = false

        while (y != 0 && idx < atr.size) {
            if ((y and 0x01) != 0 && idx < atr.size) {
                val ta = atr[idx++].toInt() and 0xFF
                when {
                    i == 1 -> fiDi = ta
                    i == 2 -> specificModeProtocol = ta and 0x0F
                    prevTdProtocol == 1 && !seenT1Ifsc -> {
                        ifsc = if (ta in 16..254) ta else 32
                        seenT1Ifsc = true
                    }
                }
            }
            if ((y and 0x02) != 0 && idx < atr.size) {
                val tb = atr[idx++].toInt() and 0xFF
                if (i >= 3 && prevTdProtocol == 1 && !seenT1Bwi) {
                    bwiCwi = tb
                    seenT1Bwi = true
                }
            }
            if ((y and 0x04) != 0 && idx < atr.size) {
                val tc = atr[idx++].toInt() and 0xFF
                when {
                    i == 1 -> extraGuardTime = tc
                    i == 2 -> wi = if (tc > 0) tc else 0x0A
                    prevTdProtocol == 1 && !seenT1Edc -> {
                        t1UseCrc = (tc and 0x01) != 0
                        seenT1Edc = true
                    }
                }
            }
            if ((y and 0x08) != 0 && idx < atr.size) {
                val td = atr[idx++].toInt() and 0xFF
                val proto = td and 0x0F
                if (proto != 15) {
                    protocols.add(proto)
                }
                prevTdProtocol = proto
                y = (td ushr 4) and 0x0F
                i++
            } else {
                y = 0
            }
        }
        if (protocols.isEmpty()) protocols.add(0)
        return AtrInfo(
            raw = atr.copyOf(),
            protocols = protocols,
            specificModeProtocol = specificModeProtocol,
            fiDi = fiDi,
            extraGuardTime = extraGuardTime,
            wi = wi,
            ifsc = ifsc,
            bwiCwi = bwiCwi,
            t1UseCrc = t1UseCrc
        )
    }

    fun buildCcidCommand(
        messageType: Int,
        slot: Int,
        seq: Int,
        param0: Int = 0,
        param1: Int = 0,
        param2: Int = 0,
        data: ByteArray = ByteArray(0)
    ): ByteArray {
        val out = ByteArray(10 + data.size)
        out[0] = messageType.toByte()
        writeU32Le(out, 1, data.size)
        out[5] = slot.toByte()
        out[6] = seq.toByte()
        out[7] = param0.toByte()
        out[8] = param1.toByte()
        out[9] = param2.toByte()
        if (data.isNotEmpty()) {
            System.arraycopy(data, 0, out, 10, data.size)
        }
        return out
    }

    fun parseCcidResponse(frame: ByteArray): CcidResponse {
        if (frame.size < 10) {
            throw IOException("CCID 响应帧过短 (${frame.size}B)")
        }
        val msgType = frame[0].toInt() and 0xFF
        val dataLen = readU32Le(frame, 1)
        if (dataLen < 0 || 10 + dataLen > frame.size) {
            throw IOException("CCID 响应长度越界 (dwLength=$dataLen, frame=${frame.size})")
        }
        return CcidResponse(
            messageType = msgType,
            slot = frame[5].toInt() and 0xFF,
            seq = frame[6].toInt() and 0xFF,
            status = frame[7].toInt() and 0xFF,
            error = frame[8].toInt() and 0xFF,
            chainOrParam = frame[9].toInt() and 0xFF,
            data = frame.copyOfRange(10, 10 + dataLen)
        )
    }

    fun describeCcidError(error: Int): String = when (error and 0xFF) {
        0x00 -> "OK"
        0xFF -> "CMD_ABORTED"
        0xFE -> "ICC_MUTE (卡未插好或无响应)"
        0xFD -> "XFR_PARITY_ERROR"
        0xFC -> "XFR_OVERRUN"
        0xFB -> "HW_ERROR"
        0xF8 -> "BAD_ATR_TS"
        0xF7 -> "BAD_ATR_TCK"
        0xF6 -> "ICC_PROTOCOL_NOT_SUPPORTED"
        0xF5 -> "ICC_CLASS_NOT_SUPPORTED"
        0xF4 -> "PROCEDURE_BYTE_CONFLICT"
        0xF3 -> "DEACTIVATED_PROTOCOL"
        0xF2 -> "BUSY_WITH_AUTO_SEQUENCE"
        0xE0 -> "CMD_SLOT_BUSY"
        0x07 -> "BAD_POWER_SELECT"
        else -> String.format("CCID_ERR_0x%02X", error and 0xFF)
    }

    /**
     * T=0 TPDU 规范化：
     * - Case 1 (4B) -> 补 0x00
     * - Case 2 (5B) -> 原样发送
     * - Case 3 (5 + Lc) -> 原样发送
     * - Case 4 (5 + Lc + 1) -> 剥离末尾 Le，发送 5 + Lc 字节（响应通过 61XX + GET RESPONSE 取回）
     */
    fun normalizeForT0Tpdu(apdu: ByteArray): ByteArray {
        if (apdu.size == 4) {
            return apdu + byteArrayOf(0x00)
        }
        if (apdu.size > 5) {
            val lc = apdu[4].toInt() and 0xFF
            if (apdu.size == 5 + lc + 1) {
                return apdu.copyOfRange(0, 5 + lc)
            }
        }
        return apdu
    }

    fun getResponseCla(originalCla: Byte): Byte {
        val c = originalCla.toInt() and 0xFF
        return if ((c and 0x40) != 0) {
            (0x40 or (c and 0x0F)).toByte()
        } else {
            (c and 0x03).toByte()
        }
    }

    internal fun computeLrc(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Byte {
        var lrc = 0
        for (i in offset until offset + length) {
            lrc = lrc xor (bytes[i].toInt() and 0xFF)
        }
        return lrc.toByte()
    }

    internal fun computeCrc16(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): ByteArray {
        var crc = 0xFFFF
        for (i in offset until offset + length) {
            crc = crc xor (bytes[i].toInt() and 0xFF)
            for (bit in 0 until 8) {
                crc = if ((crc and 1) != 0) (crc ushr 1) xor 0x8408 else crc ushr 1
            }
        }
        return byteArrayOf((crc and 0xFF).toByte(), ((crc ushr 8) and 0xFF).toByte())
    }

    private fun readU16Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or ((buf[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32Le(buf: ByteArray, offset: Int): Int =
        (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            ((buf[offset + 2].toInt() and 0xFF) shl 16) or
            ((buf[offset + 3].toInt() and 0xFF) shl 24)

    private fun writeU32Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}

/**
 * 基于 [CcidProtocol.BulkPipe] 的有状态 CCID 会话与 ISO 7816 APDU 传输器。
 */
class CcidApduSession(
    private val pipe: CcidProtocol.BulkPipe,
    val descriptor: CcidProtocol.CcidDescriptor,
    private val slot: Int = 0,
    private val ioTimeoutMs: Int = 5000
) {
    private var seqCounter = 0
    var activeProtocol: Int = 0
        private set
    var atrInfo: CcidProtocol.AtrInfo? = null
        private set

    // T=1 序列号（用于 T=1 TPDU 模式）
    private var t1SendSeq = 0
    private var t1ExpectedRecvSeq = 0

    private fun nextSeq(): Int {
        val cur = seqCounter and 0xFF
        seqCounter = (seqCounter + 1) and 0xFF
        return cur
    }

    fun getSlotStatus(): CcidProtocol.CcidResponse {
        val seq = nextSeq()
        val cmd = CcidProtocol.buildCcidCommand(CcidProtocol.PC_TO_RDR_GET_SLOT_STATUS, slot, seq)
        return exchangeRaw(cmd, seq, CcidProtocol.RDR_TO_PC_SLOT_STATUS)
    }

    fun powerOn(): CcidProtocol.AtrInfo {
        var lastError: Throwable? = null
        for (voltage in descriptor.preferredVoltages()) {
            try {
                val seq = nextSeq()
                val cmd = CcidProtocol.buildCcidCommand(
                    messageType = CcidProtocol.PC_TO_RDR_ICC_POWER_ON,
                    slot = slot,
                    seq = seq,
                    param0 = voltage
                )
                val resp = exchangeRaw(cmd, seq, CcidProtocol.RDR_TO_PC_DATA_BLOCK)
                if (resp.data.size >= 2) {
                    val parsed = CcidProtocol.parseAtr(resp.data)
                    atrInfo = parsed
                    activeProtocol = chooseProtocol(parsed)
                    t1SendSeq = 0
                    t1ExpectedRecvSeq = 0
                    configureParametersIfNeeded(parsed, activeProtocol)
                    return parsed
                }
            } catch (e: Throwable) {
                lastError = e
            }
        }
        throw IOException("CCID 卡片上电失败：${lastError?.message ?: "无 ATR 返回"}", lastError)
    }

    fun powerOff() {
        runCatching {
            val seq = nextSeq()
            val cmd = CcidProtocol.buildCcidCommand(CcidProtocol.PC_TO_RDR_ICC_POWER_OFF, slot, seq)
            exchangeRaw(cmd, seq, CcidProtocol.RDR_TO_PC_SLOT_STATUS)
        }
    }

    fun transmitApdu(apdu: ByteArray): ByteArray {
        require(apdu.size >= 4) { "APDU 长度不足 4 字节" }
        return when {
            descriptor.exchangeLevel != CcidProtocol.ExchangeLevel.TPDU -> transmitShortOrExtendedApdu(apdu)
            activeProtocol == 1 -> transmitT1TpduWithAutoGetResponse(apdu)
            else -> transmitT0Tpdu(apdu)
        }
    }

    private fun chooseProtocol(atr: CcidProtocol.AtrInfo): Int {
        val spec = atr.specificModeProtocol
        if (spec != null) {
            if (spec == 0 && descriptor.supportsT0) return 0
            if (spec == 1 && descriptor.supportsT1) return 1
        }
        if (0 in atr.protocols && descriptor.supportsT0) return 0
        if (1 in atr.protocols && descriptor.supportsT1) return 1
        return atr.primaryProtocol
    }

    private fun configureParametersIfNeeded(atr: CcidProtocol.AtrInfo, protocol: Int) {
        if (descriptor.autoParamConfig || descriptor.autoParamNegotiation || descriptor.autoPps) {
            return
        }
        val paramData = if (protocol == 1) {
            byteArrayOf(
                0x11, // 默认 Fi/Di (未执行显式 PPS 时切勿擅自升频)
                if (atr.t1UseCrc) 0x11 else 0x10,
                atr.extraGuardTime.toByte(),
                atr.bwiCwi.toByte(),
                0x00,
                atr.ifsc.coerceIn(16, 254).toByte(),
                0x00
            )
        } else {
            byteArrayOf(
                0x11, // 默认 Fi/Di
                0x00,
                atr.extraGuardTime.toByte(),
                atr.wi.toByte(),
                0x00
            )
        }
        runCatching {
            val seq = nextSeq()
            val cmd = CcidProtocol.buildCcidCommand(
                messageType = CcidProtocol.PC_TO_RDR_SET_PARAMETERS,
                slot = slot,
                seq = seq,
                param0 = protocol,
                data = paramData
            )
            exchangeRaw(cmd, seq, CcidProtocol.RDR_TO_PC_PARAMETERS)
        }
    }

    private fun transmitShortOrExtendedApdu(apdu: ByteArray): ByteArray {
        var resp = xfrBlock(apdu)
        if (resp.size >= 2 && (resp[resp.size - 2].toInt() and 0xFF) == 0x6C && apdu.size == 5) {
            val retry = apdu.copyOf()
            retry[4] = resp[resp.size - 1]
            resp = xfrBlock(retry)
        }
        return collectGetResponseIf61(apdu[0], resp)
    }

    private fun transmitT0Tpdu(apdu: ByteArray): ByteArray {
        val wire = CcidProtocol.normalizeForT0Tpdu(apdu)
        var resp = xfrBlock(wire)
        if (resp.size >= 2 && (resp[resp.size - 2].toInt() and 0xFF) == 0x6C && wire.size == 5) {
            val retry = wire.copyOf()
            retry[4] = resp[resp.size - 1]
            resp = xfrBlock(retry)
        }
        return collectGetResponseIf61(apdu[0], resp)
    }

    private fun collectGetResponseIf61(originalCla: Byte, initialResp: ByteArray): ByteArray {
        if (initialResp.size < 2) return initialResp
        var sw1 = initialResp[initialResp.size - 2].toInt() and 0xFF
        var sw2 = initialResp[initialResp.size - 1].toInt() and 0xFF
        if (sw1 != 0x61) return initialResp

        val cla = CcidProtocol.getResponseCla(originalCla)
        val collected = ByteArrayOutputStream()
        if (initialResp.size > 2) {
            collected.write(initialResp, 0, initialResp.size - 2)
        }
        var loops = 0
        while (sw1 == 0x61 && loops < 8) {
            loops++
            val chunk = xfrBlock(byteArrayOf(cla, 0xC0.toByte(), 0x00, 0x00, sw2.toByte()))
            if (chunk.size < 2) {
                collected.write(chunk)
                return collected.toByteArray()
            }
            if (chunk.size > 2) {
                collected.write(chunk, 0, chunk.size - 2)
            }
            sw1 = chunk[chunk.size - 2].toInt() and 0xFF
            sw2 = chunk[chunk.size - 1].toInt() and 0xFF
        }
        collected.write(sw1)
        collected.write(sw2)
        return collected.toByteArray()
    }

    private fun transmitT1TpduWithAutoGetResponse(apdu: ByteArray): ByteArray {
        var resp = transmitT1Tpdu(apdu)
        if (resp.size >= 2 && (resp[resp.size - 2].toInt() and 0xFF) == 0x6C && apdu.size == 5) {
            val retry = apdu.copyOf()
            retry[4] = resp[resp.size - 1]
            resp = transmitT1Tpdu(retry)
        }
        if (resp.size >= 2 && (resp[resp.size - 2].toInt() and 0xFF) == 0x61) {
            val cla = CcidProtocol.getResponseCla(apdu[0])
            val collected = ByteArrayOutputStream()
            if (resp.size > 2) collected.write(resp, 0, resp.size - 2)
            var sw1 = resp[resp.size - 2].toInt() and 0xFF
            var sw2 = resp[resp.size - 1].toInt() and 0xFF
            var loops = 0
            while (sw1 == 0x61 && loops < 8) {
                loops++
                val chunk = transmitT1Tpdu(byteArrayOf(cla, 0xC0.toByte(), 0x00, 0x00, sw2.toByte()))
                if (chunk.size < 2) break
                if (chunk.size > 2) collected.write(chunk, 0, chunk.size - 2)
                sw1 = chunk[chunk.size - 2].toInt() and 0xFF
                sw2 = chunk[chunk.size - 1].toInt() and 0xFF
            }
            collected.write(sw1)
            collected.write(sw2)
            return collected.toByteArray()
        }
        return resp
    }

    private fun transmitT1Tpdu(apdu: ByteArray): ByteArray {
        val ifsc = (atrInfo?.ifsc ?: 32).coerceIn(16, 254)
        val useCrc = atrInfo?.t1UseCrc == true
        var offset = 0
        var lastBlock = ByteArray(0)

        while (offset < apdu.size || offset == 0) {
            val chunkLen = minOf(ifsc, apdu.size - offset)
            val more = offset + chunkLen < apdu.size
            val pcb = ((t1SendSeq and 0x01) shl 6) or (if (more) 0x20 else 0x00)
            val block = buildT1Block(pcb, apdu.copyOfRange(offset, offset + chunkLen), useCrc)
            t1SendSeq = t1SendSeq xor 1
            offset += chunkLen

            lastBlock = exchangeT1BlockResolvingWtx(block, useCrc)
            if (more) {
                // 等待卡片返回 R-Block 确认分片
                val respPcb = lastBlock[1].toInt() and 0xFF
                if ((respPcb and 0xC0) != 0x80) {
                    throw IOException("T=1 发送分片未收到 R-Block 确认 (PCB=0x${String.format("%02X", respPcb)})")
                }
            }
        }

        val responsePayload = ByteArrayOutputStream()
        var current = lastBlock
        for (chainStep in 0 until 32) {
            val pcb = current[1].toInt() and 0xFF
            val len = current[2].toInt() and 0xFF
            val edcLen = if (useCrc) 2 else 1
            if (current.size < 3 + len + edcLen) {
                throw IOException("T=1 响应块长度异常 (${current.size}B, LEN=$len)")
            }
            if ((pcb and 0x80) == 0) { // I-Block
                t1ExpectedRecvSeq = ((pcb ushr 6) and 0x01) xor 1
                responsePayload.write(current, 3, len)
                val more = (pcb and 0x20) != 0
                if (!more) break
                val rBlock = buildT1Block(0x80 or ((t1ExpectedRecvSeq and 0x01) shl 4), ByteArray(0), useCrc)
                current = exchangeT1BlockResolvingWtx(rBlock, useCrc)
            } else {
                throw IOException("T=1 收到非预期块类型 PCB=0x${String.format("%02X", pcb)}")
            }
        }
        return responsePayload.toByteArray()
    }

    private fun exchangeT1BlockResolvingWtx(block: ByteArray, useCrc: Boolean): ByteArray {
        var resp = xfrBlock(block)
        for (wtx in 0 until 20) {
            if (resp.size < 4) throw IOException("T=1 响应块过短 (${resp.size}B)")
            val pcb = resp[1].toInt() and 0xFF
            if (pcb == 0xC3) { // S(WTX request)
                val len = resp[2].toInt() and 0xFF
                val inf = if (len > 0 && resp.size >= 3 + len) resp.copyOfRange(3, 3 + len) else byteArrayOf(0x01)
                val wtxResp = buildT1Block(0xE3, inf, useCrc)
                resp = xfrBlock(wtxResp)
            } else {
                return resp
            }
        }
        throw IOException("T=1 WTX 等待扩展次数超限")
    }

    private fun buildT1Block(pcb: Int, inf: ByteArray, useCrc: Boolean): ByteArray {
        val headerAndInf = ByteArray(3 + inf.size)
        headerAndInf[0] = 0x00 // NAD
        headerAndInf[1] = pcb.toByte()
        headerAndInf[2] = inf.size.toByte()
        if (inf.isNotEmpty()) {
            System.arraycopy(inf, 0, headerAndInf, 3, inf.size)
        }
        return if (useCrc) {
            headerAndInf + CcidProtocol.computeCrc16(headerAndInf)
        } else {
            headerAndInf + byteArrayOf(CcidProtocol.computeLrc(headerAndInf))
        }
    }

    private fun xfrBlock(payload: ByteArray): ByteArray {
        val seq = nextSeq()
        val cmd = CcidProtocol.buildCcidCommand(
            messageType = CcidProtocol.PC_TO_RDR_XFR_BLOCK,
            slot = slot,
            seq = seq,
            param0 = 0x00, // default BWI
            param1 = 0x00,
            param2 = 0x00,
            data = payload
        )
        val resp = exchangeRaw(cmd, seq, CcidProtocol.RDR_TO_PC_DATA_BLOCK)
        return resp.data
    }

    private fun exchangeRaw(command: ByteArray, expectedSeq: Int, expectedMsgType: Int): CcidProtocol.CcidResponse {
        val written = pipe.write(command, ioTimeoutMs)
        if (written != command.size) {
            throw IOException("USB CCID 写入失败 (written=$written, expected=${command.size})")
        }

        var staleSkips = 0
        var timeExtensions = 0
        while (true) {
            val frame = readCompleteCcidFrame()
            val resp = CcidProtocol.parseCcidResponse(frame)
            if (resp.seq != expectedSeq) {
                staleSkips++
                if (staleSkips > 4) {
                    throw IOException("CCID 响应序号失步 (expected=$expectedSeq, got=${resp.seq})")
                }
                continue
            }
            when (resp.commandStatus) {
                2 -> { // Time Extension
                    timeExtensions++
                    if (timeExtensions > 24) {
                        throw IOException("CCID Time Extension 次数超限")
                    }
                    continue
                }
                1 -> { // Failed
                    throw CcidProtocol.CcidException(
                        resp.status,
                        resp.error,
                        "CCID 指令失败: ${CcidProtocol.describeCcidError(resp.error)} (status=0x${String.format("%02X", resp.status)})"
                    )
                }
                0 -> {
                    if (resp.messageType != expectedMsgType) {
                        throw IOException(
                            "CCID 响应类型不匹配 (expected=0x${String.format("%02X", expectedMsgType)}, got=0x${String.format("%02X", resp.messageType)})"
                        )
                    }
                    return resp
                }
                else -> throw IOException("CCID 未知状态位 bmCommandStatus=${resp.commandStatus}")
            }
        }
    }

    private fun readCompleteCcidFrame(): ByteArray {
        val mps = pipe.maxPacketSizeIn.coerceAtLeast(64)
        val rawTarget = maxOf(descriptor.maxMessageLength, mps, 512)
        val bufSize = ((rawTarget + mps - 1) / mps) * mps
        val tmp = ByteArray(bufSize)
        val out = ByteArrayOutputStream()
        var expectedTotal = -1

        for (reads in 0 until 32) {
            val n = pipe.read(tmp, ioTimeoutMs)
            if (n < 0) {
                throw IOException("USB CCID 读取超时或设备已断开")
            }
            if (n == 0) continue
            out.write(tmp, 0, n)
            val current = out.toByteArray()
            if (expectedTotal < 0 && current.size >= 10) {
                val dwLen = (current[1].toInt() and 0xFF) or
                    ((current[2].toInt() and 0xFF) shl 8) or
                    ((current[3].toInt() and 0xFF) shl 16) or
                    ((current[4].toInt() and 0xFF) shl 24)
                if (dwLen < 0 || dwLen > 65536) {
                    throw IOException("CCID 帧声明了非法长度 dwLength=$dwLen")
                }
                expectedTotal = 10 + dwLen
            }
            if (expectedTotal >= 10 && current.size >= expectedTotal) {
                return if (current.size == expectedTotal) current else current.copyOfRange(0, expectedTotal)
            }
        }
        throw IOException("USB CCID 读取未收到完整响应帧 (received=${out.size()}, expected=$expectedTotal)")
    }
}
