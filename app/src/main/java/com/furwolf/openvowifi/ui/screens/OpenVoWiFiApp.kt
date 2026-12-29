package com.furwolf.openvowifi.ui.screens

import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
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
import com.furwolf.openvowifi.sim.AvailableOmapiSlot
import com.furwolf.openvowifi.sim.DiscoveredSlotAids
import com.furwolf.openvowifi.sim.OmapiSlotSelector
import com.furwolf.openvowifi.sim.UsimClientFactory
import com.furwolf.openvowifi.ui.components.LiquidDockBottomMargin
import com.furwolf.openvowifi.ui.components.LiquidDockCompactWidth
import com.furwolf.openvowifi.ui.components.LiquidDockFabGap
import com.furwolf.openvowifi.ui.components.LiquidDockFabSize
import com.furwolf.openvowifi.ui.components.LiquidGlassDock
import com.furwolf.openvowifi.ui.components.LiquidGlassFab
import com.furwolf.openvowifi.ui.theme.GlassCard
import com.furwolf.openvowifi.ui.theme.GlassPill
import com.furwolf.openvowifi.ui.theme.LiquidGlassBackdrop
import com.furwolf.openvowifi.ui.theme.LiquidGlassTheme
import com.furwolf.openvowifi.ui.theme.LocalGlassBackdrop
import com.furwolf.openvowifi.ui.theme.blockUnderlyingTouches
import com.furwolf.openvowifi.ui.theme.glassBackdropSource
import com.furwolf.openvowifi.ui.theme.rememberGlassBackdropState
import kotlinx.coroutines.CancellationException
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

enum class ConfigBusyTask(val label: String) {
    SHIZUKU_AID("Shizuku 查询完整 AID"),
    READ_CARD("读取卡槽"),
    TEST_EPDG("测试 ePDG"),
    SIM_PROBE("SIM 诊断"),
    PLMN_SWITCH("PLMN 位置切换")
}

data class OpenVoWiFiUiState(
    val connState: VoWiFiForegroundService.ConnState = VoWiFiForegroundService.ConnState.OFFLINE,
    val statusText: String = "未上线",
    val lastConnError: String? = null,
    val phoneLabel: String = "",
    val learnedSmsc: String? = null,
    val currentTab: Int = 0,
    val activeChatPeer: String? = null,
    val smsComposeOpen: Boolean = false,
    val composeInitialRecipient: String = "",
    val composeMatchedPeer: String? = null,
    val composeMatchedMessages: List<SmsMessageEntity> = emptyList(),
    val conversations: List<ConversationSummary> = emptyList(),
    val chatMessages: List<SmsMessageEntity> = emptyList(),
    val totalUnread: Int = 0,
    val smsDrafts: Map<String, String> = emptyMap(),
    val dialNumber: String = "",
    val dialpadOpen: Boolean = false,
    val callLogs: List<CallLogEntity> = emptyList(),
    val activeCall: ImsSipClient.ActiveCallInfo? = null,
    val callMinimized: Boolean = false,
    val isMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val cardInfoByMode: Map<String, String> = com.furwolf.openvowifi.ui.OpenVoWiFiViewModel.defaultCardInfoByMode(),
    val defaultEpdgHint: String = "",
    val config: VoWiFiConfig = VoWiFiConfig(),
    val socks5Probe: Socks5ProbeUiState = Socks5ProbeUiState(),
    val activeBusyTask: ConfigBusyTask? = null,
    val availableOmapiSlots: List<AvailableOmapiSlot> = emptyList(),
    val activeOmapiReader: String = "",
    val discoveredSlotAids: List<DiscoveredSlotAids> = emptyList(),
    val usbReaderDetected: Boolean = false,
    val usbReaderAuthorized: Boolean = false,
    val usbReaderStatusText: String = "未检测到 USB CCID 读卡器（请开启手机 OTG 并插入）",
    val hasNotifPermission: Boolean = true,
    val hasMicPermission: Boolean = true,
    val logLines: List<String> = emptyList(),
    val logSeq: Long = 0L,
    val logSheetOpen: Boolean = false,
    val glassBannerText: String? = null,
    val glassBannerSeq: Long = 0L
) {
    val shizukuQuerying: Boolean
        get() = activeBusyTask == ConfigBusyTask.SHIZUKU_AID

    fun activeCardInfoText(): String {
        val mode = UsimClientFactory.normalizeReaderMode(config.readerMode)
        return cardInfoByMode[mode] ?: com.furwolf.openvowifi.ui.OpenVoWiFiViewModel.defaultCardInfoForMode(mode)
    }
}

