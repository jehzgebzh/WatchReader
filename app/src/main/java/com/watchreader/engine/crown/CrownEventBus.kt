package com.watchreader.engine.crown

import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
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

    private val ZERO_FLOAT_BITS = java.lang.Float.floatToRawIntBits(0f)

    private fun addPendingDelta(bits: AtomicInteger, delta: Float) {
        while (true) {
            val prevBits = bits.get()
            val nextBits = java.lang.Float.floatToRawIntBits(
                java.lang.Float.intBitsToFloat(prevBits) + delta
            )
            if (bits.compareAndSet(prevBits, nextBits)) return
        }
    }

    private fun peekPendingDelta(bits: AtomicInteger): Float =
        java.lang.Float.intBitsToFloat(bits.get())

    private fun takePendingDelta(bits: AtomicInteger): Float =
        java.lang.Float.intBitsToFloat(bits.getAndSet(ZERO_FLOAT_BITS))

    /**
     * Frame-coalesced crown scroll collector:
     * High-frequency optical crowns (60-120 Hz) can fire multiple events per 16ms vsync frame.
     * Accumulating all deltas within a frame and dispatching ONCE on the next vsync preserves
     * 100% of total rotation distance while eliminating multi-layout-pass frame drops and
     * performing zero per-frame coroutine allocations via a single persistent drain loop.
     */
    suspend fun collectCoalescedScrollDeltas(
        transform: (CrownRawEvent) -> Float,
        onFrameDelta: (Float) -> Unit
    ): Nothing = coroutineScope {
        val pendingBits = AtomicInteger(ZERO_FLOAT_BITS)
        val wakeSignal = Channel<Unit>(Channel.CONFLATED)
        launch {
            while (true) {
                if (abs(peekPendingDelta(pendingBits)) <= 0.0001f) {
                    wakeSignal.receive()
                    continue
                }
                withFrameNanos { }
                wakeSignal.tryReceive()
                val batch = takePendingDelta(pendingBits)
                if (abs(batch) > 0.0001f) {
                    onFrameDelta(batch)
                }
            }
        }
        events.collect { raw ->
            val d = transform(raw)
            if (abs(d) > 0.0001f) {
                addPendingDelta(pendingBits, d)
                wakeSignal.trySend(Unit)
            }
        }
    }

    /**
     * Set to true only while ReaderScreen or CrownCalibrationScreen is actively resumed,
     * so physical side/volume keys never hijack system behavior on other screens.
     */
    @Volatile
    var hardwareKeyConsumerActive: Boolean = false

    /**
     * Pure frame-window coalescer for high-frequency optical crowns (unit-testable on JVM):
     * Groups raw deltas arriving within each [frameWindowMs] vsync window (default 16ms) into a
     * single combined delta so LazyColumn/ScrollState performs at most 1 layout pass per frame.
     */
    fun coalesceDeltasByFrameWindow(
        events: List<CrownRawEvent>,
        frameWindowMs: Long = 16L,
        transform: (CrownRawEvent) -> Float = { it.deltaPixels }
    ): List<Float> {
        if (events.isEmpty()) return emptyList()
        val window = frameWindowMs.coerceAtLeast(1L)
        val out = ArrayList<Float>(events.size / 2 + 1)
        var bucketStart = events.first().uptimeMillis
        var acc = 0f
        for (ev in events) {
            if (ev.uptimeMillis - bucketStart >= window) {
                if (abs(acc) > 0.0001f) out.add(acc)
                bucketStart = ev.uptimeMillis
                acc = 0f
            }
            acc += transform(ev)
        }
        if (abs(acc) > 0.0001f) out.add(acc)
        return out
    }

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
