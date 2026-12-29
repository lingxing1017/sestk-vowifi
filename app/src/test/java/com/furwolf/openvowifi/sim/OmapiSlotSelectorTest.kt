package com.furwolf.openvowifi.sim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OmapiSlotSelectorTest {

    @Test
    fun autoModeTriesAllPresentReadersInOrder() {
        val result = OmapiSlotSelector.selectCandidateReaders(
            presentReaders = listOf("SIM1", "SIM2"),
            preferredReader = ""
        )
        assertEquals(listOf("SIM1", "SIM2"), result.readersToTry)
        assertFalse(result.strictLocked)
        assertFalse(result.missingPreferred)
    }

    @Test
    fun strictModeSelectsOnlyPreferredReaderWithoutFallback() {
        val result = OmapiSlotSelector.selectCandidateReaders(
            presentReaders = listOf("SIM1", "SIM2"),
            preferredReader = " sim2 "
        )
        assertEquals(listOf("SIM2"), result.readersToTry)
        assertTrue(result.strictLocked)
        assertFalse(result.missingPreferred)
    }

    @Test
    fun strictModeReportsAbsentWhenPreferredSlotIsMissing() {
        val result = OmapiSlotSelector.selectCandidateReaders(
            presentReaders = listOf("SIM1"),
            preferredReader = "SIM2"
        )
        assertTrue(result.readersToTry.isEmpty())
        assertTrue(result.strictLocked)
        assertTrue(result.missingPreferred)
    }

    @Test
    fun formatsDisplayLabelsAndOnlineChannelNames() {
        assertEquals(1, OmapiSlotSelector.slotNumberForReader("SIM1"))
        assertEquals(2, OmapiSlotSelector.slotNumberForReader("uicc2"))
        assertNull(OmapiSlotSelector.slotNumberForReader("SIM"))

        assertEquals("卡槽 1", OmapiSlotSelector.slotDisplayLabel("SIM1"))
        assertEquals("卡槽 2", OmapiSlotSelector.slotDisplayLabel("UICC2"))
        assertEquals("卡槽", OmapiSlotSelector.slotDisplayLabel(""))
        assertEquals("SIM", OmapiSlotSelector.slotDisplayLabel("SIM"))

        assertEquals("卡槽 2（SIM2）", OmapiSlotSelector.formatSlotWithReader("sim2"))
        assertEquals("手机卡槽", OmapiSlotSelector.formatSlotWithReader(""))

        assertEquals("USB", OmapiSlotSelector.formatOnlineChannelLabel(isUsbMode = true, activeOrPreferredReader = "SIM2"))
        assertEquals("卡槽 2", OmapiSlotSelector.formatOnlineChannelLabel(isUsbMode = false, activeOrPreferredReader = "SIM2"))
        assertEquals("卡槽", OmapiSlotSelector.formatOnlineChannelLabel(isUsbMode = false, activeOrPreferredReader = ""))
    }

    @Test
    fun mapsShizukuSlotIndexToReaderName() {
        assertEquals("SIM1", OmapiSlotSelector.readerNameForSlotIndex(0))
        assertEquals("SIM2", OmapiSlotSelector.readerNameForSlotIndex(1))
        assertEquals("UICC2", OmapiSlotSelector.readerNameForSlotIndex(1, listOf("UICC1", "UICC2")))
    }

    @Test
    fun formatsNonSensitiveSlotHints() {
        assertEquals("Three UK · 234-20", OmapiSlotSelector.formatSlotHint("Three UK", "234", "20"))
        assertEquals("234-15", OmapiSlotSelector.formatSlotHint("", "234", "15"))
        assertEquals("VOXI · 234-15", OmapiSlotSelector.formatSlotHintFromNumeric("VOXI", "23415"))
        assertEquals("515-66", OmapiSlotSelector.formatSlotHintFromNumeric("", "51566"))
        assertEquals("", OmapiSlotSelector.formatSlotHintFromNumeric("", "bad"))
    }
}
