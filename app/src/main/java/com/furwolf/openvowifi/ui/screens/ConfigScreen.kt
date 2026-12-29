package com.furwolf.openvowifi.ui.screens

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.SimCard
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.furwolf.openvowifi.data.VoWiFiConfig
import com.furwolf.openvowifi.ike.Socks5ProxyConfig
import com.furwolf.openvowifi.service.VoWiFiForegroundService
import com.furwolf.openvowifi.sim.AvailableOmapiSlot
import com.furwolf.openvowifi.sim.DiscoveredSlotAids
import com.furwolf.openvowifi.sim.OmapiSlotSelector
import com.furwolf.openvowifi.sim.SimAidResolver
import com.furwolf.openvowifi.sim.UsimClientFactory
import com.furwolf.openvowifi.ui.components.LiquidDockBottomClearance
import com.furwolf.openvowifi.ui.theme.GlassCard
import com.furwolf.openvowifi.ui.theme.GlassDialog
import com.furwolf.openvowifi.ui.theme.LiquidGlassTheme
import com.furwolf.openvowifi.ui.theme.pressScale
import kotlinx.coroutines.delay
import me.sestk.vowifi.R

@Composable
fun ConfigScreen(
    state: OpenVoWiFiUiState,
    onUpdateConfig: (VoWiFiConfig, Boolean) -> Unit,
    onReadCard: () -> Unit,
    onSelectOmapiSlot: (AvailableOmapiSlot) -> Unit = {},
    onDismissOmapiSlotPicker: () -> Unit = {},
    onRefreshUsbReader: () -> Unit,
    onDiscoverAidViaShizuku: () -> Unit,
    onApplyDiscoveredSlotAids: (DiscoveredSlotAids) -> Unit,
    onDismissDiscoveredSlotAids: () -> Unit,
    onTestEpdg: () -> Unit,
    onTestSocks5Proxy: (Socks5ProxyConfig) -> Unit,
    onRunSimProbe: () -> Unit,
    onTestEnvelope: (String) -> Unit,
    onCancelBusyTask: () -> Unit = {},
    onRequestNotifPermission: () -> Unit,
    onOpenLogSheet: () -> Unit = {}
) {
    val glass = LiquidGlassTheme.colors
    val view = LocalView.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    var config by remember(state.config) { mutableStateOf(state.config) }
    var usimAidDraft by remember(state.config.usimAidOverride) { mutableStateOf(state.config.usimAidOverride) }
    var isimAidDraft by remember(state.config.isimAidOverride) { mutableStateOf(state.config.isimAidOverride) }
    var envelopePlmn by remember(state.config.lastEnvelopePlmn) { mutableStateOf(state.config.lastEnvelopePlmn) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var showEnvelope by rememberSaveable { mutableStateOf(false) }
    var showSetup by rememberSaveable { mutableStateOf(false) }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    var showProxyDialog by rememberSaveable { mutableStateOf(false) }
    var enableProxyOnDialogSave by rememberSaveable { mutableStateOf(false) }

    var autoSaveTick by remember { mutableIntStateOf(0) }
    var showAutoSaved by remember { mutableStateOf(false) }
    LaunchedEffect(autoSaveTick) {
        if (autoSaveTick > 0) {
            showAutoSaved = true
            delay(1400L)
            showAutoSaved = false
        }
    }

    val appInfo = rememberInstalledAppInfo()
    val canRunDiagnostics = state.connState == VoWiFiForegroundService.ConnState.OFFLINE
    val isOnlineLocked = !canRunDiagnostics
    val activeBusy = state.activeBusyTask
    val isAnyBusy = activeBusy != null
    val canSwitchReader = canRunDiagnostics && !isAnyBusy
    val isUsbMode = UsimClientFactory.isUsbMode(config.readerMode)
    val socks5Config = config.toSocks5ProxyConfig()
    val socks5Error = socks5Config.validateError()
    val savedProxyCandidate = config.copy(socks5Enabled = true).toSocks5ProxyConfig()
    val hasValidSavedProxy = savedProxyCandidate.validateError() == null
    val probeMatchesCurrent = state.socks5Probe.matches(savedProxyCandidate)
    val canReadUsb = canRunDiagnostics && state.usbReaderDetected
    val hasCustomAid = usimAidDraft.isNotBlank() || isimAidDraft.isNotBlank() ||
        config.usimAidOverride.isNotBlank() || config.isimAidOverride.isNotBlank()

    fun updateParam(value: VoWiFiConfig, flashSaved: Boolean = true) {
        config = value
        onUpdateConfig(value, false)
        if (flashSaved) autoSaveTick++
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 680.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, top = 4.dp, end = 16.dp, bottom = LiquidDockBottomClearance + navBottom),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 通知权限提示（仅未授权时显示）
            if (!state.hasNotifPermission) {
                GlassCard(
                    shape = RoundedCornerShape(18.dp),
                    containerColor = glass.warnBg,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.NotificationsActive,
                            contentDescription = null,
                            tint = glass.warnFill,
                            modifier = Modifier.size(19.dp)
                        )
                        Text(
                            text = "开启通知权限，接收后台来电和短信提醒。",
                            fontSize = 12.5.sp,
                            color = glass.fg,
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(glass.warnFill)
                                .clickable(onClick = onRequestNotifPermission)
                                .padding(horizontal = 12.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = "开启",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = glass.onWarnFill
                            )
                        }
                    }
                }
            }

            // 1. 当前 SIM / eSIM
            GlassCard(
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "当前 SIM / eSIM",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = glass.fg,
                            modifier = Modifier.semantics { heading() }
                        )
                        if (isUsbMode) {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(glass.rimSubtle)
                                    .padding(horizontal = 9.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = "USB CCID",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = glass.muted
                                )
                            }
                        } else {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(glass.accentSoft)
                                    .clickable {
                                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                        showSetup = true
                                    }
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Key,
                                    contentDescription = null,
                                    tint = glass.accentOnSoft,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = "签名指纹",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = glass.accentOnSoft,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }

                    // 手机卡槽 / USB OTG 分段切换（UI-022 暗色深凹内槽 + UI-010 忙时互斥锁定）
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(glass.glassInput)
                            .border(BorderStroke(1.dp, glass.rimSubtle), RoundedCornerShape(16.dp))
                            .padding(4.dp)
                            .alpha(if (canSwitchReader) 1f else 0.55f),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        ReaderSegmentButton(
                            icon = Icons.Rounded.SimCard,
                            label = "手机卡槽",
                            selected = !isUsbMode,
                            enabled = canSwitchReader,
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                updateParam(config.copy(readerMode = UsimClientFactory.READER_MODE_OMAPI), flashSaved = false)
                            },
                            modifier = Modifier.weight(1f)
                        )
                        ReaderSegmentButton(
                            icon = Icons.Rounded.Usb,
                            label = "USB OTG",
                            selected = isUsbMode,
                            enabled = canSwitchReader,
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                updateParam(config.copy(readerMode = UsimClientFactory.READER_MODE_USB_CCID), flashSaved = false)
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // 唯一统一信息框（合并 USB 状态与卡信息，绝不套双框、绝不放假授权按钮）
                    UnifiedSimInfoBox(
                        isUsbMode = isUsbMode,
                        usbDetected = state.usbReaderDetected,
                        usbAuthorized = state.usbReaderAuthorized,
                        usbStatusText = state.usbReaderStatusText,
                        cardInfoText = state.activeCardInfoText()
                    )

                    // 左次右主操作按钮（UI-010: 任务运行中原按钮变为 [◌ 取消]，其余互斥操作禁用置灰）
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val leftIsEmphasized = isUsbMode && !state.usbReaderDetected
                        val shizukuSelfBusy = !isUsbMode && activeBusy == ConfigBusyTask.SHIZUKU_AID
                        val leftEnabled = shizukuSelfBusy || !isAnyBusy
                        GlassPillButton(
                            label = if (isUsbMode) "刷新读卡器" else "Shizuku AID",
                            primary = leftIsEmphasized,
                            enabled = leftEnabled,
                            busyCancelling = shizukuSelfBusy,
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                when {
                                    shizukuSelfBusy -> onCancelBusyTask()
                                    isUsbMode -> onRefreshUsbReader()
                                    else -> onDiscoverAidViaShizuku()
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                        val readSelfBusy = activeBusy == ConfigBusyTask.READ_CARD
                        val readEnabled = readSelfBusy || (!isAnyBusy && (if (isUsbMode) canReadUsb else canRunDiagnostics))
                        GlassPillButton(
                            label = if (isUsbMode) "读取 USB 卡" else "读取卡槽",
                            primary = true,
                            enabled = readEnabled,
                            busyCancelling = readSelfBusy,
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                if (readSelfBusy) onCancelBusyTask() else onReadCard()
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // 双模式严格对称：唯一 1 行多 IMSI · PLMN 位置切换折叠区（UI-023 定稿）
                    GlassDisclosureRow(
                        title = "多 IMSI · PLMN 位置切换",
                        expanded = showEnvelope,
                        onToggle = { showEnvelope = !showEnvelope }
                    )

                    AnimatedVisibility(visible = showEnvelope) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = if (isUsbMode) {
                                    "通过 USB 直连上报目标 PLMN，触发多 IMSI 卡切换对应 IMSI（如 DITO 填 51566 切回归属 IMSI）。"
                                } else {
                                    "仅多 IMSI 卡按需使用；上报目标 PLMN 触发切换，若系统拦截 Channel 0 请改用 USB OTG 模式。"
                                },
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                                color = glass.muted
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(
                                    text = "目标 PLMN",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = glass.muted,
                                    modifier = Modifier.padding(horizontal = 4.dp)
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    GlassSingleLineInputBox(
                                        value = envelopePlmn,
                                        onValueChange = { raw ->
                                            val cleaned = raw.filter { it in '0'..'9' }.take(6)
                                            envelopePlmn = cleaned
                                            updateParam(config.copy(lastEnvelopePlmn = cleaned), flashSaved = false)
                                        },
                                        placeholder = "5~6 位数字，如 51566",
                                        enabled = canRunDiagnostics,
                                        keyboardType = KeyboardType.Number,
                                        modifier = Modifier.weight(1f)
                                    )
                                    val envSelfBusy = activeBusy == ConfigBusyTask.PLMN_SWITCH
                                    val envEnabled = envSelfBusy || (canRunDiagnostics && !isAnyBusy && envelopePlmn.length in 5..6)
                                    val envBg = if (envSelfBusy) glass.dangerBg else glass.keyBg
                                    val envRim = if (envSelfBusy) glass.danger else glass.keyRim
                                    val envFg = if (envSelfBusy) glass.dangerOnSoft else glass.fg
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .defaultMinSize(minHeight = 44.dp)
                                            .alpha(if (envEnabled) 1f else 0.45f)
                                            .clip(RoundedCornerShape(16.dp))
                                            .background(envBg)
                                            .border(BorderStroke(1.dp, envRim), RoundedCornerShape(16.dp))
                                            .clickable(enabled = envEnabled) {
                                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                                if (envSelfBusy) {
                                                    onCancelBusyTask()
                                                } else {
                                                    updateParam(config.copy(lastEnvelopePlmn = envelopePlmn), flashSaved = false)
                                                    onTestEnvelope(envelopePlmn)
                                                }
                                            }
                                            .padding(horizontal = 14.dp, vertical = 10.dp)
                                    ) {
                                        if (envSelfBusy) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                CircularProgressIndicator(
                                                    strokeWidth = 2.dp,
                                                    color = envFg,
                                                    modifier = Modifier.size(13.dp)
                                                )
                                                Text(
                                                    text = "取消",
                                                    fontSize = 12.5.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = envFg,
                                                    maxLines = 1,
                                                    softWrap = false
                                                )
                                            }
                                        } else {
                                            Text(
                                                text = "发送并切换",
                                                fontSize = 12.5.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = envFg,
                                                maxLines = 1,
                                                softWrap = false
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. 连接参数（离线自动保存；在线锁定隧道参数并右标「断开后可修改」，仅 SMSC 可改并标「即时生效」）
            GlassCard(
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(11.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "连接参数",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = glass.fg,
                            modifier = Modifier.semantics { heading() }
                        )
                        val badgeColor by animateColorAsState(
                            targetValue = when {
                                isOnlineLocked -> glass.muted
                                showAutoSaved -> glass.onlineFg
                                else -> glass.muted
                            },
                            animationSpec = tween(220),
                            label = "autoSaveBadgeColor"
                        )
                        Text(
                            text = when {
                                isOnlineLocked -> "断开后可修改"
                                showAutoSaved -> "✓ 已自动保存"
                                else -> "编辑自动保存"
                            },
                            fontSize = 12.sp,
                            fontWeight = if (!isOnlineLocked && showAutoSaved) FontWeight.SemiBold else FontWeight.Normal,
                            color = badgeColor
                        )
                    }

                    GlassLabeledInput(
                        label = "ePDG 域名 / IP",
                        value = config.epdgOverride,
                        onValueChange = { updateParam(config.copy(epdgOverride = it)) },
                        placeholder = state.defaultEpdgHint.ifBlank { "留空按当前卡自动推导" },
                        enabled = canRunDiagnostics,
                        keyboardType = KeyboardType.Uri
                    )

                    // SOCKS5 代理摘要行（UI-009: 在线态允许只读点开查看弹窗，输入框与保存置灰）
                    val proxyBorderColor = if (config.socks5Enabled && socks5Error != null) {
                        glass.danger.copy(alpha = 0.65f)
                    } else {
                        glass.inputRim
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(if (isOnlineLocked) 0.76f else 1f)
                            .clip(RoundedCornerShape(16.dp))
                            .background(glass.glassInput)
                            .border(BorderStroke(1.dp, proxyBorderColor), RoundedCornerShape(16.dp))
                            .clickable {
                                enableProxyOnDialogSave = !isOnlineLocked && !config.socks5Enabled && !hasValidSavedProxy
                                showProxyDialog = true
                            }
                            .padding(horizontal = 13.dp, vertical = 10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(9.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        !config.socks5Enabled -> glass.muted.copy(alpha = 0.55f)
                                        socks5Error != null -> glass.danger
                                        else -> glass.online
                                    }
                                )
                        )

                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "SOCKS5 代理",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = glass.fg,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                if (config.socks5Enabled && socks5Error == null && socks5Config.remoteDns) {
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(glass.skySoft)
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = "域名",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = glass.skyOnSoft,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                                if (config.socks5Enabled && probeMatchesCurrent && state.socks5Probe.badgeText.isNotBlank()) {
                                    val ok = state.socks5Probe.success == true
                                    val testing = state.socks5Probe.testing
                                    val (tagBg, tagFg) = when {
                                        testing -> glass.skySoft to glass.skyOnSoft
                                        ok -> glass.onlineBg to glass.onlineFg
                                        else -> glass.dangerBg to glass.dangerOnSoft
                                    }
                                    val rowBadge = if (ok) {
                                        state.socks5Probe.badgeText.removePrefix("UDP ")
                                    } else {
                                        state.socks5Probe.badgeText
                                    }
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(tagBg)
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = rowBadge,
                                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = tagFg,
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }

                            Text(
                                text = when {
                                    !config.socks5Enabled && hasValidSavedProxy ->
                                        "已关闭 · ${savedProxyCandidate.displayEndpoint()}"
                                    !config.socks5Enabled -> "已关闭 · 走系统直连"
                                    socks5Error == null && socks5Config.hasAuth ->
                                        "${socks5Config.displayEndpoint()} · 已认证"
                                    socks5Error == null ->
                                        socks5Config.displayEndpoint()
                                    else -> "未设置地址 · 点此填写"
                                },
                                fontSize = 11.5.sp,
                                fontFamily = if (hasValidSavedProxy) FontFamily.Monospace else FontFamily.Default,
                                color = if (config.socks5Enabled && socks5Error != null) glass.danger else glass.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = "编辑代理",
                            tint = glass.muted,
                            modifier = Modifier.size(18.dp)
                        )

                        LiquidGlassSwitch(
                            checked = config.socks5Enabled,
                            enabled = canRunDiagnostics,
                            onCheckedChange = { enabled ->
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                if (enabled && !hasValidSavedProxy) {
                                    enableProxyOnDialogSave = true
                                    showProxyDialog = true
                                } else {
                                    updateParam(config.copy(socks5Enabled = enabled))
                                }
                            }
                        )
                    }

                    // 高级参数折叠区（含全部 5 项：APN / NAI / SMSC / USIM AID / ISIM AID）
                    GlassDisclosureRow(
                        title = if (showAdvanced) {
                            "收起高级参数（APN / NAI / SMSC / AID）"
                        } else {
                            "高级参数 · APN / NAI / SMSC / AID"
                        },
                        expanded = showAdvanced,
                        onToggle = { showAdvanced = !showAdvanced }
                    )

                    AnimatedVisibility(visible = showAdvanced) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            GlassLabeledInput(
                                label = "APN (IDr)",
                                value = config.apn,
                                onValueChange = { updateParam(config.copy(apn = it)) },
                                placeholder = "默认 ims",
                                enabled = canRunDiagnostics
                            )
                            GlassLabeledInput(
                                label = "NAI 覆盖",
                                value = config.naiOverride,
                                onValueChange = { updateParam(config.copy(naiOverride = it)) },
                                placeholder = "留空按 3GPP 标准生成",
                                enabled = canRunDiagnostics
                            )
                            // UI-009 定稿：仅 SMSC 在线保持可实时编辑，并在在线态于标签同行右侧标注「即时生效」
                            GlassLabeledInput(
                                label = "SMSC 短信中心号码",
                                trailingLabel = if (isOnlineLocked) "即时生效" else null,
                                value = config.smscOverride,
                                onValueChange = { updateParam(config.copy(smscOverride = it)) },
                                placeholder = state.learnedSmsc?.let { "当前自动学习：$it" }
                                    ?: "留空时从卡内读取或收信学习",
                                enabled = true,
                                keyboardType = KeyboardType.Phone
                            )
                            val usimAidValid = SimAidResolver.isValidOptionalAidInput(usimAidDraft)
                            GlassLabeledInput(
                                label = "USIM 完整 AID（可选）",
                                value = usimAidDraft,
                                onValueChange = { next ->
                                    usimAidDraft = next
                                    if (SimAidResolver.isValidOptionalAidInput(next)) {
                                        updateParam(config.copy(usimAidOverride = next))
                                    }
                                },
                                placeholder = "留空自动匹配，例 A0000000871002...",
                                enabled = canRunDiagnostics
                            )
                            if (!usimAidValid) {
                                Text(
                                    text = "USIM AID 需为 10~32 位偶数长度十六进制字符（5~16 字节），合法后自动保存",
                                    fontSize = 11.5.sp,
                                    color = glass.dangerOnSoft,
                                    modifier = Modifier.padding(horizontal = 4.dp)
                                )
                            }
                            val isimAidValid = SimAidResolver.isValidOptionalAidInput(isimAidDraft)
                            GlassLabeledInput(
                                label = "ISIM 完整 AID（可选）",
                                value = isimAidDraft,
                                onValueChange = { next ->
                                    isimAidDraft = next
                                    if (SimAidResolver.isValidOptionalAidInput(next)) {
                                        updateParam(config.copy(isimAidOverride = next))
                                    }
                                },
                                placeholder = "留空自动推导或复用 USIM",
                                enabled = canRunDiagnostics
                            )
                            if (!isimAidValid) {
                                Text(
                                    text = "ISIM AID 需为 10~32 位偶数长度十六进制字符（5~16 字节），合法后自动保存",
                                    fontSize = 11.5.sp,
                                    color = glass.dangerOnSoft,
                                    modifier = Modifier.padding(horizontal = 4.dp)
                                )
                            }
                            if (hasCustomAid) {
                                Text(
                                    text = "清空自定义 AID（恢复自动匹配）",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = glass.dangerOnSoft,
                                    modifier = Modifier
                                        .alpha(if (canRunDiagnostics) 1f else 0.42f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable(enabled = canRunDiagnostics) {
                                            usimAidDraft = ""
                                            isimAidDraft = ""
                                            updateParam(config.copy(usimAidOverride = "", isimAidOverride = ""))
                                        }
                                        .padding(horizontal = 4.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }

            // 3. 连接诊断（UI-023 瘦身：迁出多 IMSI，右上附「>_ 查看日志」入口 + 测试 ePDG / SIM 诊断）
            GlassCard(
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "连接诊断",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = glass.fg,
                                modifier = Modifier.semantics { heading() }
                            )
                            if (isOnlineLocked) {
                                Text(
                                    text = "断开后可用",
                                    fontSize = 11.5.sp,
                                    color = glass.muted
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(glass.accentSoft)
                                .clickable {
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    onOpenLogSheet()
                                }
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = ">_",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = glass.accentOnSoft
                            )
                            Text(
                                text = "查看日志",
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = glass.accentOnSoft,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val epdgSelfBusy = activeBusy == ConfigBusyTask.TEST_EPDG
                        val simSelfBusy = activeBusy == ConfigBusyTask.SIM_PROBE
                        GlassPillButton(
                            label = "测试 ePDG",
                            primary = false,
                            enabled = epdgSelfBusy || (canRunDiagnostics && !isAnyBusy),
                            busyCancelling = epdgSelfBusy,
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                if (epdgSelfBusy) onCancelBusyTask() else onTestEpdg()
                            },
                            modifier = Modifier.weight(1f)
                        )
                        GlassPillButton(
                            label = "SIM 诊断",
                            primary = false,
                            enabled = simSelfBusy || (canRunDiagnostics && !isAnyBusy),
                            busyCancelling = simSelfBusy,
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                if (simSelfBusy) onCancelBusyTask() else onRunSimProbe()
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // 4. 关于（紧凑单块卡片：左品牌图标，第一行左名称 + 右小巧胶囊 ⓘ 网络与资费，第二行独占全宽零截断）
            GlassCard(
                shape = RoundedCornerShape(24.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    SestkBrandMark(Modifier.size(44.dp))
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = stringResource(R.string.app_name),
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = glass.fg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(glass.accentSoft)
                                    .clickable { showHelp = true }
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Info,
                                    contentDescription = null,
                                    tint = glass.accentOnSoft,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = "网络与资费",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = glass.accentOnSoft,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                        Text(
                            text = appInfo.versionName?.let { "v$it" } ?: "未知版本",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp,
                            color = glass.muted
                        )
                    }
                }
            }
        }
    }

    if (showSetup) CardSetupDialog(appInfo.signingFingerprints, onDismiss = { showSetup = false })
    if (showHelp) ConnectionHelpDialog(onDismiss = { showHelp = false })
    if (showProxyDialog) {
        Socks5ProxyDialog(
            initialConfig = config,
            probeState = state.socks5Probe,
            readOnly = isOnlineLocked,
            autoEnableOnSave = enableProxyOnDialogSave,
            onTestProxy = onTestSocks5Proxy,
            onSave = { savedProxy ->
                val next = if (savedProxy == null) {
                    config.copy(
                        socks5Enabled = false,
                        socks5Host = "",
                        socks5Port = "",
                        socks5Username = "",
                        socks5Password = "",
                        socks5RemoteDns = false
                    )
                } else {
                    config.copy(
                        socks5Enabled = if (enableProxyOnDialogSave) true else config.socks5Enabled,
                        socks5Host = savedProxy.cleanHost,
                        socks5Port = savedProxy.port.toString(),
                        socks5Username = savedProxy.username,
                        socks5Password = savedProxy.password,
                        socks5RemoteDns = savedProxy.remoteDns
                    )
                }
                config = next
                onUpdateConfig(next, true)
                enableProxyOnDialogSave = false
                showProxyDialog = false
            },
            onDismiss = {
                enableProxyOnDialogSave = false
                showProxyDialog = false
            }
        )
    }
    val currentOmapiReader = config.preferredSimReader.ifBlank { state.activeOmapiReader }
    if (state.availableOmapiSlots.isNotEmpty()) {
        SelectSimSlotDialog(
            slots = state.availableOmapiSlots,
            currentReader = currentOmapiReader,
            onSelect = onSelectOmapiSlot,
            onDismiss = onDismissOmapiSlotPicker
        )
    }
    if (state.discoveredSlotAids.isNotEmpty()) {
        DiscoveredSlotAidDialog(
            slots = state.discoveredSlotAids,
            currentReader = currentOmapiReader,
            onSelect = onApplyDiscoveredSlotAids,
            onDismiss = onDismissDiscoveredSlotAids
        )
    }
}

@Composable
private fun UnifiedSimInfoBox(
    isUsbMode: Boolean,
    usbDetected: Boolean,
    usbAuthorized: Boolean,
    usbStatusText: String,
    cardInfoText: String
) {
    val glass = LiquidGlassTheme.colors
    val dotColor = when {
        usbAuthorized -> glass.online
        usbDetected -> glass.warn
        else -> glass.muted
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(glass.glassInput)
            .border(BorderStroke(1.dp, glass.rimSubtle), RoundedCornerShape(16.dp))
            .padding(12.dp)
    ) {
        when {
            !isUsbMode -> {
                Text(
                    text = cardInfoText,
                    fontFamily = if (cardInfoText.contains('\n')) FontFamily.Monospace else FontFamily.Default,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = glass.muted
                )
            }
            !usbDetected -> {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 5.dp)
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Text(
                        text = "未检测到 USB CCID 读卡器（请开启手机 OTG 并插入）",
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = glass.muted
                    )
                }
            }
            !usbAuthorized -> {
                val cleanStatus = usbStatusText.removePrefix("🔌 ")
                Row(
                    horizontalArrangement = Arrangement.spacedBy(9.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Box(
                        modifier = Modifier
                            .padding(top = 5.dp)
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Text(
                        text = cleanStatus,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = glass.fg
                    )
                }
            }
            else -> {
                val cleanStatus = usbStatusText
                    .removePrefix("✅ ")
                    .removePrefix("已检测到 ")
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(dotColor)
                        )
                        Text(
                            text = "$cleanStatus（免 ARA-M）",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.onlineFg
                        )
                    }
                    Text(
                        text = cardInfoText,
                        fontFamily = if (cardInfoText.contains('\n')) FontFamily.Monospace else FontFamily.Default,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = glass.muted
                    )
                }
            }
        }
    }
}

@Composable
private fun ReaderSegmentButton(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LiquidGlassTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) glass.glassPillActive else Color.Transparent)
            .clickable(enabled = enabled, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) glass.fg else glass.muted,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) glass.fg else glass.muted,
            maxLines = 1
        )
    }
}

