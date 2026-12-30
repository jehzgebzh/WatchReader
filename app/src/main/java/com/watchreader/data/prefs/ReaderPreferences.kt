package com.watchreader.data.prefs

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.watchreader.engine.crown.CrownMode
import com.watchreader.engine.device.RoundMarginMode
import com.watchreader.engine.device.ScreenShapeOverride
import com.watchreader.engine.device.WatchBrandPreset
import com.watchreader.engine.memo.ParsedMemoDraft
import com.watchreader.engine.source.BookSelectionWeights
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

enum class BrowserEngineMode(val id: String, val label: String) {
    AUTO("auto", "自动选择"),
    BUILTIN_NATIVE("builtin_native", "自带原生浏览器"),
    SYSTEM_WEBVIEW("system_webview", "系统 WebView");

    companion object {
        fun fromId(raw: String?): BrowserEngineMode {
            val clean = raw?.trim().orEmpty()
            return entries.firstOrNull { it.id.equals(clean, ignoreCase = true) } ?: AUTO
        }

        /**
         * Resolves the effective browser engine at runtime:
         * - [BUILTIN_NATIVE] always runs WatchReader's zero-WebView native browser without initializing WebView.
         * - [AUTO] prefers [BUILTIN_NATIVE] automatically on Android 7.0/7.1 when the factory WebView is
         *   outdated (< v80) to avoid Chrome 51-58 white screens and 80MB+ RAM bloat, while still using
         *   system WebView on modern watches when ready.
         * - [SYSTEM_WEBVIEW] uses system WebView whenever it is not missing/unusable (even if outdated on
         *   Android 7), safely falling back to [BUILTIN_NATIVE] only when WebView is unavailable.
         */
        fun resolveEffective(
            preferred: BrowserEngineMode,
            isSystemWebViewReady: Boolean,
            isLegacyAndroid7OutdatedWebView: Boolean = false
        ): BrowserEngineMode {
            return when (preferred) {
                BUILTIN_NATIVE -> BUILTIN_NATIVE
                AUTO -> if (isSystemWebViewReady && !isLegacyAndroid7OutdatedWebView) SYSTEM_WEBVIEW else BUILTIN_NATIVE
                SYSTEM_WEBVIEW -> if (isSystemWebViewReady) SYSTEM_WEBVIEW else BUILTIN_NATIVE
            }
        }
    }
}

