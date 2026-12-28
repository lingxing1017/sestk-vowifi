package com.furwolf.openvowifi.ui.screens

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.furwolf.openvowifi.ui.theme.GlassDialog
import com.furwolf.openvowifi.ui.theme.GlassPill
import com.furwolf.openvowifi.ui.theme.GlassSheet
import com.furwolf.openvowifi.ui.theme.LiquidGlassTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * 全局底部上浮极简深海烟熏玻璃日志抽屉（UI-025 + UI-019 + UI-022）：
 * - 底层直连 VoWiFiForegroundService 全局持久队列，不因抽屉形态丢失 SIP 实时信令
 * - logSeq 驱动自动滚底（800 行环形缓冲永不停滚）；用户手动上滑自动暂停，回底自动恢复
 * - 空日志禁用「清空」与「复制全部」；非空「清空」需二次确认；「复制全部」原地 1.2s 变 ✓ 已复制
 * - 不设常驻脱敏提示条，保持终端阅读高度极简
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LogGlassSheet(
    lines: List<String>,
    logSeq: Long,
    onDismiss: () -> Unit,
    onClear: () -> Unit,
    onCopyAll: () -> Unit,
    onCopyLine: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val glass = LiquidGlassTheme.colors
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    var autoScroll by remember { mutableStateOf(true) }
    var userScrolledDown by remember { mutableStateOf(false) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var showClearConfirm by remember { mutableStateOf(false) }
    var copyTick by remember { mutableIntStateOf(0) }
    var copiedFlash by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val hasLogs = lines.isNotEmpty()

    LaunchedEffect(copyTick) {
        if (copyTick > 0) {
            copiedFlash = true
            delay(1200L)
            copiedFlash = false
        }
    }

    LaunchedEffect(logSeq, lines.size, autoScroll) {
        if (autoScroll && lines.isNotEmpty() && !listState.isScrollInProgress) {
            listState.scrollToItem(lines.lastIndex)
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                if (!scrolling && !autoScroll && userScrolledDown && !listState.canScrollForward && lines.isNotEmpty()) {
                    autoScroll = true
                    userScrolledDown = false
                }
            }
    }

    val manualScrollDetector = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) {
                    if (available.y > 0f) {
                        // 用户手指向上拉查看历史日志 -> 立即暂停自动滚底
                        userScrolledDown = false
                        if (autoScroll) autoScroll = false
                    } else if (available.y < 0f) {
                        // 仅记录下滑意图，待滑动和惯性停稳在底部后再恢复自动滚底，避免中途抢断手势
                        userScrolledDown = true
                    }
                }
                return Offset.Zero
            }
        }
    }

    GlassSheet(
        cornerRadius = 30.dp,
        fillMaxHeight = true,
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer {
                translationY = dragOffsetY.coerceAtLeast(0f)
            }
    ) {
        // 顶部拖拽把手
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(Unit) {
                    detectVerticalDragGestures(
                        onVerticalDrag = { _, dragAmount ->
                            dragOffsetY = (dragOffsetY + dragAmount).coerceAtLeast(0f)
                        },
                        onDragEnd = {
                            if (dragOffsetY > 120f) {
                                dragOffsetY = 0f
                                onDismiss()
                            } else {
                                dragOffsetY = 0f
                            }
                        },
                        onDragCancel = { dragOffsetY = 0f }
                    )
                }
                .clickable(onClick = onDismiss)
                .padding(top = 10.dp, bottom = 6.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(40.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(glass.muted.copy(alpha = 0.38f))
            )
        }

        // 标题行：诊断日志 + 行数角标 + 关闭键
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "诊断日志",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    color = glass.fg
                )
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(glass.rimSubtle)
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = "${lines.size} 行",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        color = glass.muted,
                        maxLines = 1,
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

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(glass.keyBg)
                    .border(BorderStroke(1.dp, glass.keyRim), CircleShape)
                    .clickable {
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onDismiss()
                    }
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = "关闭日志",
                    tint = glass.muted,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        // 顶部操作胶囊行（自动滚底 / 清空 / 复制全部）
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                GlassPill(
                    shadowElevation = 4.dp,
                    onClick = {
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        val next = !autoScroll
                        autoScroll = next
                        userScrolledDown = false
                        if (next && lines.isNotEmpty()) {
                            scope.launch { listState.scrollToItem(lines.lastIndex) }
                        }
                    }
                ) {
                    Text(
                        text = if (autoScroll) "● 自动滚底" else "○ 自动滚底",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (autoScroll) glass.accentOnSoft else glass.muted,
                        modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp)
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    GlassPill(
                        shadowElevation = if (hasLogs) 4.dp else 0.dp,
                        onClick = if (hasLogs) ({
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            showClearConfirm = true
                        }) else null,
                        modifier = Modifier.alpha(if (hasLogs) 1f else 0.42f)
                    ) {
                        Text(
                            text = "清空",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = glass.muted,
                            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp)
                        )
                    }

                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .alpha(if (hasLogs) 1f else 0.42f)
                            .clip(CircleShape)
                            .background(if (copiedFlash) glass.onlineFg else glass.accentFill)
                            .border(
                                BorderStroke(1.dp, Color.White.copy(alpha = if (glass.isDark) 0.18f else 0.26f)),
                                CircleShape
                            )
                            .clickable(enabled = hasLogs) {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                onCopyAll()
                                copyTick++
                            }
                            .padding(horizontal = 14.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = if (copiedFlash) "✓ 已复制" else "复制全部",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = glass.onAccent
                        )
                    }
                }
            }

            // 深海烟熏半透明玻璃终端面板（极简无常驻提示条）
            val terminalShape = RoundedCornerShape(24.dp)
            val topGleam = Brush.verticalGradient(
                colorStops = arrayOf(
                    0.0f to Color.White.copy(alpha = 0.14f),
                    0.08f to Color.Transparent
                )
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .shadow(
                        elevation = 12.dp,
                        shape = terminalShape,
                        ambientColor = Color(0xFF06101E).copy(alpha = 0.30f),
                        spotColor = Color(0xFF06101E).copy(alpha = 0.30f)
                    )
                    .clip(terminalShape)
                    .background(glass.logBg)
                    .background(topGleam)
                    .border(BorderStroke(1.dp, glass.logRim), terminalShape)
            ) {
                if (!hasLogs) {
                    Text(
                        text = "暂无日志输出…",
                        color = Color(0xFFE2ECF8).copy(alpha = 0.58f),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.Center)
                    )
                } else {
                    val baseSeq = (logSeq - lines.size).coerceAtLeast(0L)
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(manualScrollDetector),
                        contentPadding = PaddingValues(14.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        itemsIndexed(
                            items = lines,
                            key = { idx, _ -> baseSeq + idx }
                        ) { _, line ->
                            val lineColor = remember(line) { smokedLogLineColor(line) }
                            Text(
                                text = line,
                                color = lineColor,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                lineHeight = 16.5.sp,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .combinedClickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = {},
                                        onLongClick = {
                                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                                            onCopyLine(line)
                                        }
                                    )
                            )
                        }
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        GlassDialog(onDismissRequest = { showClearConfirm = false }) {
            Text(
                text = "清空诊断日志",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = glass.fg
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = "确定清空当前全部 ${lines.size} 行诊断日志吗？此操作不可撤销。",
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
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("取消", color = glass.muted, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.width(6.dp))
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(glass.dangerFill)
                        .clickable {
                            showClearConfirm = false
                            onClear()
                        }
                        .padding(horizontal = 18.dp, vertical = 9.dp)
                ) {
                    Text(
                        text = "清空",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = glass.onDangerFill
                    )
                }
            }
        }
    }
}

private fun smokedLogLineColor(line: String): Color = when {
    line.contains("❌") || line.contains("失败") || line.contains("异常") -> Color(0xFFFCA5A5)
    line.contains("✅") || line.contains("🎉") || line.contains("成功") || line.contains("通过") ||
        line.contains("200 OK") || line.contains("就绪") -> Color(0xFF6EE7B7)
    line.contains("⚠️") || line.contains("↻") -> Color(0xFFFBBF24)
    line.contains("[SMS]") || line.contains("[SOCKS5]") || line.contains("[USAT]") ||
        line.contains("📞") || line.contains("✉️") || line.contains("🔊") -> Color(0xFF7DD3FC)
    line.contains("===") || line.startsWith("══") || line.startsWith("---") || line.startsWith("【") ||
        line.contains("[DIAG]") -> Color(0xFFC4B5FD)
    else -> Color(0xFFE2ECF8)
}