interface OpenVoWiFiActions {
    fun onSelectTab(tab: Int)
    fun onToggleOnline(renderedState: VoWiFiForegroundService.ConnState)
    fun onDismissConnError()
    fun onOpenLogSheet()
    fun onCloseLogSheet()
    fun onOpenChat(peer: String)
    fun onOpenComposeSms()
    fun onMessagePeerFromCallLog(peer: String)
    fun onLookupComposeRecipient(rawRecipient: String)
    fun onCloseChat()
    fun onMarkConversationRead(peer: String)
    fun onSendSms(peer: String, text: String): Boolean
    fun onResendSms(message: SmsMessageEntity)
    fun onSaveSmsDraft(key: String, text: String)
    fun onDeleteConversation(peer: String)
    fun onUpdateDialNumber(number: String)
    fun onSetDialpadOpen(open: Boolean)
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
    fun onSelectOmapiSlot(slot: AvailableOmapiSlot)
    fun onDismissOmapiSlotPicker()
    fun onRefreshUsbReader()
    fun onDiscoverAidViaShizuku()
    fun onApplyDiscoveredSlotAids(slot: DiscoveredSlotAids)
    fun onDismissDiscoveredSlotAids()
    fun onTestEpdg()
    fun onTestSocks5Proxy(config: Socks5ProxyConfig)
    fun onRunSimProbe()
    fun onTestEnvelope(plmn: String)
    fun onCancelBusyTask()
    fun onRequestNotifPermission()
    fun onRequestMicPermission()
    fun onClearLogs()
    fun onShowNotice(message: String)
    fun onCopyText(label: String, text: String, showBanner: Boolean = true)
}

