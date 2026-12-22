package com.furwolf.openvowifi.sim

import com.furwolf.openvowifi.util.HexUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CcidProtocolTest {

    @Test
    fun parseCcidDescriptor_extractsInterfaceClass0BDescriptor() {
        // Minimal USB config + interface 0 (class 0x0B) + 54-byte CCID descriptor (type 0x21)
        val ifaceDesc = byteArrayOf(
            0x09, 0x04, 0x00, 0x00, 0x02, 0x0B, 0x00, 0x00, 0x00
        )
        val ccidDesc = ByteArray(54)
        ccidDesc[0] = 54
        ccidDesc[1] = 0x21
        ccidDesc[2] = 0x10; ccidDesc[3] = 0x01 // bcdCCID 1.10
        ccidDesc[4] = 0x00 // maxSlotIndex
        ccidDesc[5] = 0x07 // 5V, 3V, 1.8V
        ccidDesc[6] = 0x03 // T=0 | T=1
        // dwFeatures = 0x000200BA (Short APDU + auto voltage + auto PPS + auto param)
        ccidDesc[40] = 0xBA.toByte(); ccidDesc[41] = 0x00; ccidDesc[42] = 0x02; ccidDesc[43] = 0x00
        // dwMaxCCIDMessageLength = 271 (0x010F)
        ccidDesc[44] = 0x0F; ccidDesc[45] = 0x01

        val parsed = CcidProtocol.parseCcidDescriptor(ifaceDesc + ccidDesc, targetInterfaceNumber = 0)
        assertEquals(0x0110, parsed.bcdCcid)
        assertTrue(parsed.supportsT0)
        assertTrue(parsed.supportsT1)
        assertTrue(parsed.autoVoltage)
        assertTrue(parsed.autoPps)
        assertEquals(CcidProtocol.ExchangeLevel.SHORT_APDU, parsed.exchangeLevel)
        assertEquals(271, parsed.maxMessageLength)
    }

    @Test
    fun parseAtr_handlesEstkT0AtrWithGlobalT15() {
        val estkAtr = HexUtils.hexToBytes("3B9F96801FC78031E073FE2115576573746B2E6D65C1")
        val info = CcidProtocol.parseAtr(estkAtr)
        assertEquals(setOf(0), info.protocols)
        assertEquals(0, info.primaryProtocol)
        assertEquals(0x96, info.fiDi)
    }

    @Test
    fun parseAtr_handlesT1AtrIfscAndEdc() {
        // TS=3B, T0=80 (TD1), TD1=81 (TD2, T=1), TD2=71 (TA3,TB3,TC3, T=1), TA3=FE (IFSC=254), TB3=45, TC3=01 (CRC)
        val t1Atr = HexUtils.hexToBytes("3B808171FE4501")
        val info = CcidProtocol.parseAtr(t1Atr)
        assertEquals(setOf(1), info.protocols)
        assertEquals(1, info.primaryProtocol)
        assertEquals(254, info.ifsc)
        assertEquals(0x45, info.bwiCwi)
        assertTrue(info.t1UseCrc)
    }

    @Test
    fun normalizeForT0Tpdu_stripsTrailingLeOnCase4AndPadsCase1() {
        // Case 1 (4B)
        assertEquals("00A4000000", HexUtils.bytesToHex(CcidProtocol.normalizeForT0Tpdu(HexUtils.hexToBytes("00A40000"))))
        // Case 2 (5B)
        assertEquals("00B0000009", HexUtils.bytesToHex(CcidProtocol.normalizeForT0Tpdu(HexUtils.hexToBytes("00B0000009"))))
        // Case 3 (5 + Lc)
        assertEquals("00A40004026F07", HexUtils.bytesToHex(CcidProtocol.normalizeForT0Tpdu(HexUtils.hexToBytes("00A40004026F07"))))
        // Case 4 (5 + Lc + Le) -> AUTHENTICATE
        val authApdu = UsimApduCodec.buildAuthenticateApdu(ByteArray(16) { 0x11 }, ByteArray(16) { 0x22 })
        assertEquals(40, authApdu.size)
        val wire = CcidProtocol.normalizeForT0Tpdu(authApdu)
        assertEquals(39, wire.size)
        assertArrayEquals(authApdu.copyOfRange(0, 39), wire)
    }

    @Test
    fun ccidSession_handlesTimeExtensionCase4And61GetResponseInT0Tpdu() {
        val sentPayloads = mutableListOf<ByteArray>()
        val responses = ArrayDeque<ByteArray>()

        val pipe = object : CcidProtocol.BulkPipe {
            override val maxPacketSizeIn: Int = 64
            override fun write(data: ByteArray, timeoutMs: Int): Int {
                val msgType = data[0].toInt() and 0xFF
                val seq = data[6].toInt() and 0xFF
                val payload = data.copyOfRange(10, data.size)
                sentPayloads.add(payload)
                when (msgType) {
                    CcidProtocol.PC_TO_RDR_ICC_POWER_ON -> {
                        val atr = HexUtils.hexToBytes("3B9F96801FC78031E073FE2115576573746B2E6D65C1")
                        responses.addLast(buildRdrFrame(CcidProtocol.RDR_TO_PC_DATA_BLOCK, seq, status = 0x00, data = atr))
                    }
                    CcidProtocol.PC_TO_RDR_XFR_BLOCK -> {
                        val ins = payload[1].toInt() and 0xFF
                        if (ins == 0x88) {
                            // First return Time Extension (bmCommandStatus = 2 -> 0x80), then 61 06
                            responses.addLast(buildRdrFrame(CcidProtocol.RDR_TO_PC_DATA_BLOCK, seq, status = 0x80, data = ByteArray(0)))
                            responses.addLast(buildRdrFrame(CcidProtocol.RDR_TO_PC_DATA_BLOCK, seq, status = 0x00, data = HexUtils.hexToBytes("6106")))
                        } else if (ins == 0xC0) {
                            // GET RESPONSE returning 6 bytes + 9000
                            responses.addLast(buildRdrFrame(CcidProtocol.RDR_TO_PC_DATA_BLOCK, seq, status = 0x00, data = HexUtils.hexToBytes("DB01AA01BB9000")))
                        }
                    }
                }
                return data.size
            }

            override fun read(buffer: ByteArray, timeoutMs: Int): Int {
                val next = responses.removeFirst()
                System.arraycopy(next, 0, buffer, 0, next.size)
                return next.size
            }
        }

        val tpduDesc = CcidProtocol.CcidDescriptor.FALLBACK
        val session = CcidApduSession(pipe, tpduDesc)
        val atr = session.powerOn()
        assertEquals(0, session.activeProtocol)
        assertFalse(atr.t1UseCrc)

        val authApdu = UsimApduCodec.buildAuthenticateApdu(ByteArray(16) { 0x01 }, ByteArray(16) { 0x02 })
        val resp = session.transmitApdu(authApdu)
        assertEquals("DB01AA01BB9000", HexUtils.bytesToHex(resp))
        // Verify trailing Le was stripped for T=0 TPDU, and GET RESPONSE followed
        assertEquals(39, sentPayloads[1].size)
        assertEquals("00C0000006", HexUtils.bytesToHex(sentPayloads[2]))
    }

    @Test
    fun ccidSession_handlesT1TpduWithWtxAndResponseChaining() {
        val responses = ArrayDeque<ByteArray>()
        var sentWtxReply = false

        val pipe = object : CcidProtocol.BulkPipe {
            override val maxPacketSizeIn: Int = 64
            override fun write(data: ByteArray, timeoutMs: Int): Int {
                val msgType = data[0].toInt() and 0xFF
                val seq = data[6].toInt() and 0xFF
                val payload = data.copyOfRange(10, data.size)
                when (msgType) {
                    CcidProtocol.PC_TO_RDR_ICC_POWER_ON -> {
                        val atr = HexUtils.hexToBytes("3B808171204500") // T=1, IFSC=32, LRC
                        responses.addLast(buildRdrFrame(CcidProtocol.RDR_TO_PC_DATA_BLOCK, seq, status = 0x00, data = atr))
                    }
                    CcidProtocol.PC_TO_RDR_XFR_BLOCK -> {
                        val pcb = payload[1].toInt() and 0xFF
                        when {
                            (pcb and 0x80) == 0 -> {
                                // Card asks for WTX=2 first
                                val wtxReq = t1LrcBlock(0xC3, byteArrayOf(0x02))
                                responses.addLast(buildRdrFrame(CcidProtocol.RDR_TO_PC_DATA_BLOCK, seq, status = 0x00, data = wtxReq))
                            }
                            pcb == 0xE3 -> {
                                sentWtxReply = true
                                // Card sends first chained I-block (M=1, N(S)=0)
                                val part1 = t1LrcBlock(0x20, HexUtils.hexToBytes("AABB"))
                                responses.addLast(buildRdrFrame(CcidProtocol.RDR_TO_PC_DATA_BLOCK, seq, status = 0x00, data = part1))
                            }
                            (pcb and 0xC0) == 0x80 -> {
                                // R-block ACK -> card sends final I-block (M=0, N(S)=1)
                                val part2 = t1LrcBlock(0x40, HexUtils.hexToBytes("CCDD9000"))
                                responses.addLast(buildRdrFrame(CcidProtocol.RDR_TO_PC_DATA_BLOCK, seq, status = 0x00, data = part2))
                            }
                        }
                    }
                }
                return data.size
            }

            override fun read(buffer: ByteArray, timeoutMs: Int): Int {
                val next = responses.removeFirst()
                System.arraycopy(next, 0, buffer, 0, next.size)
                return next.size
            }
        }

        val session = CcidApduSession(pipe, CcidProtocol.CcidDescriptor.FALLBACK)
        session.powerOn()
        assertEquals(1, session.activeProtocol)
        val resp = session.transmitApdu(HexUtils.hexToBytes("00B0000004"))
        assertTrue(sentWtxReply)
        assertEquals("AABBCCDD9000", HexUtils.bytesToHex(resp))
    }

    private fun t1LrcBlock(pcb: Int, inf: ByteArray): ByteArray {
        val raw = byteArrayOf(0x00, pcb.toByte(), inf.size.toByte()) + inf
        return raw + byteArrayOf(CcidProtocol.computeLrc(raw))
    }

    private fun buildRdrFrame(msgType: Int, seq: Int, status: Int, data: ByteArray): ByteArray {
        val out = ByteArray(10 + data.size)
        out[0] = msgType.toByte()
        out[1] = (data.size and 0xFF).toByte()
        out[2] = ((data.size ushr 8) and 0xFF).toByte()
        out[3] = ((data.size ushr 16) and 0xFF).toByte()
        out[4] = ((data.size ushr 24) and 0xFF).toByte()
        out[5] = 0x00
        out[6] = seq.toByte()
        out[7] = status.toByte()
        out[8] = 0x00
        out[9] = 0x00
        System.arraycopy(data, 0, out, 10, data.size)
        return out
    }
}
