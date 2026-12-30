package com.watchreader.ui.calibration

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchToastBanner
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.crown.HardwareKeyAction
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.theme.WatchMotion
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

/**
 * Interactive real-device crown calibration & linear-motor haptic test screen.
 * Captures both standard Wear OS RotaryAxis and OPPO Watch 4 Pro MouseVWheel (pixart_pat9125).
 */
@Composable
fun CrownCalibrationScreen(
    readerPreferences: ReaderPreferences,
    onBack: () -> Unit
) {
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val context = LocalContext.current
    val view = LocalView.current
    val hapticDiagnosis = remember(context) { CrownHaptics.diagnose(context) }
    val shapeSpec = rememberScreenShapeSpec(settings)
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    var lastChannel by remember { mutableStateOf("等待拧动表冠或按侧键...") }
    var lastRawAxis by remember { mutableFloatStateOf(0f) }
    var lastDelta by remember { mutableFloatStateOf(0f) }
    var eventCount by remember { mutableIntStateOf(0) }
    var liveAccumulated by remember { mutableFloatStateOf(0f) }
    var peakMagnitude by remember { mutableFloatStateOf(0f) }
    var testTriggerCount by remember { mutableIntStateOf(0) }
    var savedBanner by remember { mutableStateOf<String?>(null) }

    val triggerPulse = remember { Animatable(0f) }
    LaunchedEffect(testTriggerCount, lowSpec) {
        if (testTriggerCount > 0) {
            if (lowSpec) {
                triggerPulse.snapTo(0.85f)
                triggerPulse.animateTo(0f, tween(durationMillis = 120, easing = FastOutSlowInEasing))
            } else {
                triggerPulse.snapTo(1f)
                triggerPulse.animateTo(0f, tween(durationMillis = 280, easing = FastOutSlowInEasing))
            }
        }
    }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.hardwareKeys.collect { keyEvt ->
                lastChannel = "${keyEvt.keyLabel} (${if (keyEvt.action == HardwareKeyAction.NEXT_PAGE) "下翻" else "上翻"})"
                testTriggerCount++
                if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context, view)
            }
        }
    }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.events.collect { raw ->
                val s = latestSettings
                val directed = s.applyCrownDirection(raw.deltaPixels)
                lastChannel = raw.sourceLabel
                lastRawAxis = raw.rawAxisValue
                lastDelta = directed
                eventCount++
                liveAccumulated += directed
                val magnitude = abs(liveAccumulated)
                if (magnitude > peakMagnitude) {
                    peakMagnitude = magnitude
                }
                val threshold = s.crownPageThreshold.coerceAtLeast(10f)
                val prevCrossings = (abs(liveAccumulated - directed) / threshold).toInt()
                val nowCrossings = (magnitude / threshold).toInt()
                if (nowCrossings > prevCrossings) {
                    testTriggerCount++
                    if (s.crownHapticsEnabled) {
                        CrownHaptics.tickPageTurn(context, view)
                    }
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
            .verticalScroll(rememberScrollState())
            .padding(
                start = shapeSpec.listHorizontalDp,
                end = shapeSpec.listHorizontalDp,
                top = shapeSpec.listVerticalEdgeDp,
                bottom = shapeSpec.listVerticalEdgeDp + 16.dp
            ),
        verticalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "表冠校准与震动测试",
                color = WatchPalette.TextPrimary,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
            CompactActionPill(text = "返回", onClick = onBack)
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(WatchPalette.SurfaceDark)
                .padding(9.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = "翻页阈值：${settings.crownPageThreshold.toInt()}（越大需拧动角度越大）",
                color = WatchPalette.AccentBlue,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "通道:$lastChannel | 原始:${String.format(Locale.US, "%.2f", lastRawAxis)} | 事件:$eventCount",
                color = WatchPalette.TextSecondary,
                fontSize = 10.sp
            )
            Text(
                text = "累计:${String.format(Locale.US, "%.1f", liveAccumulated)} | 峰值:${peakMagnitude.toInt()} | 触发:$testTriggerCount 次",
                color = WatchPalette.TextPrimary,
                fontSize = 11.sp
            )
            Spacer(modifier = Modifier.height(3.dp))
            val ratio = (abs(liveAccumulated) / settings.crownPageThreshold.coerceAtLeast(10f))
                .coerceIn(0f, 1f)
            val animatedRatio = animateFloatAsState(
                targetValue = ratio,
                animationSpec = WatchMotion.progressSpec(lowSpec),
                label = "crown_cal_ratio"
            )
            val barColor = animateColorAsState(
                targetValue = if (ratio >= 0.99f) WatchPalette.AccentGreen else WatchPalette.AccentBlue,
                animationSpec = WatchMotion.switchTrackColorSpec(lowSpec),
                label = "crown_cal_color"
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .graphicsLayer {
                        if (!lowSpec) {
                            val s = 1f + 0.025f * triggerPulse.value
                            scaleX = s
                            scaleY = 1f + 0.18f * triggerPulse.value
                        }
                    }
                    .drawBehind {
                        val radius = CornerRadius(size.height / 2f, size.height / 2f)
                        drawRoundRect(
                            color = WatchPalette.Divider,
                            cornerRadius = radius
                        )
                        val p = animatedRatio.value.coerceIn(0f, 1f)
                        val fillWidth = size.width * p
                        if (fillWidth > 0.5f) {
                            drawRoundRect(
                                color = barColor.value,
                                size = Size(fillWidth, size.height),
                                cornerRadius = radius
                            )
                        }
                        val pulse = triggerPulse.value
                        if (pulse > 0.01f) {
                            drawRoundRect(
                                color = WatchPalette.AccentGreen.copy(alpha = 0.45f * pulse),
                                cornerRadius = radius
                            )
                        }
                    }
            )
        }

        CompactActionPill(
            text = if (settings.invertCrownDirection) "表冠方向：已反转（点此切正向）" else "表冠方向：正向（点此反转）",
            accent = settings.invertCrownDirection,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                liveAccumulated = 0f
                peakMagnitude = 0f
                scope.launch {
                    readerPreferences.updateInvertCrownDirection(!settings.invertCrownDirection)
                    savedBanner = "已切换表冠方向"
                }
            }
        )
        CompactActionPill(
            text = if (settings.crownHapticsEnabled) "全局震动反馈：已开启（点此关闭）" else "全局震动反馈：已关闭（点此开启）",
            accent = settings.crownHapticsEnabled,
            hapticFeedback = false,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val next = !settings.crownHapticsEnabled
                CrownHaptics.setGlobalEnabled(next)
                if (next) CrownHaptics.tickPageTurn(context, view, force = true)
                scope.launch {
                    readerPreferences.updateCrownHaptics(next)
                    savedBanner = if (next) "已开启全局震动反馈" else "已关闭全局震动反馈（全应用静音）"
                }
            }
        )
        CompactActionPill(
            text = "测试标准翻页震动",
            accent = true,
            hapticFeedback = false,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                CrownHaptics.tickPageTurn(context, view, force = true)
                savedBanner = if (settings.crownHapticsEnabled) {
                    "已发送标准翻页震动脉冲"
                } else {
                    "已发送硬件测试脉冲（全局开关当前为关闭）"
                }
            }
        )
        CompactActionPill(
            text = "测试强力穿透震动（MEDIA）",
            hapticFeedback = false,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                CrownHaptics.tickStrongTest(context, view)
                savedBanner = if (settings.crownHapticsEnabled) {
                    "已发送强力穿透震动脉冲"
                } else {
                    "已发送强力硬件测试（全局开关当前为关闭）"
                }
            }
        )
        CompactActionPill(
            text = "测试窗口触感（View 通道）",
            hapticFeedback = false,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val ok = CrownHaptics.triggerViewHaptic(context, view)
                savedBanner = if (ok) {
                    "已触发 View 触感通道"
                } else {
                    "当前系统未响应 View 触感通道（已走 Vibrator 通道）"
                }
            }
        )
        Text(
            text = hapticDiagnosis,
            color = WatchPalette.TextSecondary,
            fontSize = 9.5.sp,
            lineHeight = 13.sp,
            modifier = Modifier.padding(horizontal = 4.dp)
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            CompactActionPill(
                text = "-50",
                modifier = Modifier.weight(1f),
                onClick = {
                    scope.launch {
                        readerPreferences.updateCrownPageThreshold(settings.crownPageThreshold - 50f)
                    }
                }
            )
            CompactActionPill(
                text = "-10",
                modifier = Modifier.weight(1f),
                onClick = {
                    scope.launch {
                        readerPreferences.updateCrownPageThreshold(settings.crownPageThreshold - 10f)
                    }
                }
            )
            CompactActionPill(
                text = "+10",
                modifier = Modifier.weight(1f),
                onClick = {
                    scope.launch {
                        readerPreferences.updateCrownPageThreshold(settings.crownPageThreshold + 10f)
                    }
                }
            )
            CompactActionPill(
                text = "+50",
                modifier = Modifier.weight(1f),
                onClick = {
                    scope.launch {
                        readerPreferences.updateCrownPageThreshold(settings.crownPageThreshold + 50f)
                    }
                }
            )
        }

        CompactActionPill(
            text = "设为当前峰值 (${peakMagnitude.toInt().coerceIn(10, 3000)})",
            accent = true,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                if (peakMagnitude >= 10f) {
                    val target = peakMagnitude.coerceIn(
                        ReaderPreferences.MIN_CROWN_THRESHOLD,
                        ReaderPreferences.MAX_CROWN_THRESHOLD
                    )
                    scope.launch {
                        readerPreferences.updateCrownPageThreshold(target)
                        savedBanner = "已保存翻页阈值：${target.toInt()}"
                        liveAccumulated = 0f
                        peakMagnitude = 0f
                        eventCount = 0
                        testTriggerCount = 0
                    }
                } else {
                    savedBanner = "请先拧动表冠一段角度再保存"
                }
            }
        )
        CompactActionPill(
            text = "清零当前测试计数",
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                liveAccumulated = 0f
                peakMagnitude = 0f
                eventCount = 0
                testTriggerCount = 0
                savedBanner = null
            }
        )

        if (savedBanner != null) {
            WatchToastBanner(
                text = savedBanner.orEmpty(),
                isAccent = true,
                slideFromTop = false,
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
