package com.furwolf.openvowifi.ui.theme

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.Shader
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Surface
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RenderEffect
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.furwolf.openvowifi.service.VoWiFiForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * SESTK VoWiFi · G1 轻透液态琉璃（Light Translucent Liquid Glass）设计 Token。
 */
@Immutable
data class LiquidGlassColors(
    val isDark: Boolean,
    // 环境画布：在线 / 连接中 / 离线 3-stop 渐变
    val canvasOnlineStart: Color,
    val canvasOnlineMid: Color,
    val canvasOnlineEnd: Color,
    val canvasConnectingStart: Color,
    val canvasConnectingMid: Color,
    val canvasConnectingEnd: Color,
    val canvasOfflineStart: Color,
    val canvasOfflineMid: Color,
    val canvasOfflineEnd: Color,
    // 环境极光球
    val orb1Online: Color,
    val orb2Online: Color,
    val orb1Connecting: Color,
    val orb2Connecting: Color,
    val orb1Offline: Color,
    val orb2Offline: Color,
    // 文字前景
    val fg: Color,
    val muted: Color,
    // 品牌与语义色（accent 用于文字/图标/标签高光；accentFill 用于实心按钮/FAB/开关/发信气泡）
    val accent: Color,
    val accentFill: Color,
    val accentOnSoft: Color,
    val accentStrong: Color,
    val onAccent: Color,
    val accentSoft: Color,
    val sky: Color,
    val skyOnSoft: Color,
    val skySoft: Color,
    val online: Color,
    val onlineFg: Color,
    val onlineBg: Color,
    val warn: Color,
    val warnFill: Color,
    val onWarnFill: Color,
    val warnBg: Color,
    val danger: Color,
    val dangerFill: Color,
    val onDangerFill: Color,
    val dangerOnSoft: Color,
    val dangerBg: Color,
    val callGreen: Color,
    val switchOffTrack: Color,
    val switchOffRim: Color,
    // 轻透玻璃填充（API 31+ 实时模糊 / API <31 高雾降级）
    val glassCard: Color,
    val glassDock: Color,
    val glassSheet: Color,
    val glassDialog: Color,
    val glassInput: Color,
    val glassPillActive: Color,
    val incomingBubbleBg: Color,
    val failedBubbleBg: Color,
    val failedBubbleRim: Color,
    val failedBubbleFg: Color,
    val keyBg: Color,
    // 折光高光边与阴影
    val rimTop: Color,
    val rimBottom: Color,
    val rimOuter: Color,
    val rimSubtle: Color,
    val keyRim: Color,
    val inputRim: Color,
    val topSheen: Color,
    val shadowAmbient: Color,
    // 深海烟熏玻璃日志终端
    val logBg: Color,
    val logRim: Color
)

private val SupportsNativeBackdropBlur: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

