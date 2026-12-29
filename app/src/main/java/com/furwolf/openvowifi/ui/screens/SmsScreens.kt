package com.furwolf.openvowifi.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.MarkChatRead
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.furwolf.openvowifi.data.ConversationSummary
import com.furwolf.openvowifi.data.SmsMessageEntity
import com.furwolf.openvowifi.data.SmsRepository
import com.furwolf.openvowifi.ims.Sms3gppCodec
import com.furwolf.openvowifi.ui.OpenVoWiFiViewModel
import com.furwolf.openvowifi.ui.components.LiquidDockBottomClearance
import com.furwolf.openvowifi.ui.theme.AnimatedGlassPopoverCard
import com.furwolf.openvowifi.ui.theme.GlassCard
import com.furwolf.openvowifi.ui.theme.GlassDialog
import com.furwolf.openvowifi.ui.theme.GlassSheet
import com.furwolf.openvowifi.ui.theme.LiquidGlassTheme
import com.furwolf.openvowifi.ui.theme.computeTouchAnchoredOffset
import com.furwolf.openvowifi.ui.theme.rememberSheetDragDismissState
import com.furwolf.openvowifi.ui.theme.sheetDragHandle
import com.furwolf.openvowifi.ui.theme.smoothCardPress
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import java.util.Locale

private fun formatSmsTime(tsMs: Long): String = RelativeTimeFormatter.format(tsMs)

internal fun isDialablePeer(peer: String): Boolean {
    val trimmed = peer.trim()
    return trimmed.isNotEmpty() &&
        trimmed.any { it.isDigit() } &&
        trimmed.all { it.isDigit() || it in setOf('+', '-', ' ', '(', ')', '*', '#') }
}

internal object SmsPeerMatcher {
    fun normalizeKey(raw: String): String =
        raw.trim().replace(Regex("[\\s\\-()]"), "").lowercase(Locale.ROOT)

    fun findMatchingPeer(raw: String, existingPeers: Iterable<String>): String? {
        val target = normalizeKey(raw)
        if (target.isEmpty()) return null
        return existingPeers.firstOrNull { normalizeKey(it) == target }
    }
}

