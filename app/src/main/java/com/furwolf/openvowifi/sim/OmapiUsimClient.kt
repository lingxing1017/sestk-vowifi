package com.furwolf.openvowifi.sim

import com.furwolf.openvowifi.util.HexUtils

import android.content.Context
import android.se.omapi.Channel
import android.se.omapi.SEService
import android.se.omapi.Session
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class SimProfileInfo(
    val readerName: String,
    val imsi: String,
    val mcc: String,
    val mnc: String,
    val mncLength: Int,
    val hasIsim: Boolean = false,
    val isimImpi: String? = null,
    val isimDomain: String? = null,
    val isimImpu: String? = null,
    val smscNumber: String? = null,
    val msisdn: String? = null,
    val usimAid: String = "",
    val isimAid: String = ""
) {
    val mnc3: String get() = mnc.padStart(3, '0')
    val defaultEpdgFqdn: String get() = "epdg.epc.mnc$mnc3.mcc$mcc.pub.3gppnetwork.org"
    val defaultEapAkaNai: String get() = "0$imsi@nai.epc.mnc$mnc3.mcc$mcc.3gppnetwork.org"
    val defaultEapAkaPrimeNai: String get() = "6$imsi@nai.epc.mnc$mnc3.mcc$mcc.3gppnetwork.org"

    // 3GPP TS 23.003 IMS 身份（优先用 ISIM 卡内值，无 ISIM 则从 USIM IMSI 自动派生）
    val imsDomain: String get() = isimDomain?.takeIf { it.isNotBlank() } ?: "ims.mnc$mnc3.mcc$mcc.3gppnetwork.org"
    val imsImpi: String get() = isimImpi?.takeIf { it.isNotBlank() } ?: "$imsi@$imsDomain"
    val imsImpu: String get() = isimImpu?.takeIf { it.isNotBlank() } ?: "sip:$imsi@$imsDomain"
}

sealed class AkaAuthResult {
    data class Success(val res: ByteArray, val ck: ByteArray, val ik: ByteArray) : AkaAuthResult()
    data class SyncFailure(val auts: ByteArray) : AkaAuthResult()
    data class Error(val sw: String, val rawHex: String, val message: String) : AkaAuthResult()
}

/**
 * 基于 Android OMAPI 的通用 USIM / ISIM 客户端（适配任意已激活的 eSIM Profile）：
 * - 打开 USIM 逻辑通道 (A0000000871002)，读取 EF_IMSI (6F07)、EF_AD (6FAD)、EF_SMSP (6F42)
 * - 自动尝试打开 ISIM 逻辑通道 (A0000000871004)，读取 EF_IMPI (6F02)、EF_DOMAIN (6F03)、EF_IMPU (6F04)
 * - 支持对 USIM（ePDG EAP-AKA）与 ISIM/USIM（IMS-AKA）执行硬件 AUTHENTICATE (00 88 00 81)
 */
class OmapiUsimClient(private val context: Context) : UsimClient {

    private var executor: ExecutorService? = null
    private var seService: SEService? = null
    private var session: Session? = null
    private var usimChannel: Channel? = null
    private var isimChannel: Channel? = null
    override var activeReaderName: String = ""
        private set
    override var matchedUsimAid: String = ""
        private set
    override var matchedIsimAid: String = ""
        private set
    override var lastConnectFailure: UsimConnectFailure = UsimConnectFailure.NONE
        private set

