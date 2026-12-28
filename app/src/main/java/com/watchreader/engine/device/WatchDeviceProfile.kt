package com.watchreader.engine.device

import android.content.res.Configuration
import android.os.Build
import android.util.DisplayMetrics
import kotlin.math.roundToInt

enum class WatchBrandPreset(
    val id: String,
    val displayName: String,
    val defaultIsRound: Boolean?,
    val recommendedCrownThreshold: Float,
    val recommendedCrownScrollSpeed: Float,
    val readerHInsetDp: Float,
    val readerVInsetDp: Float,
    val listHInsetDp: Float,
    val listVEdgeDp: Float,
    val browserMenuSafeX: Float,
    val browserMenuSafeY: Float,
    val notes: String
) {
    AUTO(
        id = "AUTO",
        displayName = "自动检测",
        defaultIsRound = null,
        recommendedCrownThreshold = 60f,
        recommendedCrownScrollSpeed = 10f,
        readerHInsetDp = 8f,
        readerVInsetDp = 6f,
        listHInsetDp = 10f,
        listVEdgeDp = 10f,
        browserMenuSafeX = 10f,
        browserMenuSafeY = 12f,
        notes = "根据当前设备型号、物理像素（如 466×466）与屏幕形状自动匹配最佳参数"
    ),
    ROUND_466(
        id = "ROUND_466",
        displayName = "466×466 主流圆屏精调",
        defaultIsRound = true,
        recommendedCrownThreshold = 55f,
        recommendedCrownScrollSpeed = 10f,
        readerHInsetDp = 29f,
        readerVInsetDp = 12f,
        listHInsetDp = 25f,
        listVEdgeDp = 40f,
        browserMenuSafeX = 42f,
        browserMenuSafeY = 42f,
        notes = "专为 466×466（1.43~1.5 寸）主流圆形表盘按圆弧弦宽精算安全区，四角零切字且吃满中间宽度"
    ),
    OPPO_WATCH(
        id = "OPPO_WATCH",
        displayName = "OPPO / 一加方屏手表",
        defaultIsRound = false,
        recommendedCrownThreshold = 75f,
        recommendedCrownScrollSpeed = 12f,
        readerHInsetDp = 8f,
        readerVInsetDp = 6f,
        listHInsetDp = 10f,
        listVEdgeDp = 10f,
        browserMenuSafeX = 10f,
        browserMenuSafeY = 12f,
        notes = "针对微弧矩形 OLED 与光学旋转表冠（pixart_pat9125）精调"
    ),
    OPPO_ROUND(
        id = "OPPO_ROUND",
        displayName = "OPPO / 一加圆屏手表",
        defaultIsRound = true,
        recommendedCrownThreshold = 70f,
        recommendedCrownScrollSpeed = 11f,
        readerHInsetDp = 29f,
        readerVInsetDp = 12f,
        listHInsetDp = 25f,
        listVEdgeDp = 40f,
        browserMenuSafeX = 42f,
        browserMenuSafeY = 42f,
        notes = "466×466 圆屏内接安全区与旋转表冠优化（Watch X / OnePlus Watch 2/3）"
    ),
    XIAOMI_WATCH(
        id = "XIAOMI_WATCH",
        displayName = "小米 / Redmi 手表",
        defaultIsRound = true,
        recommendedCrownThreshold = 55f,
        recommendedCrownScrollSpeed = 10f,
        readerHInsetDp = 29f,
        readerVInsetDp = 12f,
        listHInsetDp = 25f,
        listVEdgeDp = 40f,
        browserMenuSafeX = 42f,
        browserMenuSafeY = 42f,
        notes = "适配 Xiaomi Watch 2 / S3 / S4 等 466×466 圆形表盘与表冠"
    ),
    SAMSUNG_GALAXY(
        id = "SAMSUNG_GALAXY",
        displayName = "三星 Galaxy Watch",
        defaultIsRound = true,
        recommendedCrownThreshold = 48f,
        recommendedCrownScrollSpeed = 9f,
        readerHInsetDp = 29f,
        readerVInsetDp = 13f,
        listHInsetDp = 25f,
        listVEdgeDp = 40f,
        browserMenuSafeX = 42f,
        browserMenuSafeY = 42f,
        notes = "适配物理/触控旋转表圈与 450/480 圆形 Super AMOLED"
    ),
    PIXEL_WATCH(
        id = "PIXEL_WATCH",
        displayName = "Google Pixel Watch",
        defaultIsRound = true,
        recommendedCrownThreshold = 50f,
        recommendedCrownScrollSpeed = 9f,
        readerHInsetDp = 27f,
        readerVInsetDp = 13f,
        listHInsetDp = 24f,
        listVEdgeDp = 38f,
        browserMenuSafeX = 40f,
        browserMenuSafeY = 40f,
        notes = "适配高弧度穹顶圆屏，增大四角安全留白"
    ),
    TICWATCH(
        id = "TICWATCH",
        displayName = "出门问问 TicWatch",
        defaultIsRound = true,
        recommendedCrownThreshold = 52f,
        recommendedCrownScrollSpeed = 10f,
        readerHInsetDp = 29f,
        readerVInsetDp = 12f,
        listHInsetDp = 25f,
        listVEdgeDp = 40f,
        browserMenuSafeX = 42f,
        browserMenuSafeY = 42f,
        notes = "适配 TicWatch Pro 5 等 466×466 双层圆屏 Wear OS 与表冠滚动"
    ),
    HUAWEI_ANDROID(
        id = "HUAWEI_ANDROID",
        displayName = "华为 / 荣耀圆屏安卓手表",
        defaultIsRound = true,
        recommendedCrownThreshold = 52f,
        recommendedCrownScrollSpeed = 11f,
        readerHInsetDp = 29f,
        readerVInsetDp = 12f,
        listHInsetDp = 25f,
        listVEdgeDp = 40f,
        browserMenuSafeX = 42f,
        browserMenuSafeY = 42f,
        notes = "适配华为 Watch 2 / 3 / 4 系列（安卓/Wear OS APK 模式），针对 466×466 圆屏安全区、旋转表冠与侧键精调"
    ),
    HUAWEI_SQUARE(
        id = "HUAWEI_SQUARE",
        displayName = "华为 / 荣耀方屏安卓手表",
        defaultIsRound = false,
        recommendedCrownThreshold = 60f,
        recommendedCrownScrollSpeed = 11f,
        readerHInsetDp = 8f,
        readerVInsetDp = 6f,
        listHInsetDp = 10f,
        listVEdgeDp = 10f,
        browserMenuSafeX = 10f,
        browserMenuSafeY = 12f,
        notes = "适配华为方屏安卓手表（如儿童手表 3 Pro / 4 Pro / 4X / 5X 等），全幅显示不裁切"
    ),
    GENERIC_ROUND(
        id = "GENERIC_ROUND",
        displayName = "通用圆屏手表",
        defaultIsRound = true,
        recommendedCrownThreshold = 55f,
        recommendedCrownScrollSpeed = 10f,
        readerHInsetDp = 28f,
        readerVInsetDp = 12f,
        listHInsetDp = 24f,
        listVEdgeDp = 38f,
        browserMenuSafeX = 40f,
        browserMenuSafeY = 40f,
        notes = "标准圆形 Wear OS / AOSP 手表通用圆弧内接安全区"
    ),
    GENERIC_SQUARE(
        id = "GENERIC_SQUARE",
        displayName = "通用方屏 / 矩形手表",
        defaultIsRound = false,
        recommendedCrownThreshold = 65f,
        recommendedCrownScrollSpeed = 11f,
        readerHInsetDp = 8f,
        readerVInsetDp = 6f,
        listHInsetDp = 10f,
        listVEdgeDp = 10f,
        browserMenuSafeX = 10f,
        browserMenuSafeY = 12f,
        notes = "最大化矩形与微弧方屏的文字可视面积"
    );

    companion object {
        fun fromId(id: String?): WatchBrandPreset {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
        }
    }
}