val LightLiquidGlassColors = LiquidGlassColors(
    isDark = false,
    canvasOnlineStart = Color(0xFFDCF0FF),
    canvasOnlineMid = Color(0xFFE7F7F2),
    canvasOnlineEnd = Color(0xFFF1F6FC),
    canvasConnectingStart = Color(0xFFFEF3DC),
    canvasConnectingMid = Color(0xFFEDF5FB),
    canvasConnectingEnd = Color(0xFFF3F6FA),
    canvasOfflineStart = Color(0xFFE7EEF5),
    canvasOfflineMid = Color(0xFFF1F4F8),
    canvasOfflineEnd = Color(0xFFE9EFF6),
    orb1Online = Color(0xFF38BDF8).copy(alpha = 0.42f),
    orb2Online = Color(0xFF10B981).copy(alpha = 0.34f),
    orb1Connecting = Color(0xFFF59E0B).copy(alpha = 0.34f),
    orb2Connecting = Color(0xFF38BDF8).copy(alpha = 0.28f),
    orb1Offline = Color(0xFF94A3B8).copy(alpha = 0.30f),
    orb2Offline = Color(0xFFBACEE6).copy(alpha = 0.34f),
    fg = Color(0xFF0B1B2E),
    muted = Color(0xFF3D546D),
    accent = Color(0xFF007A6E),
    accentFill = Color(0xFF007A6E),
    accentOnSoft = Color(0xFF005F56),
    accentStrong = Color(0xFF00665C),
    onAccent = Color.White,
    accentSoft = Color(0xFF007A6E).copy(alpha = 0.12f),
    sky = Color(0xFF0284C7),
    skyOnSoft = Color(0xFF0369A1),
    skySoft = Color(0xFF0284C7).copy(alpha = 0.13f),
    online = Color(0xFF10B981),
    onlineFg = Color(0xFF046C4E),
    onlineBg = Color(0xFF10B981).copy(alpha = 0.15f),
    warn = Color(0xFFD97706),
    warnFill = Color(0xFFB45309),
    onWarnFill = Color.White,
    warnBg = Color(0xFFF59E0B).copy(alpha = 0.16f),
    danger = Color(0xFFDC2626),
    dangerFill = Color(0xFFDC2626),
    onDangerFill = Color.White,
    dangerOnSoft = Color(0xFFB91C1C),
    dangerBg = Color(0xFFDC2626).copy(alpha = 0.12f),
    callGreen = Color(0xFF18A058),
    switchOffTrack = Color(0xFF94A3B8),
    switchOffRim = Color(0xFF0F2D50).copy(alpha = 0.28f),
    glassCard = Color.White.copy(alpha = if (SupportsNativeBackdropBlur) 0.44f else 0.78f),
    glassDock = Color.White.copy(alpha = if (SupportsNativeBackdropBlur) 0.52f else 0.86f),
    glassSheet = Color(0xFFF7FBFF).copy(alpha = if (SupportsNativeBackdropBlur) 0.72f else 0.93f),
    glassDialog = Color(0xFFF7FBFF).copy(alpha = 0.92f),
    glassInput = Color.White.copy(alpha = 0.72f),
    glassPillActive = Color.White.copy(alpha = 0.94f),
    incomingBubbleBg = Color.White.copy(alpha = 0.88f),
    failedBubbleBg = Color(0xFFDC2626).copy(alpha = 0.08f),
    failedBubbleRim = Color(0xFFDC2626).copy(alpha = 0.24f),
    failedBubbleFg = Color(0xFF7F1D1D),
    keyBg = Color.White.copy(alpha = 0.82f),
    rimTop = Color.White.copy(alpha = 0.88f),
    rimBottom = Color.White.copy(alpha = 0.36f),
    rimOuter = Color(0xFF0F2D50).copy(alpha = 0.11f),
    rimSubtle = Color(0xFF0F2D50).copy(alpha = 0.09f),
    keyRim = Color(0xFF0F2D50).copy(alpha = 0.12f),
    inputRim = Color(0xFF0F2D50).copy(alpha = 0.14f),
    topSheen = Color.White.copy(alpha = 0.48f),
    shadowAmbient = Color(0xFF0E2A4A),
    logBg = Color(0xFF0B1422).copy(alpha = 0.86f),
    logRim = Color.White.copy(alpha = 0.24f)
)

