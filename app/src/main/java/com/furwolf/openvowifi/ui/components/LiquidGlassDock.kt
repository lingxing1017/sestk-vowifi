package com.furwolf.openvowifi.ui.components

import android.graphics.RenderEffect as AndroidRenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.provider.Settings
import android.view.HapticFeedbackConstants
import androidx.annotation.RequiresApi
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.furwolf.openvowifi.ui.theme.GlassBackdropBlurLayer
import com.furwolf.openvowifi.ui.theme.LiquidGlassTheme
import com.furwolf.openvowifi.ui.theme.LocalGlassBackdrop
import com.furwolf.openvowifi.ui.theme.createGlassBackdropRenderEffect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A1 紧凑 3-Tab 悬浮底栏与同行等高 60dp 圆形 FAB 布局常量：
 * - 底栏宽 252dp（单格 84dp），高 60dp；右侧同行 60dp FAB（间距 12dp），组合宽 324dp
 * - 内容区底部统一避让 96dp（60dp + 18dp 底距 + 18dp 内容间距），全 3 页一致且释放垂直空间
 */
val LiquidDockHeight = 60.dp
val LiquidDockCompactWidth = 252.dp
val LiquidDockFabSize = 60.dp
val LiquidDockFabGap = 12.dp
val LiquidDockBottomMargin = 18.dp
val LiquidDockContentGap = 18.dp
val LiquidDockBottomClearance = LiquidDockHeight + LiquidDockBottomMargin + LiquidDockContentGap

/**
 * A1 紧凑 3-Tab 悬浮液态玻璃底栏（短信 ｜ 电话 ｜ 配置）：
 * - 拖动水滴期间通过 onScrubStateChanged(true) 锁定底栏水平坐标不飘移，松手后再居中/让位
 * - 按住/拖动瞬间溢出底栏上下边界，膨胀为透明凸透镜液态水滴
 * - 速度驱动果冻拉伸/聚拢 + 边缘橡皮筋阻力 + 弹簧回弹 + 触觉反馈
 * - 双层像素级裁剪分色（水滴外线框图标，水滴内彩色实心微放大 ~1.085×，零重影）
 * - Android 13+ 原生 AGSL RuntimeShader 凸透镜折射与微色散高光
 */
@Composable
fun LiquidGlassDock(
    selectedTab: Int,
    unreadCount: Int,
    visible: Boolean,
    onSelectTab: (Int) -> Unit,
    onScrubStateChanged: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(tween(220)) { it / 2 } + fadeIn(tween(180)),
        exit = slideOutVertically(tween(190)) { it / 2 } + fadeOut(tween(150)),
        modifier = modifier
    ) {
        LiquidGlassDockCore(
            selectedTab = selectedTab,
            unreadCount = unreadCount,
            onSelectTab = onSelectTab,
            onScrubStateChanged = onScrubStateChanged
        )
    }
}

private data class DockTabSpec(
    val label: String,
    val outlineIcon: ImageVector,
    val filledIcon: ImageVector
)

private const val LIQUID_LENS_AGSL = """
uniform shader content;
uniform float2 center;
uniform float2 halfSize;
uniform float strength;
uniform float isDark;

float sdRoundedBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

half4 main(float2 fragCoord) {
    float2 p = fragCoord - center;
    float radius = min(halfSize.x, halfSize.y);
    float d = sdRoundedBox(p, halfSize, radius);
    if (d > 0.0) {
        return content.eval(fragCoord);
    }
    float edgeBand = max(radius * 0.56, 1.0);
    float edgeT = clamp(1.0 + d / edgeBand, 0.0, 1.0);
    float rimCurve = edgeT * edgeT * edgeT;
    float pLen = length(p);
    float2 dir = pLen > 0.001 ? (p / pLen) : float2(0.0, 0.0);

    float refractPx = rimCurve * 9.0 * strength;
    float dispPx = rimCurve * 2.0 * strength;
    float2 sampleUv = fragCoord - dir * refractPx;

    half rCh = content.eval(sampleUv - dir * dispPx).r;
    half gCh = content.eval(sampleUv).g;
    half bCh = content.eval(sampleUv + dir * dispPx).b;
    half aCh = content.eval(sampleUv).a;
    half4 refracted = half4(rCh, gCh, bCh, aCh);

    float2 nPos = p / max(halfSize, float2(1.0, 1.0));
    float topSpec = smoothstep(0.55, 1.0, -nPos.y) * (1.0 - smoothstep(0.25, 0.95, abs(nPos.x))) * (isDark > 0.5 ? 0.20 : 0.42);
    float botBounce = smoothstep(0.60, 1.0, nPos.y) * (1.0 - smoothstep(0.20, 0.90, abs(nPos.x))) * (isDark > 0.5 ? 0.12 : 0.26);
    float rimGlow = rimCurve * (isDark > 0.5 ? 0.22 : 0.46);

    half3 gleamTint = isDark > 0.5 ? half3(0.76, 0.96, 0.94) : half3(1.0, 1.0, 1.0);
    half mixAmt = half(clamp((topSpec + botBounce + rimGlow) * strength, 0.0, 0.52));
    return half4(mix(refracted.rgb, gleamTint, mixAmt), refracted.a);
}
"""

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun buildLiquidLensRenderEffect(
    shader: RuntimeShader,
    centerX: Float,
    centerY: Float,
    halfW: Float,
    halfH: Float,
    strength: Float,
    isDark: Boolean
): androidx.compose.ui.graphics.RenderEffect? = runCatching {
    shader.setFloatUniform("center", centerX, centerY)
    shader.setFloatUniform("halfSize", halfW.coerceAtLeast(1f), halfH.coerceAtLeast(1f))
    shader.setFloatUniform("strength", strength.coerceIn(0f, 1f))
    shader.setFloatUniform("isDark", if (isDark) 1f else 0f)
    AndroidRenderEffect.createRuntimeShaderEffect(shader, "content").asComposeRenderEffect()
}.getOrNull()

