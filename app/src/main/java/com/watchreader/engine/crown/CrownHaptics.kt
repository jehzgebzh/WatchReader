package com.watchreader.engine.crown

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/**
 * Crisp linear-motor haptic tick verified for OPPO Watch 4 Pro (aw-haptic-hv, Android 11 / API 30)
 * as well as standard Wear OS watches (API 28-34).
 *
 * Explicit USAGE_ASSISTANCE_SONIFICATION maps to Usage=TOUCH in Android 11 VibratorService,
 * ensuring ColorOS Watch does not suppress the vibration.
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
            }
        }
    }
}