val DarkLiquidGlassColors = LiquidGlassColors(
    isDark = true,
    canvasOnlineStart = Color(0xFF071014),
    canvasOnlineMid = Color(0xFF0C181B),
    canvasOnlineEnd = Color(0xFF080C0F),
    canvasConnectingStart = Color(0xFF120F0A),
    canvasConnectingMid = Color(0xFF101216),
    canvasConnectingEnd = Color(0xFF090A0D),
    canvasOfflineStart = Color(0xFF0A0A0D),
    canvasOfflineMid = Color(0xFF111216),
    canvasOfflineEnd = Color(0xFF09090C),
    orb1Online = Color(0xFF10B981).copy(alpha = 0.20f),
    orb2Online = Color(0xFF14B8A6).copy(alpha = 0.15f),
    orb1Connecting = Color(0xFFF59E0B).copy(alpha = 0.22f),
    orb2Connecting = Color(0xFF38BDF8).copy(alpha = 0.14f),
    orb1Offline = Color(0xFFA1A1AA).copy(alpha = 0.10f),
    orb2Offline = Color(0xFF71717A).copy(alpha = 0.12f),
    fg = Color(0xFFF4F5F7),
    muted = Color(0xFF9398A2),
    accent = Color(0xFF34D399),
    accentFill = Color(0xFF0F766E),
    accentOnSoft = Color(0xFF34D399),
    accentStrong = Color(0xFF14B8A6),
    onAccent = Color.White,
    accentSoft = Color(0xFF34D399).copy(alpha = 0.14f),
    sky = Color(0xFF38BDF8),
    skyOnSoft = Color(0xFF38BDF8),
    skySoft = Color(0xFF38BDF8).copy(alpha = 0.15f),
    online = Color(0xFF10B981),
    onlineFg = Color(0xFF34D399),
    onlineBg = Color(0xFF10B981).copy(alpha = 0.16f),
    warn = Color(0xFFF59E0B),
    warnFill = Color(0xFFB45309),
    onWarnFill = Color.White,
    warnBg = Color(0xFFF59E0B).copy(alpha = 0.15f),
    danger = Color(0xFFF87171),
    dangerFill = Color(0xFFDC2626),
    onDangerFill = Color.White,
    dangerOnSoft = Color(0xFFFCA5A5),
    dangerBg = Color(0xFFEF4444).copy(alpha = 0.16f),
    callGreen = Color(0xFF18A058),
    switchOffTrack = Color(0xFF4B5563),
    switchOffRim = Color.White.copy(alpha = 0.16f),
    glassCard = Color(0xFF202228).copy(alpha = if (SupportsNativeBackdropBlur) 0.58f else 0.86f),
    glassDock = Color(0xFF22242B).copy(alpha = if (SupportsNativeBackdropBlur) 0.70f else 0.90f),
    glassSheet = Color(0xFF16181D).copy(alpha = if (SupportsNativeBackdropBlur) 0.86f else 0.95f),
    glassDialog = Color(0xFF191B21).copy(alpha = 0.95f),
    glassInput = Color(0xFF0B0C10).copy(alpha = 0.62f),
    glassPillActive = Color.White.copy(alpha = 0.12f),
    incomingBubbleBg = Color(0xFF202228).copy(alpha = if (SupportsNativeBackdropBlur) 0.58f else 0.86f),
    failedBubbleBg = Color(0xFFDC2626).copy(alpha = 0.18f),
    failedBubbleRim = Color(0xFFF87171).copy(alpha = 0.30f),
    failedBubbleFg = Color(0xFFFEF2F2),
    keyBg = Color.White.copy(alpha = 0.08f),
    rimTop = Color.White.copy(alpha = 0.12f),
    rimBottom = Color.White.copy(alpha = 0.05f),
    rimOuter = Color.White.copy(alpha = 0.10f),
    rimSubtle = Color.White.copy(alpha = 0.07f),
    keyRim = Color.White.copy(alpha = 0.12f),
    inputRim = Color.White.copy(alpha = 0.11f),
    topSheen = Color.White.copy(alpha = 0.03f),
    shadowAmbient = Color.Black,
    logBg = Color(0xFF0C0D11).copy(alpha = 0.90f),
    logRim = Color.White.copy(alpha = 0.10f)
)

val LocalLiquidGlassColors = compositionLocalOf { LightLiquidGlassColors }

object LiquidGlassTheme {
    val colors: LiquidGlassColors
        @Composable
        get() = LocalLiquidGlassColors.current
}

/**
 * 记录底层内容层的硬件 GraphicsLayer，供上层悬浮液态玻璃组件（底栏、上浮面板、拨号盘抽屉等）
 * 在 Android 12+ (API 31+) 上实时采样并做 Backdrop Blur，避免任何第三方库依赖。
 */
@Stable
class GlassBackdropState(
    val layer: GraphicsLayer
) {
    var sourcePosition by mutableStateOf(Offset.Zero)
    var hasRecorded by mutableStateOf(false)
}

val LocalGlassBackdrop = compositionLocalOf<GlassBackdropState?> { null }

@Composable
fun rememberGlassBackdropState(): GlassBackdropState {
    val layer = rememberGraphicsLayer()
    return remember(layer) { GlassBackdropState(layer) }
}

