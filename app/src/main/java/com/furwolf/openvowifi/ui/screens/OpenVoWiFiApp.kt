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
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.LocalView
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
import com.furwolf.openvowifi.ui.components.LiquidGlassDock
import com.furwolf.openvowifi.ui.theme.GlassPill
import com.furwolf.openvowifi.ui.theme.LiquidGlassBackdrop
import com.furwolf.openvowifi.ui.theme.LiquidGlassTheme
import com.furwolf.openvowifi.ui.theme.LocalGlassBackdrop
import com.furwolf.openvowifi.ui.theme.glassBackdropSource
import com.furwolf.openvowifi.ui.theme.rememberGlassBackdropState
import kotlinx.coroutines.delay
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
    val backdropState = rememberGlassBackdropState()
    val inChatDetail = state.currentTab == 0 && state.activeChatPeer != null
    val hasActiveCall = state.activeCall != null && state.activeCall.state != ImsSipClient.CallState.IDLE
    val showMiniCallBanner = hasActiveCall && state.callMinimized
    val showFullCallOverlay = hasActiveCall && !state.callMinimized

    // 保留最近一次打开的联系人名，确保聊天页滑出动画期间不闪空
    var lastChatPeer by remember { mutableStateOf(state.activeChatPeer) }
    if (state.activeChatPeer != null) lastChatPeer = state.activeChatPeer

    CompositionLocalProvider(LocalGlassBackdrop provides backdropState) {
        Box(modifier = Modifier.fillMaxSize()) {
            // 底层：极光环境画布 + 轻透顶栏 + 各页内容（录入 Backdrop GraphicsLayer 供悬浮底栏与抽屉实时模糊）
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .glassBackdropSource(backdropState)
            ) {
                LiquidGlassBackdrop(connState = state.connState) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .windowInsetsPadding(
                                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                            )
                    ) {
                        if (showMiniCallBanner) {
                            MiniCallBanner(
                                call = state.activeCall,
                                addStatusBarPadding = false,
                                onExpand = { actions.onMinimizeCall(false) }
                            )
                        }

                        LiquidGlassTopBar(
                            currentTab = state.currentTab,
                            connState = state.connState,
                            statusText = state.statusText,
                            phoneLabel = state.phoneLabel,
                            onToggleOnline = { actions.onToggleOnline(state.connState) }
                        )

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .navigationBarsPadding()
                                .padding(bottom = 86.dp)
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
                }
            }

            // 悬浮层：固定全宽液态玻璃底部导航栏（结构 1，带实时模糊与水滴凸透镜拖动）
            LiquidGlassDock(
                selectedTab = state.currentTab,
                unreadCount = state.totalUnread,
                visible = !inChatDetail,
                onSelectTab = actions::onSelectTab,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
            )

            // 短信聊天页（将在 Commit 3 升级为底部上浮液态玻璃统一面板）
            AnimatedVisibility(
                visible = inChatDetail,
                enter = slideInHorizontally(tween(240)) { it } + fadeIn(tween(180)),
                exit = slideOutHorizontally(tween(220)) { it } + fadeOut(tween(160))
            ) {
                lastChatPeer?.let { peer ->
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (showMiniCallBanner) {
                            MiniCallBanner(
                                call = state.activeCall,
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

            // 全屏语音通话浮层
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
}

@Composable
private fun LiquidGlassTopBar(
    currentTab: Int,
    connState: VoWiFiForegroundService.ConnState,
    statusText: String,
    phoneLabel: String,
    onToggleOnline: () -> Unit,
    onTitleClick: (() -> Unit)? = null
) {
    val glass = LiquidGlassTheme.colors
    val view = LocalView.current

    val pageTitle = when (currentTab) {
        0 -> "短信"
        1 -> "电话"
        2 -> "配置"
        else -> "日志"
    }
    val subtitle = when (connState) {
        VoWiFiForegroundService.ConnState.ONLINE -> phoneLabel.ifBlank { "IMS 已注册" }
        VoWiFiForegroundService.ConnState.CONNECTING ->
            statusText.takeIf { it.isNotBlank() && it != "未上线" } ?: "正在连接…"
        VoWiFiForegroundService.ConnState.OFFLINE -> "离线"
    }
    val capsuleLabel = when (connState) {
        VoWiFiForegroundService.ConnState.ONLINE -> "已上线"
        VoWiFiForegroundService.ConnState.CONNECTING -> "连接中"
        VoWiFiForegroundService.ConnState.OFFLINE -> "未上线"
    }

    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .then(if (onTitleClick != null) Modifier.clickable(onClick = onTitleClick) else Modifier)
                    .semantics(mergeDescendants = true) {
                        liveRegion = LiveRegionMode.Polite
                    }
            ) {
                Text(
                    text = pageTitle,
                    fontSize = 26.sp,
                    lineHeight = 30.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.4).sp,
                    color = glass.fg,
                    maxLines = 1
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = glass.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            GlassPill(
                shadowElevation = 6.dp,
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onToggleOnline()
                },
                modifier = Modifier.height(40.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxHeight()
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    when (connState) {
                        VoWiFiForegroundService.ConnState.ONLINE -> {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .shadow(
                                        elevation = 6.dp,
                                        shape = CircleShape,
                                        ambientColor = glass.online,
                                        spotColor = glass.online
                                    )
                                    .clip(CircleShape)
                                    .background(glass.online)
                            )
                        }
                        VoWiFiForegroundService.ConnState.CONNECTING -> {
                            CircularProgressIndicator(
                                modifier = Modifier.size(13.dp),
                                color = glass.warn,
                                strokeWidth = 2.dp
                            )
                        }
                        VoWiFiForegroundService.ConnState.OFFLINE -> {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(glass.muted.copy(alpha = 0.72f))
                            )
                        }
                    }
                    Text(
                        text = capsuleLabel,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = glass.fg,
                        maxLines = 1
                    )
                }
            }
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
