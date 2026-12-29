package com.furwolf.openvowifi.sim

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import com.furwolf.openvowifi.util.HexUtils
import java.io.IOException

data class UsbCcidReaderInfo(
    val device: UsbDevice,
    val interfaceIndex: Int,
    val displayName: String,
    val vendorId: Int,
    val productId: Int,
    val hasPermission: Boolean
) {
    val vidPidLabel: String
        get() = String.format("%04X:%04X", vendorId, productId)
}

/**
 * 通用 USB Smart Card (CCID, Interface Class 0x0B) 读卡器探测与权限辅助。
 * 不绑定单一 VID/PID 或序列号：任意 ESTKme-RED 及标准 USB CCID 读卡器均可即插即用。
 */
object UsbCcidDeviceDetector {

    const val ACTION_USB_PERMISSION = "me.sestk.vowifi.action.USB_CCID_PERMISSION"

    fun findReaders(context: Context): List<UsbCcidReaderInfo> {
        val usbManager = context.applicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return emptyList()
        val found = mutableListOf<UsbCcidReaderInfo>()
        for (device in usbManager.deviceList.values) {
            val ifaceIndex = findCcidInterfaceIndex(device)
            if (ifaceIndex >= 0) {
                val product = device.productName?.trim().orEmpty()
                val vendor = device.manufacturerName?.trim().orEmpty()
                val label = when {
                    product.isNotEmpty() -> product
                    vendor.isNotEmpty() -> "$vendor CCID Reader"
                    else -> String.format("USB CCID (%04X:%04X)", device.vendorId, device.productId)
                }
                found.add(
                    UsbCcidReaderInfo(
                        device = device,
                        interfaceIndex = ifaceIndex,
                        displayName = label,
                        vendorId = device.vendorId,
                        productId = device.productId,
                        hasPermission = usbManager.hasPermission(device)
                    )
                )
            }
        }
        return found.sortedBy { it.displayName }
    }

    fun requestPermission(context: Context, device: UsbDevice): Boolean {
        val usbManager = context.applicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
            ?: return false
        if (usbManager.hasPermission(device)) return true
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val mutableFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val flags = mutableFlag or PendingIntent.FLAG_UPDATE_CURRENT
        val pendingIntent = PendingIntent.getBroadcast(context, 0, intent, flags)
        usbManager.requestPermission(device, pendingIntent)
        return false
    }

    internal fun findCcidInterfaceIndex(device: UsbDevice): Int {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_CSCID ||
                iface.interfaceClass == CcidProtocol.USB_CLASS_SMART_CARD
            ) {
                if (findBulkEndpoints(iface) != null) {
                    return i
                }
            }
        }
        return -1
    }

    internal fun findBulkEndpoints(iface: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
        var bulkOut: UsbEndpoint? = null
        var bulkIn: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_OUT && bulkOut == null) {
                    bulkOut = ep
                } else if (ep.direction == UsbConstants.USB_DIR_IN && bulkIn == null) {
                    bulkIn = ep
                }
            }
        }
        return if (bulkOut != null && bulkIn != null) bulkOut to bulkIn else null
    }
}

/**
 * 基于 Android USB Host (OTG) + 标准 USB CCID 协议的直连 USIM / ISIM 客户端。
 *
 * 优势：
 * - 不经过 Android OMAPI，免 ARA-M 签名、免 Shizuku、免 Root，普通物理 SIM 卡也可用
 * - 直连 SIM 卡 Basic Channel 0：可读取 EF_DIR 自动发现真实全长 USIM/ISIM AID
 * - 完整支持 5 步 USAT/STK 归属地切号（TERMINAL PROFILE + No Service + STATUS + PROVIDE LOCAL INFO + REFRESH）
 * - 手机卡槽可继续正常使用国内双卡，无需飞行模式
 */
class UsbCcidUsimClient(private val context: Context) : UsimClient {

    private var connection: UsbDeviceConnection? = null
    private var claimedInterface: UsbInterface? = null
    private var ccidSession: CcidApduSession? = null

