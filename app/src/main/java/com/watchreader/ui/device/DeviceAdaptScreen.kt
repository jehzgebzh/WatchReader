package com.watchreader.ui.device

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.device.RoundMarginMode
import com.watchreader.engine.device.ScreenShapeOverride
import com.watchreader.engine.device.WatchBrandPreset
import com.watchreader.engine.device.WatchDeviceDetector
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosSectionHeader
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.ScreenShapeSpec
import com.watchreader.ui.theme.WatchMotion
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.launch

/**
 * Device detection, 466x466 round-dial safe-area fine tuning, and multi-brand watch optimization screen.
 */
@Composable
fun DeviceAdaptScreen(
    readerPreferences: ReaderPreferences,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val displayMetrics = context.resources.displayMetrics
    val detected = remember(
        config.isScreenRound,
        config.screenWidthDp,
        config.screenHeightDp,
        config.densityDpi,
        displayMetrics.widthPixels,
        displayMetrics.heightPixels
    ) {
        WatchDeviceDetector.detect(config, displayMetrics)
    }
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    var statusBanner by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { event ->
                    latestSettings.applyCrownDirection(event.deltaPixels) * latestSettings.crownScrollSpeed
                },
                onFrameDelta = { delta -> listState.dispatchRawDelta(delta) }
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = shapeSpec.listHorizontalDp,
                end = shapeSpec.listHorizontalDp,
                top = shapeSpec.listVerticalEdgeDp,
                bottom = shapeSpec.listVerticalEdgeDp + 20.dp
            ),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = shapeSpec.listHeaderInsetDp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "设备与圆屏适配",
                        color = WatchPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }
            }

            item(key = "detected_info") {
                IosTactileCard(accentGlow = WatchPalette.AccentBlue, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "硬件与表盘几何识别",
                        color = WatchPalette.AccentBlue,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "设备：${detected.displayLabel}\n" +
                            "像素：${detected.pixelDimensionText}（${detected.widthDp}×${detected.heightDp} dp · ${detected.densityDpi} dpi）\n" +
                            "档位：${shapeSpec.badgeText} → 预设：${shapeSpec.activePreset.displayName}\n" +
                            "性能：${WatchPerfProfile.current.tierLabel}（Android API ${android.os.Build.VERSION.SDK_INT}）",
                        color = WatchPalette.TextPrimary,
                        fontSize = 10.sp,
                        lineHeight = 14.sp
                    )
                }
            }

            // Live 466x466 circular safe-area visual preview & margin tuning
            item(key = "round_safe_preview") {
                IosTactileCard(
                    accentGlow = if (shapeSpec.isRound) WatchPalette.AccentGreen else null,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (shapeSpec.isRound) {
                            "圆形表盘安全区实时预览（${shapeSpec.roundMarginMode.label}）"
                        } else {
                            "当前方屏全幅布局参数"
                        },
                        color = if (shapeSpec.isRound) WatchPalette.AccentGreen else WatchPalette.TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    if (shapeSpec.isRound) {
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            RoundSafeAreaPreviewCanvas(shapeSpec = shapeSpec, lowSpec = lowSpec)
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                    Text(
                        text = "正文左右边距：${shapeSpec.readerHorizontalBaseDp.value.toInt()}dp · 顶底栏内缩：+${shapeSpec.readerHeaderInsetDp.value.toInt()}dp\n" +
                            "列表安全边距：左右 ${shapeSpec.listHorizontalDp.value.toInt()}dp · 上下 ${shapeSpec.listVerticalEdgeDp.value.toInt()}dp",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        lineHeight = 13.5.sp
                    )
                    if (shapeSpec.isRound) {
                        Spacer(modifier = Modifier.height(7.dp))
                        Text(
                            text = "466×466 圆屏边距松紧度",
                            color = WatchPalette.TextPrimary,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Medium
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            RoundMarginMode.entries.forEach { mode ->
                                val active = shapeSpec.roundMarginMode == mode
                                CompactActionPill(
                                    text = if (active) "${mode.label} ✓" else mode.label,
                                    accent = active,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        scope.launch {
                                            readerPreferences.updateRoundMarginMode(mode)
                                            statusBanner = "已切换圆屏边距：${mode.label}（${mode.desc}）"
                                            if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }

            item(key = "shape_override") {
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "屏幕形状布局（当前：${if (shapeSpec.isRound) "圆屏安全区" else "方屏全幅"}）",
                        color = WatchPalette.TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        ScreenShapeOverride.entries.forEach { mode ->
                            CompactActionPill(
                                text = if (settings.screenShapeOverride == mode.id) "${mode.label}（当前）" else mode.label,
                                accent = settings.screenShapeOverride == mode.id,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    scope.launch {
                                        readerPreferences.updateScreenShapeOverride(mode)
                                        statusBanner = "已切换屏幕模式：${mode.label}"
                                        if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                                    }
                                }
                            )
                        }
                    }
                }
            }

            if (!statusBanner.isNullOrBlank()) {
                item(key = "banner") {
                    WatchOverlayEntrance(
                        entranceKey = statusBanner,
                        applyScale = false,
                        slideFromTop = false,
                        lowSpec = lowSpec
                    ) {
                        Text(
                            text = statusBanner.orEmpty(),
                            color = WatchPalette.AccentGreen,
                            fontSize = 11.sp,
                            lineHeight = 15.sp
                        )
                    }
                }
            }

            item(key = "brand_header") {
                IosSectionHeader(title = "品牌与 466 圆屏预设（点击即生效）")
            }

            items(items = WatchBrandPreset.entries, key = { it.id }) { preset ->
                val selected = settings.devicePresetId == preset.id
                IosTactileCard(
                    accentGlow = if (selected) WatchPalette.AccentGreen else null,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        scope.launch {
                            readerPreferences.updateDevicePreset(preset, applyRecommendedCrown = false)
                            statusBanner = "已应用预设：${preset.displayName}"
                            if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                        }
                    }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = preset.displayName,
                            color = if (selected) WatchPalette.AccentGreen else WatchPalette.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f)
                        )
                        if (selected) {
                            Text(
                                text = "当前 ✓",
                                color = WatchPalette.AccentGreen,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = preset.notes,
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.sp,
                        lineHeight = 13.sp
                    )
                    if (preset != WatchBrandPreset.AUTO) {
                        Spacer(modifier = Modifier.height(5.dp))
                        CompactActionPill(
                            text = "同步套用推荐表冠参数 (阈值${preset.recommendedCrownThreshold.toInt()} / 滚速${preset.recommendedCrownScrollSpeed.toInt()})",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    readerPreferences.updateDevicePreset(preset, applyRecommendedCrown = true)
                                    statusBanner = "已套用 ${preset.displayName} 布局及表冠推荐参数"
                                    if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                                }
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RoundSafeAreaPreviewCanvas(
    shapeSpec: ScreenShapeSpec,
    lowSpec: Boolean
) {
    val diameterDp = minOf(shapeSpec.screenWidthDp, shapeSpec.screenHeightDp).coerceAtLeast(180).toFloat()
    val targetBodyHFrac = (shapeSpec.readerHorizontalBaseDp.value / diameterDp).coerceIn(0.05f, 0.30f)
    val targetBarVFrac = (shapeSpec.readerTopDp.value / diameterDp).coerceIn(0.03f, 0.20f)
    val targetBarHFrac = ((shapeSpec.readerHorizontalBaseDp.value + shapeSpec.readerHeaderInsetDp.value) / diameterDp)
        .coerceIn(targetBodyHFrac, 0.36f)
    val targetBodyTopFrac = (targetBarVFrac + 18f / diameterDp).coerceIn(0.10f, 0.26f)

    val spec = remember(lowSpec) { WatchMotion.progressSpec(lowSpec) }
    val bodyHFracState = animateFloatAsState(targetValue = targetBodyHFrac, animationSpec = spec, label = "preview_body_h")
    val barVFracState = animateFloatAsState(targetValue = targetBarVFrac, animationSpec = spec, label = "preview_bar_v")
    val barHFracState = animateFloatAsState(targetValue = targetBarHFrac, animationSpec = spec, label = "preview_bar_h")
    val bodyTopFracState = animateFloatAsState(targetValue = targetBodyTopFrac, animationSpec = spec, label = "preview_body_top")

    Canvas(modifier = Modifier.size(88.dp)) {
        val d = size.minDimension
        val r = d / 2f
        val center = Offset(size.width / 2f, size.height / 2f)

        val bodyHFrac = bodyHFracState.value
        val barVFrac = barVFracState.value
        val barHFrac = barHFracState.value
        val bodyTopFrac = bodyTopFracState.value

        // Outer circular watch bezel
        drawCircle(
            color = Color(0xFF1E293B),
            radius = r,
            center = center
        )
        drawCircle(
            color = WatchPalette.AccentBlue.copy(alpha = 0.7f),
            radius = r - 1.dp.toPx(),
            center = center,
            style = Stroke(width = 1.5.dp.toPx())
        )

        // Top & bottom contracted status bars (green)
        val barH = (d * 0.065f).coerceAtLeast(4f)
        val barX = d * barHFrac
        val barW = (d - 2f * barX).coerceAtLeast(8f)
        drawRect(
            color = WatchPalette.AccentGreen.copy(alpha = 0.45f),
            topLeft = Offset(barX, d * barVFrac),
            size = Size(barW, barH)
        )
        drawRect(
            color = WatchPalette.AccentGreen.copy(alpha = 0.45f),
            topLeft = Offset(barX, d * (1f - barVFrac) - barH),
            size = Size(barW, barH)
        )

        // Center reading body safe rectangle (blue)
        val bodyX = d * bodyHFrac
        val bodyY = d * bodyTopFrac
        val bodyW = (d - 2f * bodyX).coerceAtLeast(12f)
        val bodyH = (d - 2f * bodyY).coerceAtLeast(12f)
        drawRect(
            color = WatchPalette.AccentBlue.copy(alpha = 0.22f),
            topLeft = Offset(bodyX, bodyY),
            size = Size(bodyW, bodyH)
        )
        drawRect(
            color = WatchPalette.AccentBlue,
            topLeft = Offset(bodyX, bodyY),
            size = Size(bodyW, bodyH),
            style = Stroke(width = 1.2.dp.toPx())
        )
    }
}
