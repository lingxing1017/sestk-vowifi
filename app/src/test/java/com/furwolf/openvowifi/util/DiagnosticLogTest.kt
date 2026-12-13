package com.furwolf.openvowifi.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticLogTest {
    @Test fun keepsOperationalDiagnosticsAndCertificateFingerprint() {
        val log = "ePDG 198.18.0.102:500；SW=9862；SIP/2.0 403 Forbidden"
        val digest = "当前App签名 SHA-1   : " + "1234567890".repeat(4)
        assertEquals(log, DiagnosticLog.forDisplay(log))
        assertEquals(digest, DiagnosticLog.forDisplay(digest))
    }

    @Test fun stripsNumberRawCardDataAndAuthenticationMaterial() {
        val log = "IMSI=001010123456789 SIP=sip:+447700900123@ims.example\n" +
            "  RAND = abcdabcdabcdabcd\nGetEID SW=9000 raw=ABCD1234ABCD1234"
        val display = DiagnosticLog.forDisplay(log)
        for (privateValue in listOf("001010123456789", "447700900123", "abcdabcdabcdabcd", "ABCD1234ABCD1234")) {
            assertFalse(display.contains(privateValue))
        }
        assertTrue(display.contains("SW=9000"))
    }
}
