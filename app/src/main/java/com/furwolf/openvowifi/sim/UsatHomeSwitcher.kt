package com.furwolf.openvowifi.sim

import com.furwolf.openvowifi.util.HexUtils

/**
 * 标准 3GPP TS 31.111 / ETSI TS 102 223 五步 USAT/STK 归属地切号引擎（适用于直连 Channel 0，如 USB CCID）。
 *
 * 流程：
 * 1. TERMINAL PROFILE (compat 20B) + 主动式指令排空
 * 2. ENVELOPE (Event Download: Location Status = No Service)
 * 3. STATUS 轮询 (80 F2 00 0C 00) 唤醒卡片 -> 响应 PROVIDE LOCAL INFORMATION (0x26, qual=0x00) 回传目标 PLMN
 * 4. 确认 REFRESH (0x01, qual=0x00..0x03)
 *
 * 安全边界：
 * - 不触碰 ISD-R、不发送 Menu Selection (0xD3) 或 Timer Expiration (0xD7)、不直接写 EF_IMSI
 * - 对未实现的主动式指令诚实回复 Result=0x30（超出终端能力）
 */
object UsatHomeSwitcher {

    interface BasicChannelTransport {
        fun transmit(apdu: ByteArray): ByteArray
    }

    data class SwitchOutcome(
        val targetPlmn: String,
        val refreshSeen: Boolean,
        val provideLocalInfoCount: Int,
        val pollingDisabled: Boolean,
        val unsupportedCommands: List<String>
    )

    // 20 字节兼容性 Terminal Profile（已在 DITO 204-04 -> 515-66 硬件验证）
    val COMPAT_TERMINAL_PROFILE: ByteArray =
        HexUtils.hexToBytes("FFFFFFFF7FFF00FFFF0000000000000003000000")

    // ENVELOPE (Event Download: Location Status = No Service)
    val ENVELOPE_NO_SERVICE_APDU: ByteArray =
        HexUtils.hexToBytes("80C200000CD60A990103820282819B0102")

    // STATUS 主动轮询（不返回 FCP 数据）
    val STATUS_POLL_APDU: ByteArray = byteArrayOf(
        0x80.toByte(), 0xF2.toByte(), 0x00, 0x0C, 0x00
    )

    private val SUPPORTED_REFRESH_QUALS = setOf(0x00, 0x01, 0x02, 0x03)

    private val CMD_NAMES = mapOf(
        0x01 to "REFRESH",
        0x02 to "MORE TIME",
        0x03 to "POLL INTERVAL",
        0x04 to "POLLING OFF",
        0x05 to "SET UP EVENT LIST",
        0x10 to "SET UP CALL",
        0x11 to "SEND SS",
        0x12 to "SEND USSD",
        0x13 to "SEND SHORT MESSAGE",
        0x21 to "DISPLAY TEXT",
        0x24 to "SELECT ITEM",
        0x25 to "SET UP MENU",
        0x26 to "PROVIDE LOCAL INFORMATION",
        0x27 to "TIMER MANAGEMENT",
        0x40 to "OPEN CHANNEL"
    )

    fun buildLocationInfoTlv(mcc: String, mnc: String): ByteArray {
        val bcd = UsimApduCodec.encodePlmnBcd(mcc, mnc)
        return byteArrayOf(
            0x93.toByte(), 0x07,
            bcd[0], bcd[1], bcd[2],
            0x00, 0x01, 0x00, 0x01
        )
    }