@Composable
private fun GlassPillButton(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    busyCancelling: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LiquidGlassTheme.colors
    val bg = when {
        busyCancelling && primary -> glass.dangerFill
        busyCancelling -> glass.dangerBg
        primary -> glass.accentFill
        else -> glass.keyBg
    }
    val fg = when {
        busyCancelling && primary -> glass.onDangerFill
        busyCancelling -> glass.dangerOnSoft
        primary -> glass.onAccent
        else -> glass.fg
    }
    val borderColor = when {
        busyCancelling && primary -> Color.Transparent
        busyCancelling -> glass.danger
        primary -> Color.White.copy(alpha = if (glass.isDark) 0.18f else 0.28f)
        else -> glass.keyRim
    }

    val btnInteraction = remember { MutableInteractionSource() }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .defaultMinSize(minHeight = 44.dp)
            .pressScale(btnInteraction, enabled = enabled)
            .alpha(if (enabled) 1f else 0.42f)
            .clip(CircleShape)
            .background(bg)
            .border(BorderStroke(1.dp, borderColor), CircleShape)
            .clickable(
                enabled = enabled,
                interactionSource = btnInteraction,
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        if (busyCancelling) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    color = fg,
                    modifier = Modifier.size(13.dp)
                )
                Text(
                    text = "取消",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = fg,
                    maxLines = 1,
                    softWrap = false
                )
            }
        } else {
            Text(
                text = label,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun GlassDisclosureRow(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit
) {
    val glass = LiquidGlassTheme.colors
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onToggle)
            .semantics { stateDescription = if (expanded) "已展开" else "已收起" }
            .padding(horizontal = 2.dp, vertical = 4.dp)
    ) {
        Text(
            text = title,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = glass.accent,
            modifier = Modifier.weight(1f)
        )
        Icon(
            imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = null,
            tint = glass.accent,
            modifier = Modifier.size(18.dp)
        )
    }
}

