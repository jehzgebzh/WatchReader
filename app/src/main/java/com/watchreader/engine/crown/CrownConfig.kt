package com.watchreader.engine.crown

enum class CrownMode(val displayName: String, val shortLabel: String) {
    SCROLL("表冠滚动看书", "滚动"),
    PAGE_TURN("表冠角度翻页", "翻页")
}

enum class CrownPageAction {
    NONE,
    NEXT_PAGE,
    PREV_PAGE
}

enum class CrownThresholdPreset(val label: String, val thresholdPixels: Float) {
    LIGHT("轻", 30f),
    STANDARD("中", 60f),
    FIRM("稳", 120f),
    HEAVY("重", 240f)
}

enum class CrownSpeedPreset(val label: String, val speed: Float) {
    VERY_SLOW("4", 4f),
    SLOW("8", 8f),
    NORMAL("14", 14f),
    FAST("22", 22f),
    VERY_FAST("32", 32f)
}

data class CrownTurnConfig(
    /** Cumulative damped rotary units required to trigger one page turn */
    val thresholdPixels: Float = 60f,
    /** Cooldown after triggering a page turn to prevent physical inertia double-flips */
    val cooldownMs: Long = 320L,
    /** Reset accumulated progress if user pauses rotating longer than this window */
    val idleResetMs: Long = 650L,
    /** Noise deadzone before treating an opposite tick as a deliberate direction reversal */
    val reverseDeadzonePx: Float = 0.5f
)

data class CrownTurnResult(
    val action: CrownPageAction,
    /** Normalized progress in [-1f, 1f]; positive = toward next page, negative = toward prev page */
    val progressRatio: Float,
    val accumulatedPixels: Float
)