enum class ScreenShapeOverride(val id: String, val label: String) {
    AUTO("AUTO", "自动"),
    ROUND("ROUND", "圆屏"),
    SQUARE("SQUARE", "方屏");

    companion object {
        fun fromId(id: String?): ScreenShapeOverride {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: AUTO
        }
    }
}

/**
 * Fine-tuning density for round watch safe insets (especially mainstream 466x466 round dials).
 */
enum class RoundMarginMode(
    val id: String,
    val label: String,
    val readerHDeltaDp: Float,
    val listHDeltaDp: Float,
    val listVDeltaDp: Float,
    val desc: String
) {
    COMPACT("COMPACT", "紧凑（大视野）", -4f, -4f, -4f, "稍微贴近圆弧边缘，单屏显示更多字"),
    BALANCED("BALANCED", "标准（466精调）", 0f, 0f, 0f, "按 466×466 圆弧弦宽精算，四角不切字且视野均衡"),
    COMFORT("COMFORT", "宽松（防误触）", 4f, 4f, 4f, "额外增大圆弧留白，适合高曲率弧面玻璃表盘");

    companion object {
        fun fromId(id: String?): RoundMarginMode {
            return entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: BALANCED
        }
    }
}

enum class RoundSizeTier(val shortLabel: String) {
    NONE("方屏"),
    COMPACT_ROUND("小圆屏"),
    STANDARD_466("466圆屏"),
    LARGE_ROUND("大圆屏")
}

