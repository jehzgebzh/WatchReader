package com.watchreader.ui.calibration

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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.wear.compose.material.Text
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.crown.HardwareKeyAction
import com.watchreader.ui.bookshelf.CompactActionPill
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
    val shapeSpec = rememberScreenShapeSpec(settings)
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var lastChannel by remember { mutableStateOf("等待拧动表冠或按侧键...") }
    var lastRawAxis by remember { mutableFloatStateOf(0f) }
    var lastDelta by remember { mutableFloatStateOf(0f) }
    var eventCount by remember { mutableIntStateOf(0) }
    var liveAccumulated by remember { mutableFloatStateOf(0f) }
    var peakMagnitude by remember { mutableFloatStateOf(0f) }
    var testTriggerCount by remember { mutableIntStateOf(0) }
    var savedBanner by remember { mutableStateOf<String?>(null) }

    androidx.compose.runtime.DisposableEffect(Unit) {
        CrownEventBus.hardwareKeyConsumerActive = true
        onDispose { CrownEventBus.hardwareKeyConsumerActive = false }
    }

    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.hardwareKeys.collect { keyEvt ->
                lastChannel = "${keyEvt.keyLabel} (${if (keyEvt.action == HardwareKeyAction.NEXT_PAGE) "下翻" else "上翻"})"
                testTriggerCount++
                if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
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
                        CrownHaptics.tickPageTurn(context)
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
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(WatchPalette.Divider)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(ratio)
                        .height(5.dp)
                        .background(
                            if (ratio >= 0.99f) WatchPalette.AccentGreen else WatchPalette.AccentBlue
                        )
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            CompactActionPill(
                text = if (settings.invertCrownDirection) "方向:反转" else "方向:正向",
                accent = settings.invertCrownDirection,
                modifier = Modifier.weight(1.2f),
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
                text = "测试震动",
                accent = true,
                modifier = Modifier.weight(1f),
                onClick = {
                    CrownHaptics.tickPageTurn(context)
                    savedBanner = "已发送线性马达震动脉冲"
                }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            CompactActionPill(
                text = "-50",
                horizontalPadding = 3.dp,
                modifier = Modifier.weight(1f),
                onClick = {
                    scope.launch {
                        readerPreferences.updateCrownPageThreshold(settings.crownPageThreshold - 50f)
                    }
                }
            )
            CompactActionPill(
                text = "-10",
                horizontalPadding = 3.dp,
                modifier = Modifier.weight(1f),
                onClick = {
                    scope.launch {
                        readerPreferences.updateCrownPageThreshold(settings.crownPageThreshold - 10f)
                    }
                }
            )
            CompactActionPill(
                text = "+10",
                horizontalPadding = 3.dp,
                modifier = Modifier.weight(1f),
                onClick = {
                    scope.launch {
                        readerPreferences.updateCrownPageThreshold(settings.crownPageThreshold + 10f)
                    }
                }
            )
            CompactActionPill(
                text = "+50",
                horizontalPadding = 3.dp,
                modifier = Modifier.weight(1f),
                onClick = {
                    scope.launch {
                        readerPreferences.updateCrownPageThreshold(settings.crownPageThreshold + 50f)
                    }
                }
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            CompactActionPill(
                text = "清零",
                modifier = Modifier.weight(1f),
                onClick = {
                    liveAccumulated = 0f
                    peakMagnitude = 0f
                    eventCount = 0
                    testTriggerCount = 0
                    savedBanner = null
                }
            )
            CompactActionPill(
                text = "设为峰值(${peakMagnitude.toInt().coerceIn(10, 3000)})",
                accent = true,
                horizontalPadding = 4.dp,
                modifier = Modifier.weight(1.7f),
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
        }

        if (savedBanner != null) {
            Text(
                text = savedBanner.orEmpty(),
                color = WatchPalette.AccentGreen,
                fontSize = 11.sp
            )
        }
    }
}
