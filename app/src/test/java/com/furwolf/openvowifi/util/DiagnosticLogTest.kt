package com.furwolf.openvowifi.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticLogTest {
    @Test fun keepsOperationalDiagnosticsSmscDomainsAndCertificateFingerprint() {
        val log = "ePDG 198.18.0.102:500；SW=9862；SIP/2.0 403 Forbidden；卡内 SMSC : +447785016005"
        val digest = "当前App签名 SHA-1   : " + "1234567890".repeat(4)
        assertEquals(log, DiagnosticLog.forDisplay(log))
        assertEquals(digest, DiagnosticLog.forDisplay(digest))
    }

    @Test fun preservesSipDomainAndAppliesStructuredPartialMaskingToIdentifiers() {
        val log = "IMSI=234150123456789 NAI=0234150123456789@wlan.mnc015.mcc234.3gppnetwork.org\n" +
            "SIP=sip:+447700900123@ims.mnc015.mcc234.pub.3gppnetwork.org tel:+447700900123\n" +
            "  RAND = abcdabcdabcdabcd\nGetEID SW=9000 raw=ABCD1234ABCD1234\n" +
            "  password: mySecretProxyPass\nsocks5://alice:hunter2@proxy.example:1080"
        val display = DiagnosticLog.forDisplay(log)

        // Tier 1: secrets and raw APDU / proxy creds / full identities are stripped
        for (privateValue in listOf("234150123456789", "447700900123", "abcdabcdabcdabcd", "ABCD1234ABCD1234", "mySecretProxyPass", "alice", "hunter2")) {
            assertFalse("Expected secret/full-id hidden: $privateValue in:\n$display", display.contains(privateValue))
        }
        // Tier 2 & 3: debug-critical domains, SW, structured IMSI/NAI prefix+suffix preserved
        assertTrue(display.contains("IMSI=234150******789"))
        assertTrue(display.contains("0234150******789@wlan.mnc015.mcc234.3gppnetwork.org"))
        assertTrue(display.contains("sip:[已隐藏]@ims.mnc015.mcc234.pub.3gppnetwork.org"))
        assertTrue(display.contains("tel:[号码已隐藏]"))
        assertTrue(display.contains("SW=9000"))
        assertTrue(display.contains("socks5://[已隐藏]@proxy.example:1080"))
    }

    @Test fun redactsProxyAuthorizationAndInlineSecrets() {
        val log = "Proxy-Authorization: Digest username=\"u\", response=\"deadbeef1234\"\n" +
            "Proxy-Authenticate: Digest realm=\"ims\", nonce=\"cafebabe\"\n" +
            "Card read ok ICCID=89860012345678901234, password=topSecret99; RAND=0011223344556677"
        val display = DiagnosticLog.forDisplay(log)

        for (secret in listOf("deadbeef1234", "cafebabe", "89860012345678901234", "topSecret99", "0011223344556677")) {
            assertFalse("Expected secret hidden: $secret in:\n$display", display.contains(secret))
        }
        assertTrue(display.contains("Proxy-Authorization: [已隐藏]"))
        assertTrue(display.contains("Proxy-Authenticate: [已隐藏]"))
        assertTrue(display.contains("ICCID=[已隐藏]"))
        assertTrue(display.contains("password=[已隐藏]"))
        assertTrue(display.contains("RAND=[已隐藏]"))
    }
}