@Immutable
data class CustomLinkMemo(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

private val Context.readerDataStore: DataStore<Preferences> by preferencesDataStore(name = "reader_prefs")

@Immutable
data class ReaderSettings(
    val fontSizeSp: Float = 16f,
    val lineHeightMultiplier: Float = 1.45f,
    val extraPaddingDp: Float = 4f,
    val crownMode: CrownMode = CrownMode.PAGE_TURN,
    /** Cumulative unamplified optical units required to trigger one page turn (10..3000) */
    val crownPageThreshold: Float = 60f,
    /** Scroll sensitivity multiplier in SCROLL mode (1..40, independent of page-turn angle threshold) */
    val crownScrollSpeed: Float = 10f,
    /** Toggle to invert rotary crown direction if it feels reversed */
    val invertCrownDirection: Boolean = false,
    /** Debounce window after a page turn to prevent double-flips from physical inertia */
    val crownCooldownMs: Long = 320L,
    val crownHapticsEnabled: Boolean = true,
    val tapPageTurnEnabled: Boolean = true,
    val keepScreenOn: Boolean = true,
    /** 0 = 夜间暗灰(#9CA3AF 省电), 1 = 柔和护眼(#D4D8E0 默认), 2 = 户外高亮(#F2F4F7) */
    val textBrightnessLevel: Int = 1,
    /** 0L means search across all enabled sources; >0L pins search to a single selected source */
    val activeSearchSourceId: Long = 0L,
    // v2.0.0 Baroutiao Stage 2 settings (preserve all v1 keys above)
    val firstLaunchDetected: Boolean = false,
    val devicePresetId: String = WatchBrandPreset.AUTO.id,
    val screenShapeOverride: String = ScreenShapeOverride.AUTO.id,
    val browserMenuCalibrated: Boolean = false,
    val browserMenuSizeDp: Float = 42f,
    val browserMenuOffsetXDp: Float = 12f,
    val browserMenuOffsetYDp: Float = 14f,
    val browserDefaultDesktop: Boolean = true,
    val browserHomepage: String = "https://cn.bing.com/",
    val updateManifestUrl: String = ReaderPreferences.DEFAULT_UPDATE_MANIFEST_URL,
    val autoCheckUpdates: Boolean = true,
    val webviewDownloadUrl: String = "",
    // v2.4.0 online search weights (Original / Spin-off / Fanfic) & custom download chapter count
    val bookWeightOriginal: Int = BookSelectionWeights.DEFAULT_ORIGINAL,
    val bookWeightSpinOff: Int = BookSelectionWeights.DEFAULT_SPIN_OFF,
    val bookWeightFanfic: Int = BookSelectionWeights.DEFAULT_FANFIC,
    /** 0 = 全本 (capped at MAX_ONLINE_DOWNLOAD_CHAPTERS); positive integer = custom chapter count */
    val onlineDownloadChapterCount: Int = ReaderPreferences.DEFAULT_ONLINE_DOWNLOAD_CHAPTERS,
    // v3.0.0 Baroutiao Stage 3 settings: 466x466 round margin tuning + auto-preload next chapters
    val roundMarginMode: String = RoundMarginMode.BALANCED.id,
    val autoPreloadNextChapter: Boolean = true,
    val autoPreloadChapterCount: Int = ReaderPreferences.DEFAULT_AUTO_PRELOAD_CHAPTERS,
    // v3.2.5 browser engine mode: AUTO / BUILTIN_NATIVE (WatchReader built-in zero-WebView) / SYSTEM_WEBVIEW
    val browserEngineMode: String = BrowserEngineMode.AUTO.id
) {
    fun applyCrownDirection(delta: Float): Float = if (invertCrownDirection) -delta else delta

    val bookSelectionWeights: BookSelectionWeights
        get() = BookSelectionWeights(
            original = bookWeightOriginal,
            spinOff = bookWeightSpinOff,
            fanfic = bookWeightFanfic
        )
}

class ReaderPreferences(private val context: Context) {

    companion object {
        const val MIN_CROWN_THRESHOLD = 10f
        const val MAX_CROWN_THRESHOLD = 3000f
        const val MIN_CROWN_SPEED = 1f
        const val MAX_CROWN_SPEED = 40f
        const val MIN_BROWSER_MENU_SIZE = 32f
        const val MAX_BROWSER_MENU_SIZE = 58f
        const val DEFAULT_ONLINE_DOWNLOAD_CHAPTERS = 30
        const val MAX_ONLINE_DOWNLOAD_CHAPTERS = 2000
        const val DEFAULT_AUTO_PRELOAD_CHAPTERS = 3
        const val MIN_AUTO_PRELOAD_CHAPTERS = 1
        const val MAX_AUTO_PRELOAD_CHAPTERS = 10
        const val DEFAULT_UPDATE_MANIFEST_URL =
            "https://github.com/jehzgebzh/WatchReader/releases/latest/download/latest.json"

        /**
         * Parses user input for custom online download chapter count with strict boundary handling:
         * - "0" / "全本" / "全部" / "all" -> 0 (full book)
         * - 1..MAX_ONLINE_DOWNLOAD_CHAPTERS -> exact count
         * - > MAX_ONLINE_DOWNLOAD_CHAPTERS -> clamped to MAX_ONLINE_DOWNLOAD_CHAPTERS
         * - blank / negative / non-numeric -> returns null (caller falls back safely & shows hint)
         */
        fun parseOnlineDownloadChapterCount(rawInput: String): Int? {
            val clean = rawInput.trim().lowercase()
            if (clean.isEmpty()) return null
            if (clean == "0" || clean == "全本" || clean == "全部" || clean == "all") return 0
            val numeric = clean.removeSuffix("章").trim().toIntOrNull() ?: return null
            if (numeric < 0) return null
            return numeric.coerceAtMost(MAX_ONLINE_DOWNLOAD_CHAPTERS)
        }

        /**
         * Pure migration helper for upgrading from legacy builds (e.g. v2.1.0 where
         * update_manifest_url_v1 was absent or blank) without overwriting custom user URLs.
         * Returns (resolvedUrl, shouldPersistDefault).
         */
        fun resolveMigratedUpdateManifestUrl(
            storedUrl: String?,
            alreadyMigrated: Boolean
        ): Pair<String, Boolean> {
            val trimmed = storedUrl?.trim().orEmpty()
            if (trimmed.isNotEmpty()) return trimmed to false
            if (alreadyMigrated) return DEFAULT_UPDATE_MANIFEST_URL to false
            return DEFAULT_UPDATE_MANIFEST_URL to true
        }
    }

    private object Keys {
        val FONT_SIZE_SP = floatPreferencesKey("font_size_sp")
        val LINE_HEIGHT_MULT = floatPreferencesKey("line_height_mult")
        val EXTRA_PADDING_DP = floatPreferencesKey("extra_padding_dp")
        val CROWN_MODE = stringPreferencesKey("crown_mode")
        val CROWN_PAGE_THRESHOLD = floatPreferencesKey("crown_page_threshold_v4")
        val CROWN_SCROLL_SPEED = floatPreferencesKey("crown_scroll_sensitivity_v5")
        val INVERT_CROWN_DIRECTION = booleanPreferencesKey("invert_crown_direction_v3")
        val CROWN_COOLDOWN_MS = longPreferencesKey("crown_cooldown_ms")
        val CROWN_HAPTICS = booleanPreferencesKey("crown_haptics")
        val TAP_PAGE_TURN = booleanPreferencesKey("tap_page_turn")
        val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        val TEXT_BRIGHTNESS_LEVEL = intPreferencesKey("text_brightness_level_v1")
        val ACTIVE_SEARCH_SOURCE_ID = longPreferencesKey("active_search_source_id_v1")

        // v2.0.0 keys
        val FIRST_LAUNCH_DETECTED = booleanPreferencesKey("first_launch_device_detected_v2")
        val DEVICE_PRESET_ID = stringPreferencesKey("device_preset_id_v2")
        val SCREEN_SHAPE_OVERRIDE = stringPreferencesKey("screen_shape_override_v2")
        val BROWSER_MENU_CALIBRATED = booleanPreferencesKey("browser_menu_calibrated_v2")
        val BROWSER_MENU_SIZE_DP = floatPreferencesKey("browser_menu_size_dp_v2")
        val BROWSER_MENU_OFFSET_X_DP = floatPreferencesKey("browser_menu_offset_x_v2")
        val BROWSER_MENU_OFFSET_Y_DP = floatPreferencesKey("browser_menu_offset_y_v2")
        val BROWSER_DEFAULT_DESKTOP = booleanPreferencesKey("browser_default_desktop_v2")
        val BROWSER_HOMEPAGE = stringPreferencesKey("browser_homepage_v2")
        val CUSTOM_LINK_MEMOS = stringPreferencesKey("custom_link_memos_v1")
        val UPDATE_MANIFEST_URL = stringPreferencesKey("update_manifest_url_v1")
        val UPDATE_SOURCE_MIGRATED_V1 = booleanPreferencesKey("update_source_migrated_v1")
        val AUTO_CHECK_UPDATES = booleanPreferencesKey("auto_check_updates_v1")
        val WEBVIEW_DOWNLOAD_URL = stringPreferencesKey("webview_download_url_v1")
        val BOOK_WEIGHT_ORIGINAL = intPreferencesKey("book_weight_original_v1")
        val BOOK_WEIGHT_SPIN_OFF = intPreferencesKey("book_weight_spin_off_v1")
        val BOOK_WEIGHT_FANFIC = intPreferencesKey("book_weight_fanfic_v1")
        val ONLINE_DOWNLOAD_CHAPTER_COUNT = intPreferencesKey("online_download_chapter_count_v1")
        val ROUND_MARGIN_MODE = stringPreferencesKey("round_margin_mode_v3")
        val AUTO_PRELOAD_NEXT_CHAPTER = booleanPreferencesKey("auto_preload_next_chapter_v3")
        val AUTO_PRELOAD_CHAPTER_COUNT = intPreferencesKey("auto_preload_chapter_count_v3")
        val BROWSER_ENGINE_MODE = stringPreferencesKey("browser_engine_mode_v3")
    }

    private val gson = Gson()
    private val memoListType = object : TypeToken<List<CustomLinkMemo>>() {}.type

    private fun decodeLinkMemos(raw: String?): List<CustomLinkMemo> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            gson.fromJson<List<CustomLinkMemo>>(raw, memoListType).orEmpty()
        }.getOrDefault(emptyList())
    }

    val customLinkMemosFlow: Flow<List<CustomLinkMemo>> = context.readerDataStore.data.map { prefs ->
        decodeLinkMemos(prefs[Keys.CUSTOM_LINK_MEMOS])
    }.distinctUntilChanged()

    val settingsFlow: Flow<ReaderSettings> = context.readerDataStore.data.map { prefs ->
        val modeName = prefs[Keys.CROWN_MODE] ?: CrownMode.PAGE_TURN.name
        val parsedMode = runCatching { CrownMode.valueOf(modeName) }.getOrDefault(CrownMode.PAGE_TURN)
        ReaderSettings(
            fontSizeSp = (prefs[Keys.FONT_SIZE_SP] ?: 16f).coerceIn(12f, 24f),
            lineHeightMultiplier = (prefs[Keys.LINE_HEIGHT_MULT] ?: 1.45f).coerceIn(1.2f, 1.9f),
            extraPaddingDp = (prefs[Keys.EXTRA_PADDING_DP] ?: 4f).coerceIn(0f, 18f),
            crownMode = parsedMode,
            crownPageThreshold = (prefs[Keys.CROWN_PAGE_THRESHOLD] ?: 60f)
                .coerceIn(MIN_CROWN_THRESHOLD, MAX_CROWN_THRESHOLD),
            crownScrollSpeed = (prefs[Keys.CROWN_SCROLL_SPEED] ?: 10f)
                .coerceIn(MIN_CROWN_SPEED, MAX_CROWN_SPEED),
            invertCrownDirection = prefs[Keys.INVERT_CROWN_DIRECTION] ?: false,
            crownCooldownMs = (prefs[Keys.CROWN_COOLDOWN_MS] ?: 320L).coerceIn(100L, 900L),
            crownHapticsEnabled = prefs[Keys.CROWN_HAPTICS] ?: true,
            tapPageTurnEnabled = prefs[Keys.TAP_PAGE_TURN] ?: true,
            keepScreenOn = prefs[Keys.KEEP_SCREEN_ON] ?: true,
            textBrightnessLevel = (prefs[Keys.TEXT_BRIGHTNESS_LEVEL] ?: 1).coerceIn(0, 2),
            activeSearchSourceId = prefs[Keys.ACTIVE_SEARCH_SOURCE_ID] ?: 0L,
            firstLaunchDetected = prefs[Keys.FIRST_LAUNCH_DETECTED] ?: false,
            devicePresetId = prefs[Keys.DEVICE_PRESET_ID] ?: WatchBrandPreset.AUTO.id,
            screenShapeOverride = prefs[Keys.SCREEN_SHAPE_OVERRIDE] ?: ScreenShapeOverride.AUTO.id,
            browserMenuCalibrated = prefs[Keys.BROWSER_MENU_CALIBRATED] ?: false,
            browserMenuSizeDp = (prefs[Keys.BROWSER_MENU_SIZE_DP] ?: 42f)
                .coerceIn(MIN_BROWSER_MENU_SIZE, MAX_BROWSER_MENU_SIZE),
            browserMenuOffsetXDp = (prefs[Keys.BROWSER_MENU_OFFSET_X_DP] ?: 12f).coerceIn(0f, 140f),
            browserMenuOffsetYDp = (prefs[Keys.BROWSER_MENU_OFFSET_Y_DP] ?: 14f).coerceIn(0f, 140f),
            browserDefaultDesktop = prefs[Keys.BROWSER_DEFAULT_DESKTOP] ?: true,
            browserHomepage = prefs[Keys.BROWSER_HOMEPAGE]?.takeIf { it.isNotBlank() } ?: "https://cn.bing.com/",
            updateManifestUrl = prefs[Keys.UPDATE_MANIFEST_URL]?.trim()?.takeIf { it.isNotBlank() }
                ?: DEFAULT_UPDATE_MANIFEST_URL,
            autoCheckUpdates = prefs[Keys.AUTO_CHECK_UPDATES] ?: true,
            webviewDownloadUrl = prefs[Keys.WEBVIEW_DOWNLOAD_URL]?.trim().orEmpty(),
            bookWeightOriginal = (prefs[Keys.BOOK_WEIGHT_ORIGINAL] ?: BookSelectionWeights.DEFAULT_ORIGINAL).coerceIn(0, 100),
            bookWeightSpinOff = (prefs[Keys.BOOK_WEIGHT_SPIN_OFF] ?: BookSelectionWeights.DEFAULT_SPIN_OFF).coerceIn(0, 100),
            bookWeightFanfic = (prefs[Keys.BOOK_WEIGHT_FANFIC] ?: BookSelectionWeights.DEFAULT_FANFIC).coerceIn(0, 100),
            onlineDownloadChapterCount = (prefs[Keys.ONLINE_DOWNLOAD_CHAPTER_COUNT] ?: DEFAULT_ONLINE_DOWNLOAD_CHAPTERS)
                .coerceIn(0, MAX_ONLINE_DOWNLOAD_CHAPTERS),
            roundMarginMode = prefs[Keys.ROUND_MARGIN_MODE] ?: RoundMarginMode.BALANCED.id,
            autoPreloadNextChapter = prefs[Keys.AUTO_PRELOAD_NEXT_CHAPTER] ?: true,
            autoPreloadChapterCount = (prefs[Keys.AUTO_PRELOAD_CHAPTER_COUNT] ?: DEFAULT_AUTO_PRELOAD_CHAPTERS)
                .coerceIn(MIN_AUTO_PRELOAD_CHAPTERS, MAX_AUTO_PRELOAD_CHAPTERS),
            browserEngineMode = BrowserEngineMode.fromId(prefs[Keys.BROWSER_ENGINE_MODE]).id
        )
    }.distinctUntilChanged()

    suspend fun updateFontSize(sizeSp: Float) {
        context.readerDataStore.edit { it[Keys.FONT_SIZE_SP] = sizeSp.coerceIn(12f, 24f) }
    }

    suspend fun updateLineHeightMultiplier(multiplier: Float) {
        context.readerDataStore.edit { it[Keys.LINE_HEIGHT_MULT] = multiplier.coerceIn(1.2f, 1.9f) }
    }

    suspend fun updateExtraPaddingDp(paddingDp: Float) {
        context.readerDataStore.edit { it[Keys.EXTRA_PADDING_DP] = paddingDp.coerceIn(0f, 18f) }
    }

    suspend fun updateCrownMode(mode: CrownMode) {
        context.readerDataStore.edit { it[Keys.CROWN_MODE] = mode.name }
    }

    suspend fun updateCrownPageThreshold(threshold: Float) {
        context.readerDataStore.edit {
            it[Keys.CROWN_PAGE_THRESHOLD] = threshold.coerceIn(MIN_CROWN_THRESHOLD, MAX_CROWN_THRESHOLD)
        }
    }

    suspend fun updateCrownScrollSpeed(speed: Float) {
        context.readerDataStore.edit {
            it[Keys.CROWN_SCROLL_SPEED] = speed.coerceIn(MIN_CROWN_SPEED, MAX_CROWN_SPEED)
        }
    }

    suspend fun updateInvertCrownDirection(invert: Boolean) {
        context.readerDataStore.edit { it[Keys.INVERT_CROWN_DIRECTION] = invert }
    }

    suspend fun updateCrownHaptics(enabled: Boolean) {
        com.watchreader.engine.crown.CrownHaptics.setGlobalEnabled(enabled)
        context.readerDataStore.edit { it[Keys.CROWN_HAPTICS] = enabled }
    }

    suspend fun updateKeepScreenOn(enabled: Boolean) {
        context.readerDataStore.edit { it[Keys.KEEP_SCREEN_ON] = enabled }
    }

    suspend fun updateTextBrightnessLevel(level: Int) {
        context.readerDataStore.edit { it[Keys.TEXT_BRIGHTNESS_LEVEL] = level.coerceIn(0, 2) }
    }

    suspend fun updateActiveSearchSourceId(sourceId: Long) {
        context.readerDataStore.edit { it[Keys.ACTIVE_SEARCH_SOURCE_ID] = sourceId.coerceAtLeast(0L) }
    }

    suspend fun applyInitialDevicePreset(
        preset: WatchBrandPreset,
        applyCrownDefaultsIfUnset: Boolean = true,
        markConfirmed: Boolean = false
    ) {
        context.readerDataStore.edit { prefs ->
            if (markConfirmed) {
                prefs[Keys.FIRST_LAUNCH_DETECTED] = true
            }
            if (prefs[Keys.DEVICE_PRESET_ID] == null) {
                prefs[Keys.DEVICE_PRESET_ID] = preset.id
            }
            if (applyCrownDefaultsIfUnset && prefs[Keys.CROWN_PAGE_THRESHOLD] == null) {
                prefs[Keys.CROWN_PAGE_THRESHOLD] = preset.recommendedCrownThreshold
            }
            if (applyCrownDefaultsIfUnset && prefs[Keys.CROWN_SCROLL_SPEED] == null) {
                prefs[Keys.CROWN_SCROLL_SPEED] = preset.recommendedCrownScrollSpeed
            }
            if (prefs[Keys.BROWSER_MENU_OFFSET_X_DP] == null) {
                prefs[Keys.BROWSER_MENU_OFFSET_X_DP] = preset.browserMenuSafeX
            }
            if (prefs[Keys.BROWSER_MENU_OFFSET_Y_DP] == null) {
                prefs[Keys.BROWSER_MENU_OFFSET_Y_DP] = preset.browserMenuSafeY
            }
        }
    }

    suspend fun updateDevicePreset(preset: WatchBrandPreset, applyRecommendedCrown: Boolean = false) {
        context.readerDataStore.edit { prefs ->
            prefs[Keys.FIRST_LAUNCH_DETECTED] = true
            prefs[Keys.DEVICE_PRESET_ID] = preset.id
            if (applyRecommendedCrown) {
                prefs[Keys.CROWN_PAGE_THRESHOLD] = preset.recommendedCrownThreshold
                prefs[Keys.CROWN_SCROLL_SPEED] = preset.recommendedCrownScrollSpeed
            }
        }
    }

    suspend fun markFirstLaunchConfirmed() {
        context.readerDataStore.edit { prefs ->
            prefs[Keys.FIRST_LAUNCH_DETECTED] = true
        }
    }

    suspend fun updateScreenShapeOverride(override: ScreenShapeOverride) {
        context.readerDataStore.edit { prefs ->
            prefs[Keys.FIRST_LAUNCH_DETECTED] = true
            prefs[Keys.SCREEN_SHAPE_OVERRIDE] = override.id
        }
    }

    suspend fun updateBrowserMenuLayout(
        sizeDp: Float,
        offsetXDp: Float,
        offsetYDp: Float,
        markCalibrated: Boolean = true
    ) {
        context.readerDataStore.edit { prefs ->
            prefs[Keys.BROWSER_MENU_SIZE_DP] = sizeDp.coerceIn(MIN_BROWSER_MENU_SIZE, MAX_BROWSER_MENU_SIZE)
            prefs[Keys.BROWSER_MENU_OFFSET_X_DP] = offsetXDp.coerceIn(0f, 140f)
            prefs[Keys.BROWSER_MENU_OFFSET_Y_DP] = offsetYDp.coerceIn(0f, 140f)
            if (markCalibrated) {
                prefs[Keys.BROWSER_MENU_CALIBRATED] = true
            }
        }
    }

    suspend fun resetBrowserMenuCalibration() {
        context.readerDataStore.edit { it[Keys.BROWSER_MENU_CALIBRATED] = false }
    }

    suspend fun updateBrowserDefaultDesktop(desktop: Boolean) {
        context.readerDataStore.edit { it[Keys.BROWSER_DEFAULT_DESKTOP] = desktop }
    }

    suspend fun updateBrowserHomepage(url: String) {
        val clean = url.trim().ifBlank { "https://cn.bing.com/" }
        context.readerDataStore.edit { it[Keys.BROWSER_HOMEPAGE] = clean }
    }

    suspend fun updateManifestUrl(url: String) {
        val clean = url.trim().ifBlank { DEFAULT_UPDATE_MANIFEST_URL }
        context.readerDataStore.edit { it[Keys.UPDATE_MANIFEST_URL] = clean.take(512) }
    }

    suspend fun updateAutoCheckUpdates(enabled: Boolean) {
        context.readerDataStore.edit { it[Keys.AUTO_CHECK_UPDATES] = enabled }
    }

    suspend fun getUpdateManifestUrlSnapshot(): String {
        return settingsFlow.first().updateManifestUrl
    }

    /**
     * First-launch / upgrade migration from legacy v2.1.0 or older installs:
     * atomically writes [DEFAULT_UPDATE_MANIFEST_URL] into DataStore when missing or blank,
     * while preserving any user-configured custom update mirror untouched.
     */
    suspend fun ensureDefaultUpdateSourceMigrated(): Boolean {
        var wroteDefault = false
        context.readerDataStore.edit { prefs ->
            val alreadyMigrated = prefs[Keys.UPDATE_SOURCE_MIGRATED_V1] ?: false
            val storedUrl = prefs[Keys.UPDATE_MANIFEST_URL]
            val (resolvedUrl, shouldPersistDefault) = resolveMigratedUpdateManifestUrl(
                storedUrl = storedUrl,
                alreadyMigrated = alreadyMigrated
            )
            if (shouldPersistDefault) {
                prefs[Keys.UPDATE_MANIFEST_URL] = resolvedUrl
                if (prefs[Keys.AUTO_CHECK_UPDATES] == null) {
                    prefs[Keys.AUTO_CHECK_UPDATES] = true
                }
                wroteDefault = true
            }
            if (!alreadyMigrated) {
                prefs[Keys.UPDATE_SOURCE_MIGRATED_V1] = true
            }
        }
        return wroteDefault
    }

    suspend fun updateWebViewDownloadUrl(url: String) {
        context.readerDataStore.edit { it[Keys.WEBVIEW_DOWNLOAD_URL] = url.trim().take(512) }
    }

    suspend fun updateBrowserEngineMode(mode: BrowserEngineMode) {
        context.readerDataStore.edit { it[Keys.BROWSER_ENGINE_MODE] = mode.id }
    }

    suspend fun getWebViewDownloadUrlSnapshot(): String {
        return settingsFlow.first().webviewDownloadUrl
    }

    suspend fun getCustomLinkMemosSnapshot(): List<CustomLinkMemo> {
        return customLinkMemosFlow.first()
    }

    suspend fun addCustomLinkMemo(title: String, url: String, note: String = ""): CustomLinkMemo {
        val cleanUrl = url.trim()
        require(cleanUrl.isNotBlank()) { "请输入网址链接" }
        val cleanTitle = title.trim().ifBlank {
            cleanUrl.substringAfter("://").substringBefore('/').ifBlank { "自定义链接" }
        }
        val item = CustomLinkMemo(
            id = UUID.randomUUID().toString(),
            title = cleanTitle.take(64),
            url = cleanUrl.take(512),
            note = note.trim().take(240),
            createdAt = System.currentTimeMillis()
        )
        context.readerDataStore.edit { prefs ->
            val current = decodeLinkMemos(prefs[Keys.CUSTOM_LINK_MEMOS])
            val updated = (listOf(item) + current).take(120)
            prefs[Keys.CUSTOM_LINK_MEMOS] = gson.toJson(updated)
        }
        return item
    }

    suspend fun addCustomLinkMemosBatch(drafts: List<ParsedMemoDraft>): Int {
        val valid = drafts.filter { it.url.trim().isNotBlank() }
        if (valid.isEmpty()) return 0
        var insertedCount = 0
        context.readerDataStore.edit { prefs ->
            val current = decodeLinkMemos(prefs[Keys.CUSTOM_LINK_MEMOS])
            val existingUrlSet = current.map { it.url.trim().lowercase() }.toMutableSet()
            val now = System.currentTimeMillis()
            val toInsert = mutableListOf<CustomLinkMemo>()
            for ((idx, d) in valid.withIndex()) {
                val cleanUrl = d.url.trim().take(512)
                if (!existingUrlSet.add(cleanUrl.lowercase())) continue
                val cleanTitle = d.title.trim().ifBlank {
                    cleanUrl.substringAfter("://").substringBefore('/').ifBlank { "备忘链接" }
                }
                toInsert.add(
                    CustomLinkMemo(
                        id = UUID.randomUUID().toString(),
                        title = cleanTitle.take(64),
                        url = cleanUrl,
                        note = d.note.trim().take(240),
                        createdAt = now + idx
                    )
                )
            }
            insertedCount = toInsert.size
            if (toInsert.isNotEmpty()) {
                val merged = (toInsert + current).take(120)
                prefs[Keys.CUSTOM_LINK_MEMOS] = gson.toJson(merged)
            }
        }
        return insertedCount
    }

    suspend fun deleteCustomLinkMemo(id: String) {
        context.readerDataStore.edit { prefs ->
            val current = decodeLinkMemos(prefs[Keys.CUSTOM_LINK_MEMOS])
            val updated = current.filterNot { it.id == id }
            prefs[Keys.CUSTOM_LINK_MEMOS] = gson.toJson(updated)
        }
    }

    suspend fun updateBookSelectionWeights(original: Int, spinOff: Int, fanfic: Int) {
        context.readerDataStore.edit { prefs ->
            prefs[Keys.BOOK_WEIGHT_ORIGINAL] = original.coerceIn(0, 100)
            prefs[Keys.BOOK_WEIGHT_SPIN_OFF] = spinOff.coerceIn(0, 100)
            prefs[Keys.BOOK_WEIGHT_FANFIC] = fanfic.coerceIn(0, 100)
        }
    }

    suspend fun updateOnlineDownloadChapterCount(count: Int) {
        context.readerDataStore.edit { prefs ->
            prefs[Keys.ONLINE_DOWNLOAD_CHAPTER_COUNT] = count.coerceIn(0, MAX_ONLINE_DOWNLOAD_CHAPTERS)
        }
    }

    suspend fun updateRoundMarginMode(mode: RoundMarginMode) {
        context.readerDataStore.edit { prefs ->
            prefs[Keys.FIRST_LAUNCH_DETECTED] = true
            prefs[Keys.ROUND_MARGIN_MODE] = mode.id
        }
    }

    suspend fun updateAutoPreloadNextChapter(enabled: Boolean) {
        context.readerDataStore.edit { prefs ->
            prefs[Keys.AUTO_PRELOAD_NEXT_CHAPTER] = enabled
        }
    }

    suspend fun updateAutoPreloadChapterCount(count: Int) {
        context.readerDataStore.edit { prefs ->
            prefs[Keys.AUTO_PRELOAD_CHAPTER_COUNT] = count.coerceIn(MIN_AUTO_PRELOAD_CHAPTERS, MAX_AUTO_PRELOAD_CHAPTERS)
        }
    }
}