    private var usimAidBytes: ByteArray? = null
    private var isimAidBytes: ByteArray? = null
    private var selectedApp: SelectedApp = SelectedApp.NONE

    override var activeReaderName: String = ""
        private set
    override var matchedUsimAid: String = ""
        private set
    override var matchedIsimAid: String = ""
        private set

    private enum class SelectedApp { NONE, USIM, ISIM }

    private class AndroidUsbBulkPipe(
        private val conn: UsbDeviceConnection,
        private val epOut: UsbEndpoint,
        private val epIn: UsbEndpoint
    ) : CcidProtocol.BulkPipe {
        override val maxPacketSizeIn: Int = epIn.maxPacketSize.coerceAtLeast(64)

        override fun write(data: ByteArray, timeoutMs: Int): Int {
            var total = 0
            while (total < data.size) {
                val slice = if (total == 0) data else data.copyOfRange(total, data.size)
                val n = conn.bulkTransfer(epOut, slice, slice.size, timeoutMs)
                if (n <= 0) return -1
                total += n
            }
            return total
        }

        override fun read(buffer: ByteArray, timeoutMs: Int): Int {
            val alignedLen = (buffer.size / maxPacketSizeIn) * maxPacketSizeIn
            val len = if (alignedLen >= maxPacketSizeIn) alignedLen else buffer.size
            return conn.bulkTransfer(epIn, buffer, len, timeoutMs)
        }
    }

