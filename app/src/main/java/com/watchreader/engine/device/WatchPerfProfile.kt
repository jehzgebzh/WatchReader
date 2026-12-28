package com.watchreader.engine.device

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * Adaptive runtime performance profile for WatchReader.
 * Automatically activates [isLowSpecSmoothMode] on Android 7.0/7.1 (API 24-25) watches or
 * low-RAM hardware (<= 1.15 GB / ActivityManager.isLowRamDevice) to keep UI scrolling,
 * page turning, and online search fluid at 60fps without GC pauses or GPU overdraw.
 */
data class PerfTierSpec(
    val isLowSpecSmoothMode: Boolean,
    val tierLabel: String,
    val simplifyCardGradients: Boolean,
    val disablePageTurnAnimation: Boolean,
    val chapterMemoryLruSize: Int,
    val searchConcurrentThreads: Int,
    val searchFanOutLimit: Int,
    val coldStartDeferMs: Long
)

object WatchPerfProfile {

    @Volatile
    var current: PerfTierSpec = resolveProfile(
        sdkInt = Build.VERSION.SDK_INT,
        isLowRamDevice = false,
        totalMemMb = 2048L
    )
        private set

    internal fun overrideForTest(spec: PerfTierSpec) {
        current = spec
    }

    internal fun resetForTest() {
        current = resolveProfile(
            sdkInt = Build.VERSION.SDK_INT,
            isLowRamDevice = false,
            totalMemMb = 2048L
        )
    }

    fun init(context: Context) {
        val am = runCatching {
            context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        }.getOrNull()
        val isLowRam = runCatching { am?.isLowRamDevice == true }.getOrDefault(false)
        val totalMemMb = runCatching {
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            mi.totalMem / (1024L * 1024L)
        }.getOrDefault(0L)

        current = resolveProfile(
            sdkInt = Build.VERSION.SDK_INT,
            isLowRamDevice = isLowRam,
            totalMemMb = totalMemMb
        )
    }

    /**
     * Pure deterministic tier resolver (unit-testable on JVM).
     */
    fun resolveProfile(
        sdkInt: Int,
        isLowRamDevice: Boolean,
        totalMemMb: Long
    ): PerfTierSpec {
        val isAndroid7 = sdkInt < Build.VERSION_CODES.O
        val isSmallMemory = isLowRamDevice || (totalMemMb in 1L..1150L)
        val lowSpec = isAndroid7 || isSmallMemory

        return if (lowSpec) {
            PerfTierSpec(
                isLowSpecSmoothMode = true,
                tierLabel = if (isAndroid7) "Android 7 流畅极速模式" else "低内存流畅优化模式",
                simplifyCardGradients = true,
                disablePageTurnAnimation = true,
                chapterMemoryLruSize = 4,
                searchConcurrentThreads = 2,
                searchFanOutLimit = 12,
                coldStartDeferMs = if (isAndroid7) 350L else 180L
            )
        } else {
            PerfTierSpec(
                isLowSpecSmoothMode = false,
                tierLabel = "标准性能模式",
                simplifyCardGradients = false,
                disablePageTurnAnimation = false,
                chapterMemoryLruSize = 8,
                searchConcurrentThreads = 4,
                searchFanOutLimit = 24,
                coldStartDeferMs = 0L
            )
        }
    }
}
