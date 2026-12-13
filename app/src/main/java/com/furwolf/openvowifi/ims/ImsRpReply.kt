package com.furwolf.openvowifi.ims

/** Decide the RP-layer reply, separately from the SIP 200 used to accept the MESSAGE request. */
internal fun respondToMtRpData(
    decoded: Sms3gppCodec.DecodedRpMessage,
    onSms: (Sms3gppCodec.DecodedRpMessage.MtSms) -> Unit,
    sendReply: (label: String, rpMsgRef: Int, body: ByteArray) -> Unit
) {
    when (decoded) {
        is Sms3gppCodec.DecodedRpMessage.MtSms -> {
            onSms(decoded)
            sendReply("RP-ACK", decoded.rpMsgRef, Sms3gppCodec.buildRpAck(decoded.rpMsgRef))
        }
        is Sms3gppCodec.DecodedRpMessage.MalformedMtSms -> {
            sendReply("RP-ERROR", decoded.rpMsgRef, Sms3gppCodec.buildRpError(decoded.rpMsgRef))
        }
        else -> error("Not a mobile-terminated RP-DATA")
    }
}
