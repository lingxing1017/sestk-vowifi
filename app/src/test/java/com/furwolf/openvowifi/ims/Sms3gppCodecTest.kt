package com.furwolf.openvowifi.ims

import com.furwolf.openvowifi.ims.Sms3gppCodec.DecodedRpMessage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class Sms3gppCodecTest {
    // Pure-JVM fixtures; no modem, Secure Element, or network access.
    private fun deliver(dcs: Int, body: ByteArray, udl: Int = body.size, udh: Boolean = false): ByteArray {
        val tpdu = byteArrayOf(
            if (udh) 0x40 else 0, 2, 0x81.toByte(), 0x21, 0,
            dcs.toByte(), 0x62, 0x10, 0x10, 0, 0, 0, 0, udl.toByte()
        ) + body
        return byteArrayOf(1, 7, 2, 0x81.toByte(), 0xF1.toByte(), 0, tpdu.size.toByte()) + tpdu
    }

    @Test fun validGsmAndUtf16MessagesKeepTheirText() {
        val gsm = Sms3gppCodec.decodeRpMessage(deliver(0, byteArrayOf(0x41), 1)) as DecodedRpMessage.MtSms
        assertEquals("A", gsm.text)
        val chars = "测试🙂"
        val unicode = Sms3gppCodec.decodeRpMessage(deliver(8, chars.toByteArray(Charsets.UTF_16BE))) as DecodedRpMessage.MtSms
        assertEquals(7, unicode.rpMsgRef)
        assertEquals(chars, unicode.text)
    }

    @Test fun concatenationHeaderIsReadSeparatelyFromUtf16Text() {
        val header = byteArrayOf(6, 8, 4, 0x01, 0x23, 2, 1)
        val message = Sms3gppCodec.decodeRpMessage(deliver(8, header + "好".toByteArray(Charsets.UTF_16BE), udh = true)) as DecodedRpMessage.MtSms
        assertEquals(Sms3gppCodec.ConcatInfo(0x123, 2, 1), message.concat)
        assertEquals("好", message.text)
    }

    @Test fun incompletePayloadsAreNotDecodedAsMessages() {
        val tpdus = listOf(
            deliver(8, byteArrayOf(0, 0x41)).dropLast(1).toByteArray(),
            deliver(8, byteArrayOf(0, 0x41), udl = 4),
            deliver(0, byteArrayOf(0x41), udl = 10),
            deliver(8, byteArrayOf(6, 0, 3, 1), udh = true)
        )
        for (input in tpdus) {
            val decoded = Sms3gppCodec.decodeRpMessage(input)
            assertTrue(decoded is DecodedRpMessage.MalformedMtSms)
            assertEquals(7, (decoded as DecodedRpMessage.MalformedMtSms).rpMsgRef)
        }
    }

    @Test fun oddLengthAndUnpairedUtf16AreRejected() {
        val odd = deliver(8, byteArrayOf(0x41))
        val unpaired = deliver(8, byteArrayOf(0xD8.toByte(), 0))
        assertTrue(Sms3gppCodec.decodeRpMessage(odd) is DecodedRpMessage.MalformedMtSms)
        assertTrue(Sms3gppCodec.decodeRpMessage(unpaired) is DecodedRpMessage.MalformedMtSms)
    }

    @Test fun rpErrorUsesTheMobileOriginatedTypeAndCauseLength() {
        assertArrayEquals(byteArrayOf(4, 7, 1, 96), Sms3gppCodec.buildRpError(7))
    }

    @Test fun outgoingSurrogatePairIsKeptInOneSegment() {
        val text = "界".repeat(66) + "🙂" + "续".repeat(5)
        val parts = Sms3gppCodec.encodeMoSmsParts({ 1 }, { 1 }, 3, "12", "1234", text)
        assertEquals(2, parts.size)
        val chunks = parts.map { (_, bytes) ->
            val tpduAt = 5 + (bytes[3].toInt() and 0xFF)
            val udAt = tpduAt + 10 // TP-SUBMIT with a four-digit address and relative validity period
            val headerSize = 1 + (bytes[udAt].toInt() and 0xFF)
            val start = udAt + headerSize
            Charsets.UTF_16BE.newDecoder().decode(ByteBuffer.wrap(bytes, start, bytes.size - start)).toString()
        }
        assertEquals(66, chunks.first().length)
        assertTrue(chunks.last().startsWith("🙂"))
        assertEquals(text, chunks.joinToString(""))
    }
}