@Composable
private fun GlassLabeledInput(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    trailingLabel: String? = null,
    enabled: Boolean = true,
    keyboardType: KeyboardType = KeyboardType.Ascii
) {
    val glass = LiquidGlassTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = glass.muted
            )
            if (!trailingLabel.isNullOrBlank()) {
                Text(
                    text = trailingLabel,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = glass.onlineFg
                )
            }
        }
        GlassSingleLineInputBox(
            value = value,
            onValueChange = onValueChange,
            placeholder = placeholder,
            enabled = enabled,
            keyboardType = keyboardType
        )
    }
}

@Composable
private fun GlassSingleLineInputBox(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    keyboardType: KeyboardType = KeyboardType.Ascii,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailing: (@Composable () -> Unit)? = null
) {
    val glass = LiquidGlassTheme.colors
    var focused by remember { mutableStateOf(false) }
    val borderColor by animateColorAsState(
        targetValue = if (focused && enabled) glass.accent.copy(alpha = 0.72f) else glass.inputRim,
        animationSpec = tween(160),
        label = "inputBorder"
    )

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .height(42.dp)
            .alpha(if (enabled) 1f else 0.56f)
            .clip(RoundedCornerShape(16.dp))
            .background(glass.glassInput)
            .border(BorderStroke(1.dp, borderColor), RoundedCornerShape(16.dp))
            .padding(start = 13.dp, end = if (trailing != null) 4.dp else 13.dp)
    ) {
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier.weight(1f)
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    fontSize = 12.5.sp,
                    color = glass.muted.copy(alpha = 0.76f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                readOnly = !enabled,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodySmall.copy(
                    color = glass.fg,
                    fontSize = 12.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum"
                ),
                cursorBrush = SolidColor(glass.accent),
                visualTransformation = visualTransformation,
                keyboardOptions = KeyboardOptions(
                    keyboardType = keyboardType,
                    autoCorrectEnabled = false
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.isFocused }
            )
        }
        if (trailing != null) {
            trailing()
        }
    }
}

