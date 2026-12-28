package com.watchreader.ui.device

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
import androidx.compose.ui.platform.LocalConfiguration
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
import com.watchreader.engine.device.ScreenShapeOverride
import com.watchreader.engine.device.WatchBrandPreset
import com.watchreader.engine.device.WatchDeviceDetector
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosSectionHeader
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.launch

/**
 * Device detection, screen shape adaptation, and multi-brand watch optimization screen (v2.0.0 #11/#15).
 */
@Composable
fun DeviceAdaptScreen(
    readerPreferences: ReaderPreferences,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val config = LocalConfiguration.current
    val detected = remember(config.isScreenRound, config.screenWidthDp, config.screenHeightDp, config.densityDpi) {
        WatchDeviceDetector.detect(config)
    }
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var statusBanner by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.events.collect { event ->
                val directed = latestSettings.applyCrownDirection(event.deltaPixels)
                listState.dispatchRawDelta(directed * latestSettings.crownScrollSpeed)
            }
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
                bottom = shapeSpec.listVerticalEdgeDp + 18.dp
            ),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "设备与屏幕适配",
                        color = WatchPalette.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }
            }

            item(key = "detected_info") {
                IosTactileCard(accentGlow = WatchPalette.AccentBlue, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "自动识别硬件信息",
                        color = WatchPalette.AccentBlue,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "设备：${detected.displayLabel}\n尺寸：${detected.widthDp}×${detected.heightDp} dp · ${detected.densityDpi} dpi\n识别屏幕：${if (detected.detectedIsRound) "圆屏" else "方屏"} → 推荐：${detected.matchedPreset.displayName}",
                        color = WatchPalette.TextPrimary,
                        fontSize = 10.sp,
                        lineHeight = 14.sp
                    )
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
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        ScreenShapeOverride.entries.forEach { mode ->
                            CompactActionPill(
                                text = mode.label,
                                accent = settings.screenShapeOverride == mode.id,
                                modifier = Modifier.weight(1f),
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
                    Text(
                        text = statusBanner.orEmpty(),
                        color = WatchPalette.AccentGreen,
                        fontSize = 11.sp
                    )
                }
            }

            item(key = "brand_header") {
                IosSectionHeader(title = "品牌手表预设优化（点击即生效）")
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
                            fontWeight = FontWeight.SemiBold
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
