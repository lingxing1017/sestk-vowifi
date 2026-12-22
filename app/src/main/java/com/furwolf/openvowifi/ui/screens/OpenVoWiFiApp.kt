package com.furwolf.openvowifi.ui.screens

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.Sms
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WifiCalling3
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.furwolf.openvowifi.data.CallLogEntity
import com.furwolf.openvowifi.data.ConversationSummary
import com.furwolf.openvowifi.data.SmsMessageEntity
import com.furwolf.openvowifi.data.VoWiFiConfig
import com.furwolf.openvowifi.ike.Socks5ProxyConfig
import com.furwolf.openvowifi.ims.ImsSipClient
import com.furwolf.openvowifi.service.VoWiFiForegroundService
import com.furwolf.openvowifi.sim.DiscoveredSlotAids
import kotlinx.coroutines.delay
import me.sestk.vowifi.R
import java.util.Locale

data class Socks5ProbeUiState(
    val testing: Boolean = false,
    val probeKey: String = "",
    val success: Boolean? = null,
    val badgeText: String = "",
    val detailText: String = ""
) {
    fun matches(config: Socks5ProxyConfig): Boolean =
        probeKey.isNotEmpty() && probeKey == keyFor(config)

    companion object {
        fun keyFor(config: Socks5ProxyConfig): String =
            "${config.displayEndpoint()}|${config.username}|${config.password.length}|${config.password.hashCode()}|${config.remoteDns}"
    }
}

data class OpenVoWiFiUiState(
    val connState: VoWiFiForegroundService.ConnState = VoWiFiForegroundService.ConnState.OFFLINE,
    val statusText: String = "未上线",
    val phoneLabel: String = "",
    val learnedSmsc: String? = null,
    val currentTab: Int = 0,
    val activeChatPeer: String? = null,
    val conversations: List<ConversationSummary> = emptyList(),
    val chatMessages: List<SmsMessageEntity> = emptyList(),
    val totalUnread: Int = 0,
    val callLogs: List<CallLogEntity> = emptyList(),
    val activeCall: ImsSipClient.ActiveCallInfo? = null,
    val callMinimized: Boolean = false,
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val cardInfoText: String = "点击下方「读取当前卡」查看当前激活的 SIM / eSIM 信息",
    val defaultEpdgHint: String = "",
    val config: VoWiFiConfig = VoWiFiConfig(),
    val socks5Probe: Socks5ProbeUiState = Socks5ProbeUiState(),
    val shizukuQuerying: Boolean = false,
    val discoveredSlotAids: List<DiscoveredSlotAids> = emptyList(),
    val usbReaderDetected: Boolean = false,
    val usbReaderAuthorized: Boolean = false,
    val usbReaderStatusText: String = "未检测到 USB CCID 读卡器（请先开启手机 OTG 并插入读卡器）",
    val hasNotifPermission: Boolean = true,
    val hasMicPermission: Boolean = true,
    val logLines: List<String> = emptyList()
)

interface OpenVoWiFiActions {
    fun onSelectTab(tab: Int)
    fun onToggleOnline(renderedState: VoWiFiForegroundService.ConnState)
    fun onOpenChat(peer: String)
    fun onCloseChat()
    fun onSendSms(peer: String, text: String)
    fun onDeleteConversation(peer: String)
    fun onPlaceCall(destNumber: String)
    fun onDeleteCallLog(id: Long)
    fun onClearCallLogs()
    fun onAnswerCall()
    fun onHangupCall()
    fun onToggleMute()
    fun onToggleSpeaker()
    fun onSendDtmf(digit: Char)
    fun onMinimizeCall(minimized: Boolean)
    fun onUpdateConfig(config: VoWiFiConfig, showToast: Boolean)
    fun onReadCard()
    fun onRefreshUsbReader()
    fun onRequestUsbPermission()
    fun onDiscoverAidViaShizuku()
    fun onApplyDiscoveredSlotAids(slot: DiscoveredSlotAids)
    fun onDismissDiscoveredSlotAids()
    fun onTestEpdg()
    fun onTestSocks5Proxy(config: Socks5ProxyConfig)
    fun onRunSimProbe()
    fun onTestEnvelope(plmn: String)
    fun onRequestNotifPermission()
    fun onRequestMicPermission()
    fun onClearLogs()
    fun onCopyText(label: String, text: String)
}