    fun executeSwitch(
        transport: BasicChannelTransport,
        plmnDigits: String,
        statusPolls: Int = 3,
        pollIntervalMs: Long = 1000L,
        settleMs: Long = 1500L,
        sleepFn: (Long) -> Unit = { ms -> if (ms > 0L) Thread.sleep(ms) },
        log: (String) -> Unit
    ): SwitchOutcome {
        val clean = plmnDigits.filter { it.isDigit() }
        require(clean.length in 5..6) { "PLMN 格式无效: '$plmnDigits'" }
        val mcc = clean.substring(0, 3)
        val mnc = clean.substring(3)
        val locTlv = buildLocationInfoTlv(mcc, mnc)

        var refreshSeen = false
        var provideLocalInfoCount = 0
        var pollingDisabled = false
        val unsupportedCommands = mutableListOf<String>()

        fun drain(initialResp: ByteArray) {
            var cur = initialResp
            for (step in 1..15) {
                if (cur.size < 2) break
                val sw1 = cur[cur.size - 2].toInt() and 0xFF
                val sw2 = cur[cur.size - 1].toInt() and 0xFF
                if (sw1 != 0x91) break
                if (sw2 < 1) {
                    log("⚠️ 卡片返回无效 FETCH 长度 9100")
                    break
                }

                val fetchResp = transport.transmit(
                    byteArrayOf(0x80.toByte(), 0x12, 0x00, 0x00, sw2.toByte())
                )
                val fSw = HexUtils.getStatusWord(fetchResp)
                if (!UsimApduCodec.isSuccessSw(fSw) || fetchResp.size <= 2) {
                    log("⚠️ FETCH #$step 失败: SW=$fSw")
                    break
                }

                val payload = fetchResp.copyOfRange(0, fetchResp.size - 2)
                val ctlvs = parseProactiveCtlvs(payload)
                if (ctlvs == null) {
                    log("⚠️ FETCH #$step 响应无法解析为 0xD0 主动式指令 (${payload.size}B)")
                    break
                }
                val details = findFirstCtlv(ctlvs, 0x01)
                if (details == null || details.size < 3) {
                    log("⚠️ FETCH #$step 缺少 Command Details (0x01)")
                    break
                }

                val cmdNum = details[0].toInt() and 0xFF
                val cmdType = details[1].toInt() and 0xFF
                val cmdQual = details[2].toInt() and 0xFF
                val cmdName = CMD_NAMES[cmdType] ?: String.format("0x%02X", cmdType)
                log("  [FETCH #$step] cmd=0x${String.format("%02X", cmdType)} ($cmdName) qual=0x${String.format("%02X", cmdQual)}")

                var resultCode = 0x30
                var extra = ByteArray(0)

                when (cmdType) {
                    0x01 -> { // REFRESH
                        if (cmdQual in SUPPORTED_REFRESH_QUALS) {
                            refreshSeen = true
                            resultCode = 0x00
                            log("    ✨ 收到 REFRESH (qual=0x${String.format("%02X", cmdQual)})，确认完成")
                        } else {
                            unsupportedCommands.add("0x01:qual=${String.format("0x%02X", cmdQual)}")
                        }
                    }
                    0x02 -> resultCode = 0x00 // MORE TIME
                    0x03 -> { // POLL INTERVAL
                        val dur = findFirstCtlv(ctlvs, 0x04)
                        if (dur != null && dur.isNotEmpty()) {
                            resultCode = 0x00
                            extra = byteArrayOf(0x84.toByte(), dur.size.toByte()) + dur
                        } else {
                            unsupportedCommands.add("0x03:missing_duration")
                        }
                    }
                    0x04 -> { // POLLING OFF
                        pollingDisabled = true
                        resultCode = 0x00
                    }
                    0x05 -> { // SET UP EVENT LIST
                        val ev = findFirstCtlv(ctlvs, 0x19)
                        if (ev == null || ev.isEmpty() || ev.any { (it.toInt() and 0xFF) == 0x03 }) {
                            resultCode = 0x00
                        } else {
                            unsupportedCommands.add("0x05:no_location_status")
                        }
                    }
                    0x25 -> { // SET UP MENU (compat 确认，不渲染菜单)
                        resultCode = 0x00
                    }
                    0x26 -> { // PROVIDE LOCAL INFORMATION
                        if (cmdQual == 0x00) {
                            provideLocalInfoCount++
                            resultCode = 0x00
                            extra = locTlv
                            log("    -> 回传归属地位置 TLV: ${HexUtils.bytesToHex(locTlv)}")
                        } else {
                            unsupportedCommands.add("0x26:qual=${String.format("0x%02X", cmdQual)}")
                        }
                    }
                    else -> {
                        unsupportedCommands.add("0x${String.format("%02X", cmdType)}($cmdName)")
                    }
                }

                val trBody = byteArrayOf(
                    0x81.toByte(), 0x03, cmdNum.toByte(), cmdType.toByte(), cmdQual.toByte(),
                    0x82.toByte(), 0x02, 0x82.toByte(), 0x81.toByte(),
                    0x83.toByte(), 0x01, resultCode.toByte()
                ) + extra
                val trApdu = byteArrayOf(
                    0x80.toByte(), 0x14, 0x00, 0x00, trBody.size.toByte()
                ) + trBody
                cur = transport.transmit(trApdu)
                val trSw = HexUtils.getStatusWord(cur)
                log("    <<< TERMINAL RESPONSE -> SW=$trSw")
                if (!UsimApduCodec.isSuccessSw(trSw)) break
            }
        }

        // Step 1: TERMINAL PROFILE
        log("\n>>> [Step 1] 发送 TERMINAL PROFILE (20B compat)...")
        val tpApdu = byteArrayOf(
            0x80.toByte(), 0x10, 0x00, 0x00, COMPAT_TERMINAL_PROFILE.size.toByte()
        ) + COMPAT_TERMINAL_PROFILE
        val tpResp = transport.transmit(tpApdu)
        log("<<< TERMINAL PROFILE -> SW=${HexUtils.getStatusWord(tpResp)}")
        drain(tpResp)

        // Step 2: ENVELOPE (Location Status = No Service)
        log("\n>>> [Step 2] 发送 ENVELOPE (Location Status = No Service)...")
        val envResp = transport.transmit(ENVELOPE_NO_SERVICE_APDU)
        log("<<< ENVELOPE (No Service) -> SW=${HexUtils.getStatusWord(envResp)}")
        drain(envResp)

        // Step 3: STATUS polling to trigger PROVIDE LOCAL INFORMATION -> REFRESH
        if (pollingDisabled) {
            log("ℹ️ 卡片已下发 POLLING OFF，跳过 STATUS 轮询")
        } else {
            log("\n>>> [Step 3] 执行 ${statusPolls}x STATUS 主动轮询 (80 F2 00 0C 00)...")
            for (idx in 1..statusPolls) {
                if (pollingDisabled) break
                sleepFn(pollIntervalMs)
                val stResp = transport.transmit(STATUS_POLL_APDU)
                val stSw = HexUtils.getStatusWord(stResp)
                log("<<< STATUS #$idx -> SW=$stSw")
                drain(stResp)
            }
        }

        sleepFn(settleMs)
        return SwitchOutcome(
            targetPlmn = clean,
            refreshSeen = refreshSeen,
            provideLocalInfoCount = provideLocalInfoCount,
            pollingDisabled = pollingDisabled,
            unsupportedCommands = unsupportedCommands
        )
    }