@Composable
private fun LiquidGlassDockCore(
    selectedTab: Int,
    unreadCount: Int,
    onSelectTab: (Int) -> Unit,
    onScrubStateChanged: (Boolean) -> Unit
) {
    val glass = LiquidGlassTheme.colors
    val backdrop = LocalGlassBackdrop.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val view = LocalView.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val reducedMotion = remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }

    val dockHeightDp = LiquidDockHeight
    val dockPadDp = 5.dp
    val overflowPadDp = 18.dp
    val dockHeightPx = with(density) { dockHeightDp.toPx() }
    val dockPadPx = with(density) { dockPadDp.toPx() }
    val overflowPadPx = with(density) { overflowPadDp.toPx() }
    val restHeightPx = with(density) { 50.dp.toPx() }
    val densityScale = density.density.coerceAtLeast(1f)

    val tabs = remember {
        listOf(
            DockTabSpec("短信", DockIcons.SmsOutline, DockIcons.SmsFilled),
            DockTabSpec("电话", DockIcons.DialpadOutline, DockIcons.DialpadFilled),
            DockTabSpec("配置", DockIcons.TuneOutline, DockIcons.TuneFilled)
        )
    }

    val currentTabState by rememberUpdatedState(selectedTab.coerceIn(0, tabs.lastIndex))
    val isRtlState by rememberUpdatedState(isRtl)
    val onSelectTabState by rememberUpdatedState(onSelectTab)
    val onScrubChangedState by rememberUpdatedState(onScrubStateChanged)

    var dockSize by remember { mutableStateOf(IntSize.Zero) }
    var dockRootPos by remember { mutableStateOf(Offset.Zero) }

    // 弹簧物理状态（在 draw/graphicsLayer 阶段读取，避免 120Hz 动画触发重组）
    var initialized by remember { mutableStateOf(false) }
    var pointerDown by remember { mutableStateOf(false) }
    var animRunning by remember { mutableStateOf(false) }
    var hopUntilNanos by remember { mutableLongStateOf(0L) }

    var targetX by remember { mutableFloatStateOf(0f) }
    var lensX by remember { mutableFloatStateOf(0f) }
    var lensVx by remember { mutableFloatStateOf(0f) }
    var lensW by remember { mutableFloatStateOf(with(density) { 80.dp.toPx() }) }
    var lensVw by remember { mutableFloatStateOf(0f) }
    var lensH by remember { mutableFloatStateOf(restHeightPx) }
    var lensVh by remember { mutableFloatStateOf(0f) }
    var lensMag by remember { mutableFloatStateOf(1f) }
    var liquidProgress by remember { mutableFloatStateOf(0f) }

    fun slotWidthPx(totalW: Float): Float = ((totalW - dockPadPx * 2f) / tabs.size.toFloat()).coerceAtLeast(1f)

    fun visualSlotIdx(tabIdx: Int): Int {
        val clamped = tabIdx.coerceIn(0, tabs.lastIndex)
        return if (isRtlState) tabs.lastIndex - clamped else clamped
    }

    fun tabFromRelX(relX: Float, totalW: Float): Int {
        val sw = slotWidthPx(totalW)
        val visualIdx = ((relX - dockPadPx) / sw).toInt().coerceIn(0, tabs.lastIndex)
        return if (isRtlState) tabs.lastIndex - visualIdx else visualIdx
    }

    fun tabCenterX(tabIdx: Int, totalW: Float): Float {
        val sw = slotWidthPx(totalW)
        return dockPadPx + (visualSlotIdx(tabIdx) + 0.5f) * sw
    }

    fun rubberBandX(rawX: Float, totalW: Float): Float {
        val sw = slotWidthPx(totalW)
        val minX = dockPadPx + 0.5f * sw
        val maxX = dockPadPx + (tabs.lastIndex + 0.5f) * sw
        return when {
            rawX < minX -> minX - (minX - rawX) * 0.28f
            rawX > maxX -> maxX + (rawX - maxX) * 0.28f
            else -> rawX
        }
    }

    fun performScrubHaptic() {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(code)
    }

    // 外部切换 Tab 或 RTL 切换时更新水滴落点；减弱动画模式下零过冲直达
    LaunchedEffect(selectedTab, dockSize.width, isRtl) {
        val totalW = dockSize.width.toFloat()
        if (totalW <= 1f) return@LaunchedEffect
        val nextCenter = tabCenterX(selectedTab, totalW)
        if (!initialized || reducedMotion) {
            initialized = true
            lensX = nextCenter
            targetX = nextCenter
            lensW = slotWidthPx(totalW)
            lensH = restHeightPx
            lensMag = 1f
            liquidProgress = 0f
            animRunning = false
        } else if (!pointerDown && abs(nextCenter - targetX) > 1f) {
            targetX = nextCenter
            hopUntilNanos = System.nanoTime() + 145_000_000L
            animRunning = true
        }
    }

    // 120Hz 弹簧与果冻形变物理循环（静止后立即停止，零后台耗电）
    LaunchedEffect(animRunning) {
        if (!animRunning) return@LaunchedEffect
        var lastNanos = 0L
        while (animRunning) {
            withFrameNanos { frameNanos ->
                val dt = if (lastNanos == 0L) 0.016f
                else ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.032f)
                lastNanos = frameNanos

                val totalW = dockSize.width.toFloat().coerceAtLeast(1f)
                val sw = slotWidthPx(totalW)
                val isHopping = System.nanoTime() < hopUntilNanos
                val inflated = pointerDown || isHopping

                // X 轴弹簧：按住时跟手紧致，松手回弹饱满
                val xStiff = if (pointerDown) 520f else 310f
                val xDamp = if (pointerDown) 32f else 22f
                val ax = (targetX - lensX) * xStiff - lensVx * xDamp
                lensVx += ax * dt
                lensX += lensVx * dt

                // 速度驱动果冻拉伸与纵向压缩（按 dp 标定，不同 DPI 手机物理一致）
                val speedDp = abs(lensVx) / densityScale
                val stretchXDp = min(28f, speedDp * 0.034f)
                val squashYDp = min(13f, speedDp * 0.015f)

                val targetW = if (inflated) sw * 1.15f + stretchXDp * densityScale else sw
                val targetH = if (inflated) max(66f, 84f - squashYDp) * densityScale else restHeightPx
                val targetMag = if (inflated) 1.085f else 1f

                val sStiff = 340f
                val sDamp = 21f
                lensVw += ((targetW - lensW) * sStiff - lensVw * sDamp) * dt
                lensW += lensVw * dt
                lensVh += ((targetH - lensH) * sStiff - lensVh * sDamp) * dt
                lensH += lensVh * dt
                lensMag += (targetMag - lensMag) * min(1f, dt * 16f)

                val heightLiquid = ((lensH - restHeightPx) / (10f * densityScale)).coerceIn(0f, 1f)
                val targetLiquid = if (pointerDown) 1f else heightLiquid
                liquidProgress += (targetLiquid - liquidProgress) * min(1f, dt * 22f)

                val settled = !pointerDown &&
                    !isHopping &&
                    abs(targetX - lensX) < 0.35f &&
                    abs(lensVx) < 1.2f &&
                    abs(targetW - lensW) < 0.35f &&
                    abs(targetH - lensH) < 0.35f &&
                    abs(lensVw) < 1.2f &&
                    abs(lensVh) < 1.2f &&
                    liquidProgress < 0.02f

                if (settled) {
                    lensX = targetX
                    lensW = targetW
                    lensH = targetH
                    lensMag = 1f
                    liquidProgress = 0f
                    lensVx = 0f
                    lensVw = 0f
                    lensVh = 0f
                    animRunning = false
                }
            }
        }
    }

    val agslShader = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader(LIQUID_LENS_AGSL) }.getOrNull()
        } else {
            null
        }
    }

    val dockRimBrush = Brush.verticalGradient(listOf(glass.rimTop, glass.rimBottom))
    val dockSheenBrush = Brush.verticalGradient(
        colorStops = arrayOf(
            0.0f to glass.topSheen,
            0.35f to Color.Transparent
        )
    )

    Box(
        modifier = Modifier
            .width(LiquidDockCompactWidth)
            .height(dockHeightDp)
            .systemGestureExclusion()
            .onSizeChanged { newSize ->
                dockSize = newSize
                if (newSize.width > 0 && !pointerDown) {
                    val totalW = newSize.width.toFloat()
                    lensX = tabCenterX(currentTabState, totalW)
                    targetX = lensX
                    lensW = slotWidthPx(totalW)
                    initialized = true
                }
            }
            .onGloballyPositioned { coords ->
                dockRootPos = coords.positionInRoot()
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val totalW = size.width.toFloat().coerceAtLeast(1f)
                    pointerDown = true
                    onScrubChangedState(true)
                    try {
                        val pressRelX = down.position.x
                        targetX = rubberBandX(pressRelX, totalW)
                        val pressedTab = tabFromRelX(pressRelX, totalW)
                        if (pressedTab != currentTabState) {
                            performScrubHaptic()
                            onSelectTabState(pressedTab)
                        } else {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        }
                        if (reducedMotion) {
                            lensX = tabCenterX(pressedTab, totalW)
                        } else {
                            animRunning = true
                        }

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                break
                            }
                            if (abs(change.position.x - down.position.x) > 4f) {
                                change.consume()
                            }
                            val relX = change.position.x
                            targetX = rubberBandX(relX, totalW)
                            val hoveredTab = tabFromRelX(relX, totalW)
                            if (hoveredTab != currentTabState) {
                                performScrubHaptic()
                                onSelectTabState(hoveredTab)
                            }
                            if (reducedMotion) {
                                lensX = tabCenterX(hoveredTab, totalW)
                            } else {
                                animRunning = true
                            }
                        }
                    } finally {
                        pointerDown = false
                        onScrubChangedState(false)
                        targetX = tabCenterX(currentTabState, totalW)
                        hopUntilNanos = 0L
                        if (reducedMotion) {
                            lensX = targetX
                            lensH = restHeightPx
                            lensMag = 1f
                            liquidProgress = 0f
                        } else {
                            animRunning = true
                        }
                    }
                }
            }
    ) {
        // 底层 0：悬浮全宽液态玻璃底栏胶囊（实时模糊背后内容 + 顶边折光高光）
        Box(
            modifier = Modifier
                .matchParentSize()
                .shadow(
                    elevation = 16.dp,
                    shape = CircleShape,
                    ambientColor = glass.shadowAmbient.copy(alpha = if (glass.isDark) 0.55f else 0.16f),
                    spotColor = glass.shadowAmbient.copy(alpha = if (glass.isDark) 0.55f else 0.16f)
                )
                .clip(CircleShape)
        ) {
            GlassBackdropBlurLayer(
                shape = CircleShape,
                blurRadius = 20.dp,
                saturation = 1.85f,
                modifier = Modifier.matchParentSize()
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(glass.glassDock, CircleShape)
                    .background(dockSheenBrush, CircleShape)
                    .border(BorderStroke(1.dp, dockRimBrush), CircleShape)
            )
        }

        // 第 1 层：水滴外未选中线框图标行（使用 ClipOp.Difference 像素级挖空水滴区域，零重影）
        val cutoutPath = remember { Path() }
        val lensPath = remember { Path() }
        Box(
            modifier = Modifier
                .matchParentSize()
                .drawWithContent {
                    val left = lensX - lensW / 2f
                    val top = dockHeightPx / 2f - lensH / 2f
                    val r = min(lensW, lensH) / 2f
                    cutoutPath.reset()
                    cutoutPath.addRoundRect(
                        RoundRect(
                            left = left,
                            top = top,
                            right = left + lensW,
                            bottom = top + lensH,
                            cornerRadius = CornerRadius(r, r)
                        )
                    )
                    clipPath(cutoutPath, clipOp = ClipOp.Difference) {
                        this@drawWithContent.drawContent()
                    }
                }
        ) {
            DockTabsRow(
                tabs = tabs,
                selectedTab = selectedTab,
                unreadCount = unreadCount,
                activeLayer = false,
                horizontalPad = dockPadDp,
                onSelectTab = onSelectTab
            )
        }

        // 第 2 层：上下溢出底栏边界的液态凸透镜水滴 + 裁剪内实心微放大高亮行
        val lensOverlayModifier = Modifier
            .fillMaxSize()
            .layout { measurable, constraints ->
                val w = constraints.maxWidth
                val h = constraints.maxHeight + (overflowPadPx * 2f).roundToInt()
                val placeable = measurable.measure(Constraints.fixed(w, h))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    placeable.place(0, -overflowPadPx.roundToInt())
                }
            }

        val api31DropletBlurEffect = remember(density) {
            if (Build.VERSION.SDK_INT in Build.VERSION_CODES.S until Build.VERSION_CODES.TIRAMISU) {
                createGlassBackdropRenderEffect(with(density) { 10.dp.toPx() }, saturation = 1.6f)
            } else {
                null
            }
        }

        Box(modifier = lensOverlayModifier) {
            // 水滴投影与折射主体（API 33+ 叠加原生 AGSL 凸透镜折射；API 31–32 叠加原生 RenderEffect 模糊采样）
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val lp = liquidProgress
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            agslShader != null &&
                            lp > 0.02f &&
                            size.width > 0f &&
                            size.height > 0f
                        ) {
                            renderEffect = buildLiquidLensRenderEffect(
                                shader = agslShader,
                                centerX = lensX,
                                centerY = overflowPadPx + dockHeightPx / 2f,
                                halfW = lensW / 2f,
                                halfH = lensH / 2f,
                                strength = lp,
                                isDark = glass.isDark
                            )
                        } else if (api31DropletBlurEffect != null && lp > 0.02f) {
                            renderEffect = api31DropletBlurEffect
                        } else {
                            renderEffect = null
                        }
                    }
                    .drawWithContent {
                        val cy = overflowPadPx + dockHeightPx / 2f
                        val left = lensX - lensW / 2f
                        val top = cy - lensH / 2f
                        val r = min(lensW, lensH) / 2f
                        lensPath.reset()
                        lensPath.addRoundRect(
                            RoundRect(
                                left = left,
                                top = top,
                                right = left + lensW,
                                bottom = top + lensH,
                                cornerRadius = CornerRadius(r, r)
                            )
                        )
                        val lp = liquidProgress
                        clipPath(lensPath, clipOp = ClipOp.Intersect) {
                            // 液态膨胀时透出背后底层画面供 AGSL 边缘凸透镜折射
                            if (lp > 0.02f && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                backdrop != null && backdrop.hasRecorded
                            ) {
                                val deltaX = backdrop.sourcePosition.x - dockRootPos.x
                                val deltaY = backdrop.sourcePosition.y - (dockRootPos.y - overflowPadPx)
                                translate(left = deltaX, top = deltaY) {
                                    drawLayer(backdrop.layer)
                                }
                            }
                            // 静止态为柔和明亮激活胶囊；膨胀态切换为清透凸透镜水滴体
                            if (lp < 0.98f) {
                                drawRoundRect(
                                    color = glass.glassPillActive.copy(alpha = glass.glassPillActive.alpha * (1f - lp)),
                                    topLeft = Offset(left, top),
                                    size = Size(lensW, lensH),
                                    cornerRadius = CornerRadius(r, r)
                                )
                            }
                            if (lp > 0.01f) {
                                val bodyBrush = if (glass.isDark) {
                                    Brush.verticalGradient(
                                        colorStops = arrayOf(
                                            0.0f to Color.White.copy(alpha = 0.22f * lp),
                                            0.55f to Color.White.copy(alpha = 0.05f * lp),
                                            1.0f to Color(0xFF5EEAD4).copy(alpha = 0.14f * lp)
                                        ),
                                        startY = top,
                                        endY = top + lensH
                                    )
                                } else {
                                    Brush.verticalGradient(
                                        colorStops = arrayOf(
                                            0.0f to Color.White.copy(alpha = 0.50f * lp),
                                            0.58f to Color.White.copy(alpha = 0.10f * lp),
                                            1.0f to Color.White.copy(alpha = 0.28f * lp)
                                        ),
                                        startY = top,
                                        endY = top + lensH
                                    )
                                }
                                drawRoundRect(
                                    brush = bodyBrush,
                                    topLeft = Offset(left, top),
                                    size = Size(lensW, lensH),
                                    cornerRadius = CornerRadius(r, r)
                                )
                            }
                            this@drawWithContent.drawContent()
                        }
                    }
            ) {
                // 激活态实心彩色 Tab 行：围绕水滴中心点进行 ~1.085× 光学微放大
                Box(
                    modifier = Modifier
                        .padding(top = overflowPadDp)
                        .fillMaxWidth()
                        .height(dockHeightDp)
                        .graphicsLayer {
                            val totalW = size.width.coerceAtLeast(1f)
                            val pivotFracX = (lensX / totalW).coerceIn(0f, 1f)
                            transformOrigin = TransformOrigin(pivotFracX, 0.5f)
                            scaleX = lensMag
                            scaleY = lensMag
                        }
                ) {
                    DockTabsRow(
                        tabs = tabs,
                        selectedTab = selectedTab,
                        unreadCount = unreadCount,
                        activeLayer = true,
                        horizontalPad = dockPadDp,
                        onSelectTab = null
                    )
                }
            }

            // 顶层玻璃弯月面折光描边 + 两侧微色散高光（不受 AGSL 折射扭曲，保持锐利边缘）
            Canvas(modifier = Modifier.fillMaxSize()) {
                val cy = overflowPadPx + dockHeightPx / 2f
                val left = lensX - lensW / 2f
                val top = cy - lensH / 2f
                val r = min(lensW, lensH) / 2f
                val lp = liquidProgress

                // 轻柔投影轮廓
                if (lp > 0.05f) {
                    drawRoundRect(
                        color = glass.shadowAmbient.copy(alpha = (if (glass.isDark) 0.28f else 0.09f) * lp),
                        topLeft = Offset(left, top + 3.dp.toPx()),
                        size = Size(lensW, lensH),
                        cornerRadius = CornerRadius(r, r),
                        style = Stroke(width = 3.dp.toPx())
                    )
                }

                // 液态左右色散微光（左天蓝 / 右紫罗兰）
                if (lp > 0.05f) {
                    val dispBrush = Brush.horizontalGradient(
                        colorStops = arrayOf(
                            0.0f to Color(0xFF38BDF8).copy(alpha = (if (glass.isDark) 0.42f else 0.36f) * lp),
                            0.20f to Color.Transparent,
                            0.80f to Color.Transparent,
                            1.0f to Color(0xFFA78BFA).copy(alpha = (if (glass.isDark) 0.36f else 0.30f) * lp)
                        ),
                        startX = left,
                        endX = left + lensW
                    )
                    drawRoundRect(
                        brush = dispBrush,
                        topLeft = Offset(left + 1.dp.toPx(), top + 1.dp.toPx()),
                        size = Size((lensW - 2.dp.toPx()).coerceAtLeast(1f), (lensH - 2.dp.toPx()).coerceAtLeast(1f)),
                        cornerRadius = CornerRadius((r - 1.dp.toPx()).coerceAtLeast(1f), (r - 1.dp.toPx()).coerceAtLeast(1f)),
                        style = Stroke(width = 2.dp.toPx())
                    )
                }

                // 顶部镜面弧光与底部反光
                if (lp > 0.05f) {
                    val topGlintCenter = Offset(lensX, top + lensH * 0.12f)
                    drawOval(
                        brush = Brush.radialGradient(
                            colorStops = arrayOf(
                                0.0f to Color.White.copy(alpha = (if (glass.isDark) 0.28f else 0.68f) * lp),
                                0.72f to Color.Transparent
                            ),
                            center = topGlintCenter,
                            radius = lensW * 0.38f
                        ),
                        topLeft = Offset(lensX - lensW * 0.34f, top + 2.dp.toPx()),
                        size = Size(lensW * 0.68f, lensH * 0.24f)
                    )
                }

                // 外轮廓折光玻璃边
                val rimAlphaTop = if (glass.isDark) 0.22f + 0.26f * lp else 0.88f + 0.08f * lp
                val rimAlphaBottom = if (glass.isDark) 0.10f + 0.18f * lp else 0.42f + 0.24f * lp
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color.White.copy(alpha = rimAlphaTop.coerceAtMost(1f)),
                            Color.White.copy(alpha = rimAlphaBottom.coerceAtMost(1f))
                        ),
                        startY = top,
                        endY = top + lensH
                    ),
                    topLeft = Offset(left + 0.5.dp.toPx(), top + 0.5.dp.toPx()),
                    size = Size((lensW - 1.dp.toPx()).coerceAtLeast(1f), (lensH - 1.dp.toPx()).coerceAtLeast(1f)),
                    cornerRadius = CornerRadius(r, r),
                    style = Stroke(width = 1.dp.toPx())
                )
            }
        }
    }
}