data class DetectedWatchDevice(
    val manufacturer: String,
    val model: String,
    val displayLabel: String,
    val detectedIsRound: Boolean,
    val widthDp: Int,
    val heightDp: Int,
    val densityDpi: Int,
    val matchedPreset: WatchBrandPreset,
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    val isRound466Class: Boolean = false,
    val roundSizeTier: RoundSizeTier = if (detectedIsRound) RoundSizeTier.STANDARD_466 else RoundSizeTier.NONE
) {
    val pixelDimensionText: String
        get() = if (widthPx > 0 && heightPx > 0) "${widthPx}×${heightPx} px" else "约 ${estimatePx(widthDp, densityDpi)}×${estimatePx(heightDp, densityDpi)} px"

    companion object {
        fun estimatePx(dp: Int, densityDpi: Int): Int {
            val safeDpi = if (densityDpi > 0) densityDpi else 320
            return (dp * safeDpi / 160f).roundToInt()
        }
    }
}

object WatchDeviceDetector {

    fun detect(config: Configuration, displayMetrics: DisplayMetrics? = null): DetectedWatchDevice {
        val rawWidthPx = displayMetrics?.widthPixels ?: 0
        val rawHeightPx = displayMetrics?.heightPixels ?: 0
        return detectRaw(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            model = Build.MODEL.orEmpty(),
            device = Build.DEVICE.orEmpty(),
            systemIsRound = config.isScreenRound,
            widthDp = config.screenWidthDp,
            heightDp = config.screenHeightDp,
            densityDpi = config.densityDpi,
            widthPx = rawWidthPx,
            heightPx = rawHeightPx
        )
    }

