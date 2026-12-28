package com.furwolf.openvowifi.sim

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UsimApduCodecTest {

    @Test
    fun parseAuthenticateResponseDecodesValid0xDbAndAcceptsProactive91Sw() {
        val res = ByteArray(8) { (0x10 + it).toByte() }
        val ck = ByteArray(16) { (0x20 + it).toByte() }
        val ik = ByteArray(16) { (0x30 + it).toByte() }
        val apduResp = byteArrayOf(0xDB.toByte(), res.size.toByte()) + res +
            byteArrayOf(ck.size.toByte()) + ck +
            byteArrayOf(ik.size.toByte()) + ik +
            byteArrayOf(0x91.toByte(), 0x1A)

        val parsed = UsimApduCodec.parseAuthenticateResponse(apduResp, "USIM") {}
        assertTrue(parsed is AkaAuthResult.Success)
        val ok = parsed as AkaAuthResult.Success
        assertArrayEquals(res, ok.res)
        assertArrayEquals(ck, ok.ck)
        assertArrayEquals(ik, ok.ik)
    }

    @Test
    fun parseAuthenticateResponseRejectsTruncated0xDbWithoutZeroPadding() {
        // Claims RES=8, CK=16, IK=16, but stops halfway through IK
        val res = ByteArray(8) { 0x11 }
        val ck = ByteArray(16) { 0x22 }
        val partialIk = ByteArray(5) { 0x33 }
        val truncatedIk = byteArrayOf(0xDB.toByte(), 8) + res +
            byteArrayOf(16) + ck +
            byteArrayOf(16) + partialIk +
            byteArrayOf(0x90.toByte(), 0x00)

        val parsedIk = UsimApduCodec.parseAuthenticateResponse(truncatedIk, "USIM") {}
        assertTrue("Expected Error on truncated IK, got $parsedIk", parsedIk is AkaAuthResult.Error)

        // Claims RES=8 but only 3 bytes remain before SW
        val truncatedRes = byteArrayOf(0xDB.toByte(), 8, 1, 2, 3, 0x90.toByte(), 0x00)
        val parsedRes = UsimApduCodec.parseAuthenticateResponse(truncatedRes, "USIM") {}
        assertTrue("Expected Error on truncated RES, got $parsedRes", parsedRes is AkaAuthResult.Error)
    }

    @Test
    fun parseAuthenticateResponseDecodesValidAndRejectsTruncated0xDc() {
        val auts = ByteArray(14) { (0x40 + it).toByte() }
        val valid = byteArrayOf(0xDC.toByte(), 14) + auts + byteArrayOf(0x90.toByte(), 0x00)
        val sync = UsimApduCodec.parseAuthenticateResponse(valid, "USIM") {}
        assertTrue(sync is AkaAuthResult.SyncFailure)
        assertArrayEquals(auts, (sync as AkaAuthResult.SyncFailure).auts)

        val truncated = byteArrayOf(0xDC.toByte(), 14, 1, 2, 3, 0x90.toByte(), 0x00)
        val err = UsimApduCodec.parseAuthenticateResponse(truncated, "USIM") {}
        assertTrue("Expected Error on truncated AUTS, got $err", err is AkaAuthResult.Error)

        val missingLen = byteArrayOf(0xDC.toByte(), 0x90.toByte(), 0x00)
        assertTrue(UsimApduCodec.parseAuthenticateResponse(missingLen, "USIM") {} is AkaAuthResult.Error)
    }

    @Test
    fun maskImsiAndIccidHideShortValuesConsistently() {
        assertEquals("[已隐藏]", UsimApduCodec.maskImsiForLog("123456789"))
        assertEquals("234150******789", UsimApduCodec.maskImsiForLog("234150123456789"))
        assertEquals("[已隐藏]", UsimApduCodec.maskIccidForLog("8986001234"))
        assertEquals("898600**********89", UsimApduCodec.maskIccidForLog("8986001234567890189"))
    }
}
