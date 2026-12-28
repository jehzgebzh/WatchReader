package com.watchreader.engine.crown

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

data class CrownRawEvent(
    /** Normalized, velocity-damped scroll delta in pixels */
    val deltaPixels: Float,
    /** Raw hardware axis value before damping (useful in calibration screen) */
    val rawAxisValue: Float,
    val uptimeMillis: Long,
    val sourceLabel: String
)

enum class HardwareKeyAction {
    NEXT_PAGE,
    PREV_PAGE
}

data class HardwareKeyEvent(
    val action: HardwareKeyAction,
    val keyCode: Int,
    val keyLabel: String,
    val uptimeMillis: Long
)

/**
 * Centralized rotary crown & physical watch side-button event bus populated by MainActivity.
 * Supports:
 *  - Standard Wear OS rotary encoders (SOURCE_ROTARY_ENCODER / AXIS_SCROLL or AXIS_VSCROLL)
 *  - OPPO Watch 4 Pro optical crown pixart_pat9125 (SOURCE_MOUSE / AXIS_VSCROLL)
 *  - Huawei Watch 2 / 3 / 4 rotary bridge & physical side buttons (STEM_1/2, Volume/Page keys)
 */
object CrownEventBus {

    private val _events = MutableSharedFlow<CrownRawEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<CrownRawEvent> = _events.asSharedFlow()

    private val _hardwareKeys = MutableSharedFlow<HardwareKeyEvent>(extraBufferCapacity = 16)
    val hardwareKeys: SharedFlow<HardwareKeyEvent> = _hardwareKeys.asSharedFlow()

    /**
     * Set to true only while ReaderScreen or CrownCalibrationScreen is actively resumed,
     * so physical side/volume keys never hijack system behavior on other screens.
     */
    @Volatile
    var hardwareKeyConsumerActive: Boolean = false

    fun emitFromActivity(
        deltaPixels: Float,
        rawAxisValue: Float,
        uptimeMillis: Long,
        sourceLabel: String
    ) {
        _events.tryEmit(
            CrownRawEvent(
                deltaPixels = deltaPixels,
                rawAxisValue = rawAxisValue,
                uptimeMillis = uptimeMillis,
                sourceLabel = sourceLabel
            )
        )
    }

    fun emitHardwareKey(
        action: HardwareKeyAction,
        keyCode: Int,
        keyLabel: String,
        uptimeMillis: Long
    ) {
        _hardwareKeys.tryEmit(
            HardwareKeyEvent(
                action = action,
                keyCode = keyCode,
                keyLabel = keyLabel,
                uptimeMillis = uptimeMillis
            )
        )
    }
}