    @Synchronized
    override fun connect(
        preferredReader: String?,
        usimAidOverride: String,
        isimAidOverride: String,
        log: (String) -> Unit
    ): Boolean {
        close()
        val usbManager = context.applicationContext.getSystemService(Context.USB_SERVICE) as? UsbManager
        if (usbManager == null) {
            log("❌ 当前系统不支持 USB Host (OTG)")
            return false
        }

        val readers = UsbCcidDeviceDetector.findReaders(context)
        if (readers.isEmpty()) {
            log("❌ 未检测到 USB CCID 读卡器（请先在手机设置中打开 OTG 开关并插好 ESTKme-RED 或标准 CCID 读卡器）")
            return false
        }

        val reader = readers.first()
        if (!reader.hasPermission) {
            log("❌ 未获得 USB 读卡器访问权限（${reader.displayName} [${reader.vidPidLabel}]），请在弹窗中点击允许")
            return false
        }

        val iface = reader.device.getInterface(reader.interfaceIndex)
        val endpoints = UsbCcidDeviceDetector.findBulkEndpoints(iface)
        if (endpoints == null) {
            log("❌ USB 读卡器接口缺少 Bulk IN/OUT 端点")
            return false
        }

        val conn = usbManager.openDevice(reader.device)
        if (conn == null) {
            log("❌ 无法打开 USB 读卡器连接（${reader.displayName}），请拔插读卡器后重试")
            return false
        }
        if (!conn.claimInterface(iface, true)) {
            conn.close()
            log("❌ 无法独占 USB CCID 接口（可能正被 EasyEUICC 等其他应用占用）")
            return false
        }

        connection = conn
        claimedInterface = iface

        try {
            val desc = CcidProtocol.parseCcidDescriptor(conn.rawDescriptors, iface.id)
            val pipe = AndroidUsbBulkPipe(conn, endpoints.first, endpoints.second)
            val session = CcidApduSession(pipe, desc)
            ccidSession = session

            log(
                "🔌 USB CCID 已连接: ${reader.displayName} (${reader.vidPidLabel}, " +
                    "level=${desc.exchangeLevel}, maxMsg=${desc.maxMessageLength}B)"
            )

            // 检查卡槽状态
            runCatching { session.getSlotStatus() }.onSuccess { st ->
                if (st.iccStatus == 2) {
                    throw IOException("读卡器卡槽为空（未检测到 SIM 卡，请确认卡片芯片朝向与接触良好）")
                }
            }

            // 卡片上电获取 ATR
            val atr = session.powerOn()
            log("✅ 卡片上电成功: 协议=T=${session.activeProtocol}, ATR=${HexUtils.bytesToHex(atr.raw)}")

            // 在 Channel 0 读取 EF_DIR (2F00) 自动发现真实全长 USIM / ISIM AID
            val efDirAids = discoverAidsFromEfDir(session)
            if (efDirAids.isNotEmpty()) {
                log("ℹ️ 从 EF_DIR 发现 ${efDirAids.size} 个应用 AID")
            }

            // 按优先级选择 USIM：自定义 AID -> EF_DIR 真实全长 AID -> 7B 前缀 -> 内置常见全长 AID
            val usimCandidates = buildUsbCandidates(
                customOverride = usimAidOverride,
                efDirAids = efDirAids,
                prefix = SimAidResolver.USIM_PREFIX_HEX,
                fallbackCatalog = SimAidResolver.buildUsimCandidates(
                    customOverride = usimAidOverride,
                    efDirAids = efDirAids
                )
            )
            var matchedUsim: AidCandidate? = null
            for (cand in usimCandidates) {
                if (selectAid(session, cand.toBytes())) {
                    matchedUsim = cand
                    break
                }
            }
            if (matchedUsim == null) {
                log("❌ USB 读卡器无法选择 USIM 应用（已尝试 ${usimCandidates.size} 个 AID）")
                close()
                return false
            }

            activeReaderName = "USB: ${reader.displayName}"
            matchedUsimAid = matchedUsim.hex
            usimAidBytes = matchedUsim.toBytes()
            selectedApp = SelectedApp.USIM
            log("✅ USB CCID 已选择 USIM (${matchedUsim.label}: ${matchedUsim.hex})")

            // 探测是否存在独立 ISIM
            val isimCandidates = buildUsbCandidates(
                customOverride = isimAidOverride,
                efDirAids = efDirAids,
                prefix = SimAidResolver.ISIM_PREFIX_HEX,
                fallbackCatalog = SimAidResolver.buildIsimCandidates(
                    customOverride = isimAidOverride,
                    efDirAids = efDirAids,
                    matchedUsimAid = matchedUsimAid
                )
            )
            for (isimCand in isimCandidates) {
                if (selectAid(session, isimCand.toBytes())) {
                    matchedIsimAid = isimCand.hex
                    isimAidBytes = isimCand.toBytes()
                    selectedApp = SelectedApp.ISIM
                    log("✅ 检测到独立 ISIM 应用 (${isimCand.label}: ${isimCand.hex})")
                    break
                }
            }
            if (isimAidBytes == null) {
                log("ℹ️ 当前卡无独立 ISIM，IMS 将自动复用 USIM 鉴权与派生身份")
            } else {
                // 切回 USIM 作为默认选中状态
                ensureAppSelected(SelectedApp.USIM)
            }
            return true
        } catch (e: Throwable) {
            log("❌ USB CCID 初始化失败 (${e.javaClass.simpleName}): ${e.message}")
            close()
            return false
        }
    }