    internal fun detectRaw(
        manufacturer: String,
        brand: String,
        model: String,
        device: String,
        systemIsRound: Boolean,
        widthDp: Int,
        heightDp: Int,
        densityDpi: Int,
        widthPx: Int = 0,
        heightPx: Int = 0
    ): DetectedWatchDevice {
        val mfr = manufacturer.trim()
        val brd = brand.trim()
        val mdl = model.trim()
        val fingerprint = "$mfr $brd $mdl $device".lowercase()

        val resolvedWidthPx = if (widthPx > 0) widthPx else DetectedWatchDevice.estimatePx(widthDp, densityDpi)
        val resolvedHeightPx = if (heightPx > 0) heightPx else DetectedWatchDevice.estimatePx(heightDp, densityDpi)
        val minPx = minOf(resolvedWidthPx, resolvedHeightPx)
        val maxPx = maxOf(resolvedWidthPx, resolvedHeightPx)
        val pxAspectRatio = if (minPx > 0) maxPx.toFloat() / minPx.toFloat() else 1f

        val isHuaweiBrand = fingerprint.contains("huawei") ||
            fingerprint.contains("honor") ||
            fingerprint.contains("sawfish") ||
            fingerprint.contains("sawshark") ||
            Regex("""\b(leo|saw|gll|arc|mds|sok|asn|kty|jny|ask|kds)[-_]""").containsMatchIn(fingerprint)

        val isHuaweiSquareModel = fingerprint.contains("kids") ||
            fingerprint.contains("儿童") ||
            Regex("""\b(asn|kty|jny|ask|kds)[-_]""").containsMatchIn(fingerprint)

        val isHuaweiRoundModel = !isHuaweiSquareModel && (
            fingerprint.contains("sawfish") ||
                fingerprint.contains("sawshark") ||
                fingerprint.contains("huawei watch") ||
                fingerprint.contains("huawei-watch") ||
                Regex("""\b(leo|saw|gll|arc|mds|sok)[-_]""").containsMatchIn(fingerprint)
            )

        val isExplicitSquareModel = isHuaweiSquareModel ||
            fingerprint.contains("watch 4 pro") && fingerprint.contains("oppo") ||
            fingerprint.contains("watch 3 pro") && fingerprint.contains("oppo") ||
            fingerprint.contains("watch 2") && fingerprint.contains("oppo") ||
            fingerprint.contains("square")

        // Mainstream 466x466 round watch pixel signature (covers 450~480px 1:1 OLED round dials)
        val is466PixelSignature = pxAspectRatio < 1.05f &&
            resolvedWidthPx in 450..480 &&
            resolvedHeightPx in 450..480

        val aspectRatio = if (widthDp > 0 && heightDp > 0) {
            maxOf(widthDp, heightDp).toFloat() / minOf(widthDp, heightDp).toFloat()
        } else {
            1f
        }
        val inferredRound = when {
            isExplicitSquareModel -> false
            aspectRatio >= 1.14f -> false // Clearly rectangular / curved-rect watch
            systemIsRound -> true
            isHuaweiRoundModel -> true
            fingerprint.contains("galaxy watch") || fingerprint.contains("sm-r") ||
                fingerprint.contains("sm-l") ||
                fingerprint.contains("pixel watch") || fingerprint.contains("ticwatch") ||
                fingerprint.contains("opww23") || fingerprint.contains("oww23") ||
                fingerprint.contains("watch x") || fingerprint.contains("watch s3") ||
                fingerprint.contains("watch s4") -> true
            // Many Android-container / AOSP 466x466 round watches report systemIsRound=false
            is466PixelSignature && resolvedWidthPx == 466 && resolvedHeightPx == 466 -> true
            else -> false
        }

        val roundSizeTier = when {
            !inferredRound -> RoundSizeTier.NONE
            minPx in 436..484 -> RoundSizeTier.STANDARD_466
            minPx > 484 -> RoundSizeTier.LARGE_ROUND
            else -> RoundSizeTier.COMPACT_ROUND
        }
        val isRound466Class = inferredRound && roundSizeTier == RoundSizeTier.STANDARD_466

        val preset = when {
            fingerprint.contains("oppo") || fingerprint.contains("oneplus") ||
                fingerprint.contains("oww") || fingerprint.contains("opww") -> {
                if (inferredRound) WatchBrandPreset.OPPO_ROUND else WatchBrandPreset.OPPO_WATCH
            }
            fingerprint.contains("xiaomi") || fingerprint.contains("redmi") ||
                fingerprint.contains("mi watch") -> {
                if (inferredRound) WatchBrandPreset.XIAOMI_WATCH else WatchBrandPreset.GENERIC_SQUARE
            }
            fingerprint.contains("samsung") || fingerprint.contains("sm-r") ||
                fingerprint.contains("sm-l") -> WatchBrandPreset.SAMSUNG_GALAXY
            fingerprint.contains("google") || fingerprint.contains("pixel watch") -> WatchBrandPreset.PIXEL_WATCH
            fingerprint.contains("mobvoi") || fingerprint.contains("ticwatch") -> WatchBrandPreset.TICWATCH
            isHuaweiBrand -> {
                if (inferredRound) WatchBrandPreset.HUAWEI_ANDROID else WatchBrandPreset.HUAWEI_SQUARE
            }
            isRound466Class -> WatchBrandPreset.ROUND_466
            inferredRound -> WatchBrandPreset.GENERIC_ROUND
            else -> WatchBrandPreset.GENERIC_SQUARE
        }

        val cleanLabel = buildString {
            if (mfr.isNotBlank() && !mdl.startsWith(mfr, ignoreCase = true)) {
                append(mfr).append(' ')
            }
            append(mdl.ifBlank { brd.ifBlank { "Android Watch" } })
        }.trim()

        return DetectedWatchDevice(
            manufacturer = mfr,
            model = mdl,
            displayLabel = cleanLabel,
            detectedIsRound = inferredRound,
            widthDp = widthDp,
            heightDp = heightDp,
            densityDpi = densityDpi,
            matchedPreset = preset,
            widthPx = resolvedWidthPx,
            heightPx = resolvedHeightPx,
            isRound466Class = isRound466Class,
            roundSizeTier = roundSizeTier
        )
    }
}
