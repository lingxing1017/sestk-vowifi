package com.furwolf.openvowifi.sim

import java.io.Closeable

/**
 * 统一 USIM / ISIM 硬件鉴权与读卡抽象：
 * - [OmapiUsimClient]：通过 Android OMAPI 访问手机卡槽内 SIM / eSIM
 * - [UsbCcidUsimClient]：通过 Android USB Host (OTG) 直连标准 USB CCID 读卡器（如 ESTKme-RED）
 */
interface UsimClient : Closeable {
    val activeReaderName: String
    val matchedUsimAid: String
    val matchedIsimAid: String
    val lastConnectFailure: UsimConnectFailure
        get() = UsimConnectFailure.NONE

    fun connect(
        preferredReader: String? = null,
        usimAidOverride: String = "",
        isimAidOverride: String = "",
        log: (String) -> Unit
    ): Boolean

    fun readProfileInfo(log: (String) -> Unit): SimProfileInfo?

    fun authenticateAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit): AkaAuthResult

    fun authenticateImsAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit): AkaAuthResult

    fun testSendLocationEnvelope(plmnDigits: String, log: (String) -> Unit)
}
