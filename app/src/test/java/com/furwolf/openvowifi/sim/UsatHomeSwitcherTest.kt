package com.furwolf.openvowifi.sim

import com.furwolf.openvowifi.util.HexUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsatHomeSwitcherTest {

    @Test
    fun buildLocationInfoTlv_encodesDito51566() {
        val tlv = UsatHomeSwitcher.buildLocationInfoTlv("515", "66")
        assertEquals("930715F56600010001", HexUtils.bytesToHex(tlv))
    }

    @Test
    fun buildLocationInfoTlv_encodesThreeDigitMnc() {
        val tlv = UsatHomeSwitcher.buildLocationInfoTlv("310", "260")
        assertEquals("930713006200010001", HexUtils.bytesToHex(tlv))
    }

    @Test
    fun executeSwitch_replaysDitoHardwareTraceAndSwitchesTo51566() {
        val frameSetupMenu = HexUtils.hexToBytes(
            "D032810301250082028182850F80005500530049004D53615E9475288F0A014361726420496E666F8F0AF14C504165204D656E75"
        )
        val frameSetupEventList = HexUtils.hexToBytes("D00E810301050082028182190303090A")
        val framePollInterval = HexUtils.hexToBytes("D00D81030103008202818204020110")
        val frameDisplayText = HexUtils.hexToBytes("D00E8103012100820281828D03044869")
        val frameProvideLocalInfo = HexUtils.hexToBytes("D009810301260082028182")
        val frameRefresh = HexUtils.hexToBytes("D009810301010382028182")

        val queue = ArrayDeque<ByteArray>()
        var noSvcSent = false
        var statusPolls = 0
        var switchedImsi = false
        var rejectedDisplayText = false
        var acknowledgedPollDuration = false

        fun nextSw(): ByteArray =
            if (queue.isNotEmpty()) byteArrayOf(0x91.toByte(), queue.first().size.toByte())
            else byteArrayOf(0x90.toByte(), 0x00)

        val fakeCard = object : UsatHomeSwitcher.BasicChannelTransport {
            override fun transmit(apdu: ByteArray): ByteArray {
                val cla = apdu[0].toInt() and 0xFF
                val ins = apdu[1].toInt() and 0xFF
                return when {
                    cla == 0x80 && ins == 0x10 -> { // TERMINAL PROFILE
                        queue.addLast(frameSetupMenu)
                        queue.addLast(frameSetupEventList)
                        queue.addLast(framePollInterval)
                        queue.addLast(frameDisplayText)
                        nextSw()
                    }
                    cla == 0x80 && ins == 0x12 -> { // FETCH
                        queue.removeFirst() + byteArrayOf(0x90.toByte(), 0x00)
                    }
                    cla == 0x80 && ins == 0x14 -> { // TERMINAL RESPONSE
                        val payload = apdu.copyOfRange(5, apdu.size)
                        val cmdType = payload[3].toInt() and 0xFF
                        val resCode = payload[11].toInt() and 0xFF
                        val payloadHex = HexUtils.bytesToHex(payload)
                        when (cmdType) {
                            0x21 -> if (resCode == 0x30) rejectedDisplayText = true
                            0x03 -> if (resCode == 0x00 && payloadHex.endsWith("84020110")) acknowledgedPollDuration = true
                            0x26 -> if (resCode == 0x00 && payloadHex.contains("930715F56600010001") && statusPolls == 1) {
                                queue.addLast(frameRefresh)
                            }
                            0x01 -> if (resCode == 0x00) switchedImsi = true
                        }
                        nextSw()
                    }
                    cla == 0x80 && ins == 0xC2 -> { // ENVELOPE No Service
                        assertArrayEquals(UsatHomeSwitcher.ENVELOPE_NO_SERVICE_APDU, apdu)
                        noSvcSent = true
                        byteArrayOf(0x90.toByte(), 0x00)
                    }
                    cla == 0x80 && ins == 0xF2 -> { // STATUS
                        statusPolls++
                        if (noSvcSent) queue.addLast(frameProvideLocalInfo)
                        nextSw()
                    }
                    else -> byteArrayOf(0x6D.toByte(), 0x00)
                }
            }
        }

        val outcome = UsatHomeSwitcher.executeSwitch(
            transport = fakeCard,
            plmnDigits = "515-66",
            statusPolls = 3,
            pollIntervalMs = 0L,
            settleMs = 0L,
            sleepFn = {},
            log = {}
        )

        assertTrue(outcome.refreshSeen)
        assertTrue(switchedImsi)
        assertTrue(rejectedDisplayText)
        assertTrue(acknowledgedPollDuration)
        assertFalse(outcome.pollingDisabled)
        assertEquals(3, outcome.provideLocalInfoCount)
        assertEquals("51566", outcome.targetPlmn)
        assertTrue(outcome.unsupportedCommands.any { it.contains("DISPLAY TEXT") })
    }

    @Test
    fun usimApduCodec_parsesImsiAndMncLength() {
        // IMSI: 515660000000001 -> len=08, first=5|0x09 -> 0x59, 15 -> 0x51, 66 -> 0x66, ...
        val rawImsi = HexUtils.hexToBytes("085951660000000010")
        assertEquals("515660000000001", UsimApduCodec.decodeImsi(rawImsi))
        assertEquals(2 to true, UsimApduCodec.resolveMncLength("515", HexUtils.hexToBytes("00000002")))
        assertEquals(3 to false, UsimApduCodec.resolveMncLength("310", null))
        assertEquals("515-66", UsimApduCodec.decodePlmnBcd(HexUtils.hexToBytes("15F566"), 0))
    }
}
