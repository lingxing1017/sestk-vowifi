package com.furwolf.openvowifi.sim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelephonyAidParserTest {

    @Test fun parsesRealVivoTelephonyDebugServiceDump() {
        val dump = """
            mUiccSlots: size=2
              mUiccSlots[0]:
                mPhoneId=0
                UiccCardApplication:
                  mAppType=APPTYPE_USIM
                  mAid=a0000000871002ff33ff018900000100
                  mIccRecords=SimRecords: iccid=899950426[****] mImsi=282040[****] spn=Cellfie mVmConfigcom.android.internal.telephony.uicc.VoiceMailConstants@123 getOperatorNumeric=28204 mPsiSmsc=null
              mUiccSlots[1]:
                mPhoneId=1
        """.trimIndent()

        val slots = TelephonyAidParser.parse(dump)
        assertEquals(1, slots.size)
        val slot0 = slots[0]
        assertEquals(0, slot0.slotIndex)
        assertEquals("A0000000871002FF33FF018900000100", slot0.usimAid)
        assertEquals("", slot0.isimAid)
        assertEquals("Cellfie", slot0.spn)
        assertEquals("28204", slot0.operatorNumeric)
        assertEquals("卡槽 1 · Cellfie (28204)", slot0.displayLabel)
    }

    @Test fun parsesDualSimWithUsimAndIsim() {
        val dump = """
            mUiccSlots: size=2
              mUiccSlots[0]:
                UiccCardApplication:
                  mAppType=APPTYPE_USIM
                  mAid=A0000000871002FF44FF018900000100
                  mIccRecords=SimRecords: spn=Vodafone UK getOperatorNumeric=23415
                UiccCardApplication:
                  mAppType=APPTYPE_ISIM
                  mAid=A0000000871004FF44FF018900000100
              mUiccSlots[1]:
                UiccCardApplication:
                  mAppType=APPTYPE_USIM
                  mAid=a0000000871002ff47f00189000001ff
                  mIccRecords=SimRecords: spn=Singtel getOperatorNumeric=52501
        """.trimIndent()

        val slots = TelephonyAidParser.parse(dump)
        assertEquals(2, slots.size)

        assertEquals(0, slots[0].slotIndex)
        assertEquals("A0000000871002FF44FF018900000100", slots[0].usimAid)
        assertEquals("A0000000871004FF44FF018900000100", slots[0].isimAid)
        assertEquals("卡槽 1 · Vodafone UK (23415)", slots[0].displayLabel)

        assertEquals(1, slots[1].slotIndex)
        assertEquals("A0000000871002FF47F00189000001FF", slots[1].usimAid)
        assertEquals("", slots[1].isimAid)
        assertEquals("卡槽 2 · Singtel (52501)", slots[1].displayLabel)
    }

    @Test fun ignoresInvalidAndEmptyEntries() {
        val dump = """
            mUiccSlots[0]:
              UiccCardApplication:
                mAppType=APPTYPE_UNKNOWN
                mAid=1234
        """.trimIndent()
        assertTrue(TelephonyAidParser.parse(dump).isEmpty())
        assertTrue(TelephonyAidParser.parse("").isEmpty())
    }
}