@Composable
private fun PeerAvatar(
    peer: String,
    highlighted: Boolean,
    sizeDp: Int = 44
) {
    val glass = LiquidGlassTheme.colors
    val bg = if (highlighted) glass.accentSoft else glass.skySoft
    val fg = if (highlighted) glass.accentOnSoft else glass.skyOnSoft
    val letter = remember(peer) { peer.firstOrNull { it.isLetter() }?.uppercaseChar() }
    val shortDigit = remember(peer) {
        if (letter == null && peer.isNotEmpty() && peer.length <= 6 && peer.all { it.isDigit() }) {
            peer.first()
        } else {
            null
        }
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(sizeDp.dp)
            .clip(CircleShape)
            .background(bg)
    ) {
        when {
            letter != null -> Text(
                text = letter.toString(),
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = fg
            )
            shortDigit != null -> Text(
                text = shortDigit.toString(),
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = fg
            )
            else -> Icon(
                imageVector = Icons.Rounded.Person,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size((sizeDp * 0.48f).dp)
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SmsInboxScreen(
    conversations: List<ConversationSummary>,
    drafts: Map<String, String> = emptyMap(),
    isOnline: Boolean,
    hasNotifPermission: Boolean,
    onRequestNotifPermission: () -> Unit,
    onOpenChat: (String) -> Unit,
    onMarkConversationRead: (String) -> Unit = {},
    onCallPeer: (String) -> Unit = {},
    onDeleteConversation: (String) -> Unit,
    onCopyText: (String, String, Boolean) -> Unit
) {
    val glass = LiquidGlassTheme.colors
    var pendingDeletePeer by remember { mutableStateOf<String?>(null) }
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Column(modifier = Modifier.fillMaxSize()) {
        // UI-017: 未授通知权限时在短信页顶部展示轻量玻璃提示条（使用 WCAG 合规 warnFill）
        if (!hasNotifPermission) {
            GlassCard(
                shape = RoundedCornerShape(18.dp),
                containerColor = glass.warnBg,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.NotificationsActive,
                        contentDescription = null,
                        tint = glass.warnFill,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "开启通知权限，后台即时提醒新短信与验证码",
                        fontSize = 12.sp,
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

        Box(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentAlignment = Alignment.TopCenter
        ) {
            if (conversations.isEmpty()) {
                Column(
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxSize()
                        .padding(start = 32.dp, end = 32.dp, bottom = LiquidDockBottomClearance + navBottom),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    GlassCard(
                        shape = CircleShape,
                        modifier = Modifier.size(68.dp)
                    ) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.MarkChatRead,
                                contentDescription = null,
                                tint = glass.accent,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = "暂无本地短信",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = glass.fg
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = if (isOnline) {
                            "VoWiFi 已在线，收到新短信将自动弹出通知并显示在此处"
                        } else {
                            "点击右上角「上线」建立 VoWiFi 连接，即可在后台持续收发短信"
                        },
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = glass.muted,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .widthIn(max = 680.dp)
                        .fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 4.dp,
                        bottom = LiquidDockBottomClearance + navBottom
                    ),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(conversations, key = { it.peer }) { conv ->
                        ConversationGlassCard(
                            conv = conv,
                            draftText = drafts[conv.peer].orEmpty(),
                            onClick = { onOpenChat(conv.peer) },
                            onMarkRead = { onMarkConversationRead(conv.peer) },
                            onCallPeer = { onCallPeer(conv.peer) },
                            onCopyPeer = { onCopyText("号码", conv.peer, true) },
                            onRequestDelete = { pendingDeletePeer = conv.peer },
                            onCopyOtp = { otp ->
                                onCopyText("验证码", otp, false)
                                if (conv.unreadCount > 0) {
                                    onMarkConversationRead(conv.peer)
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    pendingDeletePeer?.let { target ->
        GlassDialog(onDismissRequest = { pendingDeletePeer = null }) {
            Text(
                text = "删除会话",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = glass.fg
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = "确定删除与 $target 的全部本地短信记录吗？",
                fontSize = 13.sp,
                lineHeight = 19.sp,
                color = glass.muted
            )
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { pendingDeletePeer = null }) {
                    Text("取消", color = glass.muted, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.width(6.dp))
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(glass.dangerFill)
                        .clickable {
                            onDeleteConversation(target)
                            pendingDeletePeer = null
                        }
                        .padding(horizontal = 18.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = "删除",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = glass.onDangerFill
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationGlassCard(
    conv: ConversationSummary,
    draftText: String,
    onClick: () -> Unit,
    onMarkRead: () -> Unit,
    onCallPeer: () -> Unit,
    onCopyPeer: () -> Unit,
    onRequestDelete: () -> Unit,
    onCopyOtp: (String) -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val view = LocalView.current
    val density = LocalDensity.current
    var showMenu by remember(conv.peer) { mutableStateOf(false) }
    var menuOffset by remember(conv.peer) { mutableStateOf(IntOffset.Zero) }
    var cardSize by remember { mutableStateOf(IntSize.Zero) }
    var isPressed by remember(conv.peer) { mutableStateOf(false) }
    val otp = remember(conv.peer, conv.lastBody, conv.lastIsOutgoing) {
        if (!conv.lastIsOutgoing) Sms3gppCodec.extractOtpCode(conv.lastBody) else null
    }
    val canDial = remember(conv.peer) { isDialablePeer(conv.peer) }
    val latestOnClick by rememberUpdatedState(onClick)
    val pressHighlight by animateColorAsState(
        targetValue = if (isPressed || showMenu) {
            if (glass.isDark) Color.White.copy(alpha = 0.05f) else Color.White.copy(alpha = 0.24f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(140),
        label = "smsCardHighlight"
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .onSizeChanged { cardSize = it }
    ) {
        GlassCard(
            shape = RoundedCornerShape(22.dp),
            modifier = Modifier
                .fillMaxWidth()
                .smoothCardPress(isPressed)
                .clip(RoundedCornerShape(22.dp))
                .pointerInput(conv.peer) {
                    detectTapGestures(
                        onPress = {
                            isPressed = true
                            try {
                                tryAwaitRelease()
                            } finally {
                                isPressed = false
                            }
                        },
                        onTap = { latestOnClick() },
                        onLongPress = { offset ->
                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            menuOffset = computeTouchAnchoredOffset(
                                touchOffset = offset,
                                containerSize = cardSize,
                                menuWidthPx = with(density) { 112.dp.roundToPx() },
                                edgeMarginPx = with(density) { 8.dp.roundToPx() },
                                yGapPx = with(density) { 10.dp.roundToPx() }
                            )
                            showMenu = true
                        }
                    )
                }
        ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(pressHighlight)
                .padding(horizontal = 14.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            PeerAvatar(
                peer = conv.peer,
                highlighted = conv.unreadCount > 0,
                sizeDp = 44
            )

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = conv.peer,
                        fontSize = 14.5.sp,
                        fontWeight = if (conv.unreadCount > 0) FontWeight.Bold else FontWeight.SemiBold,
                        color = glass.fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = formatSmsTime(conv.lastTimestampMs),
                        style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        fontSize = 11.5.sp,
                        color = if (conv.unreadCount > 0) glass.accent else glass.muted
                    )
                }

                Spacer(Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val trimmedDraft = draftText.trim()
                    val isFailedLast = conv.lastIsOutgoing && conv.lastStatus == SmsRepository.STATUS_FAILED
                    val previewAnnotated = buildAnnotatedString {
                        when {
                            trimmedDraft.isNotEmpty() -> {
                                withStyle(SpanStyle(color = glass.dangerOnSoft, fontWeight = FontWeight.SemiBold)) {
                                    append("[草稿] ")
                                }
                                append(trimmedDraft.replace("\n", " "))
                            }
                            isFailedLast -> {
                                withStyle(SpanStyle(color = glass.dangerOnSoft, fontWeight = FontWeight.SemiBold)) {
                                    append("[发送失败] ")
                                }
                                append(conv.lastBody.replace("\n", " "))
                            }
                            else -> {
                                if (conv.lastIsOutgoing) append("我: ")
                                append(conv.lastBody.replace("\n", " "))
                            }
                        }
                    }
                    Text(
                        text = previewAnnotated,
                        fontSize = 12.5.sp,
                        lineHeight = 17.sp,
                        color = if (conv.unreadCount > 0) glass.fg.copy(alpha = 0.86f) else glass.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )

                    // UI-012: OTP 快捷复制胶囊与未读红点共存；点击 OTP 当帧即标已读消红点并保持 1.2s ✓ 已复制
                    if (!otp.isNullOrBlank() || conv.unreadCount > 0) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (!otp.isNullOrBlank()) {
                                var otpCopyTick by remember(conv.peer, otp) { mutableIntStateOf(0) }
                                var otpCopied by remember(conv.peer, otp) { mutableStateOf(false) }
                                LaunchedEffect(otpCopyTick) {
                                    if (otpCopyTick > 0) {
                                        otpCopied = true
                                        delay(1200L)
                                        otpCopied = false
                                    }
                                }
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(if (otpCopied) glass.onlineBg else glass.accentSoft)
                                        .clickable {
                                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                            otpCopyTick++
                                            onCopyOtp(otp)
                                        }
                                        .padding(horizontal = 8.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = if (otpCopied) "✓ 已复制" else otp,
                                        fontFamily = if (otpCopied) FontFamily.Default else FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        lineHeight = 16.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (otpCopied) glass.onlineFg else glass.accentOnSoft,
                                        maxLines = 1
                                    )
                                }
                            }
                            if (conv.unreadCount > 0) {
                                val badgeText = if (conv.unreadCount > 99) "99+" else conv.unreadCount.toString()
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .defaultMinSize(minWidth = 18.dp, minHeight = 18.dp)
                                        .clip(CircleShape)
                                        .background(glass.dangerFill)
                                        .padding(horizontal = if (badgeText.length > 1) 6.dp else 4.dp)
                                ) {
                                    Text(
                                        text = badgeText,
                                        color = glass.onDangerFill,
                                        fontSize = 11.sp,
                                        lineHeight = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false,
                                        style = TextStyle(
                                            fontFeatureSettings = "tnum",
                                            lineHeightStyle = LineHeightStyle(
                                                alignment = LineHeightStyle.Alignment.Center,
                                                trim = LineHeightStyle.Trim.Both
                                            )
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        }

        // 紧贴长按落点的紧凑 112dp 就近玻璃浮窗（柔滑弹入）
        if (showMenu) {
            Popup(
                alignment = Alignment.TopStart,
                offset = menuOffset,
                onDismissRequest = { showMenu = false },
                properties = PopupProperties(focusable = true)
            ) {
                AnimatedGlassPopoverCard(
                    modifier = Modifier.width(112.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (conv.unreadCount > 0) {
                            SmsPopoverMenuItem(
                                label = "标为已读",
                                color = glass.fg,
                                onClick = {
                                    showMenu = false
                                    onMarkRead()
                                }
                            )
                        }
                        if (canDial) {
                            SmsPopoverMenuItem(
                                label = "拨打电话",
                                color = glass.fg,
                                onClick = {
                                    showMenu = false
                                    onCallPeer()
                                }
                            )
                        }
                        SmsPopoverMenuItem(
                            label = "复制号码",
                            color = glass.fg,
                            onClick = {
                                showMenu = false
                                onCopyPeer()
                            }
                        )
                        SmsPopoverMenuItem(
                            label = "删除会话",
                            color = glass.dangerOnSoft,
                            onClick = {
                                showMenu = false
                                onRequestDelete()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SmsPopoverMenuItem(
    label: String,
    color: Color,
    onClick: () -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val view = LocalView.current
    Box(
        contentAlignment = Alignment.CenterStart,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(glass.glassInput)
            .clickable {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            }
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = color,
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * 统一底部上浮液态玻璃面板（新建短信 Compose 与已有会话 Chat 共用同一面板）：
 * - 从底部平滑滑出，最高覆盖至首条短信顶端（顶部大标题与状态胶囊全程露出且可交互）
 * - 新建模式无「最近联系过」列表、无冗余状态条；输入已联系过的号码时实时呈现其历史对话气泡
 * - 对话模式顶栏仅保留：头像 + 联系人名（点按复制）+ 回拨 + 关闭
 */
@Composable
fun SmsFloatingSheet(
    composeMode: Boolean,
    composeInitialRecipient: String = "",
    chatPeer: String?,
    chatMessages: List<SmsMessageEntity>,
    composeMatchedPeer: String?,
    composeMatchedMessages: List<SmsMessageEntity>,
    savedDrafts: Map<String, String> = emptyMap(),
    isOnline: Boolean,
    onLookupComposeRecipient: (String) -> Unit,
    onSaveDraft: (key: String, text: String) -> Unit = { _, _ -> },
    onDismiss: () -> Unit,
    onSendSms: (peer: String, text: String) -> Boolean,
    onResendSms: (SmsMessageEntity) -> Unit = {},
    onCallPeer: (String) -> Unit,
    onCopyText: (String, String, Boolean) -> Unit,
    onShowNotice: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val glass = LiquidGlassTheme.colors
    val context = LocalContext.current
    val density = LocalDensity.current
    val view = LocalView.current
    val imeInsets = WindowInsets.ime

    val draftKey = remember(composeMode, chatPeer) {
        if (!composeMode && !chatPeer.isNullOrBlank()) chatPeer else OpenVoWiFiViewModel.COMPOSE_DRAFT_KEY
    }
    var recipientInput by rememberSaveable(composeMode, composeInitialRecipient) { mutableStateOf(composeInitialRecipient) }
    var draft by remember(draftKey) { mutableStateOf(savedDrafts[draftKey].orEmpty()) }
    val dragState = rememberSheetDragDismissState(onDismiss = onDismiss)
    var selectingMessageId by remember(composeMode, chatPeer, composeMatchedPeer) { mutableStateOf<Long?>(null) }

    BackHandler(enabled = selectingMessageId != null) {
        selectingMessageId = null
    }

    val recipientFocus = remember { FocusRequester() }
    val draftFocus = remember { FocusRequester() }

    LaunchedEffect(composeMode) {
        dragState.resetImmediate()
        if (composeMode) {
            onLookupComposeRecipient(recipientInput)
            runCatching { recipientFocus.requestFocus() }
        }
    }

    val displayedMessages = if (composeMode) {
        if (composeMatchedPeer != null) composeMatchedMessages else emptyList()
    } else {
        chatMessages
    }
    val activePeerForCall = if (composeMode) composeMatchedPeer else chatPeer
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = (displayedMessages.size - 1).coerceAtLeast(0)
    )
    var prevCount by remember(composeMode, chatPeer, composeMatchedPeer) {
        mutableIntStateOf(displayedMessages.size)
    }

    LaunchedEffect(composeMode, chatPeer, composeMatchedPeer) {
        if (displayedMessages.isNotEmpty()) {
            listState.scrollToItem(displayedMessages.size - 1)
        }
        prevCount = displayedMessages.size
    }

    LaunchedEffect(displayedMessages.size) {
        if (displayedMessages.size > prevCount && displayedMessages.isNotEmpty()) {
            listState.animateScrollToItem(displayedMessages.size - 1)
        }
        prevCount = displayedMessages.size
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (scrolling && selectingMessageId != null) {
                    selectingMessageId = null
                }
            }
    }

    // UI-020: 弹起软键盘时自动滚至最新一条消息（仅响应可见态跳变，避免键盘动画逐帧重组）
    val latestDisplayedCount by rememberUpdatedState(displayedMessages.size)
    LaunchedEffect(imeInsets, density) {
        snapshotFlow { imeInsets.getBottom(density) > 0 }
            .distinctUntilChanged()
            .collect { visible ->
                if (visible && latestDisplayedCount > 0) {
                    listState.animateScrollToItem(latestDisplayedCount - 1)
                }
            }
    }

    fun pasteRecipientFromClipboard() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val text = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            onShowNotice("剪贴板为空")
            return
        }
        recipientInput = text
        onLookupComposeRecipient(text)
        runCatching { draftFocus.requestFocus() }
    }

    fun submitMessage() {
        val body = draft.trim()
        val targetPeer = if (composeMode) recipientInput.trim() else chatPeer.orEmpty().trim()
        if (targetPeer.isEmpty()) {
            onShowNotice("请先输入收件人号码")
            runCatching { recipientFocus.requestFocus() }
            return
        }
        if (body.isEmpty()) return
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        if (onSendSms(targetPeer, body)) {
            draft = ""
            onSaveDraft(draftKey, "")
            if (composeMode) {
                recipientInput = ""
            }
        }
    }

    GlassSheet(
        cornerRadius = 30.dp,
        fillMaxHeight = true,
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer {
                translationY = dragState.offsetYPx
            }
    ) {
        // 顶部拖拽把手（UI-018: 56dp 跟手下拉 + 弹簧回弹）
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .sheetDragHandle(dragState)
                .clickable(onClick = onDismiss)
                .padding(top = 10.dp, bottom = 8.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(40.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(glass.muted.copy(alpha = 0.38f))
            )
        }

        // 面板顶栏
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (composeMode) {
                Text(
                    text = "新信息",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = glass.fg,
                    modifier = Modifier.weight(1f)
                )
            } else {
                val peerName = chatPeer.orEmpty()
                PeerAvatar(peer = peerName, highlighted = true, sizeDp = 40)
                Text(
                    text = peerName,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = glass.fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onCopyText("号码", peerName, true) }
                        .padding(vertical = 4.dp)
                )
            }

            if (!activePeerForCall.isNullOrBlank()) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(glass.accentSoft)
                        .clickable {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onCallPeer(activePeerForCall)
                        }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Call,
                        contentDescription = "回拨电话",
                        tint = glass.accentOnSoft,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(glass.keyBg)
                    .border(BorderStroke(1.dp, glass.keyRim), CircleShape)
                    .clickable(onClick = onDismiss)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "关闭",
                    tint = glass.muted,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        // 收件人液态玻璃输入栏（仅新建模式显示；无最近联系人列表，无冗余状态条）
        if (composeMode) {
            GlassCard(
                shape = RoundedCornerShape(20.dp),
                containerColor = glass.glassInput,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp, bottom = 8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "收件人",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = glass.muted
                    )
                    Box(
                        modifier = Modifier.weight(1f),
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (recipientInput.isEmpty()) {
                            Text(
                                text = "输入号码（如 +44… / 65075）",
                                fontSize = 14.sp,
                                color = glass.muted.copy(alpha = 0.65f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        BasicTextField(
                            value = recipientInput,
                            onValueChange = { next ->
                                recipientInput = next
                                onLookupComposeRecipient(next)
                            },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(
                                color = glass.fg,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = "tnum"
                            ),
                            cursorBrush = SolidColor(glass.accent),
                            keyboardOptions = KeyboardOptions(
                                imeAction = ImeAction.Next,
                                autoCorrectEnabled = false
                            ),
                            keyboardActions = KeyboardActions(
                                onNext = { runCatching { draftFocus.requestFocus() } }
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(recipientFocus)
                        )
                    }
                    if (recipientInput.isNotEmpty()) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(glass.rimSubtle)
                                .clickable {
                                    recipientInput = ""
                                    onLookupComposeRecipient("")
                                }
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "清空收件人",
                                tint = glass.muted,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    } else {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(glass.accentSoft)
                                .clickable(onClick = ::pasteRecipientFromClipboard)
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = "粘贴",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = glass.accentOnSoft
                            )
                        }
                    }
                }
            }
        }

        // 消息气泡区域（新建未命中历史时保持清爽空白；命中历史或对话模式直接显示对话气泡）
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (displayedMessages.isEmpty()) {
                if (!composeMode && !chatPeer.isNullOrBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "与 $chatPeer 还没有短信记录\n在下方输入内容即可发送",
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            color = glass.muted,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            enabled = selectingMessageId != null,
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { selectingMessageId = null }
                        ),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(displayedMessages, key = { it.id }) { msg ->
                        LiquidChatBubble(
                            msg = msg,
                            isSelecting = selectingMessageId == msg.id,
                            onEnterSelection = { selectingMessageId = msg.id },
                            onExitSelection = {
                                if (selectingMessageId == msg.id) selectingMessageId = null
                            },
                            onCopyText = onCopyText,
                            onResendSms = onResendSms
                        )
                    }
                }
            }
        }

        // 底部悬浮液态玻璃输入条（合并 IME 与导航栏 Insets，键盘弹出时零双倍留白）
        val canSend = draft.isNotBlank() && (!composeMode || recipientInput.isNotBlank())
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 14.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                contentAlignment = Alignment.CenterStart,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(glass.glassInput)
                    .border(BorderStroke(1.dp, glass.inputRim), RoundedCornerShape(24.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp)
            ) {
                if (draft.isEmpty()) {
                    Text(
                        text = if (isOnline) "输入短信" else "输入短信（需先上线发送）",
                        fontSize = 13.5.sp,
                        color = glass.muted.copy(alpha = 0.68f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                BasicTextField(
                    value = draft,
                    onValueChange = { next ->
                        draft = next
                        onSaveDraft(draftKey, next)
                    },
                    maxLines = 4,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                        color = glass.fg,
                        fontSize = 14.sp,
                        lineHeight = 20.sp
                    ),
                    cursorBrush = SolidColor(glass.accent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(draftFocus)
                )
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(48.dp)
                    .alpha(if (canSend) 1f else 0.42f)
                    .shadow(
                        elevation = if (canSend) 10.dp else 0.dp,
                        shape = CircleShape,
                        ambientColor = glass.accentFill.copy(alpha = 0.42f),
                        spotColor = glass.accentFill.copy(alpha = 0.42f)
                    )
                    .clip(CircleShape)
                    .background(glass.accentFill)
                    .border(BorderStroke(1.dp, Color.White.copy(alpha = if (glass.isDark) 0.20f else 0.35f)), CircleShape)
                    .clickable(enabled = canSend, onClick = ::submitMessage)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Send,
                    contentDescription = "发送",
                    tint = glass.onAccent,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

private object NoOpTextToolbar : TextToolbar {
    override val status: TextToolbarStatus = TextToolbarStatus.Hidden
    override fun showMenu(
        rect: Rect,
        onCopyRequested: (() -> Unit)?,
        onPasteRequested: (() -> Unit)?,
        onCutRequested: (() -> Unit)?,
        onSelectAllRequested: (() -> Unit)?
    ) {}
    override fun hide() {}
}

@Composable
private fun SelectableBubbleText(
    body: String,
    textColor: Color,
    isSelecting: Boolean,
    isOutgoingSolid: Boolean,
    onCopySelection: (String) -> Unit,
    onExitSelection: () -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val view = LocalView.current
    val density = LocalDensity.current
    // 常态 Text 与选区态 BasicTextField 严格共用同一 TextStyle，避免字体/字距/基线跳变
    val sharedTextStyle = LocalTextStyle.current.copy(
        fontSize = 13.5.sp,
        lineHeight = 20.sp,
        color = textColor
    )

    if (!isSelecting) {
        Text(
            text = body,
            style = sharedTextStyle
        )
        return
    }

    var tfv by remember(body) {
        mutableStateOf(TextFieldValue(text = body, selection = TextRange(0, body.length)))
    }
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(body) {
        tfv = TextFieldValue(text = body, selection = TextRange(0, body.length))
        runCatching { focusRequester.requestFocus() }
    }

    val selectionColors = remember(isOutgoingSolid, glass) {
        TextSelectionColors(
            handleColor = if (isOutgoingSolid) Color.White else glass.accentFill,
            backgroundColor = if (isOutgoingSolid) {
                Color.White.copy(alpha = 0.30f)
            } else {
                glass.accentFill.copy(alpha = 0.24f)
            }
        )
    }

    // 隐形 Text 锁死常态气泡精确宽高，BasicTextField 用 matchParentSize() 像素级叠合，零尺寸跳动
    Box {
        Text(
            text = body,
            style = sharedTextStyle,
            modifier = Modifier.alpha(0f)
        )
        CompositionLocalProvider(
            LocalTextToolbar provides NoOpTextToolbar,
            LocalTextSelectionColors provides selectionColors
        ) {
            BasicTextField(
                value = tfv,
                onValueChange = { updated ->
                    // 只读选区态：保持文本不变，仅同步用户拖动双侧手柄产生的新选区范围
                    tfv = updated.copy(text = body)
                },
                readOnly = true,
                textStyle = sharedTextStyle,
                cursorBrush = SolidColor(Color.Transparent),
                modifier = Modifier
                    .matchParentSize()
                    .focusRequester(focusRequester)
            )
        }

        // 就近紧凑玻璃浮窗：全选态仅显示「复制」，拖动任一手柄变为局部选中时动态多出「全选」
        val isPartial = tfv.selection.length in 1 until body.length
        val yOffPx = with(density) { (-52).dp.roundToPx() }
        Popup(
            alignment = Alignment.TopCenter,
            offset = IntOffset(0, yOffPx),
            onDismissRequest = onExitSelection,
            properties = PopupProperties(focusable = false)
        ) {
            GlassCard(
                shape = RoundedCornerShape(16.dp),
                containerColor = glass.glassDialog,
                shadowElevation = 14.dp
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(6.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .clip(RoundedCornerShape(11.dp))
                            .background(glass.glassInput)
                            .clickable {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                val start = tfv.selection.min.coerceIn(0, body.length)
                                val end = tfv.selection.max.coerceIn(start, body.length)
                                val picked = if (end > start) body.substring(start, end) else body
                                onCopySelection(picked)
                                onExitSelection()
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "复制",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.fg
                        )
                    }
                    if (isPartial) {
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(16.dp)
                                .background(glass.rimSubtle)
                        )
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .clip(RoundedCornerShape(11.dp))
                                .background(glass.glassInput)
                                .clickable {
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    tfv = tfv.copy(selection = TextRange(0, body.length))
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = "全选",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = glass.accentOnSoft
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LiquidChatBubble(
    msg: SmsMessageEntity,
    isSelecting: Boolean = false,
    onEnterSelection: () -> Unit = {},
    onExitSelection: () -> Unit = {},
    onCopyText: (String, String, Boolean) -> Unit,
    onResendSms: (SmsMessageEntity) -> Unit = {}
) {
    val glass = LiquidGlassTheme.colors
    val view = LocalView.current
    val density = LocalDensity.current
    val isOut = msg.isOutgoing
    val isFailed = isOut && msg.status == SmsRepository.STATUS_FAILED
    var showFailReasonTip by remember(msg.id, msg.status) { mutableStateOf(false) }

    val bubbleShape = if (isOut) {
        RoundedCornerShape(topStart = 20.dp, topEnd = 6.dp, bottomStart = 20.dp, bottomEnd = 20.dp)
    } else {
        RoundedCornerShape(topStart = 6.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 20.dp)
    }
    val otp = remember(msg.id, msg.body, isOut) {
        if (!isOut) Sms3gppCodec.extractOtpCode(msg.body) else null
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isOut) Alignment.End else Alignment.Start
    ) {
        if (isOut) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End
            ) {
                if (isFailed) {
                    Box(contentAlignment = Alignment.Center) {
                        // 20dp 轻透淡红柔雾玻璃圆圈 (!) 包在 40dp 透明触控热区内
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .clickable {
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    showFailReasonTip = true
                                }
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(glass.dangerBg)
                                    .border(BorderStroke(1.dp, glass.danger), CircleShape)
                            ) {
                                Text(
                                    text = "!",
                                    fontSize = 11.sp,
                                    lineHeight = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = glass.dangerOnSoft
                                )
                            }
                        }

                        if (showFailReasonTip) {
                            val yOffPx = with(density) { (-44).dp.roundToPx() }
                            Popup(
                                alignment = Alignment.TopCenter,
                                offset = IntOffset(0, yOffPx),
                                onDismissRequest = { showFailReasonTip = false },
                                properties = PopupProperties(focusable = true)
                            ) {
                                GlassCard(
                                    shape = RoundedCornerShape(16.dp),
                                    containerColor = glass.glassDialog,
                                    shadowElevation = 14.dp,
                                    modifier = Modifier.widthIn(max = 236.dp)
                                ) {
                                    Text(
                                        text = msg.failReason.ifBlank { "短信发送失败，请检查网络或查看日志" },
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        color = glass.fg,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                    )
                                }
                            }
                        }
                    }
                }

                // UI-012 定稿方案 C：失败气泡采用极淡柔红琉璃（浅/深色分离），与正常饱满青绿气泡自然区分
                val bubbleBg = if (isFailed) glass.failedBubbleBg else glass.accentFill
                val bubbleRim = if (isFailed) glass.failedBubbleRim else Color.White.copy(alpha = if (glass.isDark) 0.16f else 0.24f)
                val bubbleTextColor = if (isFailed) glass.failedBubbleFg else glass.onAccent
                Box(
                    modifier = Modifier
                        .widthIn(max = if (isFailed) 272.dp else 296.dp)
                        .then(
                            if (!isFailed) {
                                Modifier.shadow(
                                    elevation = 8.dp,
                                    shape = bubbleShape,
                                    ambientColor = glass.accentFill.copy(alpha = if (glass.isDark) 0.28f else 0.30f),
                                    spotColor = glass.accentFill.copy(alpha = if (glass.isDark) 0.28f else 0.30f)
                                )
                            } else {
                                Modifier
                            }
                        )
                        .clip(bubbleShape)
                        .background(bubbleBg)
                        .border(BorderStroke(1.dp, bubbleRim), bubbleShape)
                        .then(
                            if (!isSelecting) {
                                Modifier.combinedClickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    onClick = {},
                                    onLongClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        onEnterSelection()
                                    }
                                )
                            } else {
                                Modifier
                            }
                        )
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    SelectableBubbleText(
                        body = msg.body,
                        textColor = bubbleTextColor,
                        isSelecting = isSelecting,
                        isOutgoingSolid = !isFailed,
                        onCopySelection = { picked -> onCopyText("", picked, true) },
                        onExitSelection = onExitSelection
                    )
                }
            }
        } else {
            GlassCard(
                shape = bubbleShape,
                containerColor = glass.incomingBubbleBg,
                modifier = Modifier
                    .widthIn(max = 296.dp)
                    .clip(bubbleShape)
                    .then(
                        if (!isSelecting) {
                            Modifier.combinedClickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = {},
                                onLongClick = {
                                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                    onEnterSelection()
                                }
                            )
                        } else {
                            Modifier
                        }
                    )
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    SelectableBubbleText(
                        body = msg.body,
                        textColor = glass.fg,
                        isSelecting = isSelecting,
                        isOutgoingSolid = false,
                        onCopySelection = { picked -> onCopyText("", picked, true) },
                        onExitSelection = onExitSelection
                    )
                    if (!otp.isNullOrBlank()) {
                        Spacer(Modifier.height(8.dp))
                        var bubbleOtpTick by remember(msg.id, otp) { mutableIntStateOf(0) }
                        var bubbleOtpCopied by remember(msg.id, otp) { mutableStateOf(false) }
                        LaunchedEffect(bubbleOtpTick) {
                            if (bubbleOtpTick > 0) {
                                bubbleOtpCopied = true
                                delay(1200L)
                                bubbleOtpCopied = false
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(if (bubbleOtpCopied) glass.onlineBg else glass.accentSoft)
                                .clickable {
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    onCopyText("验证码", otp, false)
                                    bubbleOtpTick++
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Icon(
                                imageVector = if (bubbleOtpCopied) Icons.Rounded.Check else Icons.Rounded.ContentCopy,
                                contentDescription = null,
                                tint = if (bubbleOtpCopied) glass.onlineFg else glass.accentOnSoft,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = if (bubbleOtpCopied) "已复制" else otp,
                                fontFamily = if (bubbleOtpCopied) FontFamily.Default else FontFamily.Monospace,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (bubbleOtpCopied) glass.onlineFg else glass.accentOnSoft
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(4.dp))

        if (isFailed) {
            // 紧凑对齐 "15:48 · 重新发送"（横向零额外留白，仅纵向扩展触控热区）
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 4.dp)
            ) {
                Text(
                    text = "${formatSmsTime(msg.timestampMs)} · ",
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    fontSize = 11.sp,
                    color = glass.muted
                )
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .clickable {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onResendSms(msg)
                        }
                        .padding(vertical = 6.dp)
                ) {
                    Text(
                        text = "重新发送",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = glass.dangerOnSoft
                    )
                }
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 4.dp)
            ) {
                Text(
                    text = formatSmsTime(msg.timestampMs),
                    style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                    fontSize = 11.sp,
                    color = glass.muted
                )
                if (isOut) {
                    Spacer(Modifier.width(5.dp))
                    val (icon, label, tint) = when (msg.status) {
                        SmsRepository.STATUS_SENDING -> Triple(Icons.Rounded.Schedule, "发送中", glass.muted)
                        SmsRepository.STATUS_ACCEPTED -> Triple(Icons.Rounded.Check, "已提交", glass.muted)
                        SmsRepository.STATUS_DELIVERED -> Triple(Icons.Rounded.CheckCircleOutline, "短信中心已确认", glass.accent)
                        else -> Triple(Icons.Rounded.Check, msg.status, glass.muted)
                    }
                    Icon(
                        imageVector = icon,
                        contentDescription = label,
                        tint = tint,
                        modifier = Modifier.size(12.dp)
                    )
                    Spacer(Modifier.width(2.dp))
                    Text(
                        text = label,
                        fontSize = 11.sp,
                        color = tint
                    )
                }
            }
        }
    }
}