    internal fun parseProactiveCtlvs(buf: ByteArray): List<Pair<Int, ByteArray>>? {
        if (buf.size < 4 || (buf[0].toInt() and 0xFF) != 0xD0) return null
        var idx = 1
        var outerLen = buf[idx++].toInt() and 0xFF
        if (outerLen == 0x81) {
            if (idx >= buf.size) return null
            outerLen = buf[idx++].toInt() and 0xFF
        } else if (outerLen == 0x82) {
            if (idx + 1 >= buf.size) return null
            outerLen = ((buf[idx].toInt() and 0xFF) shl 8) or (buf[idx + 1].toInt() and 0xFF)
            idx += 2
        } else if (outerLen >= 0x80) {
            return null
        }
        val end = idx + outerLen
        if (end > buf.size) return null

        val items = mutableListOf<Pair<Int, ByteArray>>()
        while (idx < end) {
            var tag = buf[idx++].toInt() and 0xFF
            if (tag == 0x7F) {
                if (idx + 1 >= end) return null
                tag = (tag shl 16) or ((buf[idx].toInt() and 0xFF) shl 8) or (buf[idx + 1].toInt() and 0xFF)
                idx += 2
            }
            if (idx >= end) return null
            var len = buf[idx++].toInt() and 0xFF
            if (len == 0x81) {
                if (idx >= end) return null
                len = buf[idx++].toInt() and 0xFF
            } else if (len == 0x82) {
                if (idx + 1 >= end) return null
                len = ((buf[idx].toInt() and 0xFF) shl 8) or (buf[idx + 1].toInt() and 0xFF)
                idx += 2
            } else if (len >= 0x80) {
                return null
            }
            if (idx + len > end) return null
            items.add(tag to buf.copyOfRange(idx, idx + len))
            idx += len
        }
        return items
    }

    internal fun findFirstCtlv(tlvs: List<Pair<Int, ByteArray>>, baseTag: Int): ByteArray? {
        for ((tag, value) in tlvs) {
            if (tag <= 0xFF && (tag and 0x7F) == baseTag) {
                return value
            }
        }
        return null
    }
}
