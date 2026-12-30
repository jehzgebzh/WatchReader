package com.watchreader

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.HardwareKeyAction
import com.watchreader.engine.update.ApkInstallStatusReceiver
import com.watchreader.engine.update.ApkInstallerHelper
import com.watchreader.ui.navigation.WatchReaderNavHost
import com.watchreader.ui.theme.WatchReaderTheme
import kotlin.math.abs

class MainActivity : ComponentActivity() {

    companion object {
        /**
         * Optical crown sensors exposed as MouseVWheel (e.g., OPPO Watch 4 Pro pixart_pat9125)
         * fire dozens of high-frequency events per tiny rotation. Keep 1:1 unamplified units with
         * tight spike clamping so 1 degree of turn never explodes into a full screen jump.
         */
        private const val MOUSE_VWHEEL_SCALE = 1.0f
        private const val MOUSE_VWHEEL_MAX_AXIS = 1.5f

        /** Standard Wear OS & Huawei Watch 3/4 mechanical/3D rotary encoders emit discrete ticks */
        private const val ROTARY_ENCODER_SCALE = 12.0f
        private const val ROTARY_ENCODER_MAX_AXIS = 2.0f

        /** Generic/trackball scroll bridge fallback used on some Huawei AOSP watch ROMs */
        private const val GENERIC_SCROLL_SCALE = 8.0f
        private const val GENERIC_SCROLL_MAX_AXIS = 2.0f
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as WatchReaderApp

        setContent {
            WatchReaderTheme {
                WatchReaderNavHost(
                    bookRepository = app.bookRepository,
                    sourceRepository = app.sourceRepository,
                    onlineSearchEngine = app.onlineSearchEngine,
                    readerPreferences = app.readerPreferences
                )
            }
        }
        handleInstallStatusIntentIfPresent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInstallStatusIntentIfPresent(intent)
    }

    private fun handleInstallStatusIntentIfPresent(intent: Intent?) {
        if (intent?.action == ApkInstallStatusReceiver.ACTION_INSTALL_STATUS) {
            ApkInstallerHelper.handleSessionCallbackIntent(this, intent)
        }
    }

    @SuppressLint("InlinedApi")
    override fun dispatchGenericMotionEvent(ev: MotionEvent?): Boolean {
        if (ev != null && ev.action == MotionEvent.ACTION_SCROLL) {
            // SOURCE_ROTARY_ENCODER (0x00400000) and AXIS_SCROLL (26) are inlined primitive constants
            // safe on API 24-25 too, restoring Wear 2.0 (Android 7.1) rotary crown support.
            val isRotaryEncoder =
                (ev.source and InputDevice.SOURCE_ROTARY_ENCODER) == InputDevice.SOURCE_ROTARY_ENCODER
            val isPointerWheel =
                (ev.source and InputDevice.SOURCE_CLASS_POINTER) != 0

            val axisScroll = ev.getAxisValue(MotionEvent.AXIS_SCROLL)
            val axisVScroll = ev.getAxisValue(MotionEvent.AXIS_VSCROLL)

            // Huawei AOSP watch ROMs may emit rotary deltas on AXIS_VSCROLL even with SOURCE_ROTARY_ENCODER,
            // or via generic/trackball ACTION_SCROLL sources. Cross-check both axes cleanly.
            val rawAxis = when {
                isRotaryEncoder -> if (abs(axisScroll) > 0.0001f) axisScroll else axisVScroll
                isPointerWheel -> if (abs(axisVScroll) > 0.0001f) axisVScroll else axisScroll
                else -> if (abs(axisScroll) > 0.0001f) axisScroll else axisVScroll
            }

            if (abs(rawAxis) > 0.0001f) {
                val (deltaPixels, label) = when {
                    isRotaryEncoder -> {
                        val d = -rawAxis.coerceIn(-ROTARY_ENCODER_MAX_AXIS, ROTARY_ENCODER_MAX_AXIS) * ROTARY_ENCODER_SCALE
                        d to if (abs(axisScroll) > 0.0001f) "RotaryAxis" else "RotaryVScroll"
                    }
                    isPointerWheel -> {
                        val d = -rawAxis.coerceIn(-MOUSE_VWHEEL_MAX_AXIS, MOUSE_VWHEEL_MAX_AXIS) * MOUSE_VWHEEL_SCALE
                        d to "MouseVWheel"
                    }
                    else -> {
                        val d = -rawAxis.coerceIn(-GENERIC_SCROLL_MAX_AXIS, GENERIC_SCROLL_MAX_AXIS) * GENERIC_SCROLL_SCALE
                        d to "GenericScroll"
                    }
                }
                CrownEventBus.emitFromActivity(
                    deltaPixels = deltaPixels,
                    rawAxisValue = rawAxis,
                    uptimeMillis = ev.eventTime,
                    sourceLabel = label
                )
                return true
            }
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    /**
     * Supports physical side buttons on watches without a rotary crown (e.g., Huawei Watch 2 STEM_1)
     * or watches with auxiliary lower buttons (Huawei Watch 3/4, Kids watches volume/page keys).
     * Never intercepts BACK, HOME, POWER, or STEM_PRIMARY (system home/launcher button).
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (CrownEventBus.hardwareKeyConsumerActive && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val mapped: Pair<HardwareKeyAction, String>? = when (event.keyCode) {
                KeyEvent.KEYCODE_STEM_1 -> HardwareKeyAction.NEXT_PAGE to "侧键(STEM_1)"
                KeyEvent.KEYCODE_STEM_2 -> HardwareKeyAction.PREV_PAGE to "侧键(STEM_2)"
                KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_PAGE_DOWN ->
                    HardwareKeyAction.NEXT_PAGE to "下翻键"
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_PAGE_UP ->
                    HardwareKeyAction.PREV_PAGE to "上翻键"
                else -> null
            }
            if (mapped != null) {
                CrownEventBus.emitHardwareKey(
                    action = mapped.first,
                    keyCode = event.keyCode,
                    keyLabel = mapped.second,
                    uptimeMillis = event.eventTime
                )
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
