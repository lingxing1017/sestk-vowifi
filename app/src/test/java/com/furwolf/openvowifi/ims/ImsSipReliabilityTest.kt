package com.furwolf.openvowifi.ims

import com.furwolf.openvowifi.ims.OutgoingSipInvite.Final
import com.furwolf.openvowifi.ims.OutgoingSipInvite.Provisional
import com.furwolf.openvowifi.ims.SipInviteAckWindow.Event
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ImsSipReliabilityTest {
    private val call = SipInviteKey("test-call", 41)

    @Test fun cachedInviteResponseRequiresCallIdAndCseq() {
        val replies = RecentSipInvites<ByteArray>()
        val ringing = "SIP/2.0 180 Ringing\r\nTo: <sip:test@example.invalid>;tag=local\r\n\r\n".toByteArray()
        val answered = "SIP/2.0 200 OK\r\nTo: <sip:test@example.invalid>;tag=local\r\n\r\n".toByteArray()
        replies.remember(call, ringing, 0)
        assertSame(ringing, replies[call, 500])
        assertNull(replies[call.copy(cseq = 42), 500])
        assertNull(replies[call.copy(callId = "other-call"), 500])
        replies.remember(call, answered, 1_000)
        assertSame(answered, replies[call, 1_001])
        assertSame(answered, replies[call, 1_000 + SIP_INVITE_WAIT_MS - 1])
        assertNull(replies[call, 1_000 + SIP_INVITE_WAIT_MS])
    }

    @Test fun incoming200RetryGrowsFromT1ToT2AndStopsAt64T1() {
        val window = SipInviteAckWindow(call, "remote", "local", 0)
        val delays = mutableListOf<Long>()
        var now = 0L
        assertEquals(Event.WAIT, window.onTimer(SIP_T1_MS - 1))
        while (window.nextWakeMs < SIP_INVITE_WAIT_MS) {
            delays += window.nextWakeMs - now
            now = window.nextWakeMs
            assertEquals(Event.RETRANSMIT, window.onTimer(now))
        }
        assertEquals(listOf(SIP_T1_MS, 2 * SIP_T1_MS, 4 * SIP_T1_MS), delays.take(3))
        assertTrue(delays.size > 3)
        assertTrue(delays.drop(3).all { it == SIP_T2_MS })
        assertEquals(SIP_INVITE_WAIT_MS, window.nextWakeMs)
        assertEquals(Event.EXPIRED, window.onTimer(SIP_INVITE_WAIT_MS))
    }

    @Test fun onlyMatchingAckStopsIncoming200Retry() {
        val window = SipInviteAckWindow(call, "remote", "local", 10_000)
        assertFalse(window.acknowledge(call.copy(callId = "other-call"), "remote", "local"))
        assertFalse(window.acknowledge(call.copy(cseq = 42), "remote", "local"))
        assertFalse(window.acknowledge(call, "another-remote", "local"))
        assertFalse(window.acknowledge(call, "remote", "another-local"))
        assertEquals(Event.RETRANSMIT, window.onTimer(10_000 + SIP_T1_MS))
        assertTrue(window.acknowledge(call, "remote", "local"))
        assertEquals(Event.ACKNOWLEDGED, window.onTimer(10_000 + SIP_INVITE_WAIT_MS))
    }

    @Test fun cancelWaitsForFirstProvisionalAndLateSuccessRequiresAckThenBye() {
        val invite = OutgoingSipInvite()
        assertFalse(invite.requestCancel())
        assertEquals(Provisional.SEND_CANCEL, invite.onProvisional()) // 包括 100 Trying
        assertEquals(Provisional.IGNORE, invite.onProvisional())
        assertEquals(Final.ACK_AND_BYE, invite.onFinal(200, "remote"))
        assertEquals(Final.ACK_AND_BYE, invite.onFinal(200, "remote"))
        assertEquals(Provisional.IGNORE, invite.onProvisional())
    }

    @Test fun canceledInviteStillAcknowledgesFinalResponseWithoutProvisional() {
        val success = OutgoingSipInvite()
        assertFalse(success.requestCancel())
        assertEquals(Final.ACK_AND_BYE, success.onFinal(200, "remote"))
        assertEquals(Provisional.IGNORE, success.onProvisional())

        val failure = OutgoingSipInvite()
        assertEquals(Provisional.CONTINUE, failure.onProvisional())
        assertTrue(failure.requestCancel())
        assertEquals(Final.ACK_FAILURE, failure.onFinal(487, "remote"))
    }

    @Test fun retransmittedAndForkedSuccessDoNotReenterActiveCall() {
        val invite = OutgoingSipInvite()
        assertEquals(Final.CONNECT, invite.onFinal(200, "selected"))
        assertEquals(Final.ACK_SUCCESS, invite.onFinal(200, "selected"))
        assertEquals(Final.ACK_AND_BYE, invite.onFinal(200, "fork"))
        assertEquals(Final.ACK_FAILURE, invite.onFinal(486, "fork-failure"))
    }

    @Test fun registrationRetriesWithinLeaseAndBackoffIsBounded() {
        val lease = ImsRegistrationLease(1_000, 600)
        var now = lease.firstRefreshAtMs
        assertEquals(301_000L, now)
        for (delay in listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L, 30_000L)) {
            val next = lease.nextRetryAtMs(now)
            assertEquals(delay, next - now)
            now = next
        }
        assertEquals(601_000L, lease.expiresAtMs)
        assertEquals(lease.expiresAtMs, lease.nextRetryAtMs(600_999))
        val renewed = ImsRegistrationLease(500_000, 2)
        assertEquals(501_000L, renewed.firstRefreshAtMs)
        assertEquals(502_000L, renewed.nextRetryAtMs(renewed.firstRefreshAtMs))
    }

    @Test fun signalingPortAndSipStartLineAllowBinarySmsWithoutTreatingMediaAsSip() {
        assertTrue(isKnownSipUdpPort(51_000, 31_001, 31_000, 31_001, 52_000, 51_000, 52_000))
        assertTrue(isKnownSipUdpPort(52_000, 32_000, 31_000, 31_001, 52_000, null, null))
        assertFalse(isKnownSipUdpPort(45_000, 44_000, 31_000, 31_001, 52_000, 51_000, 52_000))
        val start = "MESSAGE sip:test@example.invalid SIP/2.0"
        val sms = "$start\r\nContent-Type: application/vnd.3gpp.sms\r\n\r\n".toByteArray() + byteArrayOf(0, 0xff.toByte())
        assertEquals(SipStartLine(start.length, method = "MESSAGE"), parseSipStartLine(sms))
        assertEquals(403, parseSipStartLine("SIP/2.0 403 信用提示\r\n".toByteArray())?.statusCode)
        assertNotNull(parseSipStartLine("X-TEST * SIP/2.0\r\n".toByteArray()))
        assertNull(parseSipStartLine(byteArrayOf(0x80.toByte(), 0x7f, 0, 1, 13, 10)))
        assertNull(parseSipStartLine("SIP/2.0 700 Unused\r\n".toByteArray()))
        assertNull(parseSipStartLine("SIP/2.0 2000 Not a response\r\n".toByteArray()))
        assertNull(parseSipStartLine("MESSAGE sip:test@example.invalid SIP/2.1\r\n".toByteArray()))
    }

    @Test fun logKeepsCreditHintWithoutEchoingPeerText() {
        val peerText = "Credit Warning for sip:customer@example.invalid nonce=placeholder"
        val summary = sipStatusForLog(403, isSipCreditWarning(peerText))
        assertTrue(summary.contains("403"))
        assertTrue(summary.contains("核对账户"))
        assertFalse(summary.contains("customer"))
        assertFalse(summary.contains("placeholder"))
        assertEquals("SIP 486", sipStatusForLog(486, true))
        assertEquals("扩展方法", sipMethodForLog("X-TEST"))
    }

    @Test fun malformedMtRepliesWithRpErrorAndDoesNotCallSmsStore() {
        val events = mutableListOf<String>()
        val malformed = Sms3gppCodec.DecodedRpMessage.MalformedMtSms(23, "invalid MT user data")
        respondToMtRpData(malformed, { events += "stored" }) { label, reference, body ->
            events += label
            assertEquals(23, reference)
            assertArrayEquals(byteArrayOf(0x04, 23, 0x01, 96), body)
        }
        assertEquals(listOf("RP-ERROR"), events)
    }

    @Test fun acceptedMtStillCallsSmsStoreAndSendsRpAck() {
        val events = mutableListOf<String>()
        val sms = Sms3gppCodec.DecodedRpMessage.MtSms(42, "", "", "", "unit test", 0)
        respondToMtRpData(sms, { assertSame(sms, it); events += "stored" }) { label, reference, body ->
            events += label
            assertEquals(42, reference)
            assertArrayEquals(Sms3gppCodec.buildRpAck(42), body)
        }
        assertEquals(listOf("stored", "RP-ACK"), events)
    }
}
