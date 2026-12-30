package com.watchreader.engine.crown

import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class HapticKind(
    val durationMs: Long,
    val legacyDurationMs: Long,
    val amplitude: Int,
    val minIntervalMs: Long,
    val viewConstant: Int
) {
    /** Light tactile click for buttons, tiles, and switches */
    TAP(
        durationMs = 20L,
        legacyDurationMs = 34L,
        amplitude = 165,
        minIntervalMs = 40L,
        viewConstant = HapticFeedbackConstants.VIRTUAL_KEY
    ),
    /** Distinct page-turn or crown detent feedback */
    PAGE_TURN(
        durationMs = 30L,
        legacyDurationMs = 44L,
        amplitude = 215,
        minIntervalMs = 40L,
        viewConstant = HapticFeedbackConstants.CLOCK_TICK
    ),
    /** Subtle mechanical dial tick during continuous crown scrolling */
    SCROLL_DETENT(
        durationMs = 14L,
        legacyDurationMs = 26L,
        amplitude = 120,
        minIntervalMs = 70L,
        viewConstant = HapticFeedbackConstants.CLOCK_TICK
    ),
    /** Strong unmistakable diagnostic pulse for calibration & hardware testing */
    STRONG_TEST(
        durationMs = 55L,
        legacyDurationMs = 60L,
        amplitude = 255,
        minIntervalMs = 0L,
        viewConstant = HapticFeedbackConstants.LONG_PRESS
    )
}

enum class HapticDispatchChannel {
    /** Android 13+ (API 33+) VibrationAttributes.USAGE_TOUCH (system touch haptics active) */
    API33_VIBRATION_ATTRS_TOUCH,
    /** Android 13+ (API 33+) VibrationAttributes.USAGE_MEDIA (bypasses system HAPTIC_FEEDBACK_ENABLED=0 / Silent) */
    API33_VIBRATION_ATTRS_MEDIA,
    /** Android 8-12 (API 26-32) AudioAttributes.USAGE_ASSISTANCE_SONIFICATION (ColorOS/standard touch channel) */
    API26_AUDIO_ATTRS_TOUCH,
    /** Android 8-12 (API 26-32) AudioAttributes.USAGE_MEDIA (HarmonyOS 4 / Huawei Watch / Silent / Haptics-off safe) */
    API26_AUDIO_ATTRS_MEDIA,
    /** Android 7.0/7.1 (API 24-25) direct legacy Vibrator.vibrate(long) with ERM spin-up duration */
    API24_LEGACY_DIRECT
}

data class HapticDispatchPlan(
    val channel: HapticDispatchChannel,
    val durationMs: Long,
    val amplitude: Int
)

/**
 * Reliable smartwatch haptic engine across Android 7.0+ (API 24) through Android 14 (API 34),
 * including Huawei Watch 2/3/4 (HarmonyOS 4), OPPO Watch (ColorOS Watch), Wear OS, and AOSP watches.
 *
 * Key reliability fixes:
 * 1. Never relies solely on `AudioAttributes.USAGE_ASSISTANCE_SONIFICATION`, which Android 7-14 and
 *    HarmonyOS 4 silently drop (without throwing) when system `HAPTIC_FEEDBACK_ENABLED == 0`,
 *    Silent/DND mode is active, or Huawei's `HwVibrator` throttles touch-usage one-shots.
 * 2. Uses modern `VibrationAttributes` on API 33+ and switches to `USAGE_MEDIA` whenever system
 *    touch haptics are off, silent/DND is active, or on Huawei/Honor watch ROMs, while preserving
 *    `USAGE_ASSISTANCE_SONIFICATION` on ColorOS/standard watches when system touch haptics are on.
 * 3. Uses ERM-friendly 34-44ms direct `vibrate(long)` on Android 7 (API 24-25) so legacy watch
 *    motors physically spin up instead of being silently filtered or too brief to feel.
 * 4. Falls back to `VibratorManager -> VIBRATOR_SERVICE -> View.performHapticFeedback` so hardware
 *    motor feedback still fires even on restricted OEM ROMs.
 * 5. Includes a 40ms dedup cooldown so overlapping press/action callbacks never double-buzz.
 */