    companion object {
        private const val PREFS_NAME = "vowifi_aid_cache"

        /**
         * 轻量枚举当前在位的 SIM / UICC OMAPI Reader，不打开 Session，不发 APDU。
         * 返回 null 表示 OMAPI SEService 连接超时或不可用。
         */
        fun listPresentSimReaders(context: Context): List<String>? {
            val latch = CountDownLatch(1)
            val exec = Executors.newSingleThreadExecutor()
            var svc: SEService? = null
            return try {
                svc = SEService(context.applicationContext, exec) { latch.countDown() }
                if (!latch.await(5, TimeUnit.SECONDS) || !svc.isConnected) {
                    null
                } else {
                    svc.readers
                        .filter { r -> r.isSecureElementPresent && OmapiSlotSelector.isSimReaderName(r.name) }
                        .map { it.name }
                }
            } catch (_: Throwable) {
                null
            } finally {
                try { svc?.shutdown() } catch (_: Throwable) {}
                try { exec.shutdownNow() } catch (_: Throwable) {}
            }
        }

        fun loadSlotHint(context: Context, readerName: String): String {
            val key = OmapiSlotSelector.normalizeReaderName(readerName)
            if (key.isEmpty()) return ""
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return prefs.getString("${key}_slot_hint", "") ?: ""
        }

        fun saveSlotHint(context: Context, readerName: String, hint: String) {
            val key = OmapiSlotSelector.normalizeReaderName(readerName)
            val clean = hint.trim()
            if (key.isEmpty() || clean.isEmpty()) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString("${key}_slot_hint", clean).apply()
        }
    }

    private val aidCachePrefs =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun loadCachedAid(readerName: String, kind: String): String =
        aidCachePrefs.getString("${readerName.uppercase()}_$kind", "") ?: ""