/**
 * 标记为液态玻璃实时模糊的底层画面源（只能放在悬浮玻璃覆盖层的同级前置节点上，禁止嵌套自采样）。
 */
fun Modifier.glassBackdropSource(state: GlassBackdropState): Modifier =
    this
        .onGloballyPositioned { coords ->
            state.sourcePosition = coords.positionInRoot()
        }
        .drawWithContent {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && size.width > 0f && size.height > 0f) {
                state.layer.record {
                    this@drawWithContent.drawContent()
                }
                state.hasRecorded = true
                drawLayer(state.layer)
            } else {
                drawContent()
            }
        }

@RequiresApi(Build.VERSION_CODES.S)
internal fun createGlassBackdropRenderEffect(
    blurRadiusPx: Float,
    saturation: Float = 1.45f
): RenderEffect {
    val clampedRadius = blurRadiusPx.coerceAtLeast(1f)
    val blur = AndroidRenderEffect.createBlurEffect(
        clampedRadius,
        clampedRadius,
        Shader.TileMode.CLAMP
    )
    if (saturation == 1f) {
        return blur.asComposeRenderEffect()
    }
    val matrix = ColorMatrix().apply { setSaturation(saturation) }
    val saturated = AndroidRenderEffect.createColorFilterEffect(
        ColorMatrixColorFilter(matrix),
        blur
    )
    return saturated.asComposeRenderEffect()
}

/**
 * 将 [LocalGlassBackdrop] 底层内容按当前组件在窗口中的精确坐标投影并施加实时高斯模糊与微增饱和度。
 * Android 12+ 启用原生 RenderEffect；Android 9–11 自动跳过，交由高雾度半透明玻璃材质优雅降级。
 */
@Composable
fun GlassBackdropBlurLayer(
    shape: Shape,
    blurRadius: Dp = 18.dp,
    saturation: Float = 1.55f,
    modifier: Modifier = Modifier
) {
    val backdrop = LocalGlassBackdrop.current ?: return
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return

    val density = LocalDensity.current
    val blurPx = with(density) { blurRadius.toPx() }
    val padPx = blurPx.roundToInt().coerceAtLeast(0)
    val effect = remember(blurPx, saturation) {
        createGlassBackdropRenderEffect(blurPx, saturation)
    }
    var overlayPos by remember { mutableStateOf(Offset.Zero) }

    Box(
        modifier = modifier
            .clip(shape)
            .onGloballyPositioned { coords ->
                overlayPos = coords.positionInRoot()
            }
    ) {
        // 向四周扩展一个模糊半径的采样区域，避免边缘 Clamp 产生灰边或条纹
        Box(
            modifier = Modifier
                .fillMaxSize()
                .layout { measurable, constraints ->
                    val w = if (constraints.hasBoundedWidth) constraints.maxWidth else 0
                    val h = if (constraints.hasBoundedHeight) constraints.maxHeight else 0
                    val expanded = Constraints.fixed(
                        width = (w + padPx * 2).coerceAtLeast(0),
                        height = (h + padPx * 2).coerceAtLeast(0)
                    )
                    val placeable = measurable.measure(expanded)
                    layout(w, h) {
                        placeable.place(-padPx, -padPx)
                    }
                }
                .graphicsLayer {
                    renderEffect = effect
                }
                .drawBehind {
                    if (backdrop.hasRecorded) {
                        val delta = backdrop.sourcePosition - overlayPos
                        translate(left = delta.x + padPx, top = delta.y + padPx) {
                            drawLayer(backdrop.layer)
                        }
                    }
                }
        )
    }
}

/**
 * 全屏液态极光环境画布：连接状态（在线 / 连接中 / 离线）实时驱动底层梯度与双极光球色彩。
 */
