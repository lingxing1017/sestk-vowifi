package com.furwolf.openvowifi.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.provider.Settings
import android.telephony.SubscriptionManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.ViewModelProvider
import com.furwolf.openvowifi.data.CallLogRepository
import com.furwolf.openvowifi.data.SmsRepository
import com.furwolf.openvowifi.data.VoWiFiConfig
import com.furwolf.openvowifi.ike.IkeV2EpdgClient
import com.furwolf.openvowifi.ike.Socks5DnsResolver
import com.furwolf.openvowifi.ike.Socks5ProxyConfig
import com.furwolf.openvowifi.ims.ImsSipClient
import com.furwolf.openvowifi.service.VoWiFiForegroundService
import com.furwolf.openvowifi.sim.AvailableOmapiSlot
import com.furwolf.openvowifi.sim.DiscoveredSlotAids
import com.furwolf.openvowifi.sim.OmapiSlotSelector
import com.furwolf.openvowifi.sim.OmapiUsimClient
import com.furwolf.openvowifi.sim.ShizukuAidDiscovery
import com.furwolf.openvowifi.sim.SimProbeEngine
import com.furwolf.openvowifi.sim.UsbCcidDeviceDetector
import com.furwolf.openvowifi.sim.UsimClientFactory
import com.furwolf.openvowifi.sim.UsimConnectFailure
import com.furwolf.openvowifi.ui.screens.ConfigBusyTask
import com.furwolf.openvowifi.ui.screens.OpenVoWiFiActions
import com.furwolf.openvowifi.ui.screens.OpenVoWiFiApp
import com.furwolf.openvowifi.ui.screens.OpenVoWiFiUiState
import com.furwolf.openvowifi.ui.screens.SmsPeerMatcher
import com.furwolf.openvowifi.ui.screens.Socks5ProbeUiState
import com.furwolf.openvowifi.ui.theme.OpenVoWiFiTheme
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : ComponentActivity(), VoWiFiForegroundService.Listener {

    private lateinit var repo: SmsRepository
    private lateinit var callLogRepo: CallLogRepository
    private val viewModel: OpenVoWiFiViewModel by lazy {
        ViewModelProvider(this)[OpenVoWiFiViewModel::class.java]
    }
    private var uiState: OpenVoWiFiUiState
        get() = viewModel.uiState
        set(value) { viewModel.updateState { value } }

    private var pendingDialNumber: String? = null
    private data class PendingAnswer(val callId: String, val notificationToken: String?)
    private var pendingAnswerCall: PendingAnswer? = null
    private var pendingNotificationAnswer: Pair<String, String>? = null
    private var resumed = false
    private var afterMicrophoneGrant: (() -> Unit)? = null
    private var pendingUsbAction: (() -> Unit)? = null
    private val permPrefs by lazy { getSharedPreferences("vowifi_perm_prefs", Context.MODE_PRIVATE) }
    private val mainHandler = Handler(Looper.getMainLooper())

    private inline fun runOnUiIfAlive(crossinline block: () -> Unit) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) block()
        }
    }

    /**
     * UI-010: 诊断与切号不再清空历史日志，改为追加分段分隔线并直接拉起日志抽屉。
     */
    private fun openAppendedDiagnosticLogs(sectionTitle: String) {
        if (VoWiFiForegroundService.getLogLinesSnapshot().isNotEmpty()) {
            VoWiFiForegroundService.appendGlobalLog("──────────────────────────")
        }
        VoWiFiForegroundService.appendGlobalLog("=== $sectionTitle ===")
        val (lines, seq) = VoWiFiForegroundService.getLogLinesSnapshotWithSeq()
        uiState = uiState.copy(logSheetOpen = true, logLines = lines, logSeq = seq)
    }

    private fun runSerializedCardTask(
        busyTask: ConfigBusyTask,
        useProbePool: Boolean = false,
        busyNotice: String? = "已有读卡或诊断任务正在执行，请先等待或取消",
        task: (isCancelled: () -> Boolean) -> Unit
    ): Boolean {
        val started = viewModel.startBusyTask(
            task = busyTask,
            useProbePool = useProbePool,
            onFinishedOnWorker = {
                runOnUiIfAlive { viewModel.clearBusyTaskIfFinished() }
            },
            work = task
        )
        if (!started && busyNotice != null) {
            viewModel.showGlassBanner(busyNotice)
        }
        return started
    }
    private val logFlushPending = AtomicBoolean(false)
    private val logFlushRunnable = Runnable {
        logFlushPending.set(false)
        if (!uiState.logSheetOpen) return@Runnable
        val (lines, seq) = VoWiFiForegroundService.getLogLinesSnapshotWithSeq()
        if (seq != uiState.logSeq) {
            uiState = uiState.copy(logLines = lines, logSeq = seq)
        }
    }

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != UsbCcidDeviceDetector.ACTION_USB_PERMISSION) return
            val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
            runOnUiThread {
                refreshUsbReaderStatus()
                val action = pendingUsbAction
                pendingUsbAction = null
                if (granted) {
                    viewModel.showGlassBanner("USB 读卡器已授权")
                    if (action != null) {
                        action.invoke()
                    } else if (VoWiFiForegroundService.currentState == VoWiFiForegroundService.ConnState.OFFLINE) {
                        runReadProfile()
                    }
                } else {
                    viewModel.showGlassBanner("未授予 USB 读卡器权限")
                }
            }
        }
    }

    private val usbAttachDetachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == UsbManager.ACTION_USB_DEVICE_ATTACHED || action == UsbManager.ACTION_USB_DEVICE_DETACHED) {
                runOnUiThread { refreshUsbReaderStatus() }
            }
        }
    }

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != ShizukuAidDiscovery.REQUEST_CODE_PERMISSION) return@OnRequestPermissionResultListener
        runOnUiThread {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                executeShizukuAidDiscovery()
            } else {
                viewModel.showGlassBanner("未授予 Shizuku 权限")
            }
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshPermissions() }

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissions()
        val dialNum = pendingDialNumber
        val answer = pendingAnswerCall
        pendingDialNumber = null
        pendingAnswerCall = null
        if (granted) {
            // 权限回调可能发生在重获前台之前；请求只适用于原来那通电话。
            afterMicrophoneGrant = {
                if (dialNum != null) executePlaceCall(dialNum)
                else if (answer != null) VoWiFiForegroundService.instance?.answerCall(answer.callId, answer.notificationToken)
            }
            window.decorView.post(::consumeForegroundActions)
        } else {
            viewModel.showGlassBanner("请允许麦克风权限后再接打电话")
        }
    }

    private val actions = object : OpenVoWiFiActions {
        override fun onSelectTab(tab: Int) {
            val safeTab = tab.coerceIn(0, 2)
            uiState = uiState.copy(
                currentTab = safeTab,
                smsComposeOpen = if (safeTab != 0) false else uiState.smsComposeOpen,
                composeMatchedPeer = if (safeTab != 0) null else uiState.composeMatchedPeer,
                composeMatchedMessages = if (safeTab != 0) emptyList() else uiState.composeMatchedMessages
            )
            if (safeTab == 0) refreshSmsData()
            if (safeTab == 1) refreshCallLogs()
        }

        override fun onToggleOnline(renderedState: VoWiFiForegroundService.ConnState) {
            if (renderedState != VoWiFiForegroundService.currentState) return
            when (renderedState) {
                VoWiFiForegroundService.ConnState.OFFLINE -> {
                    // UI-017: 首次点击上线时顺带触发通知权限（避免冷启动直弹）
                    maybePromptNotifPermissionOnce()
                    VoWiFiForegroundService.dismissLastError()
                    uiState = uiState.copy(lastConnError = null)
                    repo.saveConfig(uiState.config)
                    ensureUsbPermissionOrRun {
                        VoWiFiForegroundService.startOnline(this@MainActivity)
                    }
                }
                VoWiFiForegroundService.ConnState.ONLINE, VoWiFiForegroundService.ConnState.CONNECTING -> {
                    VoWiFiForegroundService.stopOnline(this@MainActivity)
                }
            }
        }

        override fun onDismissConnError() {
            VoWiFiForegroundService.dismissLastError()
            uiState = uiState.copy(lastConnError = null)
        }

        override fun onOpenLogSheet() {
            val (lines, seq) = VoWiFiForegroundService.getLogLinesSnapshotWithSeq()
            uiState = uiState.copy(
                logSheetOpen = true,
                logLines = lines,
                logSeq = seq
            )
        }

        override fun onCloseLogSheet() {
            uiState = uiState.copy(logSheetOpen = false)
        }

        override fun onOpenChat(peer: String) {
            val conversations = repo.getConversations()
            val matched = SmsPeerMatcher.findMatchingPeer(peer, conversations.map { it.peer })
                ?: SmsRepository.normalizePeer(peer)
            repo.markConversationRead(matched)
            VoWiFiForegroundService.instance?.cancelSmsNotificationForPeer(matched)
            VoWiFiForegroundService.instance?.refreshForegroundNotification()
            uiState = uiState.copy(
                currentTab = 0,
                smsComposeOpen = false,
                composeMatchedPeer = null,
                composeMatchedMessages = emptyList(),
                activeChatPeer = matched,
                chatMessages = repo.getMessages(matched),
                conversations = repo.getConversations(),
                totalUnread = repo.getTotalUnreadCount()
            )
        }

        override fun onOpenComposeSms() {
            uiState = uiState.copy(
                currentTab = 0,
                smsComposeOpen = true,
                composeInitialRecipient = "",
                activeChatPeer = null,
                composeMatchedPeer = null,
                composeMatchedMessages = emptyList()
            )
        }

        override fun onMessagePeerFromCallLog(peer: String) {
            val conversations = repo.getConversations()
            val matched = SmsPeerMatcher.findMatchingPeer(peer, conversations.map { it.peer })
            viewModel.setDialpadOpen(false)
            if (matched != null) {
                onOpenChat(matched)
            } else {
                val normalized = SmsRepository.normalizePeer(peer)
                uiState = uiState.copy(
                    currentTab = 0,
                    smsComposeOpen = true,
                    composeInitialRecipient = normalized,
                    activeChatPeer = null,
                    composeMatchedPeer = null,
                    composeMatchedMessages = emptyList()
                )
            }
        }

        override fun onLookupComposeRecipient(rawRecipient: String) {
            val matched = SmsPeerMatcher.findMatchingPeer(
                raw = rawRecipient,
                existingPeers = uiState.conversations.map { it.peer }
            )
            uiState = uiState.copy(
                composeMatchedPeer = matched,
                composeMatchedMessages = if (matched != null) repo.getMessages(matched) else emptyList()
            )
        }

        override fun onCloseChat() {
            uiState = uiState.copy(
                activeChatPeer = null,
                smsComposeOpen = false,
                composeMatchedPeer = null,
                composeMatchedMessages = emptyList(),
                conversations = repo.getConversations(),
                totalUnread = repo.getTotalUnreadCount()
            )
        }

        override fun onMarkConversationRead(peer: String) {
            val normalized = SmsRepository.normalizePeer(peer)
            repo.markConversationRead(normalized)
            VoWiFiForegroundService.instance?.cancelSmsNotificationForPeer(normalized)
            VoWiFiForegroundService.instance?.refreshForegroundNotification()
            uiState = uiState.copy(
                conversations = repo.getConversations(),
                totalUnread = repo.getTotalUnreadCount()
            )
        }

        override fun onSendSms(peer: String, text: String): Boolean {
            val svc = VoWiFiForegroundService.instance
            if (svc == null || VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.ONLINE) {
                viewModel.showGlassBanner("请先点击右上角「上线」")
                return false
            }
            val targetPeer = SmsPeerMatcher.findMatchingPeer(
                raw = peer,
                existingPeers = uiState.conversations.map { it.peer }
            ) ?: SmsRepository.normalizePeer(peer)
            repo.saveConfig(uiState.config)
            svc.sendSmsAsync(targetPeer, text, uiState.config.smscOverride)
            viewModel.clearSmsDraft(targetPeer)
            if (uiState.smsComposeOpen) {
                viewModel.clearSmsDraft(OpenVoWiFiViewModel.COMPOSE_DRAFT_KEY)
                repo.markConversationRead(targetPeer)
                uiState = uiState.copy(
                    smsComposeOpen = false,
                    composeMatchedPeer = null,
                    composeMatchedMessages = emptyList(),
                    activeChatPeer = targetPeer,
                    chatMessages = repo.getMessages(targetPeer),
                    conversations = repo.getConversations(),
                    totalUnread = repo.getTotalUnreadCount()
                )
            }
            return true
        }

        override fun onResendSms(message: com.furwolf.openvowifi.data.SmsMessageEntity) {
            val svc = VoWiFiForegroundService.instance
            if (svc == null || VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.ONLINE) {
                viewModel.showGlassBanner("请先点击右上角「上线」")
                return
            }
            repo.saveConfig(uiState.config)
            svc.sendSmsAsync(
                destNumber = message.peer,
                text = message.body,
                smscOverride = uiState.config.smscOverride,
                resendMessageId = message.id
            )
        }

        override fun onDeleteConversation(peer: String) {
            repo.deleteConversation(peer)
            val closedChat = uiState.activeChatPeer == peer
            uiState = uiState.copy(
                activeChatPeer = if (closedChat) null else uiState.activeChatPeer,
                conversations = repo.getConversations(),
                chatMessages = if (closedChat) emptyList() else uiState.activeChatPeer?.let { repo.getMessages(it) } ?: emptyList(),
                totalUnread = repo.getTotalUnreadCount()
            )
            VoWiFiForegroundService.instance?.refreshForegroundNotification()
        }

        override fun onPlaceCall(destNumber: String) {
            if (VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.ONLINE) {
                viewModel.showGlassBanner("请先点击右上角「上线」")
                return
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                pendingAnswerCall = null
                pendingDialNumber = destNumber
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }
            executePlaceCall(destNumber)
        }

        override fun onDeleteCallLog(id: Long) {
            callLogRepo.deleteCallLog(id)
            refreshCallLogs()
            viewModel.showGlassBanner("已删除通话记录")
        }

        override fun onClearCallLogs() {
            callLogRepo.clearCallLogs()
            refreshCallLogs()
        }

        override fun onAnswerCall() {
            uiState.activeCall?.callId?.let { requestAnswerCall(it) }
        }

        override fun onHangupCall() {
            val call = uiState.activeCall ?: return
            val svc = VoWiFiForegroundService.instance ?: return
            if (VoWiFiForegroundService.currentCall?.callId != call.callId) return
            svc.hangupCall(call.callId)
        }

        override fun onToggleMute() {
            val muted = VoWiFiForegroundService.instance?.toggleMute() ?: false
            uiState = uiState.copy(isMuted = muted)
        }

        override fun onToggleSpeaker() {
            val spk = VoWiFiForegroundService.instance?.toggleSpeaker() ?: false
            uiState = uiState.copy(isSpeakerOn = spk)
        }

        override fun onSendDtmf(digit: Char) {
            VoWiFiForegroundService.instance?.sendDtmf(digit)
        }

        override fun onMinimizeCall(minimized: Boolean) {
            uiState = uiState.copy(callMinimized = minimized)
        }

        override fun onUpdateConfig(config: VoWiFiConfig, showToast: Boolean) {
            val modeChanged = config.readerMode != uiState.config.readerMode
            uiState = uiState.copy(config = config)
            repo.saveConfig(config)
            if (modeChanged) {
                refreshUsbReaderStatus()
            }
            if (showToast) {
                viewModel.showGlassBanner("配置已保存")
            }
        }

        override fun onReadCard() {
            if (UsimClientFactory.isUsbMode(uiState.config.readerMode)) {
                ensureUsbPermissionOrRun { runReadProfile() }
            } else {
                requestOmapiSlotRead()
            }
        }

        override fun onSelectOmapiSlot(slot: AvailableOmapiSlot) {
            val reader = OmapiSlotSelector.normalizeReaderName(slot.readerName)
            val nextCfg = uiState.config.copy(preferredSimReader = reader)
            uiState = uiState.copy(
                config = nextCfg,
                availableOmapiSlots = emptyList()
            )
            repo.saveConfig(nextCfg)
            runReadProfile(explicitReader = reader)
        }

        override fun onDismissOmapiSlotPicker() {
            uiState = uiState.copy(availableOmapiSlots = emptyList())
        }

        override fun onRefreshUsbReader() {
            refreshUsbReaderStatus()
        }

        override fun onDiscoverAidViaShizuku() {
            requestShizukuAidDiscovery()
        }

        override fun onApplyDiscoveredSlotAids(slot: DiscoveredSlotAids) {
            applyDiscoveredSlot(slot)
        }

        override fun onDismissDiscoveredSlotAids() {
            uiState = uiState.copy(discoveredSlotAids = emptyList())
        }

        override fun onTestEpdg() {
            ensureUsbPermissionOrRun { runTestEpdg() }
        }

        override fun onTestSocks5Proxy(config: Socks5ProxyConfig) {
            runTestSocks5Proxy(config)
        }

        override fun onRunSimProbe() {
            runFullProbe()
        }

        override fun onTestEnvelope(plmn: String) {
            ensureUsbPermissionOrRun { runTestEnvelope(plmn) }
        }

        override fun onRequestNotifPermission() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
            val perm = Manifest.permission.POST_NOTIFICATIONS
            val askedBefore = permPrefs.getBoolean("asked_notif", false)
            if (askedBefore && !shouldShowRequestPermissionRationale(perm)) {
                openAppNotificationSettings()
            } else {
                permPrefs.edit().putBoolean("asked_notif", true).apply()
                notifPermLauncher.launch(perm)
            }
        }

        override fun onRequestMicPermission() {
            val perm = Manifest.permission.RECORD_AUDIO
            val askedBefore = permPrefs.getBoolean("asked_mic", false)
            if (askedBefore && !shouldShowRequestPermissionRationale(perm)) {
                openAppDetailsSettings()
            } else {
                permPrefs.edit().putBoolean("asked_mic", true).apply()
                micPermLauncher.launch(perm)
            }
        }

        override fun onClearLogs() {
            VoWiFiForegroundService.clearLogs()
            val (lines, seq) = VoWiFiForegroundService.getLogLinesSnapshotWithSeq()
            uiState = uiState.copy(logLines = lines, logSeq = seq)
        }

        override fun onSaveSmsDraft(key: String, text: String) {
            viewModel.saveSmsDraft(key, text)
        }

        override fun onUpdateDialNumber(number: String) {
            viewModel.updateDialNumber(number)
        }

        override fun onSetDialpadOpen(open: Boolean) {
            viewModel.setDialpadOpen(open)
        }

        override fun onCancelBusyTask() {
            val cancelled = viewModel.cancelBusyTask() ?: return
            VoWiFiForegroundService.appendGlobalLog("⚠️ 已取消「${cancelled.label}」")
            viewModel.showGlassBanner("已取消${cancelled.label}")
        }

        override fun onShowNotice(message: String) {
            viewModel.showGlassBanner(message)
        }

        override fun onCopyText(label: String, text: String, showBanner: Boolean) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText(label, text)
            if (label.contains("验证码") || label.contains("短信")) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE", true)
                }
            }
            cm.setPrimaryClip(clip)
            if (showBanner) {
                viewModel.showGlassBanner(if (label.isBlank()) "已复制" else "已复制$label")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        repo = SmsRepository.getInstance(this)
        callLogRepo = CallLogRepository.getInstance(this)
        if (!viewModel.configLoaded) {
            val loadedCfg = repo.loadConfig()
            uiState = uiState.copy(
                config = loadedCfg,
                activeOmapiReader = loadedCfg.preferredSimReader
            )
            viewModel.configLoaded = true
        }
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermissionListener) }
        registerUsbReceivers()
        refreshUsbReaderStatus()

        setContent {
            OpenVoWiFiTheme {
                val hasVisibleCall = uiState.activeCall != null &&
                    uiState.activeCall?.state != ImsSipClient.CallState.IDLE &&
                    !uiState.callMinimized

                BackHandler(enabled = hasVisibleCall) {
                    actions.onMinimizeCall(true)
                }

                OpenVoWiFiApp(state = uiState, actions = actions)
            }
        }

        handleIncomingIntent(intent)
        syncAllFromService()
        refreshPermissions()

        if (!viewModel.initialProfileReadDone && VoWiFiForegroundService.currentState == VoWiFiForegroundService.ConnState.OFFLINE) {
            val isUsb = UsimClientFactory.isUsbMode(uiState.config.readerMode)
            if (!isUsb || uiState.usbReaderAuthorized) {
                viewModel.initialProfileReadDone = true
                runReadProfile()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        VoWiFiForegroundService.addListener(this)
        syncAllFromService()
        refreshPermissions()
        refreshUsbReaderStatus()
    }

    override fun onPostResume() {
        super.onPostResume()
        resumed = true
        consumeForegroundActions()
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onStop() {
        mainHandler.removeCallbacks(logFlushRunnable)
        logFlushPending.set(false)
        super.onStop()
        VoWiFiForegroundService.removeListener(this)
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener) }
        runCatching { unregisterReceiver(usbPermissionReceiver) }
        runCatching { unregisterReceiver(usbAttachDetachReceiver) }
        super.onDestroy()
    }

    // =========================================================================
    // VoWiFiForegroundService.Listener
    // =========================================================================

    override fun onStateChanged(
        state: VoWiFiForegroundService.ConnState,
        statusText: String,
        phoneLabel: String
    ) {
        runOnUiThread {
            uiState = uiState.copy(
                connState = state,
                statusText = statusText,
                lastConnError = VoWiFiForegroundService.lastErrorText,
                phoneLabel = phoneLabel,
                learnedSmsc = VoWiFiForegroundService.currentLearnedSmsc,
                activeOmapiReader = VoWiFiForegroundService.currentActiveReader.ifBlank { uiState.activeOmapiReader }
            )
        }
    }

    override fun onLogAppended(line: String) {
        if (logFlushPending.compareAndSet(false, true)) {
            mainHandler.postDelayed(logFlushRunnable, 60L)
        }
    }

    override fun onSmsDataChanged() {
        runOnUiThread {
            uiState.activeChatPeer?.let { peer ->
                repo.markConversationRead(peer)
                VoWiFiForegroundService.instance?.refreshForegroundNotification()
            }
            refreshSmsData()
        }
    }

    override fun onCallLogsChanged() {
        runOnUiThread {
            refreshCallLogs()
        }
    }

    override fun onCallStateChanged(call: ImsSipClient.ActiveCallInfo?) {
        runOnUiThread {
            val svc = VoWiFiForegroundService.instance
            val shouldExpand = call != null && call.state == ImsSipClient.CallState.INCOMING_RINGING
            uiState = uiState.copy(
                activeCall = call,
                callMinimized = if (call == null || shouldExpand) false else uiState.callMinimized,
                isMuted = svc?.isMuted() == true,
                isSpeakerOn = svc?.isSpeakerOn() == true
            )
        }
    }

    override fun onCallEnded(reason: String) {
        runOnUiThread {
            val prev = uiState.activeCall
            val wasSilentReject = prev != null &&
                prev.state == ImsSipClient.CallState.INCOMING_RINGING &&
                reason.contains("挂断")
            uiState = uiState.copy(activeCall = null, callMinimized = false, isMuted = false, isSpeakerOn = false)
            if (!wasSilentReject && resumed) {
                viewModel.showGlassBanner("通话结束：$reason")
            }
        }
    }

    // =========================================================================
    // 内部辅助方法
    // =========================================================================

    private fun handleIncomingIntent(intent: Intent) {
        val answer = intent.action == VoWiFiForegroundService.ACTION_ANSWER_CALL
        if (answer || intent.getBooleanExtra(VoWiFiForegroundService.EXTRA_OPEN_CALL, false)) {
            val callId = intent.getStringExtra(VoWiFiForegroundService.EXTRA_CALL_ID)
            val token = intent.getStringExtra(VoWiFiForegroundService.EXTRA_CALL_ACTION_TOKEN)
            intent.action = null
            intent.data = null
            intent.removeExtra(VoWiFiForegroundService.EXTRA_OPEN_CALL)
            intent.removeExtra(VoWiFiForegroundService.EXTRA_CALL_ID)
            intent.removeExtra(VoWiFiForegroundService.EXTRA_CALL_ACTION_TOKEN)
            val service = VoWiFiForegroundService.instance
            if (callId != null && token != null && service?.isIncomingNotificationCurrent(callId, token) == true) {
                uiState = uiState.copy(callMinimized = false, activeCall = VoWiFiForegroundService.currentCall)
                if (answer) {
                    pendingNotificationAnswer = callId to token
                    window.decorView.post(::consumeForegroundActions)
                }
            }
            return
        }
        val openPeer = intent.getStringExtra(VoWiFiForegroundService.EXTRA_OPEN_PEER)
        if (!openPeer.isNullOrBlank()) {
            intent.removeExtra(VoWiFiForegroundService.EXTRA_OPEN_PEER)
            actions.onOpenChat(openPeer)
        }
    }

    private fun consumeForegroundActions() {
        if (!resumed || isFinishing || isDestroyed) return
        val microphoneAction = afterMicrophoneGrant
        afterMicrophoneGrant = null
        microphoneAction?.invoke()
        val (callId, token) = pendingNotificationAnswer ?: return
        pendingNotificationAnswer = null
        if (VoWiFiForegroundService.instance?.isIncomingNotificationCurrent(callId, token) == true) {
            requestAnswerCall(callId, token)
        }
    }

    private fun requestAnswerCall(callId: String, notificationToken: String? = null) {
        val service = VoWiFiForegroundService.instance ?: return
        if (!service.hasIncomingCall(callId)) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingDialNumber = null
            pendingAnswerCall = PendingAnswer(callId, notificationToken)
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            service.answerCall(callId, notificationToken)
        }
    }

    private fun executePlaceCall(destNumber: String) {
        viewModel.setDialpadOpen(false)
        viewModel.updateDialNumber("")
        uiState = uiState.copy(callMinimized = false)
        VoWiFiForegroundService.instance?.placeCall(destNumber)
    }

    private fun syncAllFromService() {
        val svc = VoWiFiForegroundService.instance
        val peer = uiState.activeChatPeer
        val call = VoWiFiForegroundService.currentCall
        val (logLines, logSeq) = VoWiFiForegroundService.getLogLinesSnapshotWithSeq()
        uiState = uiState.copy(
            connState = VoWiFiForegroundService.currentState,
            statusText = VoWiFiForegroundService.currentStatusText,
            lastConnError = VoWiFiForegroundService.lastErrorText,
            phoneLabel = VoWiFiForegroundService.currentPhoneLabel,
            learnedSmsc = VoWiFiForegroundService.currentLearnedSmsc,
            activeOmapiReader = VoWiFiForegroundService.currentActiveReader.ifBlank { uiState.activeOmapiReader },
            activeCall = call,
            callMinimized = uiState.callMinimized && call != null && uiState.activeCall?.callId == call.callId,
            isMuted = svc?.isMuted() == true,
            isSpeakerOn = svc?.isSpeakerOn() == true,
            conversations = repo.getConversations(),
            chatMessages = if (peer != null) repo.getMessages(peer) else emptyList(),
            totalUnread = repo.getTotalUnreadCount(),
            callLogs = callLogRepo.getCallLogs(),
            logLines = logLines,
            logSeq = logSeq
        )
    }

    private fun refreshCallLogs() {
        uiState = uiState.copy(callLogs = callLogRepo.getCallLogs())
    }

    private fun refreshSmsData() {
        val peer = uiState.activeChatPeer
        val matchedComposePeer = uiState.composeMatchedPeer
        uiState = uiState.copy(
            conversations = repo.getConversations(),
            chatMessages = if (peer != null) repo.getMessages(peer) else emptyList(),
            composeMatchedMessages = if (matchedComposePeer != null) repo.getMessages(matchedComposePeer) else emptyList(),
            totalUnread = repo.getTotalUnreadCount(),
            learnedSmsc = VoWiFiForegroundService.currentLearnedSmsc
        )
    }

    private fun refreshPermissions() {
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        uiState = uiState.copy(hasNotifPermission = notifOk, hasMicPermission = micOk)
    }

    private fun maybePromptNotifPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val perm = Manifest.permission.POST_NOTIFICATIONS
        if (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED) return
        if (!permPrefs.getBoolean("asked_notif", false)) {
            permPrefs.edit().putBoolean("asked_notif", true).apply()
            notifPermLauncher.launch(perm)
        }
    }

    private fun openAppNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        }
        runCatching { startActivity(intent) }.onFailure { openAppDetailsSettings() }
    }

    private fun openAppDetailsSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
        runCatching { startActivity(intent) }
    }

    private fun requestShizukuAidDiscovery() {
        if (uiState.activeBusyTask != null) return
        when (val status = ShizukuAidDiscovery.checkStatus()) {
            ShizukuAidDiscovery.Status.NotRunning -> {
                viewModel.showGlassBanner("Shizuku 未运行，请先在 Shizuku 中启动无线调试服务")
            }
            ShizukuAidDiscovery.Status.PermissionRequired -> {
                runCatching { ShizukuAidDiscovery.requestPermission() }.onFailure {
                    viewModel.showGlassBanner("请求 Shizuku 权限失败：${it.message}")
                }
            }
            is ShizukuAidDiscovery.Status.Error -> {
                viewModel.showGlassBanner(status.message)
            }
            ShizukuAidDiscovery.Status.Ready -> executeShizukuAidDiscovery()
        }
    }

    private fun executeShizukuAidDiscovery() {
        var queryResult: ShizukuAidDiscovery.QueryResult? = null
        val started = viewModel.startBusyTask(
            task = ConfigBusyTask.SHIZUKU_AID,
            useProbePool = true,
            onFinishedOnWorker = { cancelled ->
                val result = queryResult
                runOnUiIfAlive {
                    viewModel.clearBusyTaskIfFinished()
                    if (cancelled || result == null) return@runOnUiIfAlive
                    when (result) {
                        is ShizukuAidDiscovery.QueryResult.Success -> {
                            if (result.slots.size == 1) {
                                applyDiscoveredSlot(result.slots.first())
                            } else {
                                uiState = uiState.copy(discoveredSlotAids = result.slots)
                            }
                        }
                        is ShizukuAidDiscovery.QueryResult.Failure -> {
                            VoWiFiForegroundService.appendGlobalLog("⚠️ Shizuku 读取 AID 失败：${result.message}")
                            viewModel.showGlassBanner(result.message)
                        }
                    }
                }
            },
            work = { isCancelled ->
                val res = ShizukuAidDiscovery.querySlotAids()
                if (!isCancelled()) {
                    queryResult = res
                }
            }
        )
        if (!started) {
            viewModel.showGlassBanner("已有读卡或诊断任务正在执行，请先等待或取消")
        }
    }

    private fun applyDiscoveredSlot(slot: DiscoveredSlotAids) {
        val targetReader = OmapiSlotSelector.readerNameForSlotIndex(slot.slotIndex)
        val next = uiState.config.copy(
            usimAidOverride = slot.usimAid,
            isimAidOverride = slot.isimAid,
            preferredSimReader = targetReader
        )
        uiState = uiState.copy(config = next, discoveredSlotAids = emptyList())
        repo.saveConfig(next)
        val hint = OmapiSlotSelector.formatSlotHintFromNumeric(slot.spn, slot.operatorNumeric)
        if (hint.isNotBlank()) {
            OmapiUsimClient.saveSlotHint(applicationContext, targetReader, hint)
        }
        VoWiFiForegroundService.appendGlobalLog(
            buildString {
                append("✅ Shizuku 已读取 ${slot.displayLabel} ($targetReader)：USIM=${slot.usimAid.ifBlank { "(无)" }}")
                if (slot.isimAid.isNotBlank()) append("，ISIM=${slot.isimAid}")
            }
        )
        viewModel.showGlassBanner("已填入${OmapiSlotSelector.slotDisplayLabel(targetReader)} AID")
        if (VoWiFiForegroundService.currentState == VoWiFiForegroundService.ConnState.OFFLINE) {
            val isUsb = UsimClientFactory.isUsbMode(uiState.config.readerMode)
            if (!isUsb || uiState.usbReaderAuthorized) {
                viewModel.initialProfileReadDone = true
                runReadProfile(explicitReader = targetReader)
            }
        }
    }

    private fun registerUsbReceivers() {
        val permFilter = IntentFilter(UsbCcidDeviceDetector.ACTION_USB_PERMISSION)
        val attachFilter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbPermissionReceiver, permFilter, Context.RECEIVER_NOT_EXPORTED)
            registerReceiver(usbAttachDetachReceiver, attachFilter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbPermissionReceiver, permFilter)
            @Suppress("DEPRECATION")
            registerReceiver(usbAttachDetachReceiver, attachFilter)
        }
    }

    private fun refreshUsbReaderStatus() {
        val readers = UsbCcidDeviceDetector.findReaders(this)
        val first = readers.firstOrNull()
        val text = when {
            first == null -> "未检测到 USB CCID 读卡器（请开启手机 OTG 并插入）"
            first.hasPermission -> "✅ 已检测到 ${first.displayName} (${first.vidPidLabel}) · 已授权"
            else -> "🔌 已检测到 ${first.displayName} (${first.vidPidLabel}) · 点击下方「读取 USB 卡」将拉起系统 USB 授权"
        }
        uiState = uiState.copy(
            usbReaderDetected = first != null,
            usbReaderAuthorized = first?.hasPermission == true,
            usbReaderStatusText = text
        )
    }

    private fun ensureUsbPermissionOrRun(action: () -> Unit) {
        if (!UsimClientFactory.isUsbMode(uiState.config.readerMode)) {
            action()
            return
        }
        refreshUsbReaderStatus()
        val readers = UsbCcidDeviceDetector.findReaders(this)
        val first = readers.firstOrNull()
        if (first == null) {
            viewModel.showGlassBanner("未检测到 USB CCID 读卡器，请先开启 OTG 并插好读卡器")
            return
        }
        if (first.hasPermission) {
            action()
        } else {
            pendingUsbAction = action
            UsbCcidDeviceDetector.requestPermission(this, first.device)
        }
    }

    @SuppressLint("MissingPermission")
    private fun querySubscriptionCarrierName(appContext: Context, readerName: String): String {
        val slotNum = OmapiSlotSelector.slotNumberForReader(readerName) ?: return ""
        if (appContext.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return ""
        }
        return try {
            val subManager = appContext.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as? SubscriptionManager
            subManager?.activeSubscriptionInfoList
                ?.firstOrNull { it.simSlotIndex + 1 == slotNum }
                ?.carrierName
                ?.toString()
                ?.trim()
                .orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun resolveSlotPickerHint(appContext: Context, readerName: String): String {
        val cached = OmapiUsimClient.loadSlotHint(appContext, readerName)
        if (cached.isNotBlank()) return cached
        return querySubscriptionCarrierName(appContext, readerName)
    }

    private fun requestOmapiSlotRead() {
        if (VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.OFFLINE) {
            viewModel.showGlassBanner("服务在线中，请先断开再单独读卡")
            return
        }
        val cfg = uiState.config
        val appContext = applicationContext
        runSerializedCardTask(busyTask = ConfigBusyTask.READ_CARD, busyNotice = null) { isCancelled ->
            try {
                val presentReaders = OmapiUsimClient.listPresentSimReaders(appContext)
                if (isCancelled()) return@runSerializedCardTask
                when {
                    presentReaders.isNullOrEmpty() -> {
                        runOnUiIfAlive {
                            viewModel.updateCardInfoForMode(
                                UsimClientFactory.READER_MODE_OMAPI,
                                "❌ 未检测到可用 SIM / eSIM 卡槽"
                            )
                        }
                    }
                    presentReaders.size == 1 -> {
                        val onlyReader = OmapiSlotSelector.normalizeReaderName(presentReaders.first())
                        val nextCfg = if (cfg.preferredSimReader != onlyReader) {
                            cfg.copy(preferredSimReader = onlyReader)
                        } else {
                            cfg
                        }
                        if (nextCfg !== cfg) {
                            repo.saveConfig(nextCfg)
                            runOnUiIfAlive { uiState = uiState.copy(config = nextCfg) }
                        }
                        runOnUiIfAlive {
                            viewModel.updateCardInfoForMode(
                                UsimClientFactory.READER_MODE_OMAPI,
                                "正在读取${OmapiSlotSelector.slotDisplayLabel(onlyReader)}…"
                            )
                        }
                        executeProfileReadOnWorker(
                            appContext = appContext,
                            cfg = nextCfg,
                            mode = UsimClientFactory.READER_MODE_OMAPI,
                            targetReader = onlyReader,
                            isCancelled = isCancelled
                        )
                    }
                    else -> {
                        val slots = presentReaders.map { reader ->
                            val normalized = OmapiSlotSelector.normalizeReaderName(reader)
                            AvailableOmapiSlot(
                                readerName = normalized,
                                cachedHint = resolveSlotPickerHint(appContext, normalized)
                            )
                        }
                        runOnUiIfAlive {
                            uiState = uiState.copy(availableOmapiSlots = slots)
                        }
                    }
                }
            } catch (e: Throwable) {
                if (!isCancelled()) {
                    runOnUiIfAlive {
                        viewModel.updateCardInfoForMode(
                            UsimClientFactory.READER_MODE_OMAPI,
                            "读卡异常: ${e.message}"
                        )
                    }
                }
            }
        }
    }

    private fun runReadProfile(explicitReader: String? = null) {
        if (VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.OFFLINE) {
            viewModel.showGlassBanner("服务在线中，请先断开再单独读卡")
            return
        }
        val cfg = uiState.config
        val mode = UsimClientFactory.normalizeReaderMode(cfg.readerMode)
        val isUsb = UsimClientFactory.isUsbMode(mode)
        val targetReader = if (isUsb) "" else OmapiSlotSelector.normalizeReaderName(explicitReader ?: cfg.preferredSimReader)
        val appContext = applicationContext
        val started = runSerializedCardTask(busyTask = ConfigBusyTask.READ_CARD, busyNotice = null) { isCancelled ->
            try {
                executeProfileReadOnWorker(
                    appContext = appContext,
                    cfg = cfg,
                    mode = mode,
                    targetReader = targetReader,
                    isCancelled = isCancelled
                )
            } catch (e: Throwable) {
                if (!isCancelled()) {
                    runOnUiIfAlive { viewModel.updateCardInfoForMode(mode, "读卡异常: ${e.message}") }
                }
            }
        }
        if (started) {
            val loadingText = when {
                isUsb -> "正在通过 USB OTG 读卡器读取 SIM 卡..."
                targetReader.isNotBlank() -> "正在读取${OmapiSlotSelector.slotDisplayLabel(targetReader)}…"
                else -> "正在读取手机卡槽…"
            }
            viewModel.updateCardInfoForMode(mode, loadingText)
        }
    }

    private fun executeProfileReadOnWorker(
        appContext: Context,
        cfg: VoWiFiConfig,
        mode: String,
        targetReader: String,
        isCancelled: () -> Boolean
    ) {
        val isUsb = UsimClientFactory.isUsbMode(mode)
        UsimClientFactory.create(appContext, mode).use { usim ->
            if (isCancelled()) return
            if (!usim.connect(
                    preferredReader = targetReader.ifBlank { null },
                    usimAidOverride = cfg.usimAidOverride,
                    isimAidOverride = cfg.isimAidOverride,
                    log = VoWiFiForegroundService::appendGlobalLog
                )
            ) {
                if (isCancelled()) return
                val errorText = when {
                    isUsb -> "❌ USB OTG 读卡器连接失败（请检查手机 OTG 开关、USB 授权与 SIM 卡接触，详见「查看日志」）"
                    usim.lastConnectFailure == UsimConnectFailure.PREFERRED_SLOT_ABSENT && targetReader.isNotBlank() ->
                        "❌ 未检测到${OmapiSlotSelector.formatSlotWithReader(targetReader)}，请检查插卡或切换卡槽"
                    usim.lastConnectFailure == UsimConnectFailure.READER_UNAVAILABLE ->
                        "❌ 未检测到可用 SIM / eSIM 卡槽"
                    targetReader.isNotBlank() ->
                        "❌ ${OmapiSlotSelector.formatSlotWithReader(targetReader)}连接失败，请确认应用签名已获该卡 ARA-M 授权，或检查高级参数中的完整 USIM AID"
                    else ->
                        "❌ OMAPI 连接失败（请确认应用签名已获卡片 ARA-M 授权，或检查高级参数中的完整 USIM AID）"
                }
                runOnUiIfAlive { viewModel.updateCardInfoForMode(mode, errorText) }
                return
            }
            if (isCancelled()) return
            val profile = usim.readProfileInfo(VoWiFiForegroundService::appendGlobalLog)
            if (isCancelled()) return
            if (profile == null) {
                runOnUiIfAlive { viewModel.updateCardInfoForMode(mode, "❌ 读取 EF_IMSI 失败") }
                return
            }
            if (!isUsb && profile.readerName.isNotBlank()) {
                val carrier = querySubscriptionCarrierName(appContext, profile.readerName)
                val hint = OmapiSlotSelector.formatSlotHint(carrier, profile.mcc, profile.mnc)
                OmapiUsimClient.saveSlotHint(appContext, profile.readerName, hint)
            }
            val masked = if (profile.imsi.length > 8) "${profile.imsi.take(6)}******${profile.imsi.takeLast(3)}" else profile.imsi
            val summary = buildString {
                append("Reader     : ${profile.readerName}\n")
                if (profile.usimAid.isNotBlank()) {
                    append("USIM AID   : ${profile.usimAid}\n")
                }
                append("MCC / MNC  : ${profile.mcc}-${profile.mnc} (MNC3=${profile.mnc3})\n")
                append("IMSI       : $masked\n")
                append("默认 ePDG  : ${profile.defaultEpdgFqdn}\n")
                append("IMS Domain : ${profile.imsDomain} (ISIM=${profile.hasIsim})\n")
                append("卡内 SMSC  : ${profile.smscNumber ?: "(未读到，收信时自动学习)"}")
            }
            runOnUiIfAlive {
                viewModel.updateCardInfoForMode(mode, summary)
                uiState = uiState.copy(
                    defaultEpdgHint = profile.defaultEpdgFqdn,
                    learnedSmsc = profile.smscNumber ?: uiState.learnedSmsc,
                    activeOmapiReader = if (!isUsb) profile.readerName else uiState.activeOmapiReader
                )
            }
        }
    }

    private fun runTestEpdg() {
        if (VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.OFFLINE) {
            viewModel.showGlassBanner("请先断开在线服务再测试 ePDG")
            return
        }
        val cfg = uiState.config
        val appContext = applicationContext
        val started = runSerializedCardTask(busyTask = ConfigBusyTask.TEST_EPDG) { isCancelled ->
            try {
                val targetReader = if (UsimClientFactory.isUsbMode(cfg.readerMode)) null else cfg.preferredSimReader.ifBlank { null }
                UsimClientFactory.create(appContext, cfg.readerMode).use { usim ->
                    if (isCancelled()) return@runSerializedCardTask
                    if (!usim.connect(
                            preferredReader = targetReader,
                            usimAidOverride = cfg.usimAidOverride,
                            isimAidOverride = cfg.isimAidOverride,
                            log = VoWiFiForegroundService::appendGlobalLog
                        )
                    ) return@runSerializedCardTask
                    if (isCancelled()) return@runSerializedCardTask
                    val profile = usim.readProfileInfo(VoWiFiForegroundService::appendGlobalLog) ?: return@runSerializedCardTask
                    if (isCancelled()) return@runSerializedCardTask
                    IkeV2EpdgClient().connectAndAcquireImsConfig(
                        usimClient = usim,
                        profile = profile,
                        epdgHostOverride = cfg.epdgOverride,
                        apn = cfg.apn,
                        naiOverride = cfg.naiOverride,
                        socks5Proxy = cfg.toSocks5ProxyConfig(),
                        keepAlive = false,
                        log = VoWiFiForegroundService::appendGlobalLog
                    )
                }
            } catch (e: Throwable) {
                if (!isCancelled()) {
                    VoWiFiForegroundService.appendGlobalLog("[异常] ${e.javaClass.name}: ${e.message}")
                }
            }
        }
        if (started) {
            repo.saveConfig(cfg)
            openAppendedDiagnosticLogs("测试 ePDG")
        }
    }

    private fun runTestSocks5Proxy(proxyCfg: Socks5ProxyConfig) {
        val normalized = proxyCfg.copy(enabled = true)
        val key = Socks5ProbeUiState.keyFor(normalized)
        val seq = ++viewModel.socks5ProbeSeq
        uiState = uiState.copy(
            socks5Probe = Socks5ProbeUiState(
                testing = true,
                probeKey = key,
                success = null,
                badgeText = "测速中",
                detailText = ""
            )
        )
        val cfg = uiState.config
        val testDomain = cfg.epdgOverride.trim()
            .ifBlank { uiState.defaultEpdgHint.trim() }
            .ifBlank { "one.one.one.one" }
        runCatching {
            viewModel.probeDiagIo.execute {
                val res = try {
                    Socks5DnsResolver.runConnectivityProbeDetailed(
                        config = normalized,
                        testDomain = testDomain,
                        log = VoWiFiForegroundService::appendGlobalLog
                    )
                } catch (e: Throwable) {
                    val msg = "${e.javaClass.simpleName}: ${e.message}"
                    VoWiFiForegroundService.appendGlobalLog("[异常] $msg")
                    Socks5DnsResolver.ProbeResult(false, null, "测试异常", msg)
                }
                runOnUiIfAlive {
                    if (viewModel.socks5ProbeSeq == seq) {
                        uiState = uiState.copy(
                            socks5Probe = Socks5ProbeUiState(
                                testing = false,
                                probeKey = key,
                                success = res.success,
                                badgeText = res.badgeText,
                                detailText = res.detailText
                            )
                        )
                    }
                }
            }
        }.onFailure {
            if (viewModel.socks5ProbeSeq == seq) {
                uiState = uiState.copy(socks5Probe = Socks5ProbeUiState())
            }
        }
    }

    private fun runFullProbe() {
        if (VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.OFFLINE) {
            viewModel.showGlassBanner("请先断开在线服务再执行诊断")
            return
        }
        val cfg = uiState.config
        val appContext = applicationContext
        val started = runSerializedCardTask(busyTask = ConfigBusyTask.SIM_PROBE) { isCancelled ->
            try {
                if (isCancelled()) return@runSerializedCardTask
                SimProbeEngine(appContext).runAllProbes(
                    usimAidOverride = cfg.usimAidOverride,
                    isimAidOverride = cfg.isimAidOverride,
                    log = VoWiFiForegroundService::appendGlobalLog
                )
            } catch (e: Throwable) {
                if (!isCancelled()) {
                    VoWiFiForegroundService.appendGlobalLog("[异常] ${e.javaClass.name}: ${e.message}")
                }
            }
        }
        if (started) {
            repo.saveConfig(cfg)
            openAppendedDiagnosticLogs("SIM 诊断")
        }
    }

    private fun runTestEnvelope(plmn: String) {
        if (VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.OFFLINE) {
            viewModel.showGlassBanner("请先断开在线服务再切换多 IMSI")
            return
        }
        val cfg = uiState.config
        val mode = UsimClientFactory.normalizeReaderMode(cfg.readerMode)
        val appContext = applicationContext
        val started = runSerializedCardTask(busyTask = ConfigBusyTask.PLMN_SWITCH) { isCancelled ->
            try {
                val targetReader = if (UsimClientFactory.isUsbMode(mode)) null else cfg.preferredSimReader.ifBlank { null }
                UsimClientFactory.create(appContext, mode).use { usim ->
                    if (isCancelled()) return@runSerializedCardTask
                    if (!usim.connect(
                            preferredReader = targetReader,
                            usimAidOverride = cfg.usimAidOverride,
                            isimAidOverride = cfg.isimAidOverride,
                            log = VoWiFiForegroundService::appendGlobalLog
                        )
                    ) return@runSerializedCardTask
                    if (isCancelled()) return@runSerializedCardTask
                    usim.testSendLocationEnvelope(plmn, VoWiFiForegroundService::appendGlobalLog)
                    if (isCancelled()) return@runSerializedCardTask
                    val profile = usim.readProfileInfo { }
                    if (profile != null && !isCancelled()) {
                        val masked = if (profile.imsi.length > 8) "${profile.imsi.take(6)}******${profile.imsi.takeLast(3)}" else profile.imsi
                        val summary = buildString {
                            append("Reader     : ${profile.readerName}\n")
                            if (profile.usimAid.isNotBlank()) {
                                append("USIM AID   : ${profile.usimAid}\n")
                            }
                            append("MCC / MNC  : ${profile.mcc}-${profile.mnc} (MNC3=${profile.mnc3})\n")
                            append("IMSI       : $masked\n")
                            append("默认 ePDG  : ${profile.defaultEpdgFqdn}\n")
                            append("IMS Domain : ${profile.imsDomain} (ISIM=${profile.hasIsim})\n")
                            append("卡内 SMSC  : ${profile.smscNumber ?: "(未读到，收信时自动学习)"}")
                        }
                        runOnUiIfAlive {
                            viewModel.updateCardInfoForMode(mode, summary)
                            uiState = uiState.copy(
                                defaultEpdgHint = profile.defaultEpdgFqdn,
                                learnedSmsc = profile.smscNumber ?: uiState.learnedSmsc
                            )
                        }
                    }
                }
            } catch (e: Throwable) {
                if (!isCancelled()) {
                    VoWiFiForegroundService.appendGlobalLog("[异常] ${e.javaClass.name}: ${e.message}")
                }
            }
        }
        if (started) {
            openAppendedDiagnosticLogs("多 IMSI · PLMN $plmn 切换")
        }
    }
}
