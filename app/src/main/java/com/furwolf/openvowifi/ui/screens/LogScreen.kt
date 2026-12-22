package com.furwolf.openvowifi.ui.screens

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.furwolf.openvowifi.ui.theme.GlassPill
import com.furwolf.openvowifi.ui.theme.LiquidGlassTheme

@Composable
fun LogScreen(
    lines: List<String>,
    onClear: () -> Unit,
    onCopyAll: () -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val view = LocalView.current
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    var autoScroll by remember { mutableStateOf(true) }
    val listState = rememberLazyListState()

    LaunchedEffect(lines.size, autoScroll) {
        if (autoScroll && lines.isNotEmpty()) {
            listState.scrollToItem(lines.size - 1)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 14.dp + navBottom),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // 顶部轻透液态玻璃控制胶囊行
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            GlassPill(
                shadowElevation = 4.dp,
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    autoScroll = !autoScroll
                }
            ) {
                Text(
                    text = if (autoScroll) "● 自动滚底" else "○ 自动滚底",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (autoScroll) glass.accent else glass.muted,
                    modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp)
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                GlassPill(
                    shadowElevation = 4.dp,
                    onClick = {
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onClear()
                    }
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
                        .clip(CircleShape)
                        .background(glass.accent)
                        .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.26f)), CircleShape)
                        .clickable {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onCopyAll()
                        }
                        .padding(horizontal = 14.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = "复制全部",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = glass.onAccent
                    )
                }
            }
        }

        // 深海烟熏半透明玻璃终端面板（底部延伸至悬浮底栏下方，列表预留底栏避让内边距）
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
            if (lines.isEmpty()) {
                Text(
                    text = "暂无日志输出...",
                    color = Color(0xFFE2ECF8).copy(alpha = 0.55f),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(bottom = 72.dp)
                )
            } else {
                SelectionContainer {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = 14.dp,
                            end = 14.dp,
                            top = 14.dp,
                            bottom = 86.dp
                        ),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        itemsIndexed(lines) { _, line ->
                            Text(
                                text = line,
                                color = smokedLogLineColor(line),
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.5.sp,
                                lineHeight = 16.5.sp
                            )
                        }
                    }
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
    line.contains("[SMS]") || line.contains("[SOCKS5]") || line.contains("📞") ||
        line.contains("✉️") || line.contains("🔊") -> Color(0xFF7DD3FC)
    line.contains("===") || line.startsWith("---") || line.startsWith("【") ||
        line.contains("[DIAG]") -> Color(0xFFC4B5FD)
    else -> Color(0xFFE2ECF8)
}