object CrownHaptics {

    private const val DEFAULT_AMPLITUDE_COMPAT = -1 // VibrationEffect.DEFAULT_AMPLITUDE

    private val touchAudioAttrs: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    private val mediaAudioAttrs: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    private val lastTickElapsedMs = AtomicLong(0L)

    /**
     * Authoritative global master gate synced from ReaderPreferences.crownHapticsEnabled.
     * Prevents any stale Compose closure, rapid async DataStore write, or UI component from
     * accidentally triggering vibration when the user has turned haptics OFF.
     */
    @Volatile
    var globalEnabled: Boolean = true
        private set

    fun setGlobalEnabled(enabled: Boolean) {
        globalEnabled = enabled
    }

    internal fun shouldDispatch(force: Boolean): Boolean = force || globalEnabled

    internal fun tryAcquireCooldownAt(nowMs: Long, minIntervalMs: Long): Boolean {
        if (minIntervalMs <= 0L) return true
        while (true) {
            val prev = lastTickElapsedMs.get()
            if (prev > 0L && (nowMs - prev) in 0L until minIntervalMs) {
                return false
            }
            if (lastTickElapsedMs.compareAndSet(prev, nowMs)) {
                return true
            }
        }
    }

    internal fun resetForTest() {
        globalEnabled = true
        lastTickElapsedMs.set(0L)
    }

    /**
     * Pure deterministic strategy resolver (unit-testable on JVM without Android runtime).
     */
    fun resolveDispatchPlan(
        sdkInt: Int,
        kind: HapticKind,
        hasAmplitudeControl: Boolean,
        systemTouchHapticsEnabled: Boolean,
        isSilentOrDnd: Boolean,
        manufacturer: String
    ): HapticDispatchPlan {
        val mfrUpper = manufacturer.trim().uppercase(Locale.ROOT)
        val isHuaweiFamily = mfrUpper.contains("HUAWEI") || mfrUpper.contains("HONOR")
        val bypassSystemTouchSuppression =
            !systemTouchHapticsEnabled || isSilentOrDnd || isHuaweiFamily || kind == HapticKind.STRONG_TEST

        if (sdkInt < Build.VERSION_CODES.O) {
            return HapticDispatchPlan(
                channel = HapticDispatchChannel.API24_LEGACY_DIRECT,
                durationMs = kind.legacyDurationMs,
                amplitude = DEFAULT_AMPLITUDE_COMPAT
            )
        }

        val resolvedAmplitude = when {
            !hasAmplitudeControl -> DEFAULT_AMPLITUDE_COMPAT
            // Huawei HwVibrator HAL calibrates DEFAULT_AMPLITUDE reliably for crisp clicks while
            // custom intermediate amplitudes on short one-shots can be heavily attenuated.
            isHuaweiFamily && kind != HapticKind.SCROLL_DETENT -> DEFAULT_AMPLITUDE_COMPAT
            else -> kind.amplitude.coerceIn(1, 255)
        }

        val channel = if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            if (bypassSystemTouchSuppression) {
                HapticDispatchChannel.API33_VIBRATION_ATTRS_MEDIA
            } else {
                HapticDispatchChannel.API33_VIBRATION_ATTRS_TOUCH
            }
        } else {
            if (bypassSystemTouchSuppression) {
                HapticDispatchChannel.API26_AUDIO_ATTRS_MEDIA
            } else {
                HapticDispatchChannel.API26_AUDIO_ATTRS_TOUCH
            }
        }