@Composable
fun OpenVoWiFiApp(
    state: OpenVoWiFiUiState,
    actions: OpenVoWiFiActions
) {
    val view = LocalView.current
    val scheme = MaterialTheme.colorScheme
    val navigationColors = NavigationBarItemDefaults.colors(
        selectedIconColor = scheme.onPrimaryContainer,
        selectedTextColor = scheme.primary,
        indicatorColor = scheme.primaryContainer,
        unselectedIconColor = scheme.onSurfaceVariant,
        unselectedTextColor = scheme.onSurfaceVariant
    )
    val inChatDetail = state.currentTab == 0 && state.activeChatPeer != null
    val hasActiveCall = state.activeCall != null && state.activeCall.state != ImsSipClient.CallState.IDLE
    val showMiniCallBanner = hasActiveCall && state.callMinimized
    val showFullCallOverlay = hasActiveCall && !state.callMinimized

    // 保留最近一次打开的联系人名，确保聊天页向右滑出动画期间不闪空
    var lastChatPeer by remember { mutableStateOf(state.activeChatPeer) }
    if (state.activeChatPeer != null) lastChatPeer = state.activeChatPeer

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = {
                Column {
                    OpenVoWiFiTopBar(
                        connState = state.connState,
                        statusText = state.statusText,
                        phoneLabel = state.phoneLabel,
                        onToggleOnline = { actions.onToggleOnline(state.connState) }
                    )
                    if (showMiniCallBanner) {
                        MiniCallBanner(
                            call = state.activeCall!!,
                            addStatusBarPadding = false,
                            onExpand = { actions.onMinimizeCall(false) }
                        )
                    }
                }
            },
            bottomBar = {
                NavigationBar(
                    containerColor = scheme.surface,
                    tonalElevation = 0.dp
                ) {
                    NavigationBarItem(
                        selected = state.currentTab == 0,
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            actions.onSelectTab(0)
                        },
                        icon = {
                            BadgedBox(
                                badge = {
                                    if (state.totalUnread > 0) {
                                        Badge {
                                            Text(if (state.totalUnread > 99) "99+" else state.totalUnread.toString())
                                        }
                                    }
                                }
                            ) {
                                Icon(Icons.Rounded.Sms, contentDescription = null)
                            }
                        },
                        colors = navigationColors,
                        label = { Text("短信") }
                    )
                    NavigationBarItem(
                        selected = state.currentTab == 1,
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            actions.onSelectTab(1)
                        },
                        icon = { Icon(Icons.Rounded.Dialpad, contentDescription = null) },
                        colors = navigationColors,
                        label = { Text("电话") }
                    )
                    NavigationBarItem(
                        selected = state.currentTab == 2,
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            actions.onSelectTab(2)
                        },
                        icon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                        colors = navigationColors,
                        label = { Text("配置") }
                    )
                    NavigationBarItem(
                        selected = state.currentTab == 3,
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            actions.onSelectTab(3)
                        },
                        icon = { Icon(Icons.Rounded.Terminal, contentDescription = null) },
                        colors = navigationColors,
                        label = { Text("日志") }
                    )
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
            ) {
                Crossfade(
                    targetState = state.currentTab,
                    animationSpec = tween(durationMillis = 180),
                    label = "tabCrossfade"
                ) { tab ->
                    when (tab) {
                        0 -> SmsInboxScreen(
                            conversations = state.conversations,
                            isOnline = state.connState == VoWiFiForegroundService.ConnState.ONLINE,
                            onOpenChat = actions::onOpenChat,
                            onDeleteConversation = actions::onDeleteConversation
                        )
                        1 -> DialerScreen(
                            isOnline = state.connState == VoWiFiForegroundService.ConnState.ONLINE,
                            hasMicPermission = state.hasMicPermission,
                            callLogs = state.callLogs,
                            onRequestMicPermission = actions::onRequestMicPermission,
                            onPlaceCall = actions::onPlaceCall,
                            onDeleteCallLog = actions::onDeleteCallLog,
                            onClearCallLogs = actions::onClearCallLogs
                        )
                        2 -> ConfigScreen(
                            state = state,
                            onUpdateConfig = actions::onUpdateConfig,
                            onReadCard = actions::onReadCard,
                            onRefreshUsbReader = actions::onRefreshUsbReader,
                            onRequestUsbPermission = actions::onRequestUsbPermission,
                            onDiscoverAidViaShizuku = actions::onDiscoverAidViaShizuku,
                            onApplyDiscoveredSlotAids = actions::onApplyDiscoveredSlotAids,
                            onDismissDiscoveredSlotAids = actions::onDismissDiscoveredSlotAids,
                            onTestEpdg = actions::onTestEpdg,
                            onTestSocks5Proxy = actions::onTestSocks5Proxy,
                            onRunSimProbe = actions::onRunSimProbe,
                            onTestEnvelope = actions::onTestEnvelope,
                            onRequestNotifPermission = actions::onRequestNotifPermission
                        )
                        3 -> LogScreen(
                            lines = state.logLines,
                            onClear = actions::onClearLogs,
                            onCopyAll = { actions.onCopyText("调试日志", state.logLines.joinToString("\n")) }
                        )
                    }
                }
            }
        }

        // 短信聊天页独立全屏滑入层：不与主 Scaffold 叠加状态栏高度，返回时底层收件箱不跳动
        AnimatedVisibility(
            visible = inChatDetail,
            enter = slideInHorizontally(tween(240)) { it } + fadeIn(tween(180)),
            exit = slideOutHorizontally(tween(220)) { it } + fadeOut(tween(160))
        ) {
            lastChatPeer?.let { peer ->
                Column(modifier = Modifier.fillMaxSize()) {
                    if (showMiniCallBanner) {
                        MiniCallBanner(
                            call = state.activeCall!!,
                            addStatusBarPadding = true,
                            onExpand = { actions.onMinimizeCall(false) }
                        )
                    }
                    SmsChatScreen(
                        peer = peer,
                        messages = state.chatMessages,
                        isOnline = state.connState == VoWiFiForegroundService.ConnState.ONLINE,
                        consumeStatusBarInset = !showMiniCallBanner,
                        onBack = actions::onCloseChat,
                        onSendSms = { text -> actions.onSendSms(peer, text) },
                        onCallPeer = { actions.onPlaceCall(peer) },
                        onDeleteConversation = { actions.onDeleteConversation(peer) },
                        onCopyText = actions::onCopyText
                    )
                }
            }
        }

        // 微信式全屏语音通话浮层
        AnimatedVisibility(
            visible = showFullCallOverlay,
            enter = fadeIn() + slideInVertically { it / 6 },
            exit = fadeOut() + slideOutVertically { it / 6 }
        ) {
            state.activeCall?.let { call ->
                CallOverlayScreen(
                    call = call,
                    isMuted = state.isMuted,
                    isSpeakerOn = state.isSpeakerOn,
                    onMinimize = { actions.onMinimizeCall(true) },
                    onAnswer = actions::onAnswerCall,
                    onHangup = actions::onHangupCall,
                    onToggleMute = actions::onToggleMute,
                    onToggleSpeaker = actions::onToggleSpeaker,
                    onSendDtmf = actions::onSendDtmf
                )
            }
        }
    }
}

