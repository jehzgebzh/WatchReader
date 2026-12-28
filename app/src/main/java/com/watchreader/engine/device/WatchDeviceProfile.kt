package com.watchreader.engine.device

import android.content.res.Configuration
import android.os.Build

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
        notes = "根据当前设备型号与屏幕形状自动匹配最佳参数"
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
        readerHInsetDp = 24f,
        readerVInsetDp = 18f,
        listHInsetDp = 18f,
        listVEdgeDp = 28f,
        browserMenuSafeX = 36f,
        browserMenuSafeY = 36f,
        notes = "圆屏内接安全区与旋转表冠优化（Watch X / OnePlus Watch 2+）"
    ),
    XIAOMI_WATCH(
        id = "XIAOMI_WATCH",
        displayName = "小米 / Redmi 手表",
        defaultIsRound = true,
        recommendedCrownThreshold = 55f,
        recommendedCrownScrollSpeed = 10f,
        readerHInsetDp = 23f,
        readerVInsetDp = 18f,
        listHInsetDp = 17f,
        listVEdgeDp = 28f,
        browserMenuSafeX = 36f,
        browserMenuSafeY = 36f,
        notes = "适配 Xiaomi Watch Wear OS / 澎湃手表圆屏与表冠"
    ),
    SAMSUNG_GALAXY(
        id = "SAMSUNG_GALAXY",
        displayName = "三星 Galaxy Watch",
        defaultIsRound = true,
        recommendedCrownThreshold = 48f,
        recommendedCrownScrollSpeed = 9f,
        readerHInsetDp = 24f,
        readerVInsetDp = 19f,
        listHInsetDp = 18f,
        listVEdgeDp = 30f,
        browserMenuSafeX = 38f,
        browserMenuSafeY = 38f,
        notes = "适配物理/触控旋转表圈与圆形 Super AMOLED"
    ),
    PIXEL_WATCH(
        id = "PIXEL_WATCH",
        displayName = "Google Pixel Watch",
        defaultIsRound = true,
        recommendedCrownThreshold = 50f,
        recommendedCrownScrollSpeed = 9f,
        readerHInsetDp = 25f,
        readerVInsetDp = 20f,
        listHInsetDp = 18f,
        listVEdgeDp = 30f,
        browserMenuSafeX = 38f,
        browserMenuSafeY = 38f,
        notes = "适配高弧度穹顶圆屏，增大四角安全留白"
    ),
    TICWATCH(
        id = "TICWATCH",
        displayName = "出门问问 TicWatch",
        defaultIsRound = true,
        recommendedCrownThreshold = 52f,
        recommendedCrownScrollSpeed = 10f,
        readerHInsetDp = 23f,
        readerVInsetDp = 18f,
        listHInsetDp = 17f,
        listVEdgeDp = 28f,
        browserMenuSafeX = 36f,
        browserMenuSafeY = 36f,
        notes = "适配双层屏 Wear OS 与表冠滚动"
    ),
    HUAWEI_ANDROID(
        id = "HUAWEI_ANDROID",
        displayName = "华为 / 荣耀圆屏安卓手表",
        defaultIsRound = true,
        recommendedCrownThreshold = 52f,
        recommendedCrownScrollSpeed = 11f,
        readerHInsetDp = 24f,
        readerVInsetDp = 18f,
        listHInsetDp = 22f,
        listVEdgeDp = 34f,
        browserMenuSafeX = 38f,
        browserMenuSafeY = 38f,
        notes = "适配华为 Watch 2 / 3 / 4 系列（安卓/Wear OS APK 模式），支持 390/466 圆屏安全区、旋转表冠与侧键翻页"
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
        readerHInsetDp = 24f,
        readerVInsetDp = 18f,
        listHInsetDp = 18f,
        listVEdgeDp = 28f,
        browserMenuSafeX = 36f,
        browserMenuSafeY = 36f,
        notes = "标准圆形 Wear OS / AOSP 手表通用内接安全区"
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

data class DetectedWatchDevice(
    val manufacturer: String,
    val model: String,
    val displayLabel: String,
    val detectedIsRound: Boolean,
    val widthDp: Int,
    val heightDp: Int,
    val densityDpi: Int,
    val matchedPreset: WatchBrandPreset
)

object WatchDeviceDetector {

    fun detect(config: Configuration): DetectedWatchDevice {
        return detectRaw(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            model = Build.MODEL.orEmpty(),
            device = Build.DEVICE.orEmpty(),
            systemIsRound = config.isScreenRound,
            widthDp = config.screenWidthDp,
            heightDp = config.screenHeightDp,
            densityDpi = config.densityDpi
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
        densityDpi: Int
    ): DetectedWatchDevice {
        val mfr = manufacturer.trim()
        val brd = brand.trim()
        val mdl = model.trim()
        val fingerprint = "$mfr $brd $mdl $device".lowercase()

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

        // Heuristic: some rectangular watches have height noticeably larger than width (e.g. 189x248dp on OPPO Watch 4 Pro),
        // while true round watches are nearly 1:1 square bounding boxes and report isScreenRound=true.
        // Note: Huawei Watch 3/4 AOSP APK containers may report systemIsRound=false on physical 466x466 round screens.
        val aspectRatio = if (widthDp > 0 && heightDp > 0) {
            maxOf(widthDp, heightDp).toFloat() / minOf(widthDp, heightDp).toFloat()
        } else {
            1f
        }
        val inferredRound = when {
            isHuaweiSquareModel -> false
            aspectRatio >= 1.14f -> false // Clearly rectangular / curved-rect watch
            systemIsRound -> true
            isHuaweiRoundModel -> true
            fingerprint.contains("galaxy watch") || fingerprint.contains("sm-r") ||
                fingerprint.contains("pixel watch") || fingerprint.contains("ticwatch") ||
                fingerprint.contains("opww23") || fingerprint.contains("oww23") -> true
            else -> false
        }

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
            matchedPreset = preset
        )
    }
}