    @Synchronized
    override fun readProfileInfo(log: (String) -> Unit): SimProfileInfo? {
        val session = ccidSession ?: run {
            log("❌ USB CCID 会话未连接")
            return null
        }
        if (!ensureAppSelected(SelectedApp.USIM)) {
            log("❌ 无法切回 USIM 应用")
            return null
        }

        val imsiRaw = selectAndReadBinary(session, byteArrayOf(0x6F, 0x07), 9, log) ?: run {
            log("❌ 读取 EF_IMSI (6F07) 失败")
            return null
        }
        val imsi = UsimApduCodec.decodeImsi(imsiRaw)
        if (imsi.length < 6) {
            log("❌ EF_IMSI 解码异常（标识数据省略）")
            return null
        }

        val adRaw = selectAndReadBinary(session, byteArrayOf(0x6F, 0xAD.toByte()), 4, log)
        val mcc = imsi.substring(0, 3)
        val (mncLen, fromEfAd) = UsimApduCodec.resolveMncLength(mcc, adRaw)
        if (!fromEfAd) {
            log("ℹ️ EF_AD 未提供 MNC 长度，按 MCC($mcc) 推断 MNC 长度=$mncLen")
        } else {
            log("✅ 从 EF_AD (6FAD) 读取到 MNC 长度=$mncLen")
        }
        val mnc = imsi.substring(3, 3 + mncLen)

        val smsc = readSmscFromEfSmsp(session)
        if (!smsc.isNullOrBlank()) {
            log("✅ 从 EF_SMSP (6F42) 读取到 SMSC: $smsc")
        }

        val msisdn = readMsisdnFromEfMsisdn(session)
        if (!msisdn.isNullOrBlank()) {
            log("✅ 从 EF_MSISDN (6F40) 读取到本机号码（号码省略）")
        } else {
            log("ℹ️ EF_MSISDN (6F40) 未预置本机号码")
        }

        var isimImpi: String? = null
        var isimDomain: String? = null
        var isimImpu: String? = null
        if (isimAidBytes != null && ensureAppSelected(SelectedApp.ISIM)) {
            isimImpi = readIsimTlvString(session, byteArrayOf(0x6F, 0x02), isRecordFile = false)
            isimDomain = readIsimTlvString(session, byteArrayOf(0x6F, 0x03), isRecordFile = false)
            isimImpu = readIsimTlvString(session, byteArrayOf(0x6F, 0x04), isRecordFile = true)
            if (!isimDomain.isNullOrBlank()) {
                log("✅ 从 ISIM 读取到 DOMAIN=$isimDomain")
            }
            ensureAppSelected(SelectedApp.USIM)
        }

        return SimProfileInfo(
            readerName = activeReaderName,
            imsi = imsi,
            mcc = mcc,
            mnc = mnc,
            mncLength = mncLen,
            hasIsim = isimAidBytes != null,
            isimImpi = isimImpi,
            isimDomain = isimDomain,
            isimImpu = isimImpu,
            smscNumber = smsc,
            msisdn = msisdn,
            usimAid = matchedUsimAid,
            isimAid = matchedIsimAid
        )
    }