@Composable
fun LiquidGlassBackdrop(
    connState: VoWiFiForegroundService.ConnState,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val animSpec = tween<Color>(durationMillis = 420)

    val startColor by animateColorAsState(
        targetValue = when (connState) {
            VoWiFiForegroundService.ConnState.ONLINE -> glass.canvasOnlineStart
            VoWiFiForegroundService.ConnState.CONNECTING -> glass.canvasConnectingStart
            VoWiFiForegroundService.ConnState.OFFLINE -> glass.canvasOfflineStart
        },
        animationSpec = animSpec,
        label = "canvasStart"
    )
    val midColor by animateColorAsState(
        targetValue = when (connState) {
            VoWiFiForegroundService.ConnState.ONLINE -> glass.canvasOnlineMid
            VoWiFiForegroundService.ConnState.CONNECTING -> glass.canvasConnectingMid
            VoWiFiForegroundService.ConnState.OFFLINE -> glass.canvasOfflineMid
        },
        animationSpec = animSpec,
        label = "canvasMid"
    )
    val endColor by animateColorAsState(
        targetValue = when (connState) {
            VoWiFiForegroundService.ConnState.ONLINE -> glass.canvasOnlineEnd
            VoWiFiForegroundService.ConnState.CONNECTING -> glass.canvasConnectingEnd
            VoWiFiForegroundService.ConnState.OFFLINE -> glass.canvasOfflineEnd
        },
        animationSpec = animSpec,
        label = "canvasEnd"
    )
    val orb1Color by animateColorAsState(
        targetValue = when (connState) {
            VoWiFiForegroundService.ConnState.ONLINE -> glass.orb1Online
            VoWiFiForegroundService.ConnState.CONNECTING -> glass.orb1Connecting
            VoWiFiForegroundService.ConnState.OFFLINE -> glass.orb1Offline
        },
        animationSpec = animSpec,
        label = "orb1"
    )
    val orb2Color by animateColorAsState(
        targetValue = when (connState) {
            VoWiFiForegroundService.ConnState.ONLINE -> glass.orb2Online
            VoWiFiForegroundService.ConnState.CONNECTING -> glass.orb2Connecting
            VoWiFiForegroundService.ConnState.OFFLINE -> glass.orb2Offline
        },
        animationSpec = animSpec,
        label = "orb2"
    )

    Box(
        modifier = modifier
            .fillMaxSize()
            .drawBehind {
                // 约 158deg 方向三段式环境画布底色
                drawRect(
                    brush = Brush.linearGradient(
                        colorStops = arrayOf(
                            0.0f to startColor,
                            0.48f to midColor,
                            1.0f to endColor
                        ),
                        start = Offset(size.width * 0.22f, 0f),
                        end = Offset(size.width * 0.78f, size.height)
                    )
                )
                // 右上环境极光球
                val orb1Radius = size.width * 0.62f
                val orb1Center = Offset(size.width * 0.92f, size.height * 0.08f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0.0f to orb1Color,
                            0.68f to Color.Transparent
                        ),
                        center = orb1Center,
                        radius = orb1Radius
                    ),
                    radius = orb1Radius,
                    center = orb1Center
                )
                // 左下环境极光球
                val orb2Radius = size.width * 0.68f
                val orb2Center = Offset(size.width * 0.12f, size.height * 0.90f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colorStops = arrayOf(
                            0.0f to orb2Color,
                            0.68f to Color.Transparent
                        ),
                        center = orb2Center,
                        radius = orb2Radius
                    ),
                    radius = orb2Radius,
                    center = orb2Center
                )
            }
    ) {
        CompositionLocalProvider(LocalContentColor provides glass.fg) {
            content()
        }
    }
}

/**
 * UI-024 / UI-026: 检测系统「减弱动画」设置，并提供全站统一的轻触微缩反馈修饰器。
 */
@Composable
fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }
}

fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.965f,
    enabled: Boolean = true
): Modifier = composed {
    val reducedMotion = rememberReducedMotion()
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed && !reducedMotion) pressedScale else 1f,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 420f),
        label = "pressScale"
    )
    this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * 列表卡片单击 + 长按手势与原生边界水波纹（80ms 滚动保护，避免滑动列表误触闪动，
 * 长按弹出浮窗及点空白关闭时卡片本体保持静止，不叠加白闪或缩放回弹）。
 */