@Composable
private fun OpenVoWiFiTopBar(
    connState: VoWiFiForegroundService.ConnState,
    statusText: String,
    phoneLabel: String,
    onToggleOnline: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val (stateLabel, fallbackDetail, actionLabel) = when (connState) {
        VoWiFiForegroundService.ConnState.OFFLINE -> Triple("未上线", "上线后可收发短信和接打电话", "上线")
        VoWiFiForegroundService.ConnState.CONNECTING -> Triple("正在连接", "正在建立运营商连接", "取消连接")
        VoWiFiForegroundService.ConnState.ONLINE -> Triple("已上线", "IMS 已注册", "断开")
    }
    val detail = if (connState == VoWiFiForegroundService.ConnState.ONLINE && phoneLabel.isNotBlank()) {
        phoneLabel
    } else {
        statusText.takeUnless { it.isBlank() || it == stateLabel } ?: fallbackDetail
    }
    val (panelColor, panelContent) = when (connState) {
        VoWiFiForegroundService.ConnState.OFFLINE -> scheme.surfaceContainer to scheme.onSurface
        VoWiFiForegroundService.ConnState.CONNECTING -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        VoWiFiForegroundService.ConnState.ONLINE -> scheme.primaryContainer to scheme.onPrimaryContainer
    }
    val actionPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)

    Surface(color = scheme.surface) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .widthIn(max = 720.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SestkBrandMark(Modifier.size(38.dp))
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.3).sp
                    )
                }

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = panelColor,
                    contentColor = panelContent
                ) {
                    Row(
                        modifier = Modifier.padding(start = 10.dp, top = 3.dp, end = 8.dp, bottom = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            modifier = Modifier.size(34.dp),
                            shape = RoundedCornerShape(10.dp),
                            color = panelContent.copy(alpha = 0.09f),
                            contentColor = panelContent
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (connState == VoWiFiForegroundService.ConnState.CONNECTING) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(17.dp),
                                        color = panelContent,
                                        strokeWidth = 2.dp
                                    )
                                } else {
                                    Icon(
                                        imageVector = if (connState == VoWiFiForegroundService.ConnState.ONLINE) {
                                            Icons.Rounded.WifiCalling3
                                        } else {
                                            Icons.Rounded.WifiOff
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                            }
                        }
                        Column(
                            modifier = Modifier.weight(1f).semantics(mergeDescendants = true) {
                                liveRegion = LiveRegionMode.Polite
                            }
                        ) {
                            Text(
                                text = stateLabel,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (connState == VoWiFiForegroundService.ConnState.OFFLINE) {
                            Button(onClick = onToggleOnline, contentPadding = actionPadding) {
                                Text(actionLabel)
                            }
                        } else {
                            OutlinedButton(
                                onClick = onToggleOnline,
                                contentPadding = actionPadding,
                                border = BorderStroke(1.dp, panelContent.copy(alpha = 0.55f)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = panelContent)
                            ) {
                                Text(actionLabel)
                            }
                        }
                    }
                }
            }
            HorizontalDivider(color = scheme.outlineVariant)
        }
    }
}