    @Synchronized
    override fun authenticateAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit): AkaAuthResult {
        return executeAuthenticate(SelectedApp.USIM, "USIM(USB)", rand, autn, log)
    }

    @Synchronized
    override fun authenticateImsAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit): AkaAuthResult {
        if (isimAidBytes != null) {
            val res = executeAuthenticate(SelectedApp.ISIM, "ISIM(USB)", rand, autn, log)
            if (res !is AkaAuthResult.Error) return res
            log("⚠️ USB ISIM 鉴权返回错误 (${res.sw})，自动回退尝试 USIM 鉴权...")
        }
        return executeAuthenticate(SelectedApp.USIM, "USIM(USB)", rand, autn, log)
    }

    @Synchronized
    override fun testSendLocationEnvelope(plmnDigits: String, log: (String) -> Unit) {
        val session = ccidSession ?: run {
            log("❌ USB CCID 会话未连接")
            return
        }
        val clean = plmnDigits.filter { it.isDigit() }
        if (clean.length !in 5..6) {
            log("❌ PLMN 格式无效: '$plmnDigits'（请输入 5 或 6 位数字，例如 51566）")
            return
        }
        val mcc = clean.substring(0, 3)
        val mnc = clean.substring(3)
        val plmnBcd = UsimApduCodec.encodePlmnBcd(mcc, mnc)

        log("========================================")
        log("📡 USB CCID Channel 0 · 5 步 USAT 归属地切号")
        log("目标 PLMN : $mcc-$mnc (BCD=${HexUtils.bytesToHex(plmnBcd)})")
        log("========================================")

        try {
            // 读取切换前 ICCID 与 EF_IMSI
            val iccid = readIccidUnderMf(session)
            if (!iccid.isNullOrBlank()) {
                log("EF_ICCID  : ${UsimApduCodec.maskIccidForLog(iccid)}")
            }
            ensureAppSelected(SelectedApp.USIM)
            val beforeImsi = selectAndReadBinary(session, byteArrayOf(0x6F, 0x07), 9, log)?.let {
                UsimApduCodec.decodeImsi(it)
            }
            val beforeAd = selectAndReadBinary(session, byteArrayOf(0x6F, 0xAD.toByte()), 4) {}
            val beforeMncLen = beforeAd?.takeIf { it.size >= 4 }?.let { it[3].toInt() and 0x0F }
            log("切换前 EF_IMSI : ${beforeImsi?.let { UsimApduCodec.maskImsiForLog(it) } ?: "(读取失败)"} | EF_AD MNC=$beforeMncLen")

            if (beforeImsi != null && beforeImsi.startsWith(clean)) {
                log("✅ 当前卡片已处于归属地 PLMN ($mcc-$mnc)，无需重复切换")
                return
            }

            // 重新冷上电卡片，确保进入干净的刚复位状态以执行 TERMINAL PROFILE
            log("\n>>> [冷复位] 正在重新上电卡片以初始化干净 USAT 会话...")
            session.powerOff()
            Thread.sleep(150L)
            session.powerOn()
            selectedApp = SelectedApp.NONE
            if (!ensureAppSelected(SelectedApp.USIM)) {
                log("❌ 卡片复位后重选 USIM 失败")
                return
            }

            val transport = object : UsatHomeSwitcher.BasicChannelTransport {
                override fun transmit(apdu: ByteArray): ByteArray = session.transmitApdu(apdu)
            }
            val outcome = UsatHomeSwitcher.executeSwitch(
                transport = transport,
                plmnDigits = clean,
                statusPolls = 3,
                pollIntervalMs = 1000L,
                settleMs = 1500L,
                log = log
            )

            // 复查 EF_IMSI / EF_AD / EF_SMSP
            log("\n>>> [复查] 重选 USIM 并读取最新 EF_IMSI 与 EF_SMSP...")
            selectedApp = SelectedApp.NONE
            ensureAppSelected(SelectedApp.USIM)
            val afterImsi = selectAndReadBinary(session, byteArrayOf(0x6F, 0x07), 9, log)?.let {
                UsimApduCodec.decodeImsi(it)
            }
            val afterAd = selectAndReadBinary(session, byteArrayOf(0x6F, 0xAD.toByte()), 4) {}
            val afterMncLen = afterAd?.takeIf { it.size >= 4 }?.let { it[3].toInt() and 0x0F }
            val afterSmsc = readSmscFromEfSmsp(session)
            log("切换后 EF_IMSI : ${afterImsi?.let { UsimApduCodec.maskImsiForLog(it) } ?: "(读取失败)"} | EF_AD MNC=$afterMncLen")
            log("切换后 EF_SMSP : ${afterSmsc ?: "(未读到)"}")
            log("USAT 统计 : PROVIDE_LOCAL_INFO=${outcome.provideLocalInfoCount} 次, REFRESH=${outcome.refreshSeen}")

            if (afterImsi != null && afterImsi.startsWith(clean)) {
                log("🎉 切回成功！活动 IMSI 已切换至归属地 PLMN $mcc-$mnc！")
            } else if (beforeImsi != null && afterImsi != null && beforeImsi != afterImsi) {
                log("ℹ️ 活动 IMSI 已变化，但前缀非目标 $mcc-$mnc，请核对目标 PLMN")
            } else {
                log("⚠️ 活动 IMSI 暂未变化（确认目标 PLMN 是否为该卡归属 PLMN，或稍等几秒再读卡复查）")
            }
        } catch (e: Throwable) {
            log("❌ USB CCID USAT 切号异常 (${e.javaClass.simpleName}): ${e.message}")
        }
    }

    /**
     * 供 SimProbeEngine 调用：向当前 USIM 发送无害假 AKA 挑战，验证硬件 AUTHENTICATE 通道可达。
     */
    @Synchronized
    fun probeFakeAkaReachability(log: (String) -> Unit): Boolean {
        val rand = ByteArray(16) { 0x11 }
        val autn = ByteArray(16) { 0x22 }
        val res = executeAuthenticate(SelectedApp.USIM, "USIM(USB)", rand, autn) {}
        return when (res) {
            is AkaAuthResult.Success -> {
                log("    ✅ 假 AKA 指令到达卡片并返回 0xDB")
                true
            }
            is AkaAuthResult.SyncFailure -> {
                log("    ✅ 假 AKA 指令到达卡片并返回预期 SyncFailure (0xDC)")
                true
            }
            is AkaAuthResult.Error -> {
                if (res.sw.equals("9862", ignoreCase = true) || res.sw.equals("9864", ignoreCase = true)) {
                    log("    ✅ 假 AKA 指令到达卡片并返回预期 MAC 校验失败 (SW=${res.sw})，证明硬件鉴权通道畅通！")
                    true
                } else {
                    log("    ⚠️ 假 AKA 测试返回 SW=${res.sw}: ${res.message}")
                    false
                }
            }
        }
    }

    private fun executeAuthenticate(
        app: SelectedApp,
        tagLabel: String,
        rand: ByteArray,
        autn: ByteArray,
        log: (String) -> Unit
    ): AkaAuthResult {
        if (rand.size != 16 || autn.size != 16) {
            return AkaAuthResult.Error("N/A", "", "RAND/AUTN 长度非法: ${rand.size}/${autn.size}")
        }
        val session = ccidSession ?: return AkaAuthResult.Error("N/A", "", "USB 读卡器已断开")
        return try {
            if (!ensureAppSelected(app)) {
                return AkaAuthResult.Error("N/A", "", "无法选择 $tagLabel 应用")
            }
            val apdu = UsimApduCodec.buildAuthenticateApdu(rand, autn)
            val resp = session.transmitApdu(apdu)
            UsimApduCodec.parseAuthenticateResponse(resp, tagLabel, log)
        } catch (e: Throwable) {
            AkaAuthResult.Error("USB_ERR", "", "USB CCID 鉴权异常 (${e.javaClass.simpleName}): ${e.message}")
        }
    }

    private fun ensureAppSelected(app: SelectedApp): Boolean {
        if (selectedApp == app) return true
        val session = ccidSession ?: return false
        val aid = when (app) {
            SelectedApp.USIM -> usimAidBytes
            SelectedApp.ISIM -> isimAidBytes
            SelectedApp.NONE -> null
        } ?: return false
        val ok = selectAid(session, aid)
        if (ok) selectedApp = app
        return ok
    }

    private fun selectAid(session: CcidApduSession, aid: ByteArray): Boolean {
        val attempts = listOf(0x04.toByte(), 0x00.toByte())
        for (p2 in attempts) {
            try {
                val apdu = byteArrayOf(0x00, 0xA4.toByte(), 0x04, p2, aid.size.toByte()) + aid
                val resp = session.transmitApdu(apdu)
                if (UsimApduCodec.isSuccessSw(HexUtils.getStatusWord(resp))) {
                    return true
                }
            } catch (_: Throwable) {
            }
        }
        return false
    }

    private fun discoverAidsFromEfDir(session: CcidApduSession): List<Pair<String, String>> {
        val found = mutableListOf<Pair<String, String>>()
        try {
            if (!selectFile(session, byteArrayOf(0x3F, 0x00))) return found
            if (!selectFile(session, byteArrayOf(0x2F, 0x00))) return found
            for (rec in 1..10) {
                val recData = readRecord(session, rec) ?: break
                if (recData.all { (it.toInt() and 0xFF) == 0xFF }) continue
                val aid = SimAidResolver.extractAidFromEfDirRecord(recData, includesStatusWord = false)
                if (aid != null) {
                    found.add("EF_DIR#$rec" to HexUtils.bytesToHex(aid))
                }
            }
        } catch (_: Throwable) {
        }
        return found
    }

    private fun readIccidUnderMf(session: CcidApduSession): String? {
        return try {
            selectedApp = SelectedApp.NONE
            if (!selectFile(session, byteArrayOf(0x3F, 0x00))) return null
            val raw = selectAndReadBinary(session, byteArrayOf(0x2F, 0xE2.toByte()), 10) {} ?: return null
            UsimApduCodec.decodeIccid(raw)
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildUsbCandidates(
        customOverride: String,
        efDirAids: List<Pair<String, String>>,
        prefix: String,
        fallbackCatalog: List<AidCandidate>
    ): List<AidCandidate> {
        val out = mutableListOf<AidCandidate>()
        val seen = HashSet<String>()
        fun addUnique(label: String, hex: String) {
            val clean = SimAidResolver.parseValidAidHex(hex) ?: return
            if (seen.add(clean)) out.add(AidCandidate(label, clean))
        }
        if (customOverride.isNotBlank()) addUnique("自定义 AID", customOverride)
        for ((label, hex) in efDirAids) {
            val clean = SimAidResolver.normalizeAidInput(hex)
            if (clean.startsWith(prefix)) addUnique(label, clean)
        }
        for (cand in fallbackCatalog) {
            addUnique(cand.label, cand.hex)
        }
        return out
    }

    private fun selectFile(session: CcidApduSession, fileId: ByteArray): Boolean {
        val attempts = listOf(
            byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x04, 0x02, fileId[0], fileId[1]),
            byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, fileId[0], fileId[1]),
            byteArrayOf(0x00, 0xA4.toByte(), 0x08, 0x04, 0x02, fileId[0], fileId[1])
        )
        for (sel in attempts) {
            try {
                val resp = session.transmitApdu(sel)
                if (UsimApduCodec.isSuccessSw(HexUtils.getStatusWord(resp))) return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    private fun readRecord(session: CcidApduSession, recordNum: Int): ByteArray? {
        val resp = session.transmitApdu(byteArrayOf(0x00, 0xB2.toByte(), recordNum.toByte(), 0x04, 0x00))
        val sw = HexUtils.getStatusWord(resp)
        if (!UsimApduCodec.isSuccessSw(sw) || resp.size <= 2) return null
        return resp.copyOfRange(0, resp.size - 2)
    }

    private fun readBinaryAuto(session: CcidApduSession, maxLen: Int): ByteArray? {
        val resp = session.transmitApdu(byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, maxLen.toByte()))
        val sw = HexUtils.getStatusWord(resp)
        if (!UsimApduCodec.isSuccessSw(sw) || resp.size <= 2) return null
        return resp.copyOfRange(0, resp.size - 2)
    }

    private fun selectAndReadBinary(
        session: CcidApduSession,
        fileId: ByteArray,
        expectedLen: Int,
        log: (String) -> Unit
    ): ByteArray? {
        if (!selectFile(session, fileId)) return null
        val res = readBinaryAuto(session, expectedLen)
        if (res == null) {
            log("⚠️ READ BINARY ${HexUtils.bytesToHex(fileId)} 失败")
        }
        return res
    }

    private fun readIsimTlvString(session: CcidApduSession, fileId: ByteArray, isRecordFile: Boolean): String? {
        return try {
            if (!selectFile(session, fileId)) return null
            val raw = if (isRecordFile) readRecord(session, 1) else readBinaryAuto(session, 128)
            raw?.let { UsimApduCodec.decodeIsimTlvString(it) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readSmscFromEfSmsp(session: CcidApduSession): String? {
        return try {
            if (!selectFile(session, byteArrayOf(0x6F, 0x42))) return null
            val rec = readRecord(session, 1) ?: return null
            UsimApduCodec.decodeSmscFromEfSmsp(rec)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readMsisdnFromEfMsisdn(session: CcidApduSession): String? {
        return try {
            if (!selectFile(session, byteArrayOf(0x6F, 0x40))) return null
            val rec = readRecord(session, 1) ?: return null
            UsimApduCodec.decodeMsisdnFromEfMsisdn(rec)
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    override fun close() {
        runCatching { ccidSession?.powerOff() }
        val iface = claimedInterface
        val conn = connection
        if (iface != null && conn != null) {
            runCatching { conn.releaseInterface(iface) }
        }
        runCatching { conn?.close() }
        ccidSession = null
        claimedInterface = null
        connection = null
        usimAidBytes = null
        isimAidBytes = null
        selectedApp = SelectedApp.NONE
        activeReaderName = ""
        matchedUsimAid = ""
        matchedIsimAid = ""
    }
}
