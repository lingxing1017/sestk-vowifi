package com.furwolf.openvowifi.sim

import android.content.Context

object UsimClientFactory {
    const val READER_MODE_OMAPI = "OMAPI"
    const val READER_MODE_USB_CCID = "USB_CCID"

    fun normalizeReaderMode(raw: String?): String =
        if (raw.equals(READER_MODE_USB_CCID, ignoreCase = true)) READER_MODE_USB_CCID else READER_MODE_OMAPI

    fun isUsbMode(readerMode: String?): Boolean =
        normalizeReaderMode(readerMode) == READER_MODE_USB_CCID

    fun create(context: Context, readerMode: String?): UsimClient {
        return if (isUsbMode(readerMode)) {
            UsbCcidUsimClient(context.applicationContext)
        } else {
            OmapiUsimClient(context.applicationContext)
        }
    }
}