@Composable
private fun MiniCallBanner(
    call: ImsSipClient.ActiveCallInfo,
    addStatusBarPadding: Boolean,
    onExpand: () -> Unit
) {
    var elapsedSec by remember(call.callId, call.startedAtMs) { mutableLongStateOf(0L) }
    LaunchedEffect(call.state, call.startedAtMs) {
        while (call.state == ImsSipClient.CallState.ACTIVE && call.startedAtMs > 0L) {
            elapsedSec = maxOf(0L, (System.currentTimeMillis() - call.startedAtMs) / 1000L)
            delay(1000L)
        }
    }
    val label = when (call.state) {
        ImsSipClient.CallState.ACTIVE -> {
            val dur = String.format(Locale.US, "%02d:%02d", elapsedSec / 60, elapsedSec % 60)
            "正在与 ${call.peerDisplay} 通话 ($dur) · 点击返回"
        }
        ImsSipClient.CallState.INCOMING_RINGING -> "语音来电 ${call.peerDisplay} · 点击接听"
        else -> "正在呼叫 ${call.peerDisplay} · 点击返回"
    }

    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onExpand() }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (addStatusBarPadding) Modifier.statusBarsPadding() else Modifier)
                .padding(horizontal = 16.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Call,
                contentDescription = null,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
