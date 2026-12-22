package com.furwolf.openvowifi.ims

import com.furwolf.openvowifi.sim.SimProfileInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class ImsPhoneLabelResolverTest {

    private fun ditoProfile(msisdn: String? = null) = SimProfileInfo(
        readerName = "USB: ESTKme-RED",
        imsi = "515660000000001",
        mcc = "515",
        mnc = "66",
        mncLength = 2,
        msisdn = msisdn
    )

    @Test
    fun prefersTelUriAndStripsParameters() {
        val uris = listOf(
            "<sip:515660000000001@ims.mnc066.mcc515.3gppnetwork.org>",
            "<tel:+639912345678;phone-context=ims.mnc066.mcc515.3gppnetwork.org>;q=1.0"
        )
        assertEquals("+639912345678", ImsPhoneLabelResolver.resolve(uris, ditoProfile()))
    }

    @Test
    fun extractsPlusPhoneFromSecondSipAssociatedUriSkippingImsiUri() {
        val uris = listOf(
            "<sip:515660000000001@ims.mnc066.mcc515.3gppnetwork.org>",
            "<sip:+639912345678@ims.mnc066.mcc515.3gppnetwork.org>"
        )
        assertEquals("+639912345678", ImsPhoneLabelResolver.resolve(uris, ditoProfile()))
    }

    @Test
    fun extractsUserPhoneSipUriWhenNotRawImsi() {
        val uris = listOf(
            "<sip:515660000000001@ims.mnc066.mcc515.3gppnetwork.org;user=phone>",
            "<sip:09912345678@ims.mnc066.mcc515.3gppnetwork.org;user=phone>"
        )
        assertEquals("09912345678", ImsPhoneLabelResolver.resolve(uris, ditoProfile()))
    }

    @Test
    fun fallsBackToEfMsisdnWhenOnlyImsiSipUriPresent() {
        val uris = listOf("<sip:515660000000001@ims.mnc066.mcc515.3gppnetwork.org>")
        assertEquals("+639912345678", ImsPhoneLabelResolver.resolve(uris, ditoProfile(msisdn = "+639912345678")))
    }

    @Test
    fun fallsBackToMccMncAndNeverExposesImsi() {
        val uris = listOf("<sip:515660000000001@ims.mnc066.mcc515.3gppnetwork.org>")
        assertEquals("515-66", ImsPhoneLabelResolver.resolve(uris, ditoProfile(msisdn = null)))
    }
}
