package com.furwolf.openvowifi.ui.screens

import android.app.Activity
import android.content.ContextWrapper
import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Dialpad
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.furwolf.openvowifi.ims.ImsSipClient
import com.furwolf.openvowifi.ui.theme.blockUnderlyingTouches
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun CallOverlayScreen(
    call: ImsSipClient.ActiveCallInfo,
    isMuted: Boolean,
    isSpeakerOn: Boolean,
    onMinimize: () -> Unit,
    onAnswer: () -> Unit,
    onHangup: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleSpeaker: () -> Unit,
    onSendDtmf: (Char) -> Unit
) {
    val view = LocalView.current
    val context = LocalContext.current
    val reducedMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }
    var showDtmf by remember(call.callId) { mutableStateOf(false) }
    var dtmfEcho by remember(call.callId) { mutableStateOf("") }
    var elapsedSec by remember(call.callId, call.startedAtMs) { mutableLongStateOf(0L) }

    // UI-013: 浅色模式下进入深海全屏通话浮层时，临时将系统状态栏与导航栏图标翻为浅色（白色），退出时立即还原
    DisposableEffect(view) {
        val window = generateSequence(view.context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>()
            .firstOrNull()
            ?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val prevLightStatus = controller?.isAppearanceLightStatusBars
        val prevLightNav = controller?.isAppearanceLightNavigationBars
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        onDispose {
            if (prevLightStatus != null) controller.isAppearanceLightStatusBars = prevLightStatus
            if (prevLightNav != null) controller.isAppearanceLightNavigationBars = prevLightNav
        }
    }

    LaunchedEffect(call.state, call.startedAtMs) {
        while (call.state == ImsSipClient.CallState.ACTIVE && call.startedAtMs > 0L) {
            elapsedSec = maxOf(0L, (System.currentTimeMillis() - call.startedAtMs) / 1000L)
            delay(1000L)
        }
    }

    val isRinging = call.state == ImsSipClient.CallState.INCOMING_RINGING ||
        call.state == ImsSipClient.CallState.OUTGOING_DIALING ||
        call.state == ImsSipClient.CallState.OUTGOING_RINGING

    val infiniteTransition = rememberInfiniteTransition(label = "callBreathing")
    val animPulseScale by infiniteTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = if (isRinging) 1.26f else 1.18f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isRinging) 1100 else 2000),
            repeatMode = RepeatMode.Reverse
        ),
        label = "callPulseScale"
    )
    val animPulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.50f,
        targetValue = 0.14f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isRinging) 1100 else 2000),
            repeatMode = RepeatMode.Reverse
        ),
        label = "callPulseAlpha"
    )
    val pulseScale = if (reducedMotion) 1.0f else animPulseScale
    val pulseAlpha = if (reducedMotion) 0.36f else animPulseAlpha

    val statusLabel = when (call.state) {
        ImsSipClient.CallState.INCOMING_RINGING -> "VoWiFi 语音来电…"
        ImsSipClient.CallState.OUTGOING_DIALING -> "正在呼叫…"
        ImsSipClient.CallState.OUTGOING_RINGING -> "等待对方接听…"
        ImsSipClient.CallState.ACTIVE -> String.format(Locale.US, "%02d:%02d", elapsedSec / 60, elapsedSec % 60)
        else -> ""
    }
    val codecBadge = if (call.codecName.isNotBlank()) "VoWiFi HD · ${call.codecName}" else "VoWiFi HD"

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .blockUnderlyingTouches()
            .semantics { isTraversalGroup = true }
            .drawBehind {
                // Graphite Jade 统一深海石墨极光底色（UI-022）
                drawRect(
                    brush = Brush.linearGradient(
                        colorStops = arrayOf(
                            0.0f to Color(0xFF071014),
                            0.48f to Color(0xFF0C1C22),
                            1.0f to Color(0xFF070C10)
                        ),
                        start = Offset(size.width * 0.20f, 0f),
                        end = Offset(size.width * 0.80f, size.height)
                    )
                )
                val orbTopCenter = Offset(size.width * 0.50f, size.height * 0.28f)
                val orbTopRadius = size.width * 0.56f
                drawCircle(
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0.0f to Color(0xFF10B981).copy(alpha = 0.22f),
                            0.68f to Color.Transparent
                        ),
                        center = orbTopCenter,
                        radius = orbTopRadius
                    ),
                    radius = orbTopRadius,
                    center = orbTopCenter
                )
                val orbBotCenter = Offset(size.width * 0.18f, size.height * 0.86f)
                val orbBotRadius = size.width * 0.52f
                drawCircle(
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0.0f to Color(0xFF14B8A6).copy(alpha = 0.14f),
                            0.70f to Color.Transparent
                        ),
                        center = orbBotCenter,
                        radius = orbBotRadius
                    ),
                    radius = orbBotRadius,
                    center = orbBotCenter
                )
            }
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 24.dp, vertical = 14.dp)
    ) {
        val isLandscape = maxWidth > maxHeight && maxHeight < 560.dp
        val isCompactPortrait = !isLandscape && maxHeight < 620.dp

        val identityBlock: @Composable (Boolean) -> Unit = { compact ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                if (!showDtmf || isLandscape) {
                    val outerSize = if (compact) 104.dp else 132.dp
                    val ringSize = if (compact) 90.dp else 112.dp
                    val avatarSize = if (compact) 78.dp else 96.dp
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.size(outerSize)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(ringSize)
                                .scale(pulseScale)
                                .alpha(pulseAlpha)
                                .clip(CircleShape)
                                .border(BorderStroke(2.dp, Color(0xFF34D399)), CircleShape)
                        )
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(avatarSize)
                                .clip(CircleShape)
                                .background(
                                    Brush.verticalGradient(
                                        listOf(
                                            Color.White.copy(alpha = 0.16f),
                                            Color.White.copy(alpha = 0.08f)
                                        )
                                    )
                                )
                                .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.24f)), CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Person,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(if (compact) 36.dp else 44.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(if (compact) 12.dp else 20.dp))
                }

                Text(
                    text = call.peerDisplay,
                    style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum"),
                    color = Color.White,
                    fontSize = if (compact) 22.sp else 27.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.3).sp,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.bodyLarge.copy(fontFeatureSettings = "tnum"),
                    color = Color(0xFF34D399),
                    fontSize = 15.sp,
                    fontFamily = if (call.state == ImsSipClient.CallState.ACTIVE) FontFamily.Monospace else FontFamily.Default
                )
            }
        }

        val controlsBlock: @Composable (Boolean) -> Unit = { compact ->
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                AnimatedVisibility(visible = showDtmf) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = if (compact) 10.dp else 18.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        if (dtmfEcho.isNotEmpty()) {
                            Text(
                                text = dtmfEcho,
                                color = Color(0xFF34D399),
                                fontSize = 18.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
                        }
                        val dtmfRows = listOf(
                            listOf('1', '2', '3'),
                            listOf('4', '5', '6'),
                            listOf('7', '8', '9'),
                            listOf('*', '0', '#')
                        )
                        val keySize = if (compact) 46.dp else 56.dp
                        Column(verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp)) {
                            for (dr in dtmfRows) {
                                Row(horizontalArrangement = Arrangement.spacedBy(if (compact) 12.dp else 18.dp)) {
                                    for (ch in dr) {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier
                                                .size(keySize)
                                                .clip(CircleShape)
                                                .background(Color.White.copy(alpha = 0.12f))
                                                .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)), CircleShape)
                                                .clickable {
                                                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                                    onSendDtmf(ch)
                                                    dtmfEcho += ch
                                                }
                                        ) {
                                            Text(
                                                text = ch.toString(),
                                                color = Color.White,
                                                fontSize = if (compact) 18.sp else 22.sp,
                                                fontWeight = FontWeight.Medium
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                if (call.state != ImsSipClient.CallState.INCOMING_RINGING) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = if (compact) 16.dp else 28.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        CallGlassCircleToggle(
                            icon = if (isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                            label = if (isMuted) "已静音" else "静音",
                            active = isMuted,
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                onToggleMute()
                            }
                        )
                        CallGlassCircleToggle(
                            icon = Icons.AutoMirrored.Rounded.VolumeUp,
                            label = if (isSpeakerOn) "免提开" else "免提",
                            active = isSpeakerOn,
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                onToggleSpeaker()
                            }
                        )
                        CallGlassCircleToggle(
                            icon = Icons.Rounded.Dialpad,
                            label = "按键",
                            active = showDtmf,
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                showDtmf = !showDtmf
                            }
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = if (compact) 6.dp else 16.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (call.state == ImsSipClient.CallState.INCOMING_RINGING) {
                        CallGlassActionButton(
                            icon = Icons.Rounded.CallEnd,
                            label = "拒接",
                            bg = Color(0xFFDC2626),
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                onHangup()
                            }
                        )
                        CallGlassActionButton(
                            icon = Icons.Rounded.Call,
                            label = "接听",
                            bg = Color(0xFF18A058),
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                onAnswer()
                            }
                        )
                    } else {
                        CallGlassActionButton(
                            icon = Icons.Rounded.CallEnd,
                            label = if (call.state == ImsSipClient.CallState.OUTGOING_DIALING) "取消" else "挂断",
                            bg = Color(0xFFDC2626),
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                onHangup()
                            }
                        )
                    }
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // 顶栏：左「收起」液态玻璃胶囊 + 右高清编码状态胶囊
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.12f))
                        .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)), CircleShape)
                        .clickable {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onMinimize()
                        }
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.KeyboardArrowDown,
                        contentDescription = "收起",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "收起",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(Color(0xFF0F766E).copy(alpha = 0.34f))
                        .border(BorderStroke(1.dp, Color(0xFF34D399).copy(alpha = 0.32f)), CircleShape)
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = Color(0xFF34D399),
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = codecBadge,
                        color = Color(0xFF34D399),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (isLandscape) {
                // UI-011: 横屏双栏自适应布局（左身份计时 / 右控制与挂断）
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(24.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        contentAlignment = Alignment.Center
                    ) {
                        identityBlock(true)
                    }
                    Box(
                        modifier = Modifier
                            .weight(1.1f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        contentAlignment = Alignment.Center
                    ) {
                        controlsBlock(true)
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(top = if (isCompactPortrait || showDtmf) 16.dp else 50.dp)
                    ) {
                        identityBlock(isCompactPortrait)
                    }
                    Spacer(Modifier.height(16.dp))
                    controlsBlock(isCompactPortrait)
                }
            }
        }
    }
}

@Composable
private fun CallGlassCircleToggle(
    icon: ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(60.dp)
                .clip(CircleShape)
                .background(if (active) Color(0xFF0F766E) else Color.White.copy(alpha = 0.12f))
                .border(
                    BorderStroke(
                        1.dp,
                        if (active) Color(0xFF34D399).copy(alpha = 0.55f) else Color.White.copy(alpha = 0.22f)
                    ),
                    CircleShape
                )
                .clickable(onClick = onClick)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = Color.White,
                modifier = Modifier.size(25.dp)
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.86f),
            fontSize = 12.sp
        )
    }
}

@Composable
private fun CallGlassActionButton(
    icon: ImageVector,
    label: String,
    bg: Color,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(68.dp)
                .shadow(
                    elevation = 16.dp,
                    shape = CircleShape,
                    ambientColor = bg.copy(alpha = 0.60f),
                    spotColor = bg.copy(alpha = 0.60f)
                )
                .clip(CircleShape)
                .background(bg)
                .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.28f)), CircleShape)
                .clickable(onClick = onClick)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = Color.White,
                modifier = Modifier.size(31.dp)
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = label,
            color = Color.White.copy(alpha = 0.92f),
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium
        )
    }
}