    private fun saveCachedAid(readerName: String, kind: String, hex: String) {
        if (hex.isNotBlank()) {
            aidCachePrefs.edit().putString("${readerName.uppercase()}_$kind", hex).apply()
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
        lastConnectFailure = UsimConnectFailure.NONE
        if (usimAidOverride.isNotBlank() && SimAidResolver.parseValidAidHex(usimAidOverride) == null) {
            log("⚠️ 自定义 USIM AID 格式无效（需为 10~32 位十六进制），已忽略并改用自动匹配")
        }
        if (isimAidOverride.isNotBlank() && SimAidResolver.parseValidAidHex(isimAidOverride) == null) {
            log("⚠️ 自定义 ISIM AID 格式无效（需为 10~32 位十六进制），已忽略并改用自动匹配")
        }

        val latch = CountDownLatch(1)
        val exec = Executors.newSingleThreadExecutor()
        executor = exec

        val svc = SEService(context, exec) { latch.countDown() }
        seService = svc

        if (!latch.await(5, TimeUnit.SECONDS) || !svc.isConnected) {
            log("❌ OMAPI SEService 连接超时")
            close()
            lastConnectFailure = UsimConnectFailure.READER_UNAVAILABLE
            return false
        }

        val simReaders = svc.readers.filter { r ->
            r.isSecureElementPresent && OmapiSlotSelector.isSimReaderName(r.name)
        }

        val selection = OmapiSlotSelector.selectCandidateReaders(
            presentReaders = simReaders.map { it.name },
            preferredReader = preferredReader
        )
        if (selection.missingPreferred) {
            val targetLabel = OmapiSlotSelector.formatSlotWithReader(preferredReader)
            log("❌ 未检测到指定卡槽 $targetLabel")
            close()
            lastConnectFailure = UsimConnectFailure.PREFERRED_SLOT_ABSENT
            return false
        }

        if (simReaders.isEmpty()) {
            log("❌ 未发现可用的 SIM OMAPI Reader")
            close()
            lastConnectFailure = UsimConnectFailure.READER_UNAVAILABLE
            return false
        }

        val readerByName = simReaders.associateBy { it.name }
        val orderedReaders = selection.readersToTry.mapNotNull { readerByName[it] }

        for (reader in orderedReaders) {
            var sess: Session? = null
            try {
                val activeSess = reader.openSession().also { sess = it }
                val triedUsim = HashSet<String>()
                var efDirAids: List<Pair<String, String>> = emptyList()
                var lastErr: Throwable? = null

                fun tryOpen(candidate: AidCandidate): Channel? {
                    triedUsim.add(candidate.hex)
                    return try {
                        openAppChannel(activeSess, candidate.toBytes())
                    } catch (e: SecurityException) {
                        throw e
                    } catch (e: Throwable) {
                        lastErr = e
                        null
                    }
                }

                // 1. 优先快速路径：用户自定义 AID → 本卡槽上次命中缓存 → 7 字节标准 USIM 前缀
                val cachedUsim = loadCachedAid(reader.name, "usim")
                val cachedIsim = loadCachedAid(reader.name, "isim")
                var matchedUsim: Pair<AidCandidate, Channel>? = null
                val quickCandidates = buildList {
                    SimAidResolver.parseValidAidHex(usimAidOverride)?.let {
                        add(AidCandidate("自定义 USIM AID", it))
                    }
                    SimAidResolver.parseValidAidHex(cachedUsim)?.let {
                        add(AidCandidate("上次命中 USIM 缓存", it))
                    }
                    add(AidCandidate("USIM前缀", SimAidResolver.USIM_PREFIX_HEX))
                }
                for (cand in quickCandidates) {
                    if (cand.hex in triedUsim) continue
                    val ch = tryOpen(cand)
                    if (ch != null) {
                        matchedUsim = cand to ch
                        break
                    }
                }

                // 2. 快速路径未命中（例如卡片不支持 7 字节部分 AID），尝试 EF_DIR 与内置常见完整 AID 回退
                if (matchedUsim == null) {
                    efDirAids = discoverAidsFromEfDir(activeSess)
                    val allUsimCandidates = SimAidResolver.buildUsimCandidates(
                        customOverride = usimAidOverride,
                        efDirAids = efDirAids,
                        cachedAid = cachedUsim
                    )
                    for (cand in allUsimCandidates) {
                        if (cand.hex in triedUsim) continue
                        val ch = tryOpen(cand)
                        if (ch != null) {
                            matchedUsim = cand to ch
                            break
                        }
                    }
                }

                if (matchedUsim != null) {
                    val (usimCand, ch) = matchedUsim
                    session = activeSess
                    usimChannel = ch
                    activeReaderName = reader.name
                    matchedUsimAid = usimCand.hex
                    saveCachedAid(reader.name, "usim", matchedUsimAid)
                    log("✅ OMAPI 已连接 ${reader.name} 并打开 USIM 逻辑通道 (${usimCand.label}: ${usimCand.hex})")

                    // 顺便探测是否存在独立的 ISIM 应用（优先自定义 / 缓存 / EF_DIR / 7B 前缀 / 由 USIM 推导完整 AID）
                    val isimCandidates = SimAidResolver.buildIsimCandidates(
                        customOverride = isimAidOverride,
                        efDirAids = efDirAids,
                        matchedUsimAid = matchedUsimAid,
                        cachedAid = cachedIsim
                    )
                    for (isimCand in isimCandidates) {
                        val iCh = try {
                            openAppChannel(activeSess, isimCand.toBytes())
                        } catch (_: SecurityException) {
                            break
                        } catch (_: Throwable) {
                            null
                        }
                        if (iCh != null) {
                            isimChannel = iCh
                            matchedIsimAid = isimCand.hex
                            saveCachedAid(reader.name, "isim", matchedIsimAid)
                            log("✅ 检测到独立 ISIM 应用，已打开 ISIM 逻辑通道 (${isimCand.label}: ${isimCand.hex})")
                            break
                        }
                    }
                    if (isimChannel == null) {
                        log("ℹ️ 当前 Profile 无独立 ISIM，IMS 将自动复用 USIM 鉴权与派生身份")
                    }
                    return true
                } else {
                    val errDetail = lastErr?.let { "（最后错误: ${it.javaClass.simpleName}: ${it.message}）" } ?: ""
                    log("⚠️ ${reader.name} 打开 USIM 失败，已尝试 ${triedUsim.size} 个 AID$errDetail")
                    activeSess.close()
                }
            } catch (e: SecurityException) {
                log("❌ ${reader.name} 打开 USIM 被拦截 (SecurityException): ${e.message}")
                try { sess?.close() } catch (_: Throwable) {}
            } catch (e: Throwable) {
                log("⚠️ ${reader.name} 打开 USIM 失败: ${e.javaClass.simpleName}: ${e.message}")
                try { sess?.close() } catch (_: Throwable) {}
            }
        }

        close()
        lastConnectFailure = UsimConnectFailure.CHANNEL_OPEN_FAILED
        return false
    }

    private fun openAppChannel(sess: Session, aid: ByteArray): Channel? {
        return try {
            sess.openLogicalChannel(aid, 0x00.toByte())
        } catch (e: SecurityException) {
            throw e
        } catch (_: Throwable) {
            sess.openLogicalChannel(aid, 0x04.toByte())
        }
    }

    private fun discoverAidsFromEfDir(sess: Session): List<Pair<String, String>> {
        val found = mutableListOf<Pair<String, String>>()
        var ch: Channel? = null
        try {
            ch = sess.openLogicalChannel(null) ?: return found
            val selResp = transmitWithAutoGetResponse(ch, HexUtils.hexToBytes("00A40804022F00"))
            val sw = HexUtils.getStatusWord(selResp)
            if (sw == "9000" || sw.startsWith("61")) {
                for (rec in 1..6) {
                    val recData = readRecord(ch, rec) ?: break
                    val aid = SimAidResolver.extractAidFromEfDirRecord(recData, includesStatusWord = false)
                    if (aid != null) {
                        found.add("EF_DIR#$rec" to HexUtils.bytesToHex(aid))
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            try { ch?.close() } catch (_: Throwable) {}
        }
        return found
    }

    @Synchronized
    override fun readProfileInfo(log: (String) -> Unit): SimProfileInfo? {
        val ch = usimChannel ?: run {
            log("❌ USIM 通道未打开")
            return null
        }

        val imsiRaw = selectAndReadBinary(ch, byteArrayOf(0x6F, 0x07), 9, log)
            ?: run {
                log("❌ 读取 EF_IMSI (6F07) 失败")
                return null
            }

        val imsi = decodeImsi(imsiRaw)
        if (imsi.length < 6) {
            log("❌ EF_IMSI 解码异常（标识数据省略）")
            return null
        }

        // 读取 EF_AD (6FAD) 判断 MNC 长度 (2位还是3位)
        val adRaw = selectAndReadBinary(ch, byteArrayOf(0x6F, 0xAD.toByte()), 4, log)
        val mcc = imsi.substring(0, 3)
        val (mncLen, fromEfAd) = UsimApduCodec.resolveMncLength(mcc, adRaw)
        if (!fromEfAd) {
            log("ℹ️ EF_AD 未提供 MNC 长度，按 MCC($mcc) 推断 MNC 长度=$mncLen")
        } else {
            log("✅ 从 EF_AD (6FAD) 读取到 MNC 长度=$mncLen")
        }

        val mnc = imsi.substring(3, 3 + mncLen)

        // 尝试从 USIM EF_SMSP (6F42) 读取短信中心号码 SMSC
        val smsc = readSmscFromEfSmsp(ch)
        if (!smsc.isNullOrBlank()) {
            log("✅ 从 EF_SMSP (6F42) 读取到 SMSC: $smsc")
        }

        // 尝试从 USIM EF_MSISDN (6F40) 读取本机号码（若卡内预置）
        val msisdn = readMsisdnFromEfMsisdn(ch)
        if (!msisdn.isNullOrBlank()) {
            log("✅ 从 EF_MSISDN (6F40) 读取到本机号码（号码省略）")
        } else {
            log("ℹ️ EF_MSISDN (6F40) 未预置本机号码")
        }

        // 若存在 ISIM，读取 EF_IMPI (6F02)、EF_DOMAIN (6F03)、EF_IMPU (6F04)
        var isimImpi: String? = null
        var isimDomain: String? = null
        var isimImpu: String? = null
        val iCh = isimChannel
        if (iCh != null) {
            isimImpi = readIsimTlvString(iCh, byteArrayOf(0x6F, 0x02), isRecordFile = false)
            isimDomain = readIsimTlvString(iCh, byteArrayOf(0x6F, 0x03), isRecordFile = false)
            isimImpu = readIsimTlvString(iCh, byteArrayOf(0x6F, 0x04), isRecordFile = true)
            if (!isimDomain.isNullOrBlank()) {
                log("✅ 从 ISIM 读取到 DOMAIN=$isimDomain")
            }
        }

        return SimProfileInfo(
            readerName = activeReaderName,
            imsi = imsi,
            mcc = mcc,
            mnc = mnc,
            mncLength = mncLen,
            hasIsim = iCh != null,
            isimImpi = isimImpi,
            isimDomain = isimDomain,
            isimImpu = isimImpu,
            smscNumber = smsc,
            msisdn = msisdn,
            usimAid = matchedUsimAid,
            isimAid = matchedIsimAid
        )
    }

    /**
     * ePDG EAP-AKA 鉴权（始终走 USIM）
     */
    @Synchronized
    override fun authenticateAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit): AkaAuthResult {
        val ch = usimChannel ?: return AkaAuthResult.Error("N/A", "", "USIM 通道未打开")
        return executeAuthenticate(ch, "USIM", rand, autn, log)
    }

    /**
     * IMS-AKA 鉴权（若存在 ISIM 则优先走 ISIM，否则自动回退到 USIM）
     */
    @Synchronized
    override fun authenticateImsAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit): AkaAuthResult {
        val iCh = isimChannel
        if (iCh != null) {
            val res = executeAuthenticate(iCh, "ISIM", rand, autn, log)
            if (res !is AkaAuthResult.Error) return res
            log("⚠️ ISIM 鉴权返回错误 (${res.sw})，自动回退尝试 USIM 鉴权...")
        }
        val uCh = usimChannel ?: return AkaAuthResult.Error("N/A", "", "USIM 通道未打开")
        return executeAuthenticate(uCh, "USIM", rand, autn, log)
    }

    /**
     * 通过 OMAPI 向 SIM 发送标准 ETSI TS 102 223 ENVELOPE (Event Download: Location Status)
     * 用于在飞行模式下向 Multi-IMSI 卡片模拟上报归属地基站 PLMN，触发切回本土主 IMSI（如 20404 -> 23487）。
     */
    @Synchronized
    override fun testSendLocationEnvelope(plmnDigits: String, log: (String) -> Unit) {
        val clean = plmnDigits.filter { it.isDigit() }
        if (clean.length !in 5..6) {
            log("❌ PLMN 格式无效: '$plmnDigits'（请输入 5 或 6 位数字，例如 23487 或 23415）")
            return
        }
        val mcc = clean.substring(0, 3)
        val mnc = clean.substring(3)
        val plmnBytes = encodePlmnBcd(mcc, mnc)

        log("========================================")
        log("📡 发送 STK ENVELOPE (Location Status)")
        log("目标 PLMN : $mcc-$mnc (BCD=${HexUtils.bytesToHex(plmnBytes)})")
        log("========================================")

        val ch = usimChannel ?: run {
            log("❌ USIM 通道未打开")
            return
        }

        // 1. 发送前先读取当前 EF_IMSI 与 EF_LOCI
        val beforeImsi = selectAndReadBinary(ch, byteArrayOf(0x6F, 0x07), 9, log)?.let { decodeImsi(it) }
        log("发送前 EF_IMSI : ${beforeImsi?.let { maskImsiForLog(it) } ?: "(读取失败)"}")
        val lociRaw = selectAndReadBinary(ch, byteArrayOf(0x6F, 0x7E), 11, log)
        if (lociRaw != null && lociRaw.size >= 11) {
            val lociPlmn = decodePlmnBcd(lociRaw, 4)
            val updStatus = lociRaw[10].toInt() and 0xFF
            log("发送前 EF_LOCI : 已读取 (PLMN=$lociPlmn, status=$updStatus)")
        } else {
            log("发送前 EF_LOCI : (未读到或不支持)")
        }

        // 2. 构造标准 ETSI TS 102 223 ENVELOPE (Event Download: Location Status = Normal Service)
        val envelopeApdu = byteArrayOf(
            0x80.toByte(), 0xC2.toByte(), 0x00, 0x00, 0x13,
            0xD6.toByte(), 0x11,
            0x99.toByte(), 0x01, 0x03,             // Event list: Location status (0x03)
            0x82.toByte(), 0x02, 0x82.toByte(), 0x81.toByte(), // Device IDs: ME -> UICC
            0x9B.toByte(), 0x01, 0x00,             // Location status: Normal service (0x00)
            0x93.toByte(), 0x05,                   // Location info: PLMN(3B) + LAC(2B)
            plmnBytes[0], plmnBytes[1], plmnBytes[2],
            0x00, 0x01
        )
        log("构造 ENVELOPE APDU (${envelopeApdu.size}B)")

        // 3. 尝试方式 A：通过 Basic Channel (Channel 0) 发送（规范要求）
        val sess = session
        if (sess != null) {
            log("\n>>> [尝试 A] openBasicChannel(null) -> Channel 0 发送 ENVELOPE...")
            var basicCh: Channel? = null
            try {
                basicCh = sess.openBasicChannel(null)
                if (basicCh == null) {
                    log("⚠️ openBasicChannel 返回 null（当前系统/ROM 未对第三方应用开放 Channel 0）")
                } else {
                    log("✅ 成功打开 Basic Channel (Channel 0)！")
                    val resp = basicCh.transmit(envelopeApdu)
                    val sw = HexUtils.getStatusWord(resp)
                    log("<<< Basic Channel 响应: SW=$sw（响应内容省略）")
                    tryFetchIfProactive(basicCh, sw, "Basic Channel", log)
                }
            } catch (e: SecurityException) {
                log("⚠️ Basic Channel 被 OMAPI 拦截 (SecurityException): ${e.message}")
            } catch (e: Throwable) {
                log("⚠️ Basic Channel 异常 (${e.javaClass.simpleName}): ${e.message}")
            } finally {
                try { basicCh?.close() } catch (_: Throwable) {}
            }
        }

        // 4. 尝试方式 B：通过已打开的 USIM 逻辑通道发送（OMAPI 自动映射 CLA 通道号）
        log("\n>>> [尝试 B] 通过 USIM 逻辑通道发送 ENVELOPE...")
        try {
            val resp = ch.transmit(envelopeApdu)
            val sw = HexUtils.getStatusWord(resp)
            log("<<< 逻辑通道响应: SW=$sw（响应内容省略）")
            tryFetchIfProactive(ch, sw, "逻辑通道", log)
        } catch (e: SecurityException) {
            log("⚠️ 逻辑通道发送 ENVELOPE 被 OMAPI 拦截 (SecurityException): ${e.message}")
        } catch (e: Throwable) {
            log("⚠️ 逻辑通道发送 ENVELOPE 异常 (${e.javaClass.simpleName}): ${e.message}")
        }

        // 5. 发送后复查 EF_IMSI 与 EF_SMSP 是否变化
        log("\n>>> [复查] 重新读取 EF_IMSI 与 EF_SMSP...")
        val afterImsi = selectAndReadBinary(ch, byteArrayOf(0x6F, 0x07), 9, log)?.let { decodeImsi(it) }
        val afterSmsc = readSmscFromEfSmsp(ch)
        log("发送后 EF_IMSI : ${afterImsi?.let { maskImsiForLog(it) } ?: "(读取失败)"}")
        log("发送后 EF_SMSP : ${afterSmsc ?: "(未读到)"}")
        if (beforeImsi != null && afterImsi != null && beforeImsi != afterImsi) {
            log("🎉 检测到活动 IMSI 已发生变化！")
        } else {
            log("ℹ️ 活动 IMSI 暂未立即变化（若 SW=91XX 可在飞行模式下重启/切换 Profile 复查）")
        }
    }

    private fun tryFetchIfProactive(ch: Channel, sw: String, tag: String, log: (String) -> Unit) {
        if (sw.length == 4 && sw.startsWith("91", ignoreCase = true)) {
            val fetchLen = sw.substring(2, 4).toIntOrNull(16) ?: return
            log("✨ $tag 返回 $sw（SIM 卡挂起了 ${fetchLen}B STK 主动式指令），尝试 FETCH...")
            try {
                val fetchApdu = byteArrayOf(0x80.toByte(), 0x12, 0x00, 0x00, fetchLen.toByte())
                val fetchResp = ch.transmit(fetchApdu)
                val fetchSw = HexUtils.getStatusWord(fetchResp)
                log("<<< FETCH 响应: SW=$fetchSw（响应内容省略）")
            } catch (e: Throwable) {
                log("⚠️ FETCH 异常 (${e.javaClass.simpleName}): ${e.message}")
            }
        }
    }

    private fun encodePlmnBcd(mcc: String, mnc: String): ByteArray =
        UsimApduCodec.encodePlmnBcd(mcc, mnc)

    private fun decodePlmnBcd(data: ByteArray, offset: Int): String =
        UsimApduCodec.decodePlmnBcd(data, offset)

    private fun maskImsiForLog(imsi: String): String =
        UsimApduCodec.maskImsiForLog(imsi)

    private fun executeAuthenticate(
        ch: Channel,
        tagLabel: String,
        rand: ByteArray,
        autn: ByteArray,
        log: (String) -> Unit
    ): AkaAuthResult {
        if (rand.size != 16 || autn.size != 16) {
            return AkaAuthResult.Error("N/A", "", "RAND/AUTN 长度非法: ${rand.size}/${autn.size}")
        }
        val apdu = UsimApduCodec.buildAuthenticateApdu(rand, autn)
        val resp = try {
            transmitWithAutoGetResponse(ch, apdu)
        } catch (e: Throwable) {
            return AkaAuthResult.Error("IO", "", "$tagLabel 鉴权通道异常: ${e.message ?: e.javaClass.simpleName}")
        }
        return UsimApduCodec.parseAuthenticateResponse(resp, tagLabel, log)
    }

    private fun readIsimTlvString(ch: Channel, fileId: ByteArray, isRecordFile: Boolean): String? {
        return try {
            if (!selectFile(ch, fileId)) return null
            val raw = if (isRecordFile) {
                readRecord(ch, 1)
            } else {
                readBinaryAuto(ch, 128)
            } ?: return null
            UsimApduCodec.decodeIsimTlvString(raw)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readSmscFromEfSmsp(ch: Channel): String? {
        return try {
            if (!selectFile(ch, byteArrayOf(0x6F, 0x42))) return null
            val rec = readRecord(ch, 1) ?: return null
            UsimApduCodec.decodeSmscFromEfSmsp(rec)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readMsisdnFromEfMsisdn(ch: Channel): String? {
        return try {
            if (!selectFile(ch, byteArrayOf(0x6F, 0x40))) return null
            val rec = readRecord(ch, 1) ?: return null
            UsimApduCodec.decodeMsisdnFromEfMsisdn(rec)
        } catch (_: Throwable) {
            null
        }
    }

    private fun selectFile(ch: Channel, fileId: ByteArray): Boolean {
        val selectAttempts = listOf(
            byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x04, 0x02, fileId[0], fileId[1]),
            byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, fileId[0], fileId[1]),
            byteArrayOf(0x00, 0xA4.toByte(), 0x08, 0x04, 0x02, fileId[0], fileId[1])
        )
        for (sel in selectAttempts) {
            try {
                val r = transmitWithAutoGetResponse(ch, sel)
                if (UsimApduCodec.isSuccessSw(HexUtils.getStatusWord(r))) return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    private fun readRecord(ch: Channel, recordNum: Int): ByteArray? {
        var resp = transmitWithAutoGetResponse(ch, byteArrayOf(0x00, 0xB2.toByte(), recordNum.toByte(), 0x04, 0x00))
        var sw = HexUtils.getStatusWord(resp)
        if (sw.startsWith("6C") && resp.size >= 2) {
            val le = resp[resp.size - 1]
            resp = transmitWithAutoGetResponse(ch, byteArrayOf(0x00, 0xB2.toByte(), recordNum.toByte(), 0x04, le))
            sw = HexUtils.getStatusWord(resp)
        }
        if (!UsimApduCodec.isSuccessSw(sw) || resp.size <= 2) return null
        return resp.copyOfRange(0, resp.size - 2)
    }

    private fun readBinaryAuto(ch: Channel, maxLen: Int): ByteArray? {
        var resp = transmitWithAutoGetResponse(ch, byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, maxLen.toByte()))
        var sw = HexUtils.getStatusWord(resp)
        if (sw.startsWith("6C") && resp.size >= 2) {
            val le = resp[resp.size - 1]
            resp = transmitWithAutoGetResponse(ch, byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, le))
            sw = HexUtils.getStatusWord(resp)
        }
        if (!UsimApduCodec.isSuccessSw(sw) || resp.size <= 2) return null
        return resp.copyOfRange(0, resp.size - 2)
    }

    private fun selectAndReadBinary(
        ch: Channel,
        fileId: ByteArray,
        expectedLen: Int,
        log: (String) -> Unit
    ): ByteArray? {
        if (!selectFile(ch, fileId)) return null
        val res = readBinaryAuto(ch, expectedLen)
        if (res == null) {
            log("⚠️ READ BINARY ${HexUtils.bytesToHex(fileId)} 失败")
        }
        return res
    }

    private fun transmitWithAutoGetResponse(ch: Channel, apdu: ByteArray): ByteArray {
        var resp = ch.transmit(apdu)
        if (resp.size < 2 || resp[resp.size - 2] != 0x61.toByte()) return resp
        val combined = ByteArrayOutputStream()
        var steps = 0
        while (resp.size >= 2 && resp[resp.size - 2] == 0x61.toByte() && steps < 8) {
            if (resp.size > 2) combined.write(resp, 0, resp.size - 2)
            val le = resp[resp.size - 1]
            resp = ch.transmit(byteArrayOf(0x00, 0xC0.toByte(), 0x00, 0x00, le))
            steps++
        }
        if (resp.size >= 2) {
            combined.write(resp, 0, resp.size - 2)
            combined.write(resp, resp.size - 2, 2)
            return combined.toByteArray()
        }
        return resp
    }

    private fun decodeImsi(raw: ByteArray): String = UsimApduCodec.decodeImsi(raw)

    @Synchronized
    override fun close() {
        try { isimChannel?.close() } catch (_: Throwable) {}
        try { usimChannel?.close() } catch (_: Throwable) {}
        try { session?.closeChannels() } catch (_: Throwable) {}
        try { session?.close() } catch (_: Throwable) {}
        try { seService?.shutdown() } catch (_: Throwable) {}
        try { executor?.shutdownNow() } catch (_: Throwable) {}
        isimChannel = null
        usimChannel = null
        session = null
        seService = null
        executor = null
        activeReaderName = ""
        matchedUsimAid = ""
        matchedIsimAid = ""
    }
}
