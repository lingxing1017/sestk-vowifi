package com.furwolf.openvowifi.service

import com.furwolf.openvowifi.data.CallLogRepository
import com.furwolf.openvowifi.data.SmsRepository
import com.furwolf.openvowifi.ike.IkeV2EpdgClient
import com.furwolf.openvowifi.ims.ImsPhoneLabelResolver
import com.furwolf.openvowifi.ims.ImsSipClient
import com.furwolf.openvowifi.ims.Sms3gppCodec
import com.furwolf.openvowifi.media.RtpAudioEngine
import com.furwolf.openvowifi.sim.OmapiSlotSelector
import com.furwolf.openvowifi.sim.UsimClient
import com.furwolf.openvowifi.sim.UsimClientFactory
import com.furwolf.openvowifi.sim.UsimConnectFailure
import com.furwolf.openvowifi.tunnel.EspTunnel
import com.furwolf.openvowifi.ui.MainActivity
import com.furwolf.openvowifi.util.DiagnosticLog

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import me.sestk.vowifi.R

/**
 * VoWiFi 短信前台保活服务：
 * - 将 OMAPI / EspTunnel / ImsSipClient 生命周期独立于 Activity，锁屏/切后台持续在线
 * - 自动拼接长短信 (Multipart SMS UDH 0x00 / 0x08，含 15 秒残片兜底防丢信)
 * - 自动持久化到 SQLite，并在系统通知栏弹窗提醒（支持一键复制验证码）
 */
class VoWiFiForegroundService : Service() {

    enum class ConnState { OFFLINE, CONNECTING, ONLINE }

    interface Listener {
        fun onStateChanged(state: ConnState, statusText: String, phoneLabel: String)
        fun onLogAppended(line: String)
        fun onSmsDataChanged()
        fun onCallLogsChanged()
        fun onCallStateChanged(call: ImsSipClient.ActiveCallInfo?)
        fun onCallEnded(reason: String)
    }

