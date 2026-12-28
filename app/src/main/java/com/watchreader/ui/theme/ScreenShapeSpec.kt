package com.watchreader.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.engine.device.DetectedWatchDevice
import com.watchreader.engine.device.ScreenShapeOverride
import com.watchreader.engine.device.WatchBrandPreset
import com.watchreader.engine.device.WatchDeviceDetector

/**
 * Adaptive screen safe-area specification powered by WatchDeviceDetector + brand presets.
 * Supports automatic shape detection, brand-tuned margins, and manual round/square override.
 */
@Immutable
data class ScreenShapeSpec(
    val isRound: Boolean,
    val screenWidthDp: Int,
    val screenHeightDp: Int,
    val readerHorizontalBaseDp: Dp,
    val readerTopDp: Dp,
    val readerBottomDp: Dp,
    val listHorizontalDp: Dp,
    val listVerticalEdgeDp: Dp,
    val activePreset: WatchBrandPreset = WatchBrandPreset.AUTO,
    val detectedDevice: DetectedWatchDevice? = null
)

@Composable
fun rememberScreenShapeSpec(settings: ReaderSettings? = null): ScreenShapeSpec {
    val config = LocalConfiguration.current
    val detected = remember(config.isScreenRound, config.screenWidthDp, config.screenHeightDp, config.densityDpi) {
        WatchDeviceDetector.detect(config)
    }

    val presetId = settings?.devicePresetId ?: WatchBrandPreset.AUTO.id
    val shapeOverrideId = settings?.screenShapeOverride ?: ScreenShapeOverride.AUTO.id

    return remember(detected, presetId, shapeOverrideId) {
        val chosenPreset = WatchBrandPreset.fromId(presetId)
        val effectivePreset = if (chosenPreset == WatchBrandPreset.AUTO) {
            detected.matchedPreset
        } else {
            chosenPreset
        }
        val shapeOverride = ScreenShapeOverride.fromId(shapeOverrideId)
        val isRound = when (shapeOverride) {
            ScreenShapeOverride.ROUND -> true
            ScreenShapeOverride.SQUARE -> false
            ScreenShapeOverride.AUTO -> effectivePreset.defaultIsRound ?: detected.detectedIsRound
        }

        if (isRound) {
            val minDim = minOf(detected.widthDp, detected.heightDp).coerceAtLeast(160)
            val baseH = if (effectivePreset.defaultIsRound == true) {
                minOf(effectivePreset.readerHInsetDp, (minDim * 0.125f).coerceIn(18f, 26f))
            } else {
                (minDim * 0.125f).coerceIn(18f, 26f)
            }
            val baseV = if (effectivePreset.defaultIsRound == true) {
                minOf(effectivePreset.readerVInsetDp, (minDim * 0.095f).coerceIn(14f, 22f))
            } else {
                (minDim * 0.09f).coerceIn(14f, 22f)
            }
            val listH = (minDim * 0.105f).coerceIn(18f, 25f)
            val listV = (minDim * 0.165f).coerceIn(30f, 40f)
            ScreenShapeSpec(
                isRound = true,
                screenWidthDp = detected.widthDp,
                screenHeightDp = detected.heightDp,
                readerHorizontalBaseDp = baseH.dp,
                readerTopDp = baseV.dp,
                readerBottomDp = baseV.dp,
                listHorizontalDp = maxOf(effectivePreset.listHInsetDp.coerceAtMost(24f), listH).dp,
                listVerticalEdgeDp = maxOf(effectivePreset.listVEdgeDp.coerceAtMost(38f), listV).dp,
                activePreset = effectivePreset,
                detectedDevice = detected
            )
        } else {
            ScreenShapeSpec(
                isRound = false,
                screenWidthDp = detected.widthDp,
                screenHeightDp = detected.heightDp,
                readerHorizontalBaseDp = effectivePreset.readerHInsetDp.coerceAtMost(12f).dp,
                readerTopDp = effectivePreset.readerVInsetDp.coerceAtMost(10f).dp,
                readerBottomDp = effectivePreset.readerVInsetDp.coerceAtMost(10f).dp,
                listHorizontalDp = effectivePreset.listHInsetDp.coerceAtMost(12f).dp,
                listVerticalEdgeDp = effectivePreset.listVEdgeDp.coerceAtMost(12f).dp,
                activePreset = effectivePreset,
                detectedDevice = detected
            )
        }
    }
}
