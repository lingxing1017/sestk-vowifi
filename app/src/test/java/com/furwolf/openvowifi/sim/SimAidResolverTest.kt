package com.furwolf.openvowifi.sim

import com.furwolf.openvowifi.util.HexUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimAidResolverTest {

    @Test fun normalizesAndValidatesIso7816AidLengths() {
        assertEquals(
            "A0000000871002FF47F00189000001FF",
            SimAidResolver.parseValidAidHex("a0 00 00 00 87 10 02 ff 47 f0 01 89 00 00 01 ff")
        )
        assertEquals(
            "A000000087",
            SimAidResolver.parseValidAidHex("a0:00:00:00:87")
        )
        assertNull(SimAidResolver.parseValidAidHex(""))
        assertNull(SimAidResolver.parseValidAidHex("A0000000")) // 4 bytes < 5
        assertNull(SimAidResolver.parseValidAidHex("A0000000871002FF47F00189000001FF00")) // 17 bytes > 16
        assertNull(SimAidResolver.parseValidAidHex("A0000000871")) // odd hex length
        assertNull(SimAidResolver.parseValidAidHex("A000000087ZZZZ")) // non-hex

        assertTrue(SimAidResolver.isValidOptionalAidInput(""))
        assertTrue(SimAidResolver.isValidOptionalAidInput("  "))
        assertTrue(SimAidResolver.isValidOptionalAidInput("a0000000871002ff33ff018900000100"))
        assertFalse(SimAidResolver.isValidOptionalAidInput("not-hex"))
    }

    @Test fun derivesFullIsimAidFromFullUsimAid() {
        assertEquals(
            "A0000000871004FF47F00189000001FF",
            SimAidResolver.deriveIsimAidFromUsim("A0000000871002FF47F00189000001FF")
        )
        assertNull(SimAidResolver.deriveIsimAidFromUsim("A0000000871002"))
        assertNull(SimAidResolver.deriveIsimAidFromUsim("A0000005591010FFFFFFFF8900000100"))
    }

    @Test fun ordersAndDeduplicatesUsimCandidatesWithCustomFirst() {
        val singtel = "A0000000871002FF47F00189000001FF"
        val custom = "A0000000871002FF99FF018900000100"
        val candidates = SimAidResolver.buildUsimCandidates(
            customOverride = " $custom ",
            efDirAids = listOf(
                "EF_DIR#1" to singtel,
                "EF_DIR#2" to "A0000000871004FF47F00189000001FF"
            )
        )

        assertEquals(custom, candidates[0].hex)
        assertEquals("自定义 USIM AID", candidates[0].label)
        assertEquals(singtel, candidates[1].hex)
        assertEquals("EF_DIR#1", candidates[1].label)
        assertEquals(SimAidResolver.USIM_PREFIX_HEX, candidates[2].hex)
        assertEquals(1, candidates.count { it.hex == singtel })
        assertTrue(candidates.any { it.hex == "A0000000871002FF33FF018900000100" })
        assertFalse(candidates.any { it.hex.startsWith(SimAidResolver.ISIM_PREFIX_HEX) })
    }

    @Test fun prioritizesCachedAidAfterCustomOverrideAndBeforePrefix() {
        val cached = "A0000000871002FF85F00189000001FF"
        val custom = "A0000000871002FF99FF018900000100"

        val withoutCustom = SimAidResolver.buildUsimCandidates(cachedAid = cached)
        assertEquals(cached, withoutCustom[0].hex)
        assertEquals("上次命中 USIM 缓存", withoutCustom[0].label)
        assertEquals(SimAidResolver.USIM_PREFIX_HEX, withoutCustom[1].hex)
        assertEquals(1, withoutCustom.count { it.hex == cached })

        val withCustom = SimAidResolver.buildUsimCandidates(customOverride = custom, cachedAid = cached)
        assertEquals(custom, withCustom[0].hex)
        assertEquals(cached, withCustom[1].hex)
    }

    @Test fun includesDerivedFullIsimAidWhenMatchedUsimIsFullAid() {
        val matchedUsim = "A0000000871002FF33FF018900000100"
        val candidates = SimAidResolver.buildIsimCandidates(
            matchedUsimAid = matchedUsim
        )

        assertEquals(SimAidResolver.ISIM_PREFIX_HEX, candidates[0].hex)
        assertEquals("A0000000871004FF33FF018900000100", candidates[1].hex)
        assertEquals("由 USIM 推导 ISIM", candidates[1].label)
    }

    @Test fun extractsAidFromEfDirRecordWithOrWithoutStatusWord() {
        val rawRecord = HexUtils.hexToBytes(
            "611B4F10A0000000871002FF47F00189000001FF500753696E6774656CFFFFFFFF"
        )
        val withSw = rawRecord + byteArrayOf(0x90.toByte(), 0x00)

        assertEquals(
            "A0000000871002FF47F00189000001FF",
            HexUtils.bytesToHex(SimAidResolver.extractAidFromEfDirRecord(rawRecord, includesStatusWord = false))
        )
        assertEquals(
            "A0000000871002FF47F00189000001FF",
            HexUtils.bytesToHex(SimAidResolver.extractAidFromEfDirRecord(withSw, includesStatusWord = true))
        )
        assertNull(SimAidResolver.extractAidFromEfDirRecord(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())))
    }
}