    companion object {
        const val ACTION_START = "me.sestk.vowifi.ACTION_START"
        const val ACTION_STOP = "me.sestk.vowifi.ACTION_STOP"
        const val ACTION_COPY_OTP = "me.sestk.vowifi.ACTION_COPY_OTP"
        const val ACTION_ANSWER_CALL = "me.sestk.vowifi.ACTION_ANSWER_CALL"
        const val ACTION_HANGUP_CALL = "me.sestk.vowifi.ACTION_HANGUP_CALL"

        const val EXTRA_OTP = "extra_otp"
        const val EXTRA_OPEN_PEER = "extra_open_peer"
        const val EXTRA_OPEN_CALL = "extra_open_call"
        const val EXTRA_NOTIF_ID = "extra_notif_id"
        const val EXTRA_CALL_ID = "extra_call_id"
        const val EXTRA_CALL_ACTION_TOKEN = "extra_call_action_token"

        private const val CHANNEL_STATUS = "vowifi_status"
        private const val CHANNEL_SMS = "vowifi_sms"
        private const val CHANNEL_CALL_LEGACY = "vowifi_call"
        private const val CHANNEL_CALL = "vowifi_call_v2"
        private const val GROUP_KEY_SMS = "me.sestk.vowifi.GROUP_SMS"
        private const val NOTIF_ID_FG = 1001
        private const val NOTIF_ID_INCOMING_CALL = 1002
        private const val NOTIF_ID_SMS_SUMMARY = 1999

        private fun smsNotifIdForPeer(peer: String): Int =
            2000 + (SmsRepository.normalizePeer(peer).hashCode() and 0x1FFF)

        private val listeners = CopyOnWriteArraySet<Listener>()
        private val logLock = Any()
        private val logLines = ArrayDeque<String>(600)

        @Volatile var instance: VoWiFiForegroundService? = null
            private set
        @Volatile var currentState: ConnState = ConnState.OFFLINE
            private set
        @Volatile var currentStatusText: String = "未上线"
            private set
        @Volatile var currentPhoneLabel: String = ""
            private set
        @Volatile var currentActiveReader: String = ""
            private set
        @Volatile var currentLearnedSmsc: String? = null
            private set
        @Volatile var currentCall: ImsSipClient.ActiveCallInfo? = null
            private set
        @Volatile var lastErrorText: String? = null
            private set
        @Volatile var logSeq: Long = 0L
            private set

        fun dismissLastError() {
            lastErrorText = null
        }

        fun addListener(l: Listener) {
            listeners.add(l)
        }

        fun removeListener(l: Listener) {
            listeners.remove(l)
        }

        fun getLogSnapshot(): String = synchronized(logLock) {
            logLines.joinToString("\n")
        }

        fun getLogLinesSnapshot(): List<String> = synchronized(logLock) {
            logLines.toList()
        }

        fun getLogLinesSnapshotWithSeq(): Pair<List<String>, Long> = synchronized(logLock) {
            logLines.toList() to logSeq
        }

        fun clearLogs() {
            synchronized(logLock) {
                logLines.clear()
                logSeq++
            }
        }

        fun appendGlobalLog(line: String) {
            val display = DiagnosticLog.forDisplay(line)
            synchronized(logLock) {
                if (logLines.size >= 800) logLines.removeFirst()
                logLines.addLast(display)
                logSeq++
            }
            for (l in listeners) l.onLogAppended(display)
        }

        fun startOnline(context: Context) {
            val intent = Intent(context, VoWiFiForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopOnline(context: Context) {
            val intent = Intent(context, VoWiFiForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private lateinit var repo: SmsRepository
    private lateinit var callLogRepo: CallLogRepository
    private lateinit var notifManager: NotificationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    private data class OnlineSession(
        val usim: UsimClient,
        val tunnel: EspTunnel,
        val sip: ImsSipClient
    ) {
        fun close() {
            runCatching { sip.close() }
            runCatching { tunnel.close() }
            runCatching { usim.close() }
        }
    }

    // 生命周期切换只在主线程写入，连接线程用代次校验结果/回调是否仍属于当前会话。
    private val connectionIo = Executors.newSingleThreadExecutor { task ->
        Thread(task, "SESTK-Connection").apply { isDaemon = true }
    }
    private val dbIo = Executors.newSingleThreadExecutor { task ->
        Thread(task, "SESTK-DbIo").apply { isDaemon = true }
    }
    private val retryBudget = ReconnectBudget()
    @Volatile private var connectionEpoch = 0L
    @Volatile private var wantsOnline = false
    private var connectFuture: Future<*>? = null
    private var retryTask: Runnable? = null
    @Volatile private var activeSession: OnlineSession? = null
    private val activeSip get() = activeSession?.sip

    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private var observedNetwork: Network? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val checkDefaultNetwork = Runnable {
        val next = connectivity?.activeNetwork
        val previous = observedNetwork
        observedNetwork = next
        if (next != previous && wantsOnline && (activeSession != null || connectFuture != null)) {
            retryConnection(if (next == null) "默认网络已断开" else "默认网络已切换")
        }
    }

    private data class IncomingAction(val callId: String, val token: String)
    @Volatile private var incomingAction: IncomingAction? = null

    @Volatile private var activeRingtone: Ringtone? = null
    @Volatile private var activeRingbackTone: ToneGenerator? = null

    // 长短信分片拼接缓存（有界 + 停服/断线时统一清理）
    private data class MultipartBuffer(
        val sender: String,
        val totalParts: Int,
        val parts: TreeMap<Int, String> = TreeMap(),
        var flushFuture: ScheduledFuture<*>? = null
    )
    private val multipartMap = LinkedHashMap<String, MultipartBuffer>()

    override fun onCreate() {
        super.onCreate()
        instance = this
        repo = SmsRepository.getInstance(this)
        callLogRepo = CallLogRepository.getInstance(this)
        dbIo.execute {
            runCatching {
                repo.getTotalUnreadCount()
                if (wantsOnline) mainHandler.post { refreshForegroundNotification() }
            }
        }
        notifManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannels()
        observeDefaultNetwork()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_COPY_OTP -> {
                val otp = intent.getStringExtra(EXTRA_OTP)
                val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)
                val openPeer = intent.getStringExtra(EXTRA_OPEN_PEER)
                if (!otp.isNullOrBlank()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = ClipData.newPlainText("OTP", otp)
                    clip.description.extras = android.os.PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    cm.setPrimaryClip(clip)
                    toast("已复制验证码")
                    if (notifId > 0) notifManager.cancel(notifId)
                    if (!openPeer.isNullOrBlank()) {
                        dbIo.execute {
                            runCatching {
                                repo.markConversationRead(openPeer)
                                notifySmsChanged()
                                mainHandler.post { refreshForegroundNotification() }
                            }
                        }
                    }
                }
                if (currentState == ConnState.OFFLINE) stopSelf()
                return START_NOT_STICKY
            }

            ACTION_STOP -> {
                val label = if (currentState == ConnState.CONNECTING) "已取消连接" else "未上线"
                lastErrorText = null
                appendGlobalLog("🔌 ${if (label == "已取消连接") label else "已主动断开 SESTK VoWiFi"}")
                endSession(label, errorReason = null)
            }

            ACTION_HANGUP_CALL -> {
                val callId = intent.getStringExtra(EXTRA_CALL_ID)
                val token = intent.getStringExtra(EXTRA_CALL_ACTION_TOKEN)
                if (callId != null && token != null && isIncomingNotificationCurrent(callId, token)) {
                    hangupCall(callId, notificationToken = token)
                }
                if (!wantsOnline) stopSelf()
            }

            ACTION_START -> {
                if (wantsOnline) return START_NOT_STICKY
                lastErrorText = null
                if (!setForegroundTypes("正在连接 ePDG…", microphone = false)) {
                    endSession("系统未允许启动前台服务", errorReason = "系统未允许启动前台服务")
                    return START_NOT_STICKY
                }
                retryBudget.reset()
                clearLogs()
                wantsOnline = true
                connectAsync(++connectionEpoch)
            }

            else -> if (!wantsOnline) stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        networkCallback?.let { cb -> runCatching { connectivity?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        mainHandler.removeCallbacks(checkDefaultNetwork)
        invalidateSession()
        if (instance === this && currentState != ConnState.OFFLINE) {
            updateState(ConnState.OFFLINE, "服务已停止", "")
        }
        scheduler.shutdownNow()
        connectionIo.shutdown()
        dbIo.shutdown()
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun sendSmsAsync(
        destNumber: String,
        text: String,
        smscOverride: String = "",
        resendMessageId: Long? = null
    ) {
        val sip = activeSip
        if (sip == null || !sip.isRegistered) {
            if (listeners.isEmpty()) {
                mainHandler.post { Toast.makeText(applicationContext, "VoWiFi 尚未上线", Toast.LENGTH_SHORT).show() }
            }
            return
        }

        val normalizedPeer = SmsRepository.normalizePeer(destNumber)

        Thread({
            val wl = acquireShortWakeLock("VoWiFiSendSms", 15_000L)
            var msgId = -1L
            try {
                msgId = if (resendMessageId != null && repo.markOutgoingResending(resendMessageId)) {
                    resendMessageId
                } else {
                    repo.insertOutgoing(normalizedPeer, text)
                }
                notifySmsChanged()
                val cfg = repo.loadConfig()
                val smsc = smscOverride.trim().ifEmpty { cfg.smscOverride }.ifEmpty { currentLearnedSmsc ?: "" }
                val res = sip.sendSms(normalizedPeer, text, smsc)
                val failReason = if (res.accepted) {
                    ""
                } else {
                    DiagnosticLog.forDisplay(res.error.trim().ifEmpty { "短信中心未确认" })
                }
                if (msgId >= 0L) {
                    repo.updateOutgoingSubmitted(msgId, res.lastRpMr, res.accepted, failReason)
                    notifySmsChanged()
                }
                if (!res.accepted && failReason.isNotBlank() && listeners.isEmpty()) {
                    mainHandler.post {
                        Toast.makeText(applicationContext, "发送失败: $failReason", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Throwable) {
                val err = DiagnosticLog.forDisplay(e.message?.take(120) ?: e.javaClass.simpleName)
                appendGlobalLog("❌ 发送短信异常: $err")
                if (msgId >= 0L) {
                    repo.updateOutgoingSubmitted(msgId, -1, false, err)
                    notifySmsChanged()
                }
            } finally {
                releaseWakeLock(wl)
            }
        }, "VoWiFi-SendSms").apply { isDaemon = true; start() }
    }

    fun placeCall(destNumber: String) {
        val session = activeSession
        if (session == null || !session.sip.isRegistered) {
            toast("SESTK VoWiFi 尚未上线")
            return
        }
        val sip = session.sip
        if (sip.getActiveCallInfo() != null || !enableCallMicrophone()) return
        Thread({
            try {
                sip.placeCall(destNumber) { localRtpPort ->
                    RtpAudioEngine(applicationContext, session.tunnel, localRtpPort, ::appendGlobalLog)
                }
            } catch (e: Exception) {
                appendGlobalLog("⚠️ 拨出失败：${e.javaClass.simpleName}")
                toast("拨号未成功，请查看日志")
            } finally {
                resetMicrophoneIfIdle(session)
            }
        }, "SESTK-CallOut").start()
    }

    fun isIncomingNotificationCurrent(callId: String, token: String): Boolean =
        incomingAction == IncomingAction(callId, token) && hasIncomingCall(callId)

    fun hasIncomingCall(callId: String): Boolean = activeSip?.getActiveCallInfo()?.let {
        it.callId == callId && it.state == ImsSipClient.CallState.INCOMING_RINGING
    } == true

    fun answerCall(callId: String, notificationToken: String? = null) {
        val session = activeSession ?: return
        fun stillRinging(): Boolean = activeSession === session && if (notificationToken == null) {
            hasIncomingCall(callId)
        } else {
            isIncomingNotificationCurrent(callId, notificationToken)
        }
        if (!stillRinging() || !enableCallMicrophone()) return
        Thread({
            try {
                if (!stillRinging()) return@Thread
                session.sip.answerIncomingCall(callId) { localRtpPort ->
                    RtpAudioEngine(applicationContext, session.tunnel, localRtpPort, ::appendGlobalLog)
                }
            } catch (e: Exception) {
                appendGlobalLog("⚠️ 接听失败：${e.javaClass.simpleName}")
                toast("接听未成功，请查看日志")
            } finally {
                resetMicrophoneIfIdle(session)
            }
        }, "SESTK-CallAnswer").start()
    }

    fun hangupCall(callId: String, notificationToken: String? = null) {
        val sip = activeSip ?: return
        Thread({
            try {
                if (notificationToken != null && !isIncomingNotificationCurrent(callId, notificationToken)) return@Thread
                sip.hangupOrRejectCall(callId, requireRinging = notificationToken != null)
            } catch (e: Exception) {
                appendGlobalLog("⚠️ 结束通话时信令连接失效：${e.javaClass.simpleName}")
            }
        }, "SESTK-CallHangup").start()
    }

    private fun enableCallMicrophone(): Boolean {
        if (setForegroundTypes(currentStatusText, microphone = true)) return true
        appendGlobalLog("⚠️ 麦克风前台权限未就绪，未接听或拨出")
        toast("请打开 SESTK VoWiFi 并允许麦克风，再接听或拨出")
        return false
    }

    private fun resetMicrophoneIfIdle(session: OnlineSession) {
        mainHandler.post {
            if (activeSession !== session) return@post
            val call = session.sip.getActiveCallInfo()
            if (call == null || call.state == ImsSipClient.CallState.INCOMING_RINGING) {
                setForegroundTypes(currentStatusText, microphone = false)
            }
        }
    }

    fun sendDtmf(digit: Char) {
        activeSip?.sendDtmf(digit)
    }

    fun toggleMute(): Boolean {
        val sip = activeSip ?: return false
        val next = !sip.isCallMuted()
        sip.setCallMuted(next)
        return next
    }

    fun isMuted(): Boolean = activeSip?.isCallMuted() == true

    fun toggleSpeaker(): Boolean {
        val sip = activeSip ?: return false
        val next = !sip.isCallSpeakerOn()
        sip.setCallSpeaker(next)
        return next
    }

    fun isSpeakerOn(): Boolean = activeSip?.isCallSpeakerOn() == true

    fun refreshForegroundNotification() {
        if (currentState != ConnState.OFFLINE) {
            notifManager.notify(NOTIF_ID_FG, buildStatusNotification(currentStatusText))
        }
    }

    private fun observeDefaultNetwork() {
        val manager = connectivity ?: return
        observedNetwork = manager.activeNetwork
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleSample()
            override fun onLost(network: Network) = scheduleSample()

            private fun scheduleSample() {
                // Network switches can emit both lost and available; sample the settled default once.
                mainHandler.removeCallbacks(checkDefaultNetwork)
                mainHandler.postDelayed(checkDefaultNetwork, 600L)
            }
        }
        try {
            manager.registerDefaultNetworkCallback(cb, mainHandler)
            networkCallback = cb
        } catch (e: RuntimeException) {
            appendGlobalLog("ℹ️ 默认网络监听不可用：${e.javaClass.simpleName}；仍监测隧道和 IMS 失效")
        }
    }

    private fun isCurrent(epoch: Long): Boolean = wantsOnline && connectionEpoch == epoch

    private fun connectAsync(epoch: Long) {
        if (!isCurrent(epoch)) return
        showConnecting("正在连接 ePDG…")
        connectFuture = connectionIo.submit(Runnable {
            val wl = acquireShortWakeLock("connect", 30_000L)
            var usim: UsimClient? = null
            var tunnel: EspTunnel? = null
            var sip: ImsSipClient? = null
            var live: IkeV2EpdgClient.LiveEpdgTunnel? = null
            var handedOff = false
            fun ensureCurrent() {
                if (!isCurrent(epoch) || Thread.currentThread().isInterrupted) throw InterruptedException()
            }
            val emit: (String) -> Unit = { line -> if (isCurrent(epoch)) appendGlobalLog(line) }
            try {
                ensureCurrent()
                val cfg = repo.loadConfig()
                val isUsb = UsimClientFactory.isUsbMode(cfg.readerMode)
                emit(if (isUsb) "══ SESTK VoWiFi · 开始连接 (USB OTG 读卡器) ══" else "══ SESTK VoWiFi · 开始连接 ══")
                val sim = UsimClientFactory.create(applicationContext, cfg.readerMode).also { usim = it }
                val targetReader = if (isUsb) null else cfg.preferredSimReader.ifBlank { null }
                check(
                    sim.connect(
                        preferredReader = targetReader,
                        usimAidOverride = cfg.usimAidOverride,
                        isimAidOverride = cfg.isimAidOverride,
                        log = emit
                    )
                ) {
                    if (isUsb) {
                        "USB OTG 读卡器连接失败；请检查手机 OTG 开关、读卡器连接、USB 授权及 SIM 卡接触"
                    } else if (!targetReader.isNullOrBlank()) {
                        val slotText = OmapiSlotSelector.formatSlotWithReader(targetReader)
                        if (sim.lastConnectFailure == UsimConnectFailure.PREFERRED_SLOT_ABSENT) {
                            "未检测到${slotText}，请检查插卡或切换卡槽"
                        } else {
                            "$slotText OMAPI 连接失败；请检查完整 USIM AID 配置和 STK 工具箱中的 ARA-M 指纹"
                        }
                    } else {
                        "OMAPI 连接失败；请检查卡槽、完整 USIM AID 配置和 STK 工具箱中的 ARA-M 指纹"
                    }
                }
                ensureCurrent()
                val profile = checkNotNull(sim.readProfileInfo(emit)) {
                    if (isUsb) "无法读取 USB 读卡器中的 SIM 卡信息" else "无法读取当前 SIM / eSIM 卡信息"
                }
                ensureCurrent()
                val epdg = IkeV2EpdgClient().connectAndAcquireImsConfig(
                    usimClient = sim,
                    profile = profile,
                    epdgHostOverride = cfg.epdgOverride,
                    apn = cfg.apn,
                    naiOverride = cfg.naiOverride,
                    socks5Proxy = cfg.toSocks5ProxyConfig(),
                    keepAlive = true,
                    log = emit
                )
                live = epdg.liveTunnel
                ensureCurrent()
                val liveTunnel = live
                check(epdg.success && liveTunnel != null) {
                    "ePDG 建链失败：${epdg.failureReason.orEmpty().ifBlank { "没有可用隧道" }}"
                }
                onCurrent(epoch) { showConnecting("ePDG 已连通，正在注册 IMS…") }
                val esp = EspTunnel(liveTunnel, emit).also { tunnel = it }
                esp.onTunnelBroken = { reason -> onCurrent(epoch) { retryConnection(reason) } }
                val client = ImsSipClient(
                    tunnel = esp,
                    usimClient = sim,
                    profile = profile,
                    log = emit,
                    onSmsReceived = { sms -> if (isCurrent(epoch)) handleIncomingMtSms(sms) },
                    onRpDeliveryReport = { rpMr, ok, cause ->
                        if (isCurrent(epoch)) {
                            val failReason = if (ok) "" else SmsRepository.formatRpErrorCause(cause)
                            repo.updateDeliveryByRpMr(rpMr, ok, failReason)
                            notifySmsChanged()
                        }
                    },
                    callListener = object : ImsSipClient.CallEventListener {
                        override fun onCallStateChanged(info: ImsSipClient.ActiveCallInfo?) =
                            onCurrent(epoch) { handleCallStateChanged(info) }

                        override fun onCallEnded(reason: String) = onCurrent(epoch) {
                            recordEndedCall(reason)
                            dismissIncomingCall()
                            setForegroundTypes(currentStatusText, microphone = false)
                            for (l in listeners) l.onCallEnded(reason)
                        }

                        override fun onEarlyMediaStarted() = onCurrent(epoch) { stopRingbackTone() }
                    },
                    onRegistrationLost = { reason -> onCurrent(epoch) { retryConnection(reason) } }
                ).also { sip = it }
                esp.start()
                ensureCurrent()
                check(client.register()) { "IMS SIP 注册失败，请查看日志" }
                ensureCurrent()

                val session = OnlineSession(sim, esp, client)
                val label = ImsPhoneLabelResolver.resolve(client.associatedUris, profile)
                handedOff = mainHandler.post {
                    if (!isCurrent(epoch)) {
                        closeSessionAsync(session)
                    } else {
                        connectFuture = null
                        activeSession = session
                        currentActiveReader = sim.activeReaderName
                        currentLearnedSmsc = client.learnedSmsc ?: profile.smscNumber
                        retryBudget.connected(SystemClock.elapsedRealtime())
                        lastErrorText = null
                        updateState(ConnState.ONLINE, "IMS 已在线", label)
                        refreshForegroundNotification()
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (e: Exception) {
                val reason = DiagnosticLog.forDisplay(e.message?.take(200) ?: "连接异常：${e.javaClass.simpleName}")
                emit("❌ $reason")
                onCurrent(epoch) {
                    if (retryBudget.hasRetried) retryConnection(reason) else endSession(reason, errorReason = reason)
                }
            } finally {
                if (!handedOff) {
                    runCatching { sip?.close() }
                    runCatching { tunnel?.close() }
                    if (tunnel == null) runCatching { live?.transport?.close() }
                    runCatching { usim?.close() }
                }
                releaseWakeLock(wl)
            }
        })
    }

    private fun onCurrent(epoch: Long, action: () -> Unit) {
        mainHandler.post { if (isCurrent(epoch)) action() }
    }

    private fun showConnecting(status: String) {
        updateState(ConnState.CONNECTING, status, "")
        refreshForegroundNotification()
    }

    private fun retryConnection(reason: String) {
        val retry = retryBudget.disconnected(SystemClock.elapsedRealtime())
        if (retry == null) {
            appendGlobalLog("❌ 自动重连次数已用完，可检查网络后手动上线")
            endSession("重连未成功 · 请检查网络后重试", errorReason = "重连未成功 · 请检查网络后重试")
            return
        }
        invalidateSession()
        wantsOnline = true
        val epoch = connectionEpoch
        val status = "连接中断 · ${retry.delayMs / 1000} 秒后重试（${retry.number}/${retry.limit}）"
        appendGlobalLog("↻ $reason · $status")
        showConnecting(status)
        retryTask = Runnable {
            retryTask = null
            if (isCurrent(epoch)) connectAsync(epoch)
        }.also { mainHandler.postDelayed(it, retry.delayMs) }
    }

    private fun handleIncomingMtSms(mtSms: Sms3gppCodec.DecodedRpMessage.MtSms) {
        if (mtSms.smsc.isNotBlank()) {
            currentLearnedSmsc = mtSms.smsc
        }
        val concat = mtSms.concat
        if (concat == null || concat.totalParts <= 1) {
            commitIncomingSms(mtSms.sender, mtSms.text)
            return
        }

        // 长短信分片重组
        if (concat.totalParts !in 1..255 || concat.partSeq !in 1..concat.totalParts) {
            appendGlobalLog("⚠️ 收到异常长短信分片头 [${concat.partSeq}/${concat.totalParts}]，按普通短信保存")
            commitIncomingSms(mtSms.sender, mtSms.text)
            return
        }
        val key = "${mtSms.sender}|${concat.refNum}|${concat.totalParts}"
        var completedText: String? = null
        synchronized(multipartMap) {
            if (!multipartMap.containsKey(key) && multipartMap.size >= 64) {
                val oldestKey = multipartMap.keys.firstOrNull()
                if (oldestKey != null) {
                    multipartMap.remove(oldestKey)?.flushFuture?.cancel(false)
                }
            }
            val buf = multipartMap.getOrPut(key) {
                MultipartBuffer(mtSms.sender, concat.totalParts)
            }
            buf.parts[concat.partSeq] = mtSms.text
            appendGlobalLog("🧩 收到长短信分片 [${concat.partSeq}/${concat.totalParts}] (ref=${concat.refNum})")

            if (buf.parts.size >= buf.totalParts) {
                buf.flushFuture?.cancel(false)
                multipartMap.remove(key)
                completedText = (1..buf.totalParts).joinToString("") { buf.parts[it] ?: "" }
            } else {
                // 15 秒兜底：如果个别分片丢失，仍把已收到的拼起来，避免整条短信消失
                buf.flushFuture?.cancel(false)
                buf.flushFuture = try {
                    scheduler.schedule({
                        var partial: String? = null
                        synchronized(multipartMap) {
                            val b = multipartMap.remove(key)
                            if (b != null && b.parts.isNotEmpty()) {
                                partial = b.parts.values.joinToString("")
                            }
                        }
                        partial?.let {
                            appendGlobalLog("⚠️ 长短信分片超时未收齐，已保存已收到的分片")
                            commitIncomingSms(mtSms.sender, it)
                        }
                    }, 15, TimeUnit.SECONDS)
                } catch (_: RejectedExecutionException) {
                    null
                }
            }
        }

        completedText?.let { fullText ->
            appendGlobalLog("✅ 长短信拼接完成 (${concat.totalParts} 片, 共 ${fullText.length} 字)")
            commitIncomingSms(mtSms.sender, fullText)
        }
    }

    private fun commitIncomingSms(rawSender: String, body: String) {
        val wl = acquireShortWakeLock("VoWiFiIncomingSms", 5_000L)
        try {
            val sender = SmsRepository.normalizePeer(rawSender)
            repo.insertIncoming(sender, body)
            notifySmsChanged()
            postIncomingSmsNotification(sender, body)
            refreshForegroundNotification()
        } finally {
            releaseWakeLock(wl)
        }
    }

    fun cancelSmsNotificationForPeer(peer: String) {
        notifManager.cancel(smsNotifIdForPeer(peer))
        val unreadPeers = runCatching { repo.getConversations().count { it.unreadCount > 0 } }.getOrDefault(0)
        if (unreadPeers <= 1) {
            notifManager.cancel(NOTIF_ID_SMS_SUMMARY)
        }
    }

    private fun postIncomingSmsNotification(sender: String, body: String) {
        val normalizedPeer = SmsRepository.normalizePeer(sender)
        val notifId = smsNotifIdForPeer(normalizedPeer)
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_PEER, normalizedPeer)
        }
        val openPi = PendingIntent.getActivity(
            this,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val selfPerson = Person.Builder().setName("我").build()
        val senderPerson = Person.Builder().setName(normalizedPeer).build()
        val recentUnread = runCatching {
            repo.getMessages(normalizedPeer)
                .filter { !it.isOutgoing && !it.isRead }
                .takeLast(5)
        }.getOrDefault(emptyList())
        val messagingStyle = Notification.MessagingStyle(selfPerson).apply {
            if (recentUnread.isEmpty()) {
                addMessage(body, System.currentTimeMillis(), senderPerson)
            } else {
                for (msg in recentUnread) {
                    addMessage(msg.body, msg.timestampMs, senderPerson)
                }
            }
        }

        val builder = Notification.Builder(this, CHANNEL_SMS)
            .setSmallIcon(R.drawable.ic_stat_vowifi)
            .setContentTitle(normalizedPeer)
            .setContentText(body)
            .setStyle(messagingStyle)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .setGroup(GROUP_KEY_SMS)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)

        // 若检测到验证码，直接在通知栏提供「复制验证码」快捷按钮
        val otp = Sms3gppCodec.extractOtpCode(body)
        if (!otp.isNullOrBlank()) {
            val copyIntent = Intent(this, VoWiFiForegroundService::class.java).apply {
                action = ACTION_COPY_OTP
                putExtra(EXTRA_OTP, otp)
                putExtra(EXTRA_NOTIF_ID, notifId)
                putExtra(EXTRA_OPEN_PEER, normalizedPeer)
            }
            val copyPi = PendingIntent.getService(
                this,
                notifId + 10000,
                copyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val action = Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_vowifi),
                "复制验证码 $otp",
                copyPi
            ).build()
            builder.addAction(action)
        }

        notifManager.notify(notifId, builder.build())

        val unreadConvs = runCatching { repo.getConversations().filter { it.unreadCount > 0 } }.getOrDefault(emptyList())
        if (unreadConvs.size >= 2) {
            val totalUnread = unreadConvs.sumOf { it.unreadCount }
            val inboxStyle = Notification.InboxStyle()
                .setSummaryText("${unreadConvs.size} 个对话 · $totalUnread 条未读短信")
            unreadConvs.take(5).forEach { conv ->
                inboxStyle.addLine("${conv.peer}: ${conv.lastBody.replace("\n", " ")}")
            }
            val summaryIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val summaryPi = PendingIntent.getActivity(
                this,
                NOTIF_ID_SMS_SUMMARY,
                summaryIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val summary = Notification.Builder(this, CHANNEL_SMS)
                .setSmallIcon(R.drawable.ic_stat_vowifi)
                .setContentTitle(getString(R.string.app_name))
                .setContentText("$totalUnread 条未读短信")
                .setStyle(inboxStyle)
                .setGroup(GROUP_KEY_SMS)
                .setGroupSummary(true)
                .setAutoCancel(true)
                .setContentIntent(summaryPi)
                .build()
            notifManager.notify(NOTIF_ID_SMS_SUMMARY, summary)
        }
    }

    private fun setForegroundTypes(statusText: String, microphone: Boolean): Boolean {
        if (microphone && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        val notif = buildStatusNotification(statusText)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var types = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                } else ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE
                if (microphone && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                startForeground(NOTIF_ID_FG, notif, types)
            } else {
                startForeground(NOTIF_ID_FG, notif)
            }
            true
        } catch (e: RuntimeException) {
            appendGlobalLog("⚠️ 前台服务状态更新失败：${e.javaClass.simpleName}")
            false
        }
    }

    private fun buildStatusNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, VoWiFiForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val unread = repo.getCachedUnreadCount()
        val primaryStatus = if (currentState == ConnState.ONLINE && currentPhoneLabel.isNotBlank()) {
            currentPhoneLabel
        } else {
            statusText
        }
        val detail = if (unread > 0) "$primaryStatus · $unread 条未读短信" else primaryStatus

        return Notification.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_vowifi)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(detail)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stat_vowifi),
                    if (currentState == ConnState.CONNECTING) "取消连接" else "断开",
                    stopPi
                ).build()
            )
            .build()
    }

    private val callTrackLock = Any()
    private var trackedCallSnapshot: ImsSipClient.ActiveCallInfo? = null
    private var trackedCallCreatedAtMs: Long = 0L

    private fun handleCallStateChanged(info: ImsSipClient.ActiveCallInfo?) {
        currentCall = info
        if (info != null && info.state != ImsSipClient.CallState.IDLE) {
            synchronized(callTrackLock) {
                if (trackedCallSnapshot?.callId != info.callId) {
                    trackedCallCreatedAtMs = System.currentTimeMillis()
                }
                trackedCallSnapshot = info
            }
        }
        when (info?.state) {
            ImsSipClient.CallState.INCOMING_RINGING -> {
                if (incomingAction?.callId != info.callId) startIncomingRingtone()
                postIncomingCallNotification(info)
            }
            ImsSipClient.CallState.OUTGOING_RINGING -> startRingbackTone()
            ImsSipClient.CallState.ACTIVE -> dismissIncomingCall()
            null, ImsSipClient.CallState.IDLE -> dismissIncomingCall()
            else -> stopAllTones()
        }
        for (l in listeners) l.onCallStateChanged(info)
    }

    private fun startIncomingRingtone() {
        stopAllTones()
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val r = RingtoneManager.getRingtone(applicationContext, uri)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                r?.isLooping = true
            }
            r?.play()
            activeRingtone = r
        } catch (_: Throwable) {
        }
    }

    private fun startRingbackTone() {
        if (activeRingbackTone != null) return
        try { activeRingtone?.stop() } catch (_: Throwable) {}
        activeRingtone = null
        var tg: ToneGenerator? = null
        try {
            tg = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 50)
            tg.startTone(ToneGenerator.TONE_SUP_RINGTONE)
            activeRingbackTone = tg
        } catch (_: Throwable) {
            runCatching { tg?.release() }
        }
    }

    private fun stopRingbackTone() {
        val tg = activeRingbackTone
        activeRingbackTone = null
        if (tg != null) {
            runCatching { tg.stopTone() }
            runCatching { tg.release() }
        }
    }

    private fun stopAllTones() {
        try { activeRingtone?.stop() } catch (_: Throwable) {}
        activeRingtone = null
        stopRingbackTone()
    }

    private fun postIncomingCallNotification(info: ImsSipClient.ActiveCallInfo) {
        val action = incomingAction?.takeIf { it.callId == info.callId }
            ?: IncomingAction(info.callId, UUID.randomUUID().toString()).also { incomingAction = it }
        fun callUri(verb: String): Uri = Uri.Builder().scheme("sestk").authority("call")
            .appendPath(verb).appendPath(action.token).build()
        fun Intent.forCall(verb: String): Intent = apply {
            data = callUri(verb)
            putExtra(EXTRA_CALL_ID, action.callId)
            putExtra(EXTRA_CALL_ACTION_TOKEN, action.token)
        }
        val activityFlags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        val openIntent = Intent(this, MainActivity::class.java).forCall("show").apply {
            flags = activityFlags
            putExtra(EXTRA_OPEN_CALL, true)
        }
        val ansIntent = Intent(this, MainActivity::class.java).forCall("answer").apply {
            flags = activityFlags
            this.action = ACTION_ANSWER_CALL
        }
        val rejIntent = Intent(this, VoWiFiForegroundService::class.java).forCall("reject").apply {
            this.action = ACTION_HANGUP_CALL
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val openPi = PendingIntent.getActivity(this, 5001, openIntent, piFlags)
        val ansPi = PendingIntent.getActivity(this, 5002, ansIntent, piFlags)
        val rejPi = PendingIntent.getService(this, 5003, rejIntent, piFlags)
        val builder = Notification.Builder(this, CHANNEL_CALL)
            .setSmallIcon(R.drawable.ic_stat_vowifi)
            .setContentTitle(info.peerDisplay)
            .setContentText("SESTK VoWiFi · 语音来电")
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(openPi)
            .setFullScreenIntent(openPi, true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val caller = Person.Builder()
                .setName(info.peerDisplay)
                .setImportant(true)
                .build()
            builder.setStyle(Notification.CallStyle.forIncomingCall(caller, rejPi, ansPi))
        } else {
            builder
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_vowifi),
                        "接听",
                        ansPi
                    ).build()
                )
                .addAction(
                    Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_vowifi),
                        "拒接",
                        rejPi
                    ).build()
                )
        }
        notifManager.notify(NOTIF_ID_INCOMING_CALL, builder.build())
    }

    private fun dismissIncomingCall() {
        incomingAction = null
        stopAllTones()
        notifManager.cancel(NOTIF_ID_INCOMING_CALL)
    }

    private fun ensureNotificationChannels() {
        val statusChannel = NotificationChannel(
            CHANNEL_STATUS,
            "VoWiFi 在线状态保活",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "用于保持 VoWiFi 短信/电话后台在线的常驻通知"
            setShowBadge(false)
        }
        val smsChannel = NotificationChannel(
            CHANNEL_SMS,
            "VoWiFi 新短信提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "收到新的 VoWiFi 短信时弹窗与响铃提醒"
            enableVibration(true)
        }
        // UI-004: 通知通道静音，由应用内单通道 Ringtone 统一循环响铃，避免系统通知音与铃声双响
        val callChannel = NotificationChannel(
            CHANNEL_CALL,
            "VoWiFi 语音来电提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "收到新的 VoWiFi 语音来电时弹窗提醒"
            setSound(null, null)
            enableVibration(true)
        }
        notifManager.deleteNotificationChannel(CHANNEL_CALL_LEGACY)
        notifManager.createNotificationChannel(statusChannel)
        notifManager.createNotificationChannel(smsChannel)
        notifManager.createNotificationChannel(callChannel)
    }

    private fun endSession(status: String, errorReason: String? = null) {
        invalidateSession()
        lastErrorText = errorReason
        updateState(ConnState.OFFLINE, status, "")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun clearMultipartBuffers() {
        synchronized(multipartMap) {
            for (buf in multipartMap.values) {
                buf.flushFuture?.cancel(false)
                buf.flushFuture = null
            }
            multipartMap.clear()
        }
    }

    private fun invalidateSession() {
        wantsOnline = false
        ++connectionEpoch
        retryTask?.let { mainHandler.removeCallbacks(it) }
        retryTask = null
        connectFuture?.cancel(true)
        connectFuture = null
        clearMultipartBuffers()
        val existing = activeSession
        activeSession = null
        currentActiveReader = ""
        currentLearnedSmsc = null
        val hadCall = currentCall != null
        currentCall = null
        dismissIncomingCall()
        if (hadCall) {
            recordEndedCall("连接已断开")
            for (l in listeners) l.onCallStateChanged(null)
        }
        if (existing != null) closeSessionAsync(existing)
    }

    private fun closeSessionAsync(session: OnlineSession) {
        try {
            connectionIo.execute { session.close() }
        } catch (_: RejectedExecutionException) {
            Thread({ session.close() }, "SESTK-Cleanup").apply { isDaemon = true; start() }
        }
    }

    private fun toast(text: String) {
        mainHandler.post { Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show() }
    }

    private fun updateState(state: ConnState, statusText: String, phoneLabel: String) {
        currentState = state
        currentStatusText = statusText
        currentPhoneLabel = phoneLabel
        for (l in listeners) l.onStateChanged(state, statusText, phoneLabel)
    }

    private fun recordEndedCall(reason: String) {
        val snap: ImsSipClient.ActiveCallInfo?
        val createdAt: Long
        synchronized(callTrackLock) {
            snap = trackedCallSnapshot
            createdAt = trackedCallCreatedAtMs
            trackedCallSnapshot = null
            trackedCallCreatedAtMs = 0L
        }
        if (snap == null) return
        val endMs = System.currentTimeMillis()
        val wasConnected = snap.state == ImsSipClient.CallState.ACTIVE && snap.startedAtMs > 0L
        val durationSec = if (wasConnected) {
            ((endMs - snap.startedAtMs) / 1000L).coerceAtLeast(1L).toInt()
        } else 0
        val status = when {
            wasConnected -> CallLogRepository.STATUS_CONNECTED
            !snap.isOutgoing -> {
                if (reason.contains("挂断")) CallLogRepository.STATUS_REJECTED
                else CallLogRepository.STATUS_MISSED
            }
            else -> {
                if (reason == "已挂断") CallLogRepository.STATUS_CANCELLED
                else CallLogRepository.STATUS_FAILED
            }
        }
        val recordTimestampMs = if (createdAt > 0L) createdAt else endMs
        val writeTask = Runnable {
            try {
                callLogRepo.insertCallLog(
                    rawPeer = snap.peerDisplay,
                    isOutgoing = snap.isOutgoing,
                    status = status,
                    durationSec = durationSec,
                    reason = reason,
                    timestampMs = recordTimestampMs
                )
                notifyCallLogsChanged()
            } catch (_: Throwable) {
            }
        }
        try {
            dbIo.execute(writeTask)
        } catch (_: RejectedExecutionException) {
            Thread(writeTask, "SESTK-CallLog").apply { isDaemon = true; start() }
        }
    }

    private fun notifySmsChanged() {
        for (l in listeners) l.onSmsDataChanged()
    }

    private fun notifyCallLogsChanged() {
        for (l in listeners) l.onCallLogsChanged()
    }

    private fun acquireShortWakeLock(tag: String, timeoutMs: Long): PowerManager.WakeLock? {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SESTK:$tag").apply {
                acquire(timeoutMs)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseWakeLock(wl: PowerManager.WakeLock?) {
        try {
            if (wl != null && wl.isHeld) wl.release()
        } catch (_: Throwable) {
        }
    }
}