@Composable
private fun LiquidGlassSwitch(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val trackColor by animateColorAsState(
        targetValue = if (checked) glass.accentFill else glass.switchOffTrack,
        animationSpec = tween(180),
        label = "switchTrack"
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 18.dp else 2.dp,
        animationSpec = tween(180),
        label = "switchThumb"
    )

    Box(
        contentAlignment = Alignment.CenterStart,
        modifier = Modifier
            .size(width = 42.dp, height = 24.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .clip(CircleShape)
            .background(trackColor)
            .border(
                BorderStroke(1.dp, if (checked) Color.Transparent else glass.switchOffRim),
                CircleShape
            )
            .clickable(enabled = enabled, role = Role.Switch) { onCheckedChange(!checked) }
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffset)
                .size(20.dp)
                .shadow(2.dp, CircleShape)
                .clip(CircleShape)
                .background(Color.White)
        )
    }
}

@Composable
private fun Socks5ProxyDialog(
    initialConfig: VoWiFiConfig,
    probeState: Socks5ProbeUiState,
    readOnly: Boolean,
    autoEnableOnSave: Boolean,
    onTestProxy: (Socks5ProxyConfig) -> Unit,
    onSave: (Socks5ProxyConfig?) -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val initialEndpoint = remember(initialConfig) {
        val h = Socks5ProxyConfig.normalizeHost(initialConfig.socks5Host)
        if (h.isBlank()) {
            ""
        } else {
            val port = initialConfig.socks5Port.trim().ifEmpty { Socks5ProxyConfig.DEFAULT_PORT.toString() }
            if (h.contains(':')) "[$h]:$port" else "$h:$port"
        }
    }
    var endpointInput by rememberSaveable { mutableStateOf(initialEndpoint) }
    var remoteDns by rememberSaveable { mutableStateOf(initialConfig.socks5RemoteDns) }
    var needAuth by rememberSaveable {
        mutableStateOf(initialConfig.socks5Username.isNotEmpty() || initialConfig.socks5Password.isNotEmpty())
    }
    var username by rememberSaveable { mutableStateOf(initialConfig.socks5Username) }
    var password by rememberSaveable { mutableStateOf(initialConfig.socks5Password) }
    var showPassword by rememberSaveable { mutableStateOf(false) }

    val parseResult = remember(endpointInput, remoteDns, needAuth, username, password) {
        Socks5ProxyConfig.parseEndpointInput(
            raw = endpointInput,
            username = if (needAuth) username else "",
            password = if (needAuth) password else "",
            remoteDns = remoteDns
        )
    }
    val validConfig = parseResult.config
    val clearingExisting = endpointInput.isBlank() && initialEndpoint.isNotBlank()
    val canSave = !readOnly && (validConfig != null || clearingExisting)
    val probeMatchesDraft = validConfig != null && probeState.matches(validConfig)

    GlassDialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "SOCKS5 代理",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = glass.fg
                    )
                    if (readOnly) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(glass.rimSubtle)
                                .padding(horizontal = 7.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = "只读",
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = glass.muted
                            )
                        }
                    }
                }
                if (probeMatchesDraft && !probeState.testing && probeState.badgeText.isNotBlank()) {
                    val ok = probeState.success == true
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(if (ok) glass.onlineBg else glass.dangerBg)
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = if (ok) probeState.badgeText.removePrefix("UDP ") else probeState.badgeText,
                            style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (ok) glass.onlineFg else glass.dangerOnSoft
                        )
                    }
                }
            }

            if (readOnly) {
                Text(
                    text = "当前在线中，代理配置仅可查看；断开连接后可修改。",
                    fontSize = 11.5.sp,
                    color = glass.muted
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = "代理地址 (host:port 或 socks5:// 链接，仅支持 UDP)",
                    fontSize = 11.5.sp,
                    color = glass.muted,
                    modifier = Modifier.padding(horizontal = 2.dp)
                )
                GlassSingleLineInputBox(
                    value = endpointInput,
                    onValueChange = { raw ->
                        val uriCheck = Socks5ProxyConfig.parseEndpointInput(raw)
                        if ((uriCheck.extractedCredentials || uriCheck.extractedRemoteDns) && uriCheck.config != null) {
                            if (uriCheck.extractedCredentials) {
                                needAuth = true
                                username = uriCheck.config.username
                                password = uriCheck.config.password
                            }
                            if (uriCheck.extractedRemoteDns) {
                                remoteDns = true
                            }
                            endpointInput = uriCheck.config.displayEndpoint()
                        } else {
                            endpointInput = raw
                        }
                    },
                    placeholder = "127.0.0.1:7890",
                    enabled = !readOnly,
                    keyboardType = KeyboardType.Uri
                )

                val helperText = when {
                    clearingExisting -> "清空地址保存将同时关闭 SOCKS5 代理"
                    endpointInput.isBlank() -> "支持 IPv4 / 域名 / [IPv6]:端口，默认 1080"
                    parseResult.error != null -> parseResult.error
                    validConfig != null && validConfig.remoteDns -> "${validConfig.displayEndpoint()} · 域名直传"
                    validConfig != null -> "${validConfig.displayEndpoint()} · UDP"
                    else -> ""
                }
                Text(
                    text = helperText,
                    fontSize = 11.5.sp,
                    color = if (endpointInput.isNotBlank() && parseResult.error != null) glass.dangerOnSoft else glass.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 2.dp)
                )

                if (probeMatchesDraft && probeState.success == false && probeState.detailText.isNotBlank()) {
                    Text(
                        text = probeState.detailText,
                        fontSize = 11.5.sp,
                        color = glass.dangerOnSoft,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 2.dp)
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(enabled = !readOnly) { remoteDns = !remoteDns }
                    .padding(horizontal = 2.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = "向代理传递域名",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = glass.fg
                    )
                    Text(
                        text = "跳过本机 DNS，便于 Clash/mihomo 按域名分流",
                        fontSize = 11.5.sp,
                        color = glass.muted
                    )
                }
                LiquidGlassSwitch(
                    checked = remoteDns,
                    enabled = !readOnly,
                    onCheckedChange = { remoteDns = it }
                )
            }

            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (readOnly) 0.56f else 1f)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(enabled = !readOnly) { needAuth = !needAuth },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Checkbox(
                        checked = needAuth,
                        enabled = !readOnly,
                        onCheckedChange = { needAuth = it },
                        colors = CheckboxDefaults.colors(
                            checkedColor = glass.accentFill,
                            checkmarkColor = glass.onAccent
                        )
                    )
                    Text(
                        text = "需要用户名和密码",
                        fontSize = 13.sp,
                        color = glass.fg
                    )
                }

                AnimatedVisibility(visible = needAuth) {
                    Column(
                        modifier = Modifier.padding(top = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        GlassSingleLineInputBox(
                            value = username,
                            onValueChange = { username = it },
                            placeholder = "用户名",
                            enabled = !readOnly,
                            keyboardType = KeyboardType.Ascii
                        )
                        GlassSingleLineInputBox(
                            value = password,
                            onValueChange = { password = it },
                            placeholder = "密码",
                            enabled = !readOnly,
                            keyboardType = KeyboardType.Password,
                            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                            trailing = {
                                IconButton(
                                    onClick = { showPassword = !showPassword },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        imageVector = if (showPassword) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                        contentDescription = if (showPassword) "隐藏密码" else "显示密码",
                                        tint = glass.muted,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val canTest = !readOnly && validConfig != null && !probeState.testing
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier
                        .height(36.dp)
                        .alpha(if (canTest) 1f else 0.45f)
                        .clip(CircleShape)
                        .background(glass.keyBg)
                        .border(BorderStroke(1.dp, glass.keyRim), CircleShape)
                        .clickable(enabled = canTest) { validConfig?.let(onTestProxy) }
                        .padding(horizontal = 13.dp)
                ) {
                    if (probeState.testing && probeMatchesDraft) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                            color = glass.accent
                        )
                        Text("测速中", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = glass.fg)
                    } else if (probeMatchesDraft && probeState.success == true) {
                        Text(
                            text = "✓ ${probeState.badgeText}",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.onlineFg,
                            maxLines = 1,
                            softWrap = false
                        )
                    } else {
                        Text(
                            text = "测试 UDP",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.fg,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(if (readOnly) "关闭" else "取消", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = glass.muted)
                    }
                    val saveLabel = when {
                        clearingExisting -> "清空并关闭"
                        autoEnableOnSave -> "保存并启用"
                        else -> "保存"
                    }
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .height(36.dp)
                            .alpha(if (canSave) 1f else 0.42f)
                            .clip(CircleShape)
                            .background(glass.accentFill)
                            .clickable(enabled = canSave) {
                                if (clearingExisting) onSave(null) else validConfig?.let(onSave)
                            }
                            .padding(horizontal = 16.dp)
                    ) {
                        Text(
                            text = saveLabel,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.onAccent
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectionHelpDialog(onDismiss: () -> Unit) {
    val glass = LiquidGlassTheme.colors
    GlassDialog(onDismissRequest = onDismiss) {
        Text(
            text = "网络与资费提示",
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
            color = glass.fg
        )
        Spacer(Modifier.height(12.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            HelpNote(
                title = "ePDG 超时 / 地区 IP 限制",
                text = "若日志解析到 198.18.0.0/15，可能是本机代理 TUN 的 fake-ip，可将 3gppnetwork.org 排除 fake-ip。若运营商限制来源地区 IP，可在「连接参数」开启内置 SOCKS5 UDP 代理（需代理与上游节点支持 UDP ASSOCIATE）。"
            )
            HelpNote(
                title = "运营商资费与漫游",
                text = "VoWiFi 上线不代表免资费。通话与短信按运营商原套餐及归属地/漫游规则计费，请在运营商账户核对套餐余额及扣费明细。"
            )
            HelpNote(
                title = "锁屏后离线",
                text = "检查系统电池管理是否限制本应用后台运行，并开启通知以接收来电和短信提醒。"
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(glass.accentFill)
                    .clickable(onClick = onDismiss)
                    .padding(horizontal = 18.dp, vertical = 9.dp)
            ) {
                Text(
                    text = "知道了",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = glass.onAccent
                )
            }
        }
    }
}

@Composable
private fun HelpNote(title: String, text: String) {
    val glass = LiquidGlassTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = glass.fg)
        Text(text, fontSize = 12.sp, lineHeight = 18.sp, color = glass.muted)
    }
}

@Composable
private fun SelectSimSlotDialog(
    slots: List<AvailableOmapiSlot>,
    currentReader: String,
    onSelect: (AvailableOmapiSlot) -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val normalizedCurrent = OmapiSlotSelector.normalizeReaderName(currentReader)
    GlassDialog(onDismissRequest = onDismiss) {
        Text(
            text = "选择卡槽",
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
            color = glass.fg
        )
        Spacer(Modifier.height(10.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "当前存在多个可用卡槽，请选择要使用的卡槽",
                fontSize = 12.sp,
                color = glass.muted
            )
            for (slot in slots) {
                val isCurrent = normalizedCurrent.isNotEmpty() &&
                    slot.readerName.equals(normalizedCurrent, ignoreCase = true)
                val borderColor = if (isCurrent) glass.accent else glass.rimSubtle
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(glass.glassInput)
                        .border(BorderStroke(1.dp, borderColor), RoundedCornerShape(16.dp))
                        .clickable { onSelect(slot) }
                        .padding(12.dp)
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = slot.displayLabel,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = glass.fg
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(glass.rimSubtle)
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            ) {
                                Text(
                                    text = slot.readerName,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Medium,
                                    color = glass.muted
                                )
                            }
                        }
                        Text(
                            text = slot.cachedHint.ifBlank { "点击读取" },
                            fontSize = 12.sp,
                            color = glass.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (isCurrent) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(glass.accentSoft)
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text(
                                text = "当前",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = glass.accentOnSoft
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = glass.muted,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = onDismiss) {
                Text("取消", color = glass.muted, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun DiscoveredSlotAidDialog(
    slots: List<DiscoveredSlotAids>,
    currentReader: String,
    onSelect: (DiscoveredSlotAids) -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val currentSlotNum = OmapiSlotSelector.slotNumberForReader(currentReader)
    GlassDialog(onDismissRequest = onDismiss) {
        Text(
            text = "选择 AID",
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
            color = glass.fg
        )
        Spacer(Modifier.height(10.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "当前存在多个可用 AID，请选择要使用的 AID",
                fontSize = 12.sp,
                color = glass.muted
            )
            for (slot in slots) {
                val isCurrent = currentSlotNum != null && (slot.slotIndex + 1) == currentSlotNum
                val borderColor = if (isCurrent) glass.accent else glass.rimSubtle
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(glass.glassInput)
                        .border(BorderStroke(1.dp, borderColor), RoundedCornerShape(16.dp))
                        .clickable { onSelect(slot) }
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = slot.displayLabel,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.fg,
                            modifier = Modifier.weight(1f)
                        )
                        if (isCurrent) {
                            Box(
                                modifier = Modifier
                                    .clip(CircleShape)
                                    .background(glass.accentSoft)
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = "当前",
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = glass.accentOnSoft
                                )
                            }
                        }
                    }
                    if (slot.usimAid.isNotBlank()) {
                        Text(
                            text = "USIM: ${slot.usimAid}",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = glass.muted
                        )
                    }
                    if (slot.isimAid.isNotBlank()) {
                        Text(
                            text = "ISIM: ${slot.isimAid}",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = glass.muted
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End
        ) {
            TextButton(onClick = onDismiss) {
                Text("取消", color = glass.muted, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
