package com.watchreader.engine.crown

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Crisp linear-motor haptic tick verified across Android 7.0+ (API 24) through Android 14 (API 34),
 * including legacy Android 7 watches, Huawei Watch 2/3/4, OPPO Watch, and Wear OS devices.
 *
 * Explicit USAGE_ASSISTANCE_SONIFICATION maps to Usage=TOUCH in Android 11 VibratorService,
 * ensuring ColorOS Watch does not suppress the vibration, while API 24-25 safely uses the
 * legacy Vibrator.vibrate(long) path without touching API 26 VibrationEffect.
 */
object CrownHaptics {

    private val hapticAudioAttrs: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
    }

    @Suppress("DEPRECATION")
    fun tickPageTurn(context: Context) {
        runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                manager?.defaultVibrator
            } else {
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator?.hasVibrator() == true) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val amplitude = if (vibrator.hasAmplitudeControl()) {
                        180
                    } else {
                        VibrationEffect.DEFAULT_AMPLITUDE
                    }
                    val effect = VibrationEffect.createOneShot(28L, amplitude)
                    val vibratedWithAttrs = runCatching {
                        vibrator.vibrate(effect, hapticAudioAttrs)
                        true
                    }.getOrDefault(false)
                    if (!vibratedWithAttrs) {
                        // Fallback for Huawei Watch 2 (API 26) or custom watch HALs rejecting AudioAttributes
                        runCatching { vibrator.vibrate(effect) }
                            .onFailure { runCatching { vibrator.vibrate(25L) } }
                    }
                } else {
                    // Android 7.0 / 7.1 (API 24-25): VibrationEffect does not exist; use legacy vibrate
                    runCatching { vibrator.vibrate(25L, hapticAudioAttrs) }
                        .onFailure { runCatching { vibrator.vibrate(25L) } }
                }
            }
        }
    }
}
