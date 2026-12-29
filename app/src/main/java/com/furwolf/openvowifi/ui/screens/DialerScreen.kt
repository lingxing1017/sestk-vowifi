package com.furwolf.openvowifi.ui.screens

import android.content.ClipboardManager
import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.CallMade
import androidx.compose.material.icons.automirrored.rounded.CallMissed
import androidx.compose.material.icons.automirrored.rounded.CallReceived
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.furwolf.openvowifi.data.CallLogEntity
import com.furwolf.openvowifi.data.CallLogRepository
import com.furwolf.openvowifi.ui.components.LiquidDockBottomClearance
import com.furwolf.openvowifi.ui.components.LiquidDockFabSize
import com.furwolf.openvowifi.ui.theme.AnimatedGlassPopoverCard
import com.furwolf.openvowifi.ui.theme.GlassCard
import com.furwolf.openvowifi.ui.theme.GlassDialog
import com.furwolf.openvowifi.ui.theme.GlassSheet
import com.furwolf.openvowifi.ui.theme.LiquidGlassTheme
import com.furwolf.openvowifi.ui.theme.computeTouchAnchoredOffset
import com.furwolf.openvowifi.ui.theme.pressScale
import com.furwolf.openvowifi.ui.theme.rememberSheetDragDismissState
import com.furwolf.openvowifi.ui.theme.sheetDragHandle
import com.furwolf.openvowifi.ui.theme.smoothCardPress
import java.util.Locale
import kotlin.math.abs

private fun formatCallTime(tsMs: Long): String =
    RelativeTimeFormatter.format(tsMs, todayPrefix = "今天 ")

private fun formatDuration(sec: Int): String {
    val m = sec / 60
    val s = sec % 60
    return String.format(Locale.US, "%02d:%02d", m, s)
}

internal fun extractDialableFromClipboard(raw: String): String {
    val sb = StringBuilder()
    for (ch in raw) {
        when {
            ch in '0'..'9' || ch == '*' || ch == '#' -> sb.append(ch)
            ch == '+' && sb.isEmpty() -> sb.append(ch)
        }
    }
    return sb.toString()
}

@Composable
fun DialerScreen(
    isOnline: Boolean,
    hasMicPermission: Boolean,
    callLogs: List<CallLogEntity>,
    dialpadVisible: Boolean,
    onFillNumberAndOpenDialpad: (String) -> Unit,
    onCollapseDialpad: () -> Unit,
    onRequestMicPermission: () -> Unit,
    onPlaceCall: (String) -> Unit,
    onSendSmsToPeer: (String) -> Unit = {},
    onCopyText: (String, String, Boolean) -> Unit = { _, _, _ -> },
    onDeleteCallLog: (Long) -> Unit,
    onClearCallLogs: () -> Unit
) {
    val glass = LiquidGlassTheme.colors
    var showClearDialog by remember { mutableStateOf(false) }

    val listState = rememberLazyListState()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    // 用户滑动通话记录时自动收起拨号盘抽屉
    val autoCollapseConnection = remember(dialpadVisible) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && abs(available.y) > 2f && dialpadVisible) {
                    onCollapseDialpad()
                }
                return Offset.Zero
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (!hasMicPermission) {
            GlassCard(
                shape = RoundedCornerShape(18.dp),
                containerColor = glass.dangerBg,
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Mic,
                        contentDescription = null,
                        tint = glass.danger,
                        modifier = Modifier.size(19.dp)
                    )
                    Text(
                        text = "语音通话需要麦克风权限",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = glass.fg,
                        modifier = Modifier.weight(1f)
                    )
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(glass.dangerFill)
                            .clickable(onClick = onRequestMicPermission)
                            .padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "授权",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.onDangerFill
                        )
                    }
                }
            }
        }

        if (callLogs.isEmpty()) {
            Column(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(
                        start = 28.dp,
                        end = 28.dp,
                        bottom = (if (dialpadVisible) 420.dp else LiquidDockBottomClearance) + navBottom
                    ),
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
                            imageVector = Icons.Rounded.History,
                            contentDescription = null,
                            tint = glass.accent,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                Text(
                    text = "暂无通话记录",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    color = glass.fg
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (isOnline) {
                        "呼出与呼入通话将记录在此处"
                    } else {
                        "上线后即可发起或接听 VoWiFi 通话"
                    },
                    fontSize = 13.sp,
                    lineHeight = 19.sp,
                    color = glass.muted,
                    textAlign = TextAlign.Center
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .fillMaxWidth()
                    .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "最近通话 (${callLogs.size})",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = glass.muted,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "清空",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = glass.accent,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { showClearDialog = true }
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }

            LazyColumn(
                state = listState,
                modifier = Modifier
                    .widthIn(max = 680.dp)
                    .weight(1f)
                    .fillMaxWidth()
                    .nestedScroll(autoCollapseConnection),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 2.dp,
                    bottom = (if (dialpadVisible) 430.dp else LiquidDockBottomClearance) + navBottom
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(callLogs, key = { it.id }) { item ->
                    CallLogGlassCard(
                        item = item,
                        onClick = { onFillNumberAndOpenDialpad(item.peer.replace(Regex("\\s+"), "")) },
                        onSendSms = { onSendSmsToPeer(item.peer) },
                        onCopyNumber = { onCopyText("号码", item.peer, true) },
                        onDelete = { onDeleteCallLog(item.id) },
                        onCallBack = { onPlaceCall(item.peer) }
                    )
                }
            }
        }
    }

    if (showClearDialog) {
        GlassDialog(onDismissRequest = { showClearDialog = false }) {
            Text(
                text = "清空全部通话记录",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = glass.fg
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = "确定清空所有本地通话记录吗？此操作不可撤销。",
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
                TextButton(onClick = { showClearDialog = false }) {
                    Text("取消", color = glass.muted, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.width(6.dp))
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(glass.dangerFill)
                        .clickable {
                            onClearCallLogs()
                            showClearDialog = false
                        }
                        .padding(horizontal = 18.dp, vertical = 9.dp)
                ) {
                    Text("清空", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = glass.onDangerFill)
                }
            }
        }
    }
}

