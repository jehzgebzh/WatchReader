package com.watchreader.engine.crown

import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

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

    private val _events = MutableSharedFlow<CrownRawEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<CrownRawEvent> = _events.asSharedFlow()

    private val _hardwareKeys = MutableSharedFlow<HardwareKeyEvent>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val hardwareKeys: SharedFlow<HardwareKeyEvent> = _hardwareKeys.asSharedFlow()

    /**
     * Frame-coalesced crown scroll collector:
     * High-frequency optical crowns (60-120 Hz) can fire multiple events per 16ms vsync frame.
     * Accumulating all deltas within a frame and dispatching ONCE on the next vsync preserves
     * 100% of total rotation distance while eliminating multi-layout-pass frame drops.
     */
    suspend fun collectCoalescedScrollDeltas(
        transform: (CrownRawEvent) -> Float,
        onFrameDelta: (Float) -> Unit
    ): Nothing = coroutineScope {
        val pendingDelta = AtomicReference(0f)
        val flushScheduled = AtomicBoolean(false)
        events.collect { raw ->
            val d = transform(raw)
            if (abs(d) > 0.0001f) {
                while (true) {
                    val prev = pendingDelta.get()
                    if (pendingDelta.compareAndSet(prev, prev + d)) break
                }
                if (flushScheduled.compareAndSet(false, true)) {
                    launch {
                        withFrameNanos { }
                        flushScheduled.set(false)
                        val batch = pendingDelta.getAndSet(0f)
                        if (abs(batch) > 0.0001f) {
                            onFrameDelta(batch)
                        }
                    }
                }
            }
        }
    }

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