fun Modifier.listCardTouch(
    key: Any?,
    rippleColor: Color,
    onTap: () -> Unit,
    onLongPress: (Offset) -> Unit
): Modifier = composed {
    val interactionSource = remember(key) { MutableInteractionSource() }
    val latestOnTap by rememberUpdatedState(onTap)
    val latestOnLongPress by rememberUpdatedState(onLongPress)
    val scope = rememberCoroutineScope()
    val activePress = remember(key) { mutableStateOf<PressInteraction.Press?>(null) }

    DisposableEffect(interactionSource) {
        onDispose {
            activePress.value?.let { press ->
                interactionSource.tryEmit(PressInteraction.Cancel(press))
                activePress.value = null
            }
        }
    }

    this
        .indication(
            interactionSource = interactionSource,
            indication = ripple(bounded = true, color = rippleColor)
        )
        .pointerInput(key) {
            detectTapGestures(
                onPress = { pressOffset ->
                    val press = PressInteraction.Press(pressOffset)
                    val delayJob = scope.launch {
                        delay(80L)
                        activePress.value = press
                        interactionSource.tryEmit(press)
                    }
                    val released = try {
                        tryAwaitRelease()
                    } finally {
                        delayJob.cancel()
                    }
                    val emitted = activePress.value
                    if (emitted != null) {
                        activePress.value = null
                        interactionSource.tryEmit(
                            if (released) PressInteraction.Release(emitted)
                            else PressInteraction.Cancel(emitted)
                        )
                    } else if (released) {
                        interactionSource.tryEmit(press)
                        interactionSource.tryEmit(PressInteraction.Release(press))
                    }
                },
                onTap = { latestOnTap() },
                onLongPress = { offset -> latestOnLongPress(offset) }
            )
        }
}

