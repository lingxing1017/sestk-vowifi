package com.furwolf.openvowifi.sim

import com.furwolf.openvowifi.util.HexUtils

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.se.omapi.Channel
import android.se.omapi.Reader
import android.se.omapi.SEService
import android.se.omapi.Session
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Base64
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SimProbeEngine(private val context: Context) {

    private val aidCachePrefs =
        context.applicationContext.getSharedPreferences("vowifi_aid_cache", Context.MODE_PRIVATE)

    data class Summary(
        var hasCarrierPrivileges: Boolean = false,
        var iccAuthAllowed: Boolean = false,
        var omapiConnected: Boolean = false,
        var omapiIsdrAllowed: Boolean = false,
        var omapiUsimOpened: Boolean = false,
        var omapiIsimOpened: Boolean = false,
        var omapiUsimAuthReachedCard: Boolean = false,
        var usbReaderDetected: Boolean = false,
        var usbUsimAuthReachedCard: Boolean = false
    )

    companion object {
        // GlobalPlatform ARA-M AID
        private val AID_ARA_M = hexToBytes("A00000015141434C00")
        // GSMA SGP.22 ISD-R AID (EasyEUICC 等 LPA 使用)
        private val AID_ISDR = hexToBytes("A0000005591010FFFFFFFF8900000100")

        // GP SEAC GET DATA (ALL ARA-M rules)
        private val APDU_ARAM_GET_ALL = hexToBytes("80CAFF4000")
        // GP SEAC GET DATA (NEXT)
        private val APDU_ARAM_GET_NEXT = hexToBytes("80CAFF6000")
        // SGP.22 ES10c GetEuiccData (Tag 5A = EID)，纯只读
        private val APDU_ISDR_GET_EID = hexToBytes("80E2910006BF3E035C015A00")

        // 构造无害的假 3G/AKA 鉴权挑战（16B RAND + 16B AUTN，不会改变卡状态或锁卡）
        private fun buildFakeAkaChallengePayload(): ByteArray {
            val payload = ByteArray(34)
            payload[0] = 0x10 // RAND len = 16
            for (i in 1..16) payload[i] = 0x11
            payload[17] = 0x10 // AUTN len = 16
            for (i in 18..33) payload[i] = 0x22
            return payload
        }

        // 3GPP TS 31.102 AUTHENTICATE (3G/AKA context, P2=0x81)
        private fun buildFakeAkaAuthenticateApdu(): ByteArray {
            val data = buildFakeAkaChallengePayload()
            val apdu = ByteArray(5 + data.size + 1)
            apdu[0] = 0x00 // CLA (OMAPI 会自动填入逻辑通道号)
            apdu[1] = 0x88.toByte() // INS = AUTHENTICATE
            apdu[2] = 0x00 // P1
            apdu[3] = 0x81.toByte() // P2 = 3G/AKA security context
            apdu[4] = data.size.toByte() // Lc = 0x22 (34)
            System.arraycopy(data, 0, apdu, 5, data.size)
            apdu[apdu.size - 1] = 0x00 // Le
            return apdu
        }

        fun hexToBytes(hex: String): ByteArray = HexUtils.hexToBytes(hex)
        fun bytesToHex(bytes: ByteArray?): String = HexUtils.bytesToHex(bytes)
        fun getStatusWord(resp: ByteArray?): String = HexUtils.getStatusWord(resp)
    }

    fun runAllProbes(log: (String) -> Unit) = runAllProbes("", "", log)

    fun runAllProbes(
        usimAidOverride: String = "",
        isimAidOverride: String = "",
        log: (String) -> Unit
    ) {
        val summary = Summary()

        log("========================================")
        log("SIM / OMAPI VoWiFi 兼容性诊断")
        log("========================================")
        printDeviceAndAppInfo(log)
        SimAidResolver.parseValidAidHex(usimAidOverride)?.let { log("自定义 USIM AID     : $it") }
        SimAidResolver.parseValidAidHex(isimAidOverride)?.let { log("自定义 ISIM AID     : $it") }

        log("\n----------------------------------------")
        log("[测试 1] Android Carrier Privileges & Telephony 鉴权")
        log("----------------------------------------")
        probeTelephony(summary, log)

        log("\n----------------------------------------")
        log("[测试 2] Android OMAPI (SecureElement) 探测")
        log("----------------------------------------")
        probeOmapi(summary, usimAidOverride, isimAidOverride, log)

        log("\n----------------------------------------")
        log("[测试 3] USB OTG 读卡器 (CCID Class 0x0B) 探测")
        log("----------------------------------------")
        probeUsbCcid(summary, usimAidOverride, isimAidOverride, log)

        log("\n========================================")
        log("【综合结论】")
        log("========================================")
        log("1. Android Carrier Privileges : ${if (summary.hasCarrierPrivileges) "✅ 支持" else "❌ 无"}")
        log("2. getIccAuthentication 调用   : ${if (summary.iccAuthAllowed) "✅ 可调用" else "❌ 无权限"}")
        log("3. OMAPI 服务连接              : ${if (summary.omapiConnected) "✅ 正常" else "❌ 失败"}")
        log("4. OMAPI → ISD-R 管理通道：${if (summary.omapiIsdrAllowed) "可访问" else "未打开（与 VoWiFi 无直接依赖）"}")
        log("5. USIM：${if (summary.omapiUsimOpened) "已打开" else "未打开"} · ISIM：${if (summary.omapiIsimOpened) "已打开" else "未打开或由 USIM 代用"}")
        log("6. OMAPI -> USIM AKA 鉴权通道  : ${if (summary.omapiUsimAuthReachedCard) "✅ 可正常调用" else "❌ 不可用"}")
        log("7. USB OTG CCID 读卡器通道     : ${when {
            summary.usbUsimAuthReachedCard -> "✅ 可正常调用（支持免 ARA-M VoWiFi 与 5 步 USAT 切号）"
            summary.usbReaderDetected -> "⚠️ 已检测到读卡器，但未完成鉴权测试（请检查 USB 权限与插卡）"
            else -> "ℹ️ 未检测到 USB CCID 读卡器"
        }}")

        log("")
        when {
            summary.omapiUsimAuthReachedCard || summary.usbUsimAuthReachedCard -> {
                log("👉 卡侧通道已通过：测试命令到达 USIM。下一步测试 ePDG 并注册 IMS；本诊断未验证运营商鉴权或收发业务。")
            }
            !summary.omapiConnected -> {
                log("👉 未连到系统 OMAPI 服务。先检查手机系统和卡槽是否支持 OMAPI。")
            }
            summary.omapiUsimOpened -> {
                log("👉 USIM 通道已打开，但 AKA 探测未通过。检查上方状态字及当前活动 Profile。")
            }
            else -> {
                log("👉 未打开 USIM 通道。检查在位卡槽、活动 Profile 和卡片的 ARA-M 放行范围。")
                log("   若提示 no APDU access allowed，请到系统 SIM 工具箱 → eSTK.ME → Settings → ARA-M SHA-1，检查已写入上方指纹。")
                log("   若卡片不支持 7 字节部分 AID（返回 6A82），请在「配置 → 高级参数」填写该 Profile 的完整 16 字节 USIM AID 后重测。")
            }
        }
    }

    private fun probeUsbCcid(
        summary: Summary,
        usimAidOverride: String,
        isimAidOverride: String,
        log: (String) -> Unit
    ) {
        val readers = UsbCcidDeviceDetector.findReaders(context)
        if (readers.isEmpty()) {
            log("未检测到已连接的 USB CCID 读卡器（若需使用请先开启手机 OTG 开关并插入读卡器）")
            return
        }
        summary.usbReaderDetected = true
        for (reader in readers) {
            log("发现 USB CCID 读卡器: ${reader.displayName} (${reader.vidPidLabel}, 已授权=${reader.hasPermission})")
        }
        val first = readers.first()
        if (!first.hasPermission) {
            log("⚠️ 尚未获得 USB 访问权限，请在「配置」页切换为 USB OTG 模式并授权后重测")
            return
        }
        UsbCcidUsimClient(context).use { client ->
            if (!client.connect(
                    usimAidOverride = usimAidOverride,
                    isimAidOverride = isimAidOverride,
                    log = log
                )
            ) {
                return
            }
            val profile = client.readProfileInfo(log)
            if (profile != null) {
                log("  读取到 PLMN=${profile.mcc}-${profile.mnc}, ePDG=${profile.defaultEpdgFqdn}")
            }
            log("  尝试发送无害假 AKA 鉴权指令探测 USB USIM 通道...")
            if (client.probeFakeAkaReachability(log)) {
                summary.usbUsimAuthReachedCard = true
            }
        }
    }

    private fun printDeviceAndAppInfo(log: (String) -> Unit) {
        log("设备型号 : ${Build.MANUFACTURER} ${Build.MODEL}")
        log("系统版本 : Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        log("应用包名 : ${context.packageName}")

        try {
            val pkgInfo = context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES
            )
            val signers = pkgInfo.signingInfo?.apkContentsSigners
            if (signers != null && signers.isNotEmpty()) {
                val certBytes = signers[0].toByteArray()
                val sha1 = bytesToHex(MessageDigest.getInstance("SHA-1").digest(certBytes))
                val sha256 = bytesToHex(MessageDigest.getInstance("SHA-256").digest(certBytes))
                log("当前App签名 SHA-1   : $sha1")
                log("当前App签名 SHA-256 : $sha256")
                log("(若使用支持自定义 ARA-M 的 eUICC 卡片，可将上方 SHA-1 写入访问规则)")
            }
        } catch (e: Throwable) {
            log("读取应用签名失败: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION", "HardwareIds")
    private fun probeTelephony(summary: Summary, log: (String) -> Unit) {
        val defaultTm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        if (defaultTm == null) {
            log("无法获取 TelephonyManager")
            return
        }

        val subManager = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
        val targets = mutableListOf<Pair<String, TelephonyManager>>()

        try {
            val subs = subManager?.activeSubscriptionInfoList
            if (!subs.isNullOrEmpty()) {
                for (sub in subs) {
                    val label = "卡槽${sub.simSlotIndex + 1} (subId=${sub.subscriptionId}, ${sub.carrierName})"
                    targets.add(label to defaultTm.createForSubscriptionId(sub.subscriptionId))
                }
            }
        } catch (e: SecurityException) {
            log("提示: 未授予 READ_PHONE_STATE，跳过多卡枚举，仅测默认卡槽 (可点击上方按钮授权后重测)")
        } catch (e: Throwable) {
            log("枚举卡槽异常: ${e.javaClass.simpleName}: ${e.message}")
        }

        if (targets.isEmpty()) {
            targets.add("默认卡槽 (default)" to defaultTm)
        }

        val fakeChallengeBase64 = Base64.encodeToString(
            buildFakeAkaChallengePayload(),
            Base64.NO_WRAP
        )

        for ((label, tm) in targets) {
            log("\n>>> 检测 $label")
            try {
                val op = tm.simOperator ?: ""
                val opName = tm.simOperatorName ?: ""
                log("  simState        : ${tm.simState} (5=READY)")
                log("  simOperator     : ${op.ifEmpty { "(empty)" }} ($opName)")
            } catch (e: Throwable) {
                log("  基础状态读取异常 : ${e.javaClass.simpleName}: ${e.message}")
            }

            val hasPriv = try {
                tm.hasCarrierPrivileges()
            } catch (e: Throwable) {
                log("  hasCarrierPrivileges 异常: ${e.javaClass.simpleName}: ${e.message}")
                false
            }
            log("  hasCarrierPrivileges() : $hasPriv")
            if (hasPriv) summary.hasCarrierPrivileges = true

            // 尝试读取 IMSI
            try {
                val imsi = tm.subscriberId
                log("  subscriberId (IMSI)    : ${if (imsi.isNullOrEmpty()) "null/empty" else "${imsi.take(6)}****** (成功读取!)"}")
            } catch (e: SecurityException) {
                log("  subscriberId (IMSI)    : SecurityException (无权限)")
            } catch (e: Throwable) {
                log("  subscriberId (IMSI)    : ${e.javaClass.simpleName}: ${e.message}")
            }

            // 尝试调用 getIccAuthentication (USIM & ISIM)
            val appTypes = listOf(
                "USIM" to TelephonyManager.APPTYPE_USIM,
                "ISIM" to TelephonyManager.APPTYPE_ISIM
            )
            for ((appName, appType) in appTypes) {
                try {
                    val resp = tm.getIccAuthentication(
                        appType,
                        TelephonyManager.AUTHTYPE_EAP_AKA,
                        fakeChallengeBase64
                    )
                    // 注意：如果没抛 SecurityException，说明权限校验通过了！
                    // 因为发的是假 RAND/AUTN，真卡计算 MAC 失败时系统通常返回 null 或同步失败数据
                    summary.iccAuthAllowed = true
                    log("  getIccAuthentication($appName, EAP_AKA)：权限通过；${if (resp == null) "测试挑战未获响应" else "卡已响应（内容省略）"}")
                } catch (e: SecurityException) {
                    log("  getIccAuthentication($appName, EAP_AKA): SecurityException (被权限拦截)")
                } catch (e: Throwable) {
                    log("  getIccAuthentication($appName, EAP_AKA): ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
    }

    private fun probeOmapi(
        summary: Summary,
        usimAidOverride: String,
        isimAidOverride: String,
        log: (String) -> Unit
    ) {
        val latch = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        var seService: SEService? = null

        try {
            seService = SEService(context, executor) {
                latch.countDown()
            }

            val connected = latch.await(5, TimeUnit.SECONDS)
            if (!connected || !seService.isConnected) {
                log("OMAPI SEService 连接超时或失败 (部分国产精简ROM可能移除了 SecureElement 服务)")
                return
            }

            summary.omapiConnected = true
            val readers: Array<Reader> = seService.readers
            log("发现 OMAPI Reader 数量: ${readers.size}")
            if (readers.isEmpty()) {
                log("未发现任何 SecureElement Reader")
                return
            }

            for (reader in readers) {
                log("\n>>> Reader: ${reader.name} | 在位(isSecureElementPresent)=${reader.isSecureElementPresent}")
                if (!reader.isSecureElementPresent) continue
                if (!reader.name.startsWith("SIM", ignoreCase = true) &&
                    !reader.name.startsWith("UICC", ignoreCase = true)
                ) {
                    log("  (非 SIM Reader，跳过)")
                    continue
                }

                var session: Session? = null
                try {
                    session = reader.openSession()
                    log("  Session 打开成功, ATR = ${bytesToHex(session.atr)}")

                    // 2a. 尝试读取 ARA-M 规则内容
                    probeAramRules(session, log)

                    // 2b. 测试 ISD-R (EasyEUICC 用)
                    probeIsdr(session, summary, log)

                    // 2c. 尝试探测 EF_DIR 获取真实 AID，再测试 USIM / ISIM 通道与 AUTHENTICATE
                    val discoveredAids = probeEfDir(session, log)
                    probeUsimAndIsim(session, reader.name, discoveredAids, usimAidOverride, isimAidOverride, summary, log)

                } catch (e: Throwable) {
                    log("  打开 Session 失败: ${e.javaClass.simpleName}: ${e.message}")
                } finally {
                    try {
                        session?.closeChannels()
                        session?.close()
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (e: Throwable) {
            log("OMAPI 探测异常: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try {
                seService?.shutdown()
            } catch (_: Throwable) {
            }
            executor.shutdownNow()
        }
    }

    private fun probeAramRules(session: Session, log: (String) -> Unit) {
        log("  [2a] 尝试访问 ARA-M (${bytesToHex(AID_ARA_M)})...")
        var channel: Channel? = null
        try {
            channel = session.openLogicalChannel(AID_ARA_M)
            if (channel == null) {
                log("    打开通道返回 null")
                return
            }
            log("    通道打开成功! selectResp=${bytesToHex(channel.selectResponse)}")
            val resp = channel.transmit(APDU_ARAM_GET_ALL)
            val sw = getStatusWord(resp)
            log("    GET DATA ALL → SW=$sw（规则内容省略）")
            if (sw == "6310") {
                val next = channel.transmit(APDU_ARAM_GET_NEXT)
                log("    GET DATA NEXT → SW=${getStatusWord(next)}（规则内容省略）")
            }
        } catch (e: SecurityException) {
            log("    被拦截: SecurityException (${e.message})")
        } catch (e: Throwable) {
            log("    失败: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { channel?.close() } catch (_: Throwable) {}
        }
    }

    private fun probeIsdr(session: Session, summary: Summary, log: (String) -> Unit) {
        log("  [2b] 尝试访问 ISD-R (${bytesToHex(AID_ISDR)})...")
        var channel: Channel? = null
        try {
            channel = session.openLogicalChannel(AID_ISDR)
            if (channel == null) {
                log("    打开通道返回 null (未找到 ISD-R 或被拒绝)")
                return
            }
            summary.omapiIsdrAllowed = true
            log("    ✅ ISD-R 通道打开成功! selectResp=${bytesToHex(channel.selectResponse)}")
            val eidResp = channel.transmit(APDU_ISDR_GET_EID)
            log("    GetEID → SW=${getStatusWord(eidResp)}（EID 已隐藏）")
        } catch (e: SecurityException) {
            log("    ❌ 被拦截: SecurityException (${e.message})")
        } catch (e: Throwable) {
            log("    失败: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { channel?.close() } catch (_: Throwable) {}
        }
    }

    private fun probeEfDir(session: Session, log: (String) -> Unit): List<Pair<String, ByteArray>> {
        val found = mutableListOf<Pair<String, ByteArray>>()
        log("  [2c-1] 尝试通过默认通道读取 EF_DIR (2F00) 发现真实 AID...")
        var channel: Channel? = null
        try {
            channel = session.openLogicalChannel(null)
            if (channel == null) {
                log("    默认通道返回 null")
                return found
            }
            // SELECT EF_DIR (2F00)
            val selResp = channel.transmit(hexToBytes("00A40804022F00"))
            val sw = getStatusWord(selResp)
            log("    SELECT 2F00 -> SW=$sw")
            if (sw == "9000" || sw.startsWith("61")) {
                for (rec in 1..6) {
                    val readCmd = byteArrayOf(0x00, 0xB2.toByte(), rec.toByte(), 0x04, 0x00)
                    val recResp = channel.transmit(readCmd)
                    val recSw = getStatusWord(recResp)
                    if (recSw == "9000" && recResp.size > 2) {
                        val aid = SimAidResolver.extractAidFromEfDirRecord(recResp, includesStatusWord = true)
                        if (aid != null) {
                            val hex = bytesToHex(aid)
                            log("    发现 EF_DIR 记录#$rec AID: $hex")
                            found.add("EF_DIR#$rec" to aid)
                        }
                    } else if (recSw == "6A83") {
                        break // Record not found
                    }
                }
            }
        } catch (e: SecurityException) {
            log("    默认通道被拦截: SecurityException (${e.message})")
        } catch (e: Throwable) {
            log("    读取 EF_DIR 失败: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { channel?.close() } catch (_: Throwable) {}
        }
        return found
    }

    private fun probeUsimAndIsim(
        session: Session,
        readerName: String,
        discoveredAids: List<Pair<String, ByteArray>>,
        usimAidOverride: String,
        isimAidOverride: String,
        summary: Summary,
        log: (String) -> Unit
    ) {
        log("  [2c-2] 尝试打开 USIM / ISIM 通道并发送无害 AKA 测试指令...")
        val discoveredHex = discoveredAids.map { (name, aid) -> name to bytesToHex(aid) }
        val cachedUsim = aidCachePrefs.getString("${readerName.uppercase()}_usim", "") ?: ""
        val cachedIsim = aidCachePrefs.getString("${readerName.uppercase()}_isim", "") ?: ""
        val usimCandidates = SimAidResolver.buildUsimCandidates(usimAidOverride, discoveredHex, cachedUsim)
        val authApdu = buildFakeAkaAuthenticateApdu()

        var blockedBySecurity = false
        var matchedUsimHex = ""

        fun tryProbeCandidate(candidate: AidCandidate, isUsim: Boolean): Boolean {
            var channel: Channel? = null
            try {
                log("    尝试 [${candidate.label}] AID=${candidate.hex}...")
                val aidBytes = candidate.toBytes()
                channel = try {
                    session.openLogicalChannel(aidBytes, 0x00.toByte())
                } catch (e: Throwable) {
                    // 部分手机/卡片 P2=0x04 才能选中
                    if (e is SecurityException) throw e
                    session.openLogicalChannel(aidBytes, 0x04.toByte())
                }

                if (channel == null) {
                    log("      返回 null (未匹配到此 AID)")
                    return false
                }

                if (isUsim) {
                    summary.omapiUsimOpened = true
                    matchedUsimHex = candidate.hex
                    aidCachePrefs.edit().putString("${readerName.uppercase()}_usim", candidate.hex).apply()
                } else {
                    summary.omapiIsimOpened = true
                    aidCachePrefs.edit().putString("${readerName.uppercase()}_isim", candidate.hex).apply()
                }
                log("      ✅ 通道打开成功！SELECT SW=${getStatusWord(channel.selectResponse)}")

                // 发送测试 AUTHENTICATE APDU
                val resp = channel.transmit(authApdu)
                val sw = getStatusWord(resp)
                log("      AUTHENTICATE（测试挑战）→ SW=$sw（响应内容省略）")

                when {
                    sw == "9862" -> {
                        if (isUsim) summary.omapiUsimAuthReachedCard = true
                        log("      ✅ SW=9862 (测试挑战 MAC 校验失败属正常现象，确认 ${if (isUsim) "USIM" else "ISIM"} AKA 引擎可正常访问)")
                    }
                    sw.startsWith("61") || sw == "9000" -> {
                        if (isUsim) summary.omapiUsimAuthReachedCard = true
                        log("      🎯 SIM 卡返回了正常/同步响应 ($sw) -> 证明 AKA 引擎可直接调用!")
                    }
                    sw == "6982" || sw == "6985" -> {
                        log("      ⚠️ 卡片拒绝执行 ($sw: 安全状态或条件不满足)")
                    }
                    else -> {
                        log("      ℹ️ 卡片返回状态字: $sw")
                    }
                }
                return true
            } catch (e: SecurityException) {
                blockedBySecurity = true
                log("      ❌ 被拦截: SecurityException (${e.message})")
                return false
            } catch (e: Throwable) {
                log("      失败: ${e.javaClass.simpleName}: ${e.message}")
                return false
            } finally {
                try { channel?.close() } catch (_: Throwable) {}
            }
        }

        for (candidate in usimCandidates) {
            if (tryProbeCandidate(candidate, isUsim = true) || blockedBySecurity) break
        }
        if (blockedBySecurity) return

        val isimCandidates = SimAidResolver.buildIsimCandidates(
            customOverride = isimAidOverride,
            efDirAids = discoveredHex,
            matchedUsimAid = matchedUsimHex,
            cachedAid = cachedIsim
        )
        for (candidate in isimCandidates) {
            if (tryProbeCandidate(candidate, isUsim = false) || blockedBySecurity) break
        }
    }
}