@Composable
private fun DockTabsRow(
    tabs: List<DockTabSpec>,
    selectedTab: Int,
    unreadCount: Int,
    activeLayer: Boolean,
    horizontalPad: Dp,
    onSelectTab: ((Int) -> Unit)?
) {
    val glass = LiquidGlassTheme.colors
    val tint = if (activeLayer) glass.accent else glass.fg.copy(alpha = 0.72f)
    val fontWeight = if (activeLayer) FontWeight.Bold else FontWeight.Medium

    Row(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = horizontalPad),
        verticalAlignment = Alignment.CenterVertically
    ) {
        tabs.forEachIndexed { idx, tab ->
            val semanticMod = if (!activeLayer && onSelectTab != null) {
                Modifier
                    .focusable()
                    .onPreviewKeyEvent { keyEvent ->
                        if (keyEvent.type == KeyEventType.KeyUp &&
                            (keyEvent.key == Key.Enter || keyEvent.key == Key.Spacebar || keyEvent.key == Key.DirectionCenter)
                        ) {
                            onSelectTab(idx)
                            true
                        } else {
                            false
                        }
                    }
                    .semantics(mergeDescendants = true) {
                        role = Role.Tab
                        selected = idx == selectedTab
                        contentDescription = if (idx == 0 && unreadCount > 0) {
                            "${tab.label}，$unreadCount 条未读"
                        } else {
                            tab.label
                        }
                        onClick(label = tab.label) {
                            onSelectTab(idx)
                            true
                        }
                    }
            } else {
                Modifier
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .then(semanticMod),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = if (activeLayer) tab.filledIcon else tab.outlineIcon,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(20.dp)
                    )
                    if (idx == 0 && unreadCount > 0) {
                        val badgeText = if (unreadCount > 99) "99+" else unreadCount.toString()
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .graphicsLayer {
                                    translationX = 7.dp.toPx()
                                    translationY = (-4).dp.toPx()
                                }
                                .defaultMinSize(minWidth = 14.dp, minHeight = 14.dp)
                                .clip(CircleShape)
                                .background(glass.dangerFill)
                                .padding(horizontal = if (badgeText.length > 1) 4.dp else 2.dp)
                        ) {
                            Text(
                                text = badgeText,
                                color = glass.onDangerFill,
                                fontSize = 9.sp,
                                lineHeight = 9.sp,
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
                Text(
                    text = tab.label,
                    color = tint,
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    fontWeight = fontWeight,
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * 结构 1 上方独立圆形液态玻璃 FAB（短信 `+` / 电话 `拨号盘 ↔ ⌄`）。
 */
@Composable
fun LiquidGlassFab(
    visible: Boolean,
    icon: ImageVector,
    contentDescription: String,
    neutralGlass: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val glass = LiquidGlassTheme.colors
    val containerColor by animateColorAsState(
        targetValue = if (neutralGlass) glass.keyBg else glass.accentFill,
        animationSpec = tween(200),
        label = "fabContainer"
    )
    val contentColor by animateColorAsState(
        targetValue = if (neutralGlass) glass.muted else glass.onAccent,
        animationSpec = tween(200),
        label = "fabContent"
    )
    val shadowDp by animateDpAsState(
        targetValue = if (neutralGlass) 0.dp else 12.dp,
        animationSpec = tween(200),
        label = "fabShadow"
    )
    val borderColor = if (neutralGlass) glass.keyRim else Color.White.copy(alpha = if (glass.isDark) 0.24f else 0.45f)

    AnimatedVisibility(
        visible = visible,
        enter = scaleIn(tween(220), initialScale = 0.6f) + fadeIn(tween(180)),
        exit = scaleOut(tween(180), targetScale = 0.55f) + fadeOut(tween(150)),
        modifier = modifier
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(LiquidDockFabSize)
                .shadow(
                    elevation = shadowDp,
                    shape = CircleShape,
                    ambientColor = if (glass.isDark) glass.accentFill.copy(alpha = 0.45f) else glass.accentFill.copy(alpha = 0.42f),
                    spotColor = if (glass.isDark) glass.accentFill.copy(alpha = 0.45f) else glass.accentFill.copy(alpha = 0.42f)
                )
                .clip(CircleShape)
                .background(containerColor, CircleShape)
                .border(BorderStroke(1.dp, borderColor), CircleShape)
                .clickable(onClick = onClick)
        ) {
            Crossfade(
                targetState = icon to neutralGlass,
                animationSpec = tween(180),
                label = "glassFabIcon",
                modifier = Modifier.fillMaxSize()
            ) { (currentIcon, isNeutral) ->
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.fillMaxSize()
                ) {
                    Icon(
                        imageVector = currentIcon,
                        contentDescription = contentDescription,
                        tint = contentColor,
                        modifier = Modifier.size(if (isNeutral) 28.dp else 24.dp)
                    )
                }
            }
        }
    }
}

/**
 * 定制线框/实心成对底栏矢量图标（对齐评审稿 SVG，保证水滴内外线框→实心分色极度清晰）。
 */
private object DockIcons {
    val SmsOutline: ImageVector by lazy {
        val nodes = PathParser().parsePathString(
            "M21 11.5a8.38 8.38 0 0 1-.9 3.8 8.5 8.5 0 0 1-7.6 4.7 8.38 8.38 0 0 1-3.8-.9L3 21l1.9-5.7a8.38 8.38 0 0 1-.9-3.8 8.5 8.5 0 0 1 4.7-7.6 8.38 8.38 0 0 1 3.8-.9h.5a8.48 8.48 0 0 1 8 8v.5z"
        ).toNodes()
        ImageVector.Builder("SmsOutline", 24.dp, 24.dp, 24f, 24f).apply {
            addPath(
                pathData = nodes,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            )
        }.build()
    }

    val SmsFilled: ImageVector by lazy {
        val nodes = PathParser().parsePathString(
            "M21 11.5a8.38 8.38 0 0 1-.9 3.8 8.5 8.5 0 0 1-7.6 4.7 8.38 8.38 0 0 1-3.8-.9L3 21l1.9-5.7a8.38 8.38 0 0 1-.9-3.8 8.5 8.5 0 0 1 4.7-7.6 8.38 8.38 0 0 1 3.8-.9h.5a8.48 8.48 0 0 1 8 8v.5z"
        ).toNodes()
        ImageVector.Builder("SmsFilled", 24.dp, 24.dp, 24f, 24f).apply {
            addPath(pathData = nodes, fill = SolidColor(Color.Black))
        }.build()
    }

    private fun circlePath(cx: Float, cy: Float, r: Float): String =
        "M${cx - r},${cy}a$r,$r 0 1,0 ${r * 2},0a$r,$r 0 1,0 -${r * 2},0"

    val DialpadOutline: ImageVector by lazy {
        val dots = listOf(
            Triple(6.4f, 5.4f, 1.75f), Triple(12f, 5.4f, 1.75f), Triple(17.6f, 5.4f, 1.75f),
            Triple(6.4f, 11f, 1.75f), Triple(12f, 11f, 1.75f), Triple(17.6f, 11f, 1.75f),
            Triple(6.4f, 16.6f, 1.75f), Triple(12f, 16.6f, 1.75f), Triple(17.6f, 16.6f, 1.75f),
            Triple(12f, 20.6f, 1.55f)
        )
        ImageVector.Builder("DialpadOutline", 24.dp, 24.dp, 24f, 24f).apply {
            for ((cx, cy, r) in dots) {
                addPath(
                    pathData = PathParser().parsePathString(circlePath(cx, cy, r)).toNodes(),
                    stroke = SolidColor(Color.Black),
                    strokeLineWidth = 1.45f
                )
            }
        }.build()
    }

    val DialpadFilled: ImageVector by lazy {
        val dots = listOf(
            Triple(6.5f, 5.5f, 1.9f), Triple(12f, 5.5f, 1.9f), Triple(17.5f, 5.5f, 1.9f),
            Triple(6.5f, 11f, 1.9f), Triple(12f, 11f, 1.9f), Triple(17.5f, 11f, 1.9f),
            Triple(6.5f, 16.5f, 1.9f), Triple(12f, 16.5f, 1.9f), Triple(17.5f, 16.5f, 1.9f),
            Triple(12f, 20.6f, 1.7f)
        )
        ImageVector.Builder("DialpadFilled", 24.dp, 24.dp, 24f, 24f).apply {
            for ((cx, cy, r) in dots) {
                addPath(
                    pathData = PathParser().parsePathString(circlePath(cx, cy, r)).toNodes(),
                    fill = SolidColor(Color.Black)
                )
            }
        }.build()
    }

    val TuneOutline: ImageVector by lazy {
        ImageVector.Builder("TuneOutline", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round
            ) {
                moveTo(4f, 7f); lineTo(6.7f, 7f)
                moveTo(11.3f, 7f); lineTo(20f, 7f)
                moveTo(4f, 17f); lineTo(12.7f, 17f)
                moveTo(17.3f, 17f); lineTo(20f, 17f)
            }
            addPath(
                pathData = PathParser().parsePathString(circlePath(9f, 7f, 2.3f)).toNodes(),
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f
            )
            addPath(
                pathData = PathParser().parsePathString(circlePath(15f, 17f, 2.3f)).toNodes(),
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.9f
            )
        }.build()
    }

    val TuneFilled: ImageVector by lazy {
        ImageVector.Builder("TuneFilled", 24.dp, 24.dp, 24f, 24f).apply {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 2.2f,
                strokeLineCap = StrokeCap.Round
            ) {
                moveTo(4f, 7f); lineTo(20f, 7f)
                moveTo(4f, 17f); lineTo(20f, 17f)
            }
            addPath(
                pathData = PathParser().parsePathString(circlePath(9f, 7f, 2.9f)).toNodes(),
                fill = SolidColor(Color.Black)
            )
            addPath(
                pathData = PathParser().parsePathString(circlePath(15f, 17f, 2.9f)).toNodes(),
                fill = SolidColor(Color.Black)
            )
        }.build()
    }
}