@Composable
fun OpenVoWiFiApp(
    state: OpenVoWiFiUiState,
    actions: OpenVoWiFiActions
) {
    val backdropState = rememberGlassBackdropState()
    val density = LocalDensity.current
    val view = LocalView.current

    val currentTab = state.currentTab.coerceIn(0, 2)
    val smsSheetVisible = currentTab == 0 && (state.smsComposeOpen || state.activeChatPeer != null) && !state.logSheetOpen
    val dialpadOpen = state.dialpadOpen
    val dialNumber = state.dialNumber
    val showDialpadSheet = currentTab == 1 && dialpadOpen && !state.logSheetOpen

    var statusPopoverOpen by remember { mutableStateOf(false) }
    var errorBannerAcked by remember { mutableStateOf(false) }
    var dockScrubbing by remember { mutableStateOf(false) }
    var dockCentered by rememberSaveable { mutableStateOf(currentTab == 2) }
    var dialpadDragOffsetPx by remember { mutableFloatStateOf(0f) }
    var predictiveBackProgress by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(currentTab, dockScrubbing) {
        if (currentTab != 1 && dialpadOpen) actions.onSetDialpadOpen(false)
        if (!dockScrubbing) {
            dockCentered = currentTab == 2
        }
    }
    LaunchedEffect(state.connState, state.logSheetOpen, state.lastConnError) {
        if (state.connState == VoWiFiForegroundService.ConnState.OFFLINE) {
            statusPopoverOpen = false
        }
        if (state.connState != VoWiFiForegroundService.ConnState.OFFLINE || state.lastConnError.isNullOrBlank()) {
            errorBannerAcked = false
        } else if (state.logSheetOpen) {
            // 已开着日志抽屉目睹失败，或刚打开日志查看：视为已阅错误条，避免冗余提示与抽屉跳动
            errorBannerAcked = true
        }
    }

    // 顶部轻量玻璃反馈胶囊（统一所有前台轻提示与隐式复制反馈）
    var bannerVisible by remember { mutableStateOf(false) }
    var bannerDisplayText by remember { mutableStateOf("") }
    LaunchedEffect(state.glassBannerSeq) {
        val text = state.glassBannerText
        if (state.glassBannerSeq > 0L && !text.isNullOrBlank()) {
            bannerDisplayText = text
            bannerVisible = true
            delay(if (text.length > 18) 2200L else 1600L)
            bannerVisible = false
        }
    }

    val hasActiveCall = state.activeCall != null && state.activeCall.state != ImsSipClient.CallState.IDLE
    val showMiniCallBanner = hasActiveCall && state.callMinimized
    val showFullCallOverlay = hasActiveCall && !state.callMinimized

    BackHandler(enabled = !showFullCallOverlay && statusPopoverOpen) {
        statusPopoverOpen = false
    }

    // UI-021: Android 14+ 预测性返回手势支持（短信面板 / 日志抽屉 / 拨号盘跟手预览位移）
    val sheetBackEnabled = !showFullCallOverlay && !statusPopoverOpen &&
        (state.logSheetOpen || smsSheetVisible || showDialpadSheet)
    PredictiveBackHandler(enabled = sheetBackEnabled) { progressFlow ->
        try {
            progressFlow.collect { backEvent ->
                predictiveBackProgress = backEvent.progress.coerceIn(0f, 1f)
            }
            predictiveBackProgress = 0f
            when {
                state.logSheetOpen -> actions.onCloseLogSheet()
                smsSheetVisible -> actions.onCloseChat()
                showDialpadSheet -> actions.onSetDialpadOpen(false)
            }
        } catch (_: CancellationException) {
            predictiveBackProgress = 0f
        }
    }
    val predictiveShiftPx = with(density) { (predictiveBackProgress * 72f).dp.toPx() }

    // 精确测量顶部栏（状态栏 + 迷你通话条 + 大标题与状态胶囊）高度，用于浮窗和上浮面板对齐
    var topHeaderHeightPx by remember { mutableIntStateOf(0) }
    var topBarOnlyHeightPx by remember { mutableIntStateOf(0) }

    // 保留最近一次面板模式与联系人，确保向下滑出动画期间不闪空
    var lastSheetCompose by remember { mutableStateOf(state.smsComposeOpen) }
    var lastChatPeer by remember { mutableStateOf(state.activeChatPeer) }
    SideEffect {
        if (smsSheetVisible) {
            lastSheetCompose = state.smsComposeOpen
            if (state.activeChatPeer != null) lastChatPeer = state.activeChatPeer
        }
    }

    val hasFullSheet = smsSheetVisible || state.logSheetOpen
    val inboxDepthScale by animateFloatAsState(
        targetValue = if (hasFullSheet) 0.975f else 1f,
        animationSpec = tween(220),
        label = "inboxDepthScale"
    )
    val inboxDepthAlpha by animateFloatAsState(
        targetValue = if (hasFullSheet) 0.68f else 1f,
        animationSpec = tween(220),
        label = "inboxDepthAlpha"
    )

    CompositionLocalProvider(LocalGlassBackdrop provides backdropState) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val screenWidthDp = maxWidth
            val screenHeightDp = maxHeight
            val isCompactHeight = screenHeightDp < 620.dp
            val imeInsets = WindowInsets.ime
            val imeVisible by remember(isCompactHeight, smsSheetVisible, density) {
                derivedStateOf {
                    isCompactHeight && smsSheetVisible && imeInsets.getBottom(density) > 0
                }
            }

            // 底层：极光环境画布 + 轻透顶栏 + 各页内容（录入 Backdrop GraphicsLayer 供悬浮底栏与上浮面板实时模糊）
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .glassBackdropSource(backdropState)
            ) {
                LiquidGlassBackdrop(connState = state.connState) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        // 顶部常驻区（即便拉起短信上浮面板或日志抽屉也保持露出且可交互）
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .onSizeChanged { topHeaderHeightPx = it.height }
                                .windowInsetsPadding(
                                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                                )
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onSizeChanged { topBarOnlyHeightPx = it.height }
                            ) {
                                if (showMiniCallBanner) {
                                    MiniCallBanner(
                                        call = state.activeCall,
                                        onExpand = { actions.onMinimizeCall(false) }
                                    )
                                }

                                LiquidGlassTopBar(
                                    currentTab = currentTab,
                                    connState = state.connState,
                                    statusText = state.statusText,
                                    phoneLabel = state.phoneLabel,
                                    onStatusCapsuleClick = {
                                        if (state.connState == VoWiFiForegroundService.ConnState.OFFLINE) {
                                            statusPopoverOpen = false
                                            actions.onToggleOnline(VoWiFiForegroundService.ConnState.OFFLINE)
                                        } else {
                                            statusPopoverOpen = !statusPopoverOpen
                                        }
                                    },
                                    onTitleClick = when {
                                        state.logSheetOpen -> actions::onCloseLogSheet
                                        smsSheetVisible -> actions::onCloseChat
                                        else -> null
                                    }
                                )
                            }

                            // UI-002: 离线连接失败可关闭轻透玻璃错误条（仅未看日志时展示，已开/看过日志后自动收起并保留顶栏错因副标题）
                            val showErrorBanner = state.connState == VoWiFiForegroundService.ConnState.OFFLINE &&
                                !state.lastConnError.isNullOrBlank() &&
                                !state.logSheetOpen &&
                                !errorBannerAcked
                            AnimatedVisibility(
                                visible = showErrorBanner,
                                enter = fadeIn(tween(180)) + slideInVertically(tween(200)) { -it / 3 },
                                exit = fadeOut(tween(140)) + slideOutVertically(tween(160)) { -it / 3 }
                            ) {
                                ConnectionErrorGlassBanner(
                                    errorText = state.lastConnError.orEmpty(),
                                    onOpenLog = {
                                        statusPopoverOpen = false
                                        errorBannerAcked = true
                                        actions.onOpenLogSheet()
                                    },
                                    onDismiss = actions::onDismissConnError
                                )
                            }
                        }

                        // 主内容区（3 个 Tab 流式透出至悬浮液态玻璃底栏后方）
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .graphicsLayer {
                                    transformOrigin = TransformOrigin(0.5f, 0f)
                                    scaleX = inboxDepthScale
                                    scaleY = inboxDepthScale
                                    alpha = inboxDepthAlpha
                                }
                        ) {
                            Crossfade(
                                targetState = currentTab,
                                animationSpec = tween(durationMillis = 180),
                                label = "tabCrossfade"
                            ) { tab ->
                                when (tab) {
                                    0 -> SmsInboxScreen(
                                        conversations = state.conversations,
                                        drafts = state.smsDrafts,
                                        isOnline = state.connState == VoWiFiForegroundService.ConnState.ONLINE,
                                        hasNotifPermission = state.hasNotifPermission,
                                        onRequestNotifPermission = actions::onRequestNotifPermission,
                                        onOpenChat = actions::onOpenChat,
                                        onMarkConversationRead = actions::onMarkConversationRead,
                                        onCallPeer = actions::onPlaceCall,
                                        onDeleteConversation = actions::onDeleteConversation,
                                        onCopyText = actions::onCopyText
                                    )
                                    1 -> DialerScreen(
                                        isOnline = state.connState == VoWiFiForegroundService.ConnState.ONLINE,
                                        hasMicPermission = state.hasMicPermission,
                                        callLogs = state.callLogs,
                                        dialpadVisible = showDialpadSheet,
                                        onFillNumberAndOpenDialpad = { num ->
                                            actions.onUpdateDialNumber(num)
                                            actions.onSetDialpadOpen(true)
                                        },
                                        onCollapseDialpad = { actions.onSetDialpadOpen(false) },
                                        onRequestMicPermission = actions::onRequestMicPermission,
                                        onPlaceCall = actions::onPlaceCall,
                                        onSendSmsToPeer = actions::onMessagePeerFromCallLog,
                                        onCopyText = actions::onCopyText,
                                        onDeleteCallLog = actions::onDeleteCallLog,
                                        onClearCallLogs = actions::onClearCallLogs
                                    )
                                    else -> ConfigScreen(
                                        state = state,
                                        onUpdateConfig = actions::onUpdateConfig,
                                        onReadCard = actions::onReadCard,
                                        onSelectOmapiSlot = actions::onSelectOmapiSlot,
                                        onDismissOmapiSlotPicker = actions::onDismissOmapiSlotPicker,
                                        onRefreshUsbReader = actions::onRefreshUsbReader,
                                        onDiscoverAidViaShizuku = actions::onDiscoverAidViaShizuku,
                                        onApplyDiscoveredSlotAids = actions::onApplyDiscoveredSlotAids,
                                        onDismissDiscoveredSlotAids = actions::onDismissDiscoveredSlotAids,
                                        onTestEpdg = actions::onTestEpdg,
                                        onTestSocks5Proxy = actions::onTestSocks5Proxy,
                                        onRunSimProbe = actions::onRunSimProbe,
                                        onTestEnvelope = actions::onTestEnvelope,
                                        onCancelBusyTask = actions::onCancelBusyTask,
                                        onRequestNotifPermission = actions::onRequestNotifPermission,
                                        onOpenLogSheet = actions::onOpenLogSheet
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 悬浮层 1：A1 紧凑 252dp 3-Tab 液态玻璃底栏（拖动锁位，落位配置页后柔滑居中）
            val dockShiftDp = (LiquidDockFabSize + LiquidDockFabGap) / 2
            val dockOffsetX by animateDpAsState(
                targetValue = if (dockCentered) 0.dp else -dockShiftDp,
                animationSpec = spring(dampingRatio = 0.84f, stiffness = 420f),
                label = "dockOffsetX"
            )
            LiquidGlassDock(
                selectedTab = currentTab,
                unreadCount = state.totalUnread,
                visible = !smsSheetVisible && !showDialpadSheet && !state.logSheetOpen,
                onSelectTab = actions::onSelectTab,
                onScrubStateChanged = { scrubbing -> dockScrubbing = scrubbing },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .offset(x = dockOffsetX)
                    .navigationBarsPadding()
                    .padding(bottom = LiquidDockBottomMargin)
            )

            // 悬浮层 2：电话页半透液态玻璃拨号盘抽屉（位于悬浮层，实时模糊背后通话记录）
            AnimatedVisibility(
                visible = showDialpadSheet,
                enter = slideInVertically(tween(240)) { it } + fadeIn(tween(180)),
                exit = slideOutVertically(tween(200)) { it } + fadeOut(tween(150)),
                modifier = Modifier.align(Alignment.BottomCenter)
            ) {
                DialpadGlassSheet(
                    number = dialNumber,
                    onNumberChange = actions::onUpdateDialNumber,
                    onCollapse = { actions.onSetDialpadOpen(false) },
                    onShowNotice = actions::onShowNotice,
                    onDragOffsetPxChanged = { dialpadDragOffsetPx = it },
                    onPlaceCall = {
                        if (dialNumber.isNotBlank()) {
                            actions.onPlaceCall(dialNumber)
                        }
                    },
                    modifier = Modifier.graphicsLayer {
                        if (showDialpadSheet && !state.logSheetOpen && !smsSheetVisible) {
                            translationY = predictiveShiftPx
                        }
                    }
                )
            }

            // 悬浮层 3：A1 同行独立 60dp 圆形液态玻璃 FAB（短信 `+` / 电话 `拨号盘 ↔ ⌄`；展开拨号盘几乎原地变为 `⌄`）
            val fabVisible = !state.logSheetOpen && !dockCentered &&
                ((currentTab == 0 && !smsSheetVisible) || currentTab == 1)
            val pairWidth = LiquidDockCompactWidth + LiquidDockFabGap + LiquidDockFabSize
            val restingFabEndPad = ((screenWidthDp - pairWidth) / 2).coerceAtLeast(16.dp)
            val fabEndPad by animateDpAsState(
                targetValue = if (showDialpadSheet) 20.dp else restingFabEndPad,
                animationSpec = tween(220),
                label = "fabEndPad"
            )
            val fabBottomPad by animateDpAsState(
                targetValue = if (showDialpadSheet) 21.dp else LiquidDockBottomMargin,
                animationSpec = tween(220),
                label = "fabBottomPad"
            )
            val fabIcon = when {
                currentTab == 0 -> Icons.Rounded.Add
                showDialpadSheet -> Icons.Rounded.KeyboardArrowDown
                else -> Icons.Rounded.Dialpad
            }
            val fabDesc = when {
                currentTab == 0 -> "新建短信"
                showDialpadSheet -> "收起拨号盘"
                else -> "打开拨号盘"
            }
            val fabDragY = remember { Animatable(0f) }
            LaunchedEffect(showDialpadSheet, dialpadDragOffsetPx, predictiveShiftPx) {
                if (showDialpadSheet) {
                    fabDragY.snapTo(dialpadDragOffsetPx + predictiveShiftPx)
                } else if (fabDragY.value != 0f) {
                    fabDragY.animateTo(0f, spring(dampingRatio = 0.82f, stiffness = 420f))
                }
            }
            LiquidGlassFab(
                visible = fabVisible,
                icon = fabIcon,
                contentDescription = fabDesc,
                neutralGlass = showDialpadSheet,
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    if (currentTab == 0) {
                        actions.onOpenComposeSms()
                    } else if (currentTab == 1) {
                        actions.onSetDialpadOpen(!dialpadOpen)
                    }
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = fabEndPad, bottom = fabBottomPad)
                    .graphicsLayer {
                        translationY = fabDragY.value
                    }
            )

            // 悬浮层 4：短信新建与已有对话统一底部上浮液态玻璃面板
            // 常态竖屏精准覆盖至首条短信顶端（露出顶栏与状态胶囊）；仅矮屏/分屏弹键盘时收缩顶距借空间（UI-011）
            val statusTopPad = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
            val normalSheetTopPad = with(density) { topHeaderHeightPx.toDp() }
            val sheetTopPad by animateDpAsState(
                targetValue = if (smsSheetVisible && isCompactHeight && imeVisible) statusTopPad + 6.dp else normalSheetTopPad,
                animationSpec = tween(200),
                label = "smsSheetTopPad"
            )
            AnimatedVisibility(
                visible = smsSheetVisible,
                enter = slideInVertically(tween(250)) { it } + fadeIn(tween(190)),
                exit = slideOutVertically(tween(210)) { it } + fadeOut(tween(160)),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = sheetTopPad)
            ) {
                SmsFloatingSheet(
                    composeMode = lastSheetCompose,
                    composeInitialRecipient = state.composeInitialRecipient,
                    chatPeer = lastChatPeer,
                    chatMessages = state.chatMessages,
                    composeMatchedPeer = state.composeMatchedPeer,
                    composeMatchedMessages = state.composeMatchedMessages,
                    savedDrafts = state.smsDrafts,
                    isOnline = state.connState == VoWiFiForegroundService.ConnState.ONLINE,
                    onLookupComposeRecipient = actions::onLookupComposeRecipient,
                    onSaveDraft = actions::onSaveSmsDraft,
                    onDismiss = actions::onCloseChat,
                    onSendSms = actions::onSendSms,
                    onResendSms = actions::onResendSms,
                    onCallPeer = actions::onPlaceCall,
                    onCopyText = actions::onCopyText,
                    onShowNotice = actions::onShowNotice,
                    modifier = Modifier.graphicsLayer {
                        if (smsSheetVisible && !state.logSheetOpen) {
                            translationY = predictiveShiftPx
                        }
                    }
                )
            }

            // 悬浮层 5：全局底部上浮极简深海烟熏玻璃诊断日志抽屉（UI-025 + UI-019）
            AnimatedVisibility(
                visible = state.logSheetOpen,
                enter = slideInVertically(tween(250)) { it } + fadeIn(tween(190)),
                exit = slideOutVertically(tween(210)) { it } + fadeOut(tween(160)),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = normalSheetTopPad)
            ) {
                LogGlassSheet(
                    lines = state.logLines,
                    logSeq = state.logSeq,
                    onDismiss = actions::onCloseLogSheet,
                    onClear = actions::onClearLogs,
                    onCopyAll = {
                        actions.onCopyText("调试日志", state.logLines.joinToString("\n"), showBanner = false)
                    },
                    onCopyLine = { line ->
                        actions.onCopyText("日志行", line, showBanner = true)
                    },
                    modifier = Modifier.graphicsLayer {
                        if (state.logSheetOpen) {
                            translationY = predictiveShiftPx
                        }
                    }
                )
            }

            // 悬浮层 6：顶栏状态胶囊 152dp 紧凑小浮窗（仅连接中 / 在线态弹出；离线直连不弹）
            val popoverTopOffset = with(density) { (topBarOnlyHeightPx.takeIf { it > 0 } ?: topHeaderHeightPx).toDp() } + statusTopPad
            if (statusPopoverOpen && state.connState != VoWiFiForegroundService.ConnState.OFFLINE) {
                Box(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { statusPopoverOpen = false }
                            )
                    )
                    StatusCapsulePopover(
                        connState = state.connState,
                        isUsbMode = UsimClientFactory.isUsbMode(state.config.readerMode),
                        activeOmapiReader = state.activeOmapiReader.ifBlank { state.config.preferredSimReader },
                        socks5Enabled = state.config.socks5Enabled,
                        hasActiveCall = hasActiveCall,
                        onOpenLog = {
                            statusPopoverOpen = false
                            actions.onOpenLogSheet()
                        },
                        onDisconnectOrCancel = {
                            statusPopoverOpen = false
                            actions.onToggleOnline(state.connState)
                        },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = (popoverTopOffset - 4.dp).coerceAtLeast(statusTopPad + 56.dp), end = 20.dp)
                    )
                }
            }

            // 悬浮层 7：全屏语音通话浮层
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

            // 悬浮层 8：顶部轻量玻璃提示胶囊（统一所有前台轻提示与隐式复制反馈）
            AnimatedVisibility(
                visible = bannerVisible,
                enter = fadeIn(tween(160)) + scaleIn(tween(180), initialScale = 0.92f),
                exit = fadeOut(tween(160)) + scaleOut(tween(160), targetScale = 0.94f),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 8.dp, start = 16.dp, end = 16.dp)
            ) {
                val glass = LiquidGlassTheme.colors
                GlassPill(
                    containerColor = glass.glassSheet,
                    shadowElevation = 10.dp,
                    modifier = Modifier.widthIn(max = 328.dp)
                ) {
                    Text(
                        text = bannerDisplayText,
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = glass.fg,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusCapsulePopover(
    connState: VoWiFiForegroundService.ConnState,
    isUsbMode: Boolean,
    activeOmapiReader: String,
    socks5Enabled: Boolean,
    hasActiveCall: Boolean,
    onOpenLog: () -> Unit,
    onDisconnectOrCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LiquidGlassTheme.colors
    val view = LocalView.current

    GlassCard(
        shape = RoundedCornerShape(20.dp),
        containerColor = glass.glassDialog,
        shadowElevation = 18.dp,
        modifier = modifier
            .width(152.dp)
            .blockUnderlyingTouches()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (connState == VoWiFiForegroundService.ConnState.ONLINE) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("通道", fontSize = 12.sp, color = glass.muted)
                        Text(
                            text = OmapiSlotSelector.formatOnlineChannelLabel(isUsbMode, activeOmapiReader),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.fg
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("网络", fontSize = 12.sp, color = glass.muted)
                        Text(
                            text = if (socks5Enabled) "SOCKS5" else "直连",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (socks5Enabled) glass.onlineFg else glass.fg
                        )
                    }
                }
                HorizontalDivider(color = glass.rimSubtle)
            }

            // >_ 查看日志 ›
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(glass.glassInput)
                    .clickable {
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onOpenLog()
                    }
                    .padding(horizontal = 8.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = ">_",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = glass.accentOnSoft
                    )
                    Text(
                        text = "查看日志",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = glass.fg
                    )
                }
                Icon(
                    imageVector = Icons.Rounded.ChevronRight,
                    contentDescription = null,
                    tint = glass.muted,
                    modifier = Modifier.size(16.dp)
                )
            }

            HorizontalDivider(color = glass.rimSubtle)

            val isConnecting = connState == VoWiFiForegroundService.ConnState.CONNECTING
            val btnLabel = when {
                isConnecting -> "取消连接"
                hasActiveCall -> "挂断下线"
                else -> "断开连接"
            }
            val btnBg = if (!isConnecting && hasActiveCall) glass.dangerFill else glass.keyBg
            val btnFg = when {
                isConnecting -> glass.fg
                hasActiveCall -> glass.onDangerFill
                else -> glass.dangerOnSoft
            }
            val btnBorder = if (!isConnecting && hasActiveCall) null else BorderStroke(1.dp, glass.keyRim)

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(CircleShape)
                    .background(btnBg)
                    .then(if (btnBorder != null) Modifier.border(btnBorder, CircleShape) else Modifier)
                    .clickable {
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onDisconnectOrCancel()
                    }
                    .padding(vertical = 7.dp)
            ) {
                Text(
                    text = btnLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = btnFg
                )
            }
        }
    }
}