/**
 * 半透液态玻璃拨号盘抽屉（位于悬浮层，Android 12+ 实时模糊背后通话记录）：
 * - 退格键位于号码栏右侧（点按删一位，长按清空）
 * - 底部操作行：左 56dp 粘贴键 | 中 62dp 绿色呼叫键 | 右 56dp 预留给滑入变形为 ⌄ 的常驻圆钮，水平垂直完全对称
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DialpadGlassSheet(
    number: String,
    onNumberChange: (String) -> Unit,
    onCollapse: () -> Unit,
    onPlaceCall: () -> Unit,
    onShowNotice: (String) -> Unit = {},
    onDragOffsetPxChanged: (Float) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val glass = LiquidGlassTheme.colors
    val context = LocalContext.current
    val view = LocalView.current

    val dragState = rememberSheetDragDismissState(onDismiss = onCollapse)
    LaunchedEffect(dragState.offsetYPx) {
        onDragOffsetPxChanged(dragState.offsetYPx)
    }
    DisposableEffect(Unit) {
        onDispose { onDragOffsetPxChanged(0f) }
    }

    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    val toneGenerator = remember {
        try {
            ToneGenerator(AudioManager.STREAM_DTMF, 65)
        } catch (_: Throwable) {
            null
        }
    }
    DisposableEffect(toneGenerator) {
        onDispose {
            try { toneGenerator?.release() } catch (_: Throwable) {}
        }
    }

    fun pasteFromClipboard() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        val cleaned = extractDialableFromClipboard(clipText)
        if (cleaned.isEmpty()) {
            onShowNotice("剪贴板中没有有效电话号码")
            return
        }
        val next = if (number.startsWith("+") && number.length <= 4 && !cleaned.startsWith("+")) {
            number + cleaned
        } else {
            cleaned
        }
        onNumberChange(next)
        onShowNotice("已粘贴号码")
    }

    fun playKeyFeedback(digit: String) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        if (audioManager?.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        val tone = when (digit) {
            "0" -> ToneGenerator.TONE_DTMF_0
            "1" -> ToneGenerator.TONE_DTMF_1
            "2" -> ToneGenerator.TONE_DTMF_2
            "3" -> ToneGenerator.TONE_DTMF_3
            "4" -> ToneGenerator.TONE_DTMF_4
            "5" -> ToneGenerator.TONE_DTMF_5
            "6" -> ToneGenerator.TONE_DTMF_6
            "7" -> ToneGenerator.TONE_DTMF_7
            "8" -> ToneGenerator.TONE_DTMF_8
            "9" -> ToneGenerator.TONE_DTMF_9
            "*" -> ToneGenerator.TONE_DTMF_S
            "#" -> ToneGenerator.TONE_DTMF_P
            else -> return
        }
        try {
            toneGenerator?.startTone(tone, 110)
        } catch (_: Throwable) {
        }
    }

    val padRows = remember {
        listOf(
            listOf("1" to "", "2" to "ABC", "3" to "DEF"),
            listOf("4" to "GHI", "5" to "JKL", "6" to "MNO"),
            listOf("7" to "PQRS", "8" to "TUV", "9" to "WXYZ"),
            listOf("*" to "", "0" to "+", "#" to "")
        )
    }

    GlassSheet(
        cornerRadius = 28.dp,
        fillMaxHeight = false,
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                translationY = dragState.offsetYPx
            }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 21.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // 顶部收起把手（UI-018: 56dp 跟手下拉 + 弹簧回弹，并与右下 ⌄ 圆钮同步）
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .sheetDragHandle(dragState)
                    .clickable(onClick = onCollapse)
                    .padding(vertical = 6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .width(40.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(glass.muted.copy(alpha = 0.36f))
                )
            }

            // 号码显示栏：输入号码后自动展开，退格键位于右侧（点按删一位、长按清空）
            AnimatedVisibility(
                visible = number.isNotEmpty(),
                enter = expandVertically(tween(180)) + fadeIn(tween(160)),
                exit = shrinkVertically(tween(160)) + fadeOut(tween(120))
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Spacer(Modifier.width(40.dp))
                        val numScrollState = rememberScrollState()
                        LaunchedEffect(number) {
                            numScrollState.scrollTo(numScrollState.maxValue)
                        }
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .combinedClickable(onClick = {}, onLongClick = ::pasteFromClipboard)
                        ) {
                            Text(
                                text = number,
                                style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"),
                                fontSize = if (number.length > 13) 21.sp else 26.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = glass.fg,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .horizontalScroll(numScrollState)
                                    .padding(horizontal = 6.dp)
                            )
                        }
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(40.dp)
                                .clip(CircleShape)
                                .background(glass.keyBg)
                                .border(BorderStroke(1.dp, glass.keyRim), CircleShape)
                                .combinedClickable(
                                    onClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                        if (number.isNotEmpty()) onNumberChange(number.dropLast(1))
                                    },
                                    onLongClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                        onNumberChange("")
                                    }
                                )
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Backspace,
                                contentDescription = "退格",
                                tint = glass.muted,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }
                    HorizontalDivider(
                        color = glass.rimSubtle,
                        modifier = Modifier.padding(top = 4.dp, bottom = 10.dp)
                    )
                }
            }

            Spacer(Modifier.height(4.dp))

            // 3x4 液态玻璃拨号按键
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp)
            ) {
                for (row in padRows) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(18.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        for ((digit, sub) in row) {
                            val keyInteraction = remember { MutableInteractionSource() }
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .weight(1f)
                                    .defaultMinSize(minHeight = 54.dp)
                                    .pressScale(keyInteraction, pressedScale = 0.93f)
                                    .clip(CircleShape)
                                    .background(glass.keyBg)
                                    .border(BorderStroke(1.dp, glass.keyRim), CircleShape)
                                    .combinedClickable(
                                        interactionSource = keyInteraction,
                                        indication = null,
                                        onClick = {
                                            playKeyFeedback(digit)
                                            onNumberChange(number + digit)
                                        },
                                        onLongClick = if (digit == "0") ({
                                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                            onNumberChange("$number+")
                                        }) else null
                                    )
                                    .padding(vertical = 4.dp)
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        text = digit,
                                        style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                                        fontSize = 22.sp,
                                        lineHeight = 24.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = glass.fg
                                    )
                                    Text(
                                        text = sub.ifEmpty { " " },
                                        fontSize = 9.5.sp,
                                        lineHeight = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        letterSpacing = 1.2.sp,
                                        color = glass.muted.copy(alpha = 0.72f)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            // 底部对称操作行：左 56dp 粘贴 | 中 62dp 绿色呼叫 | 右 56dp 预留给滑入变身 ⌄ 的悬浮圆钮
            val canCall = number.isNotBlank()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(62.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(glass.keyBg)
                        .border(BorderStroke(1.dp, glass.keyRim), CircleShape)
                        .clickable {
                            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            pasteFromClipboard()
                        }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ContentPaste,
                        contentDescription = "粘贴号码",
                        tint = glass.muted,
                        modifier = Modifier.size(21.dp)
                    )
                }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(62.dp)
                        .alpha(if (canCall) 1f else 0.42f)
                        .shadow(
                            elevation = if (canCall) 14.dp else 0.dp,
                            shape = CircleShape,
                            ambientColor = glass.callGreen.copy(alpha = 0.50f),
                            spotColor = glass.callGreen.copy(alpha = 0.50f)
                        )
                        .clip(CircleShape)
                        .background(glass.callGreen)
                        .clickable(enabled = canCall) {
                            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            onPlaceCall()
                        }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Call,
                        contentDescription = "发起 VoWiFi 通话",
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }

                // 右侧与 A1 60dp 悬浮圆钮对齐预留位（由上层常驻 FAB 精准落位）
                Spacer(Modifier.size(LiquidDockFabSize))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CallLogGlassCard(
    item: CallLogEntity,
    onClick: () -> Unit,
    onSendSms: () -> Unit,
    onCopyNumber: () -> Unit,
    onDelete: () -> Unit,
    onCallBack: () -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val view = LocalView.current
    val density = LocalDensity.current
    var showMenu by remember(item.id) { mutableStateOf(false) }
    var menuOffset by remember(item.id) { mutableStateOf(IntOffset.Zero) }
    var cardSize by remember { mutableStateOf(IntSize.Zero) }
    var isPressed by remember(item.id) { mutableStateOf(false) }
    val latestOnClick by rememberUpdatedState(onClick)
    val pressHighlight by animateColorAsState(
        targetValue = if (isPressed || showMenu) {
            if (glass.isDark) Color.White.copy(alpha = 0.05f) else Color.White.copy(alpha = 0.24f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(140),
        label = "callLogHighlight"
    )
    val isMissedOrFailed = item.status == CallLogRepository.STATUS_MISSED ||
        item.status == CallLogRepository.STATUS_FAILED
    val icon = when {
        item.isOutgoing -> Icons.AutoMirrored.Rounded.CallMade
        item.status == CallLogRepository.STATUS_CONNECTED -> Icons.AutoMirrored.Rounded.CallReceived
        else -> Icons.AutoMirrored.Rounded.CallMissed
    }
    val (badgeBg, badgeTint) = when {
        isMissedOrFailed -> glass.dangerBg to glass.dangerOnSoft
        item.status == CallLogRepository.STATUS_CONNECTED -> glass.onlineBg to glass.onlineFg
        else -> glass.skySoft to glass.muted
    }
    val statusLabel = when (item.status) {
        CallLogRepository.STATUS_CONNECTED -> {
            val dir = if (item.isOutgoing) "呼出" else "呼入"
            "$dir · ${formatDuration(item.durationSec)}"
        }
        CallLogRepository.STATUS_MISSED -> "未接来电"
        CallLogRepository.STATUS_REJECTED -> "已拒接"
        CallLogRepository.STATUS_CANCELLED -> "呼出已取消"
        CallLogRepository.STATUS_FAILED -> {
            val shortReason = item.reason.take(24)
            if (shortReason.isNotBlank()) "呼出失败 · $shortReason" else "呼出失败"
        }
        else -> if (item.isOutgoing) "呼出" else "呼入"
    }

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
                .pointerInput(item.id) {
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
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(badgeBg)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = badgeTint,
                        modifier = Modifier.size(19.dp)
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.peer,
                        style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isMissedOrFailed) glass.danger else glass.fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "$statusLabel · ${formatCallTime(item.timestampMs)}",
                        fontSize = 12.sp,
                        color = glass.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // UI-020 / UI-016: 点击 ⋯ 在按钮旁弹出；长按卡片任意位置在手指旁弹出
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            val menuW = with(density) { 112.dp.roundToPx() }
                            val rightAnchorX = (cardSize.width - menuW - with(density) { 48.dp.roundToPx() })
                                .coerceAtLeast(with(density) { 8.dp.roundToPx() })
                            menuOffset = IntOffset(rightAnchorX, cardSize.height - with(density) { 6.dp.roundToPx() })
                            showMenu = true
                        }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreHoriz,
                        contentDescription = "更多操作",
                        tint = glass.muted,
                        modifier = Modifier.size(18.dp)
                    )
                }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(glass.onlineBg)
                        .clickable {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onCallBack()
                        }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Call,
                        contentDescription = "立即回拨",
                        tint = glass.onlineFg,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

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
                        CallLogPopoverItem(
                            label = "发送短信",
                            color = glass.fg,
                            onClick = {
                                showMenu = false
                                onSendSms()
                            }
                        )
                        CallLogPopoverItem(
                            label = "复制号码",
                            color = glass.fg,
                            onClick = {
                                showMenu = false
                                onCopyNumber()
                            }
                        )
                        CallLogPopoverItem(
                            label = "删除记录",
                            color = glass.dangerOnSoft,
                            onClick = {
                                showMenu = false
                                onDelete()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CallLogPopoverItem(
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