        return HapticDispatchPlan(
            channel = channel,
            durationMs = kind.durationMs,
            amplitude = resolvedAmplitude
        )
    }

    fun tickTap(context: Context, view: View? = null, force: Boolean = false) {
        trigger(context = context, kind = HapticKind.TAP, view = view, force = force)
    }

    fun tickPageTurn(context: Context, view: View? = null, force: Boolean = false) {
        trigger(context = context, kind = HapticKind.PAGE_TURN, view = view, force = force)
    }

    fun tickScrollDetent(context: Context, view: View? = null) {
        trigger(context = context, kind = HapticKind.SCROLL_DETENT, view = view, force = false)
    }

    fun tickStrongTest(context: Context, view: View? = null) {
        trigger(context = context, kind = HapticKind.STRONG_TEST, view = view, force = true)
    }

    /**
     * Triggers WindowManager/View haptic channel directly (useful for on-watch diagnostics).
     */
    @Suppress("DEPRECATION")
    fun triggerViewHaptic(context: Context, view: View? = null, kind: HapticKind = HapticKind.PAGE_TURN): Boolean {
        val targetView = view ?: findDecorView(context) ?: return false
        return runCatching {
            val flags = HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING or
                HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
            targetView.performHapticFeedback(kind.viewConstant, flags)
        }.getOrDefault(false)
    }

    /**
     * Concise runtime diagnostic readout for CrownCalibrationScreen.
     */
    fun diagnose(context: Context): String {
        val vibrator = resolveVibrator(context)
        val hasVib = runCatching { vibrator?.hasVibrator() == true }.getOrDefault(false)
        val hasAmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && hasVib) {
            runCatching { vibrator?.hasAmplitudeControl() == true }.getOrDefault(false)
        } else {
            false
        }
        val sysTouch = isSystemTouchHapticsEnabled(context)
        val silentOrDnd = isSilentOrDnd(context)
        val plan = resolveDispatchPlan(
            sdkInt = Build.VERSION.SDK_INT,
            kind = HapticKind.PAGE_TURN,
            hasAmplitudeControl = hasAmp,
            systemTouchHapticsEnabled = sysTouch,
            isSilentOrDnd = silentOrDnd,
            manufacturer = Build.MANUFACTURER.orEmpty()
        )
        val channelShort = when (plan.channel) {
            HapticDispatchChannel.API33_VIBRATION_ATTRS_TOUCH -> "API33-TOUCH"
            HapticDispatchChannel.API33_VIBRATION_ATTRS_MEDIA -> "API33-MEDIA穿透"
            HapticDispatchChannel.API26_AUDIO_ATTRS_TOUCH -> "API26-TOUCH"
            HapticDispatchChannel.API26_AUDIO_ATTRS_MEDIA -> "API26-MEDIA穿透"
            HapticDispatchChannel.API24_LEGACY_DIRECT -> "API24直驱(${plan.durationMs}ms)"
        }
        return "API ${Build.VERSION.SDK_INT} · 马达:${if (hasVib) "就绪" else "无"} · 系统触感:${if (sysTouch) "开" else "关"} · 静音/勿扰:${if (silentOrDnd) "是" else "否"} · 通道:$channelShort"
    }

    @Suppress("DEPRECATION")
    private fun trigger(context: Context, kind: HapticKind, view: View?, force: Boolean) {
        if (!shouldDispatch(force)) return
        if (!force && !acquireCooldownSlot(kind.minIntervalMs)) return

        runCatching {
            val vibrator = resolveVibrator(context)
            val hasVib = vibrator?.hasVibrator() == true
            if (!hasVib) {
                triggerViewHaptic(context, view, kind)
                return
            }

            val hasAmp = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                runCatching { vibrator.hasAmplitudeControl() }.getOrDefault(false)
            val plan = resolveDispatchPlan(
                sdkInt = Build.VERSION.SDK_INT,
                kind = kind,
                hasAmplitudeControl = hasAmp,
                systemTouchHapticsEnabled = isSystemTouchHapticsEnabled(context),
                isSilentOrDnd = isSilentOrDnd(context),
                manufacturer = Build.MANUFACTURER.orEmpty()
            )

            val vibrated = dispatchToVibrator(vibrator, plan)
            if (!vibrated) {
                triggerViewHaptic(context, view, kind)
            }
        }.onFailure {
            triggerViewHaptic(context, view, kind)
        }
    }

    private fun acquireCooldownSlot(minIntervalMs: Long): Boolean {
        if (minIntervalMs <= 0L) return true
        val now = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }
        return tryAcquireCooldownAt(now, minIntervalMs)
    }

    @Suppress("DEPRECATION")
    private fun dispatchToVibrator(vibrator: Vibrator, plan: HapticDispatchPlan): Boolean {
        return when (plan.channel) {
            HapticDispatchChannel.API33_VIBRATION_ATTRS_TOUCH,
            HapticDispatchChannel.API33_VIBRATION_ATTRS_MEDIA -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val effect = VibrationEffect.createOneShot(plan.durationMs, plan.amplitude)
                    val usage = if (plan.channel == HapticDispatchChannel.API33_VIBRATION_ATTRS_MEDIA) {
                        VibrationAttributes.USAGE_MEDIA
                    } else {
                        VibrationAttributes.USAGE_TOUCH
                    }
                    val attrs = VibrationAttributes.Builder().setUsage(usage).build()
                    runCatching {
                        vibrator.vibrate(effect, attrs)
                        true
                    }.getOrElse {
                        runCatching { vibrator.vibrate(effect); true }.getOrDefault(false)
                    }
                } else {
                    false
                }
            }

            HapticDispatchChannel.API26_AUDIO_ATTRS_TOUCH,
            HapticDispatchChannel.API26_AUDIO_ATTRS_MEDIA -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val effect = VibrationEffect.createOneShot(plan.durationMs, plan.amplitude)
                    val attrs = if (plan.channel == HapticDispatchChannel.API26_AUDIO_ATTRS_MEDIA) {
                        mediaAudioAttrs
                    } else {
                        touchAudioAttrs
                    }
                    val primaryOk = runCatching {
                        vibrator.vibrate(effect, attrs)
                        true
                    }.getOrDefault(false)
                    if (primaryOk) {
                        true
                    } else {
                        runCatching { vibrator.vibrate(effect); true }
                            .getOrElse { runCatching { vibrator.vibrate(plan.durationMs); true }.getOrDefault(false) }
                    }
                } else {
                    false
                }
            }

            HapticDispatchChannel.API24_LEGACY_DIRECT -> {
                runCatching {
                    vibrator.vibrate(plan.durationMs)
                    true
                }.getOrDefault(false)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveVibrator(context: Context): Vibrator? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val manager = runCatching {
                context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            }.getOrNull()
            val managed = manager?.defaultVibrator
            if (managed != null && runCatching { managed.hasVibrator() }.getOrDefault(false)) {
                return managed
            }
        }
        val direct = runCatching {
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }.getOrNull()
        if (direct != null) return direct
        return runCatching {
            context.applicationContext?.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }.getOrNull()
    }

    @Suppress("DEPRECATION")
    private fun isSystemTouchHapticsEnabled(context: Context): Boolean {
        return runCatching {
            Settings.System.getInt(
                context.contentResolver,
                Settings.System.HAPTIC_FEEDBACK_ENABLED,
                1
            ) != 0
        }.getOrDefault(true)
    }

    private fun isSilentOrDnd(context: Context): Boolean {
        val silent = runCatching {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.ringerMode == AudioManager.RINGER_MODE_SILENT
        }.getOrDefault(false)
        if (silent) return true
        return runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            val filter = nm?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL
            filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
                filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        }.getOrDefault(false)
    }

    private fun findDecorView(context: Context): View? {
        var cur: Context? = context
        repeat(6) {
            if (cur is Activity) {
                return cur.window?.decorView
            }
            cur = (cur as? ContextWrapper)?.baseContext
        }
        return null
    }
}