@Composable
private fun ConnectionErrorGlassBanner(
    errorText: String,
    onOpenLog: () -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val view = LocalView.current

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(glass.dangerBg)
                .border(BorderStroke(1.dp, glass.danger.copy(alpha = 0.55f)), RoundedCornerShape(18.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(glass.dangerFill)
            )
            Text(
                text = errorText,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                fontWeight = FontWeight.Medium,
                color = glass.fg,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(glass.dangerFill)
                    .clickable {
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onOpenLog()
                    }
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            ) {
                Text(
                    text = "查看日志",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = glass.onDangerFill
                )
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .defaultMinSize(minWidth = 40.dp, minHeight = 40.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onDismiss)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "关闭错误提示",
                    tint = glass.muted,
                    modifier = Modifier.size(16.dp)
                )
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
    onStatusCapsuleClick: () -> Unit,
    onTitleClick: (() -> Unit)? = null
) {
    val glass = LiquidGlassTheme.colors
    val view = LocalView.current

    val pageTitle = when (currentTab) {
        0 -> "短信"
        1 -> "电话"
        else -> "配置"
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
        VoWiFiForegroundService.ConnState.OFFLINE -> "上线"
    }
    val isOffline = connState == VoWiFiForegroundService.ConnState.OFFLINE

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
                borderColorTop = if (isOffline) glass.accent.copy(alpha = 0.70f) else glass.rimTop,
                borderColorBottom = if (isOffline) glass.accent.copy(alpha = 0.45f) else glass.rimBottom,
                shadowElevation = 6.dp,
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onStatusCapsuleClick()
                }
            ) {
                Row(
                    modifier = Modifier
                        .defaultMinSize(minHeight = 42.dp)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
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
                            Icon(
                                imageVector = Icons.Rounded.PowerSettingsNew,
                                contentDescription = null,
                                tint = glass.accentOnSoft,
                                modifier = Modifier.size(15.dp)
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
    onExpand: () -> Unit
) {
    val glass = LiquidGlassTheme.colors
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
            "正在通话 ${call.peerDisplay} · $dur"
        }
        ImsSipClient.CallState.INCOMING_RINGING -> "语音来电 ${call.peerDisplay}"
        else -> "正在呼叫 ${call.peerDisplay}"
    }
    // UI-007: 文案与点击展开行为严格一致，避免写「接听」却仅展开的歧义
    val actionHint = if (call.state == ImsSipClient.CallState.INCOMING_RINGING) "查看来电" else "返回"

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        GlassPill(
            shadowElevation = 6.dp,
            onClick = onExpand,
            modifier = Modifier
                .widthIn(max = 720.dp)
                .fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .shadow(
                                elevation = 6.dp,
                                shape = CircleShape,
                                ambientColor = glass.callGreen,
                                spotColor = glass.callGreen
                            )
                            .clip(CircleShape)
                            .background(glass.callGreen)
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = glass.fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    text = actionHint,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = glass.accentOnSoft
                )
            }
        }
    }
}