fun computeTouchAnchoredOffset(
    touchOffset: Offset,
    containerSize: IntSize,
    menuWidthPx: Int,
    edgeMarginPx: Int,
    yGapPx: Int
): IntOffset {
    val maxX = (containerSize.width - menuWidthPx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
    val targetX = (touchOffset.x.roundToInt() - menuWidthPx / 2).coerceIn(edgeMarginPx, maxX)
    val targetY = (touchOffset.y.roundToInt() + yGapPx).coerceAtLeast(0)
    return IntOffset(targetX, targetY)
}

@Composable
fun AnimatedGlassPopoverCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(18.dp),
    content: @Composable BoxScope.() -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val reducedMotion = rememberReducedMotion()
    val progress = remember { Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(reducedMotion) {
        if (reducedMotion) {
            progress.snapTo(1f)
        } else {
            progress.animateTo(1f, spring(dampingRatio = 0.92f, stiffness = 620f))
        }
    }
    val p = progress.value
    GlassCard(
        shape = shape,
        containerColor = glass.glassDialog,
        shadowElevation = 16.dp,
        modifier = modifier.graphicsLayer {
            val s = 0.92f + 0.08f * p
            scaleX = s
            scaleY = s
            alpha = p.coerceIn(0f, 1f)
            transformOrigin = TransformOrigin(0.5f, 0f)
        },
        content = content
    )
}

/**
 * UI-018: 统一 56dp 下拉收起 + 未达阈值弹簧回弹手势状态（供短信面板、日志抽屉与拨号盘共用）。
 */
@Stable
class SheetDragDismissState(
    private val thresholdPx: Float,
    private val scope: CoroutineScope,
    private val onDismiss: () -> Unit
) {
    private val animatable = Animatable(0f)
    private var dragTarget = 0f
    private var dismissing = false
    val offsetYPx: Float get() = animatable.value

    fun dragBy(deltaY: Float) {
        if (dismissing) return
        dragTarget = (dragTarget + deltaY).coerceAtLeast(0f)
        val target = dragTarget
        scope.launch { animatable.snapTo(target) }
    }

    fun endDrag() {
        if (dismissing) return
        if (dragTarget >= thresholdPx) {
            // 保留松手瞬间的偏移量，由 AnimatedVisibility exit 动画顺势向下滑出，杜绝先弹回 0 再消失
            dismissing = true
            onDismiss()
        } else {
            cancelDrag()
        }
    }

    fun cancelDrag() {
        if (dismissing) return
        dragTarget = 0f
        scope.launch {
            animatable.animateTo(0f, spring(dampingRatio = 0.78f, stiffness = 480f))
        }
    }

    fun resetImmediate() {
        dismissing = false
        dragTarget = 0f
        scope.launch { animatable.snapTo(0f) }
    }
}

@Composable
fun rememberSheetDragDismissState(
    dismissThreshold: Dp = 56.dp,
    onDismiss: () -> Unit
): SheetDragDismissState {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    val latestDismiss by rememberUpdatedState(onDismiss)
    val thresholdPx = with(density) { dismissThreshold.toPx() }
    return remember(thresholdPx, scope) {
        SheetDragDismissState(thresholdPx, scope) { latestDismiss() }
    }
}

fun Modifier.sheetDragHandle(state: SheetDragDismissState): Modifier =
    this.pointerInput(state) {
        detectVerticalDragGestures(
            onVerticalDrag = { _, dragAmount -> state.dragBy(dragAmount) },
            onDragEnd = { state.endDrag() },
            onDragCancel = { state.cancelDrag() }
        )
    }

/**
 * UI-001: 拦截同级底层页面的命中测试（与 Material3 Surface 一致），防止浮层（通话浮层/上浮面板/拨号盘）
 * 空白区点击或滑动穿透到底层页面，同时不消费未达滑动阈值的 PointerEvent，避免打断内部列表与下拉手势。
 */
fun Modifier.blockUnderlyingTouches(): Modifier = pointerInput(Unit) {}

/**
 * 轻透液态琉璃卡片：顶部折光高光边 + 浅色外轮廓压边防白叠白 + 微弱内顶光泽 + 可选悬浮级实时模糊。
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(24.dp),
    containerColor: Color = LiquidGlassTheme.colors.glassCard,
    contentColor: Color = LiquidGlassTheme.colors.fg,
    borderColorTop: Color = LiquidGlassTheme.colors.rimTop,
    borderColorBottom: Color = LiquidGlassTheme.colors.rimBottom,
    shadowElevation: Dp = 0.dp,
    useLiveBlur: Boolean = false,
    blurRadius: Dp = 16.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val useLightOuterRim = !glass.isDark && borderColorTop == glass.rimTop && borderColorBottom == glass.rimBottom
    val rimBrush = if (useLightOuterRim) {
        Brush.verticalGradient(listOf(glass.rimOuter, glass.rimOuter))
    } else {
        Brush.verticalGradient(listOf(borderColorTop, borderColorBottom))
    }
    val sheenBrush = Brush.verticalGradient(
        colorStops = arrayOf(
            0.0f to glass.topSheen,
            0.22f to Color.Transparent
        )
    )

    val cardInteraction = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .then(if (onClick != null) Modifier.pressScale(cardInteraction, pressedScale = 0.985f) else Modifier)
            .then(
                if (shadowElevation > 0.dp) {
                    Modifier.shadow(
                        elevation = shadowElevation,
                        shape = shape,
                        ambientColor = glass.shadowAmbient.copy(alpha = if (glass.isDark) 0.45f else 0.14f),
                        spotColor = glass.shadowAmbient.copy(alpha = if (glass.isDark) 0.45f else 0.14f)
                    )
                } else {
                    Modifier
                }
            )
            .clip(shape)
            .then(
                if (onClick != null) {
                    Modifier.clickable(
                        interactionSource = cardInteraction,
                        indication = null,
                        onClick = onClick
                    )
                } else {
                    Modifier
                }
            )
    ) {
        if (useLiveBlur) {
            GlassBackdropBlurLayer(
                shape = shape,
                blurRadius = blurRadius,
                saturation = 1.6f,
                modifier = Modifier.matchParentSize()
            )
        }
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(containerColor, shape)
                .background(sheenBrush, shape)
                .border(BorderStroke(1.dp, rimBrush), shape)
        )
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            content()
        }
    }
}

/**
 * 液态琉璃胶囊（顶栏在线状态胶囊、迷你通话胶囊、悬浮操作胶囊等）。
 */
@Composable
fun GlassPill(
    modifier: Modifier = Modifier,
    containerColor: Color = LiquidGlassTheme.colors.glassCard,
    contentColor: Color = LiquidGlassTheme.colors.fg,
    borderColorTop: Color = LiquidGlassTheme.colors.rimTop,
    borderColorBottom: Color = LiquidGlassTheme.colors.rimBottom,
    shadowElevation: Dp = 6.dp,
    useLiveBlur: Boolean = false,
    blurRadius: Dp = 16.dp,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    GlassCard(
        modifier = modifier,
        shape = CircleShape,
        containerColor = containerColor,
        contentColor = contentColor,
        borderColorTop = borderColorTop,
        borderColorBottom = borderColorBottom,
        shadowElevation = shadowElevation,
        useLiveBlur = useLiveBlur,
        blurRadius = blurRadius,
        onClick = onClick,
        content = content
    )
}

/**
 * 底部上浮液态玻璃面板：用于短信新建/对话统一上浮层、拨号盘抽屉等，
 * 在 Android 12+ 上实时模糊背后内容层，带顶边强折光边与高对比度半透明玻璃底。
 */
@Composable
fun GlassSheet(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 30.dp,
    containerColor: Color = LiquidGlassTheme.colors.glassSheet,
    contentColor: Color = LiquidGlassTheme.colors.fg,
    blurRadius: Dp = 22.dp,
    useLiveBlur: Boolean = true,
    fillMaxHeight: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val shape = RoundedCornerShape(topStart = cornerRadius, topEnd = cornerRadius)
    val rimBrush = Brush.verticalGradient(
        colorStops = arrayOf(
            0.0f to glass.rimTop,
            0.35f to glass.rimBottom,
            1.0f to Color.Transparent
        )
    )
    val sheenBrush = Brush.verticalGradient(
        colorStops = arrayOf(
            0.0f to glass.topSheen.copy(alpha = if (glass.isDark) 0.12f else 0.55f),
            0.12f to Color.Transparent
        )
    )

    Box(
        modifier = modifier
            .blockUnderlyingTouches()
            .shadow(
                elevation = 20.dp,
                shape = shape,
                ambientColor = glass.shadowAmbient.copy(alpha = if (glass.isDark) 0.55f else 0.18f),
                spotColor = glass.shadowAmbient.copy(alpha = if (glass.isDark) 0.55f else 0.18f)
            )
            .clip(shape)
    ) {
        if (useLiveBlur) {
            GlassBackdropBlurLayer(
                shape = shape,
                blurRadius = blurRadius,
                saturation = 1.75f,
                modifier = Modifier.matchParentSize()
            )
        }
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(containerColor, shape)
                .background(sheenBrush, shape)
                .border(BorderStroke(1.dp, rimBrush), shape)
        )
        CompositionLocalProvider(LocalContentColor provides contentColor) {
            Column(
                modifier = if (fillMaxHeight) Modifier.fillMaxSize() else Modifier.fillMaxWidth(),
                content = content
            )
        }
    }
}

/**
 * 液态琉璃弹窗容器：在独立 Dialog Window 中渲染高对比度玻璃材质与折光边框，不跨窗口引用 GraphicsLayer。
 */
@Composable
fun GlassDialog(
    onDismissRequest: () -> Unit,
    maxWidth: Dp = 368.dp,
    content: @Composable ColumnScope.() -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val shape = RoundedCornerShape(26.dp)
    val rimBrush = Brush.verticalGradient(listOf(glass.rimTop, glass.rimBottom))

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .padding(horizontal = 20.dp)
                .fillMaxWidth()
                .widthIn(max = maxWidth),
            shape = shape,
            color = glass.glassDialog,
            contentColor = glass.fg,
            border = BorderStroke(1.dp, rimBrush),
            shadowElevation = 18.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colorStops = arrayOf(
                                0.0f to glass.topSheen.copy(alpha = if (glass.isDark) 0.08f else 0.35f),
                                0.25f to Color.Transparent
                            )
                        )
                    )
                    .padding(20.dp),
                content = content
            )
        }
    }
}
