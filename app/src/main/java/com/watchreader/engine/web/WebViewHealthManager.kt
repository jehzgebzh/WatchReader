package com.watchreader.engine.web

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.webkit.WebView
import com.google.gson.Gson
import com.watchreader.engine.download.DownloadControlHandle
import com.watchreader.engine.download.ResumableCheckpoint
import com.watchreader.engine.download.ResumableDownloadOutcome
import com.watchreader.engine.download.ResumableHttpDownloader
import com.watchreader.engine.update.ApkInstallerHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

sealed class WebViewHealthStatus {
    data object Unknown : WebViewHealthStatus()

    data class Available(
        val packageName: String,
        val versionName: String,
        val majorVersion: Int
    ) : WebViewHealthStatus()

    data class Outdated(
        val packageName: String,
        val versionName: String,
        val majorVersion: Int,
        val minRequiredMajor: Int
    ) : WebViewHealthStatus()

    data class Missing(
        val reason: String
    ) : WebViewHealthStatus()

    data class Unusable(
        val reason: String,
        val disabledPackageName: String? = null,
        val installedInactivePackage: String? = null,
        val isWhitelistBlocked: Boolean = false
    ) : WebViewHealthStatus()

    val isReady: Boolean get() = this is Available
    val needsAction: Boolean get() = this is Missing || this is Outdated || this is Unusable
}

enum class WebViewInstallStage {
    IDLE,
    SYSTEM_STORE_OPENED,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    NEEDS_INSTALL_PERMISSION,
    WAITING_INSTALL_CONFIRM,
    INSTALLED,
    FAILED,
    DECLINED
}

enum class LocalWebViewApkDecision {
    USE_EXISTING_VALID,
    DELETE_AND_REDOWNLOAD,
    RESUME_PARTIAL,
    FRESH_DOWNLOAD
}

data class WebViewInstallProgress(
    val stage: WebViewInstallStage = WebViewInstallStage.IDLE,
    val percent: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val message: String = "",
    val errorReason: String? = null,
    val hasCachedApk: Boolean = false,
    val hasPartialDownload: Boolean = false,
    val exportedApkPath: String? = null,
    // v2.5.0 autonomous service & self-healing state
    val serviceRunning: Boolean = false,
    val autoHealAttempt: Int = 0,
    val lastActionLog: String = "",
    val cachedApkInfo: String = "",
    val activeSourceUrl: String = ""
)

data class SystemInstallEntryResult(
    val launched: Boolean,
    val message: String
)

internal data class AutonomousHealTestResult(
    val success: Boolean,
    val usedExistingValid: Boolean,
    val deletedCorruptSource: Boolean,
    val finalFile: File?,
    val chosenUrl: String,
    val actionLog: List<String>,
    val errorReason: String? = null
)

/**
 * Centralized WebView health detection, autonomous self-healing download service controller,
 * HTTP Range pause/resume checkpoint recovery, Huawei-resilient multi-tier installer,
 * manual APK export, and safe plain-text fallback signaling.
 */
object WebViewHealthManager {

    const val MIN_RECOMMENDED_MAJOR_VERSION = 80
    const val MAX_AUTO_HEAL_ATTEMPTS = 2
    private const val WEBVIEW_INSTALLER_DIR = "apk_installer"
    private const val LEGACY_CACHE_DIR = "webview_installer"
    private const val WEBVIEW_APK_NAME = "SystemWebView.apk"
    private const val WEBVIEW_PART_NAME = "$WEBVIEW_APK_NAME.part"
    private const val WEBVIEW_META_NAME = "$WEBVIEW_APK_NAME.meta.json"
    private const val WEBVIEW_VERIFIED_NAME = "$WEBVIEW_APK_NAME.verified"
    private const val MIN_VALID_APK_BYTES = 512L * 1024L // 512 KB sanity floor
    private const val MIN_FREE_SPACE_BYTES = 120L * 1024L * 1024L // 120 MB free floor

    private const val BROMITE_BASE = "https://github.com/bromite/bromite/releases/latest/download"
    private const val CROMITE_BASE = "https://github.com/uazo/cromite/releases/latest/download"

    private val gson = Gson()
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _statusFlow = MutableStateFlow<WebViewHealthStatus>(WebViewHealthStatus.Unknown)
    val statusFlow: StateFlow<WebViewHealthStatus> = _statusFlow.asStateFlow()

    private val _installProgressFlow = MutableStateFlow(WebViewInstallProgress())
    val installProgressFlow: StateFlow<WebViewInstallProgress> = _installProgressFlow.asStateFlow()

    @Volatile
    private var activeDownloadJob: Job? = null

    @Volatile
    private var activeControlHandle: DownloadControlHandle? = null

    @Volatile
    private var pendingInstallApk: File? = null

    @Volatile
    private var lastInstallLaunchMs: Long = 0L

    @Volatile
    private var lastOverrideMirrorUrl: String? = null

    @Volatile
    private var lastDownloadedSourceUrl: String = ""

    private val autoHealCounter = AtomicInteger(0)
    private val failedInstallSourceUrls = CopyOnWriteArraySet<String>()
    private val runtimeInitFailure = AtomicReference<Pair<String, String>?>(null) // (providerKey, reason)

    fun parseMajorVersion(versionName: String?): Int {
        val raw = versionName?.trim().orEmpty()
        if (raw.isEmpty()) return 0
        val leadingDigits = Regex("""^(\d+)""").find(raw)?.groupValues?.getOrNull(1)
        return leadingDigits?.toIntOrNull() ?: 0
    }

    fun evaluatePackage(
        packageName: String?,
        versionName: String?,
        minMajor: Int = MIN_RECOMMENDED_MAJOR_VERSION
    ): WebViewHealthStatus {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) {
            return WebViewHealthStatus.Missing("当前手表未检测到系统 WebView 组件")
        }
        val ver = versionName?.trim().orEmpty().ifBlank { "未知版本" }
        val major = parseMajorVersion(ver)
        return when {
            major <= 0 -> WebViewHealthStatus.Available(pkg, ver, 0)
            major < minMajor -> WebViewHealthStatus.Outdated(pkg, ver, major, minMajor)
            else -> WebViewHealthStatus.Available(pkg, ver, major)
        }
    }

    /**
     * Pure decision engine for autonomous WebView self-healing:
     * - Local APK exists and passes validation -> USE_EXISTING_VALID (install directly).
     * - Local APK exists but is corrupt/unusable -> DELETE_AND_REDOWNLOAD.
     * - Partial `.part` exists -> RESUME_PARTIAL (HTTP Range 206).
     * - Otherwise -> FRESH_DOWNLOAD.
     */
    fun evaluateLocalApkAndDecide(
        finalApk: File,
        partFile: File,
        isApkValid: (File) -> Boolean
    ): LocalWebViewApkDecision {
        if (finalApk.exists()) {
            return if (isApkValid(finalApk)) {
                LocalWebViewApkDecision.USE_EXISTING_VALID
            } else {
                LocalWebViewApkDecision.DELETE_AND_REDOWNLOAD
            }
        }
        if (partFile.exists() && partFile.length() > 0L) {
            return LocalWebViewApkDecision.RESUME_PARTIAL
        }
        return LocalWebViewApkDecision.FRESH_DOWNLOAD
    }

    /**
     * Pure rule deciding whether a PackageInstaller failure indicates an unusable/corrupt APK
     * that should trigger automatic source-file deletion + redownload-and-install.
     * User cancellation (ABORTED), low storage (STORAGE), and ROM popup blocks (BLOCKED) never
     * blindly wipe and loop.
     */
    fun shouldAutoHealOnInstallFailure(status: Int, currentAttempt: Int): Boolean {
        if (currentAttempt >= MAX_AUTO_HEAL_ATTEMPTS) return false
        return status == PackageInstaller.STATUS_FAILURE_INVALID ||
            status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ||
            status == PackageInstaller.STATUS_FAILURE_CONFLICT
    }

    fun resolveDownloadAssetForAbis(supportedAbis: Array<String>): Pair<String, String> {
        for (abi in supportedAbis) {
            when (abi.lowercase()) {
                "arm64-v8a" -> return "arm64-v8a" to "$BROMITE_BASE/arm64_SystemWebView.apk"
                "armeabi-v7a", "armeabi" -> return "armeabi-v7a" to "$BROMITE_BASE/arm_SystemWebView.apk"
                "x86_64", "x86" -> return abi.lowercase() to "$BROMITE_BASE/x86_SystemWebView.apk"
            }
        }
        return "armeabi-v7a" to "$BROMITE_BASE/arm_SystemWebView.apk"
    }

    internal fun resolveFallbackDownloadUrl(abiLabel: String): String? {
        return if (abiLabel == "arm64-v8a") "$CROMITE_BASE/arm64_SystemWebView.apk" else null
    }

    fun resolveCustomMirrorUrl(rawTemplate: String?, supportedAbis: Array<String>): String? {
        val trimmed = rawTemplate?.trim().orEmpty()
        if (!(trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true))) {
            return null
        }
        val (abiFull, _) = resolveDownloadAssetForAbis(supportedAbis)
        val abiShort = when (abiFull) {
            "arm64-v8a" -> "arm64"
            "armeabi-v7a" -> "arm"
            else -> "x86"
        }
        return trimmed
            .replace("{abi}", abiShort, ignoreCase = true)
            .replace("{abiFull}", abiFull, ignoreCase = true)
    }

    private fun resolveInstallerDir(context: Context): File {
        return File(context.filesDir, WEBVIEW_INSTALLER_DIR).apply { mkdirs() }
    }

    private fun resolveInstallerApkFile(context: Context): File = File(resolveInstallerDir(context), WEBVIEW_APK_NAME)
    private fun resolvePartFile(context: Context): File = File(resolveInstallerDir(context), WEBVIEW_PART_NAME)
    private fun resolveMetaFile(context: Context): File = File(resolveInstallerDir(context), WEBVIEW_META_NAME)
    private fun resolveVerifiedFile(context: Context): File = File(resolveInstallerDir(context), WEBVIEW_VERIFIED_NAME)

    internal fun readCheckpoint(metaFile: File, partFile: File): ResumableCheckpoint? {
        if (!partFile.exists() || partFile.length() <= 0L) return null
        val parsed = if (metaFile.exists()) {
            runCatching {
                gson.fromJson(metaFile.readText(StandardCharsets.UTF_8), ResumableCheckpoint::class.java)
            }.getOrNull()
        } else null
        val len = partFile.length()
        return (parsed ?: ResumableCheckpoint()).copy(downloadedBytes = len)
    }

    internal fun writeCheckpoint(metaFile: File, checkpoint: ResumableCheckpoint) {
        runCatching {
            metaFile.parentFile?.mkdirs()
            metaFile.writeText(gson.toJson(checkpoint), StandardCharsets.UTF_8)
        }
    }

    private fun clearPartialFiles(context: Context) {
        runCatching { resolvePartFile(context).delete() }
        runCatching { resolveMetaFile(context).delete() }
        runCatching { resolveVerifiedFile(context).delete() }
    }

    /**
     * Deletes all local downloaded WebView source files (complete APK + partial temp + checkpoint).
     */
    fun deleteLocalSourceFiles(context: Context) {
        val appCtx = context.applicationContext
        pendingInstallApk = null
        runCatching { resolveInstallerApkFile(appCtx).delete() }
        clearPartialFiles(appCtx)
        runCatching { File(appCtx.cacheDir, LEGACY_CACHE_DIR).deleteRecursively() }
        _installProgressFlow.value = _installProgressFlow.value.copy(
            hasCachedApk = false,
            hasPartialDownload = false,
            cachedApkInfo = "",
            downloadedBytes = 0L,
            percent = 0
        )
    }

    fun getCachedApkIfValid(context: Context): File? {
        val appCtx = context.applicationContext
        val candidate = resolveInstallerApkFile(appCtx)
        if (!candidate.exists() || candidate.length() < MIN_VALID_APK_BYTES) {
            pendingInstallApk = null
            return null
        }
        val check = ApkInstallerHelper.inspectApkCompatibility(appCtx, candidate, MIN_VALID_APK_BYTES)
        return if (check.valid) {
            pendingInstallApk = candidate
            candidate
        } else {
            null
        }
    }

    private fun describeCachedApk(context: Context): Pair<Boolean, String> {
        val appCtx = context.applicationContext
        val file = resolveInstallerApkFile(appCtx)
        if (!file.exists()) return false to ""
        val check = ApkInstallerHelper.inspectApkCompatibility(appCtx, file, MIN_VALID_APK_BYTES)
        return if (check.valid) {
            val verPart = if (check.versionName.isNotBlank()) " v${check.versionName}" else ""
            true to "${check.packageName}$verPart · ${formatMb(file.length())} · 校验可用"
        } else {
            false to "本地安装包不可用（${check.errorReason ?: "文件损坏"}），启动服务将自动删源重下"
        }
    }

    internal data class InstalledProviderCandidate(
        val packageName: String,
        val versionName: String,
        val enabled: Boolean
    )

    private val THIRD_PARTY_UNWHITELISTED_WEBVIEWS = setOf(
        "org.bromite.webview",
        "org.cromite.webview"
    )

    /**
     * Records a real runtime failure when instantiating `android.webkit.WebView(context)` so that
     * even on modified ROMs where `WebView.getCurrentWebViewPackage()` falsely reports a package,
     * WatchReader immediately corrects its global health status and never loops in false-positive
     * "Available" state. Automatically clears if the active provider package/version later changes.
     */
    fun reportRuntimeWebViewFailure(error: Throwable?) {
        val cur = _statusFlow.value
        val providerKey = when (cur) {
            is WebViewHealthStatus.Available -> "${cur.packageName}@${cur.versionName}"
            is WebViewHealthStatus.Outdated -> "${cur.packageName}@${cur.versionName}"
            else -> ""
        }
        val errDetail = error?.message?.trim()?.take(80).orEmpty().ifBlank {
            error?.javaClass?.simpleName ?: "系统 WebView 引擎初始化失败"
        }
        if (providerKey.isNotBlank()) {
            runtimeInitFailure.set(providerKey to errDetail)
        }
        _statusFlow.value = WebViewHealthStatus.Unusable(
            reason = "系统 WebView 实际初始化失败（$errDetail），已自动切换「无 WebView 极速网页模式」",
            installedInactivePackage = (cur as? WebViewHealthStatus.Available)?.packageName,
            isWhitelistBlocked = true
        )
    }

    internal fun clearRuntimeWebViewFailureForTest() {
        runtimeInitFailure.set(null)
    }

    /**
     * Pure JVM-testable provider health resolver that eliminates HarmonyOS 4 / Android 10+ false
     * positives:
     * - On API 26+, Android's `WebViewUpdateService` only activates whitelisted providers reported
     *   by `WebView.getCurrentWebViewPackage()`. If that returns null, a third-party APK such as
     *   `org.bromite.webview` may be installed on disk yet remain completely unusable by
     *   `android.webkit.WebView`!
     * - If a provider previously crashed during real `WebView(context)` instantiation and its
     *   package+version has not changed, keep reporting `Unusable` instead of false `Available`.
     * - On API 24-25 (Android 7.x), `getCurrentWebViewPackage()` does not exist, so enabled
     *   system/Chrome packages are probed directly.
     */
    internal fun evaluateProviderState(
        sdkInt: Int,
        activePackageName: String?,
        activeVersionName: String?,
        installedCandidates: List<InstalledProviderCandidate>,
        isHuaweiOrHonor: Boolean = false,
        priorRuntimeFailure: Pair<String, String>? = null
    ): WebViewHealthStatus {
        if (!activePackageName.isNullOrBlank()) {
            val activeKey = "$activePackageName@${activeVersionName.orEmpty().ifBlank { "未知版本" }}"
            if (priorRuntimeFailure != null && priorRuntimeFailure.first == activeKey) {
                return WebViewHealthStatus.Unusable(
                    reason = "系统虽报告 $activePackageName，但实际初始化 WebView 失败（${priorRuntimeFailure.second}）；已启用「无 WebView 极速网页模式」",
                    installedInactivePackage = activePackageName,
                    isWhitelistBlocked = true
                )
            }
            return evaluatePackage(activePackageName, activeVersionName)
        }

        // Check if a built-in system WebView is installed but disabled first
        val disabledSystem = installedCandidates.firstOrNull {
            !it.enabled && it.packageName.lowercase() !in THIRD_PARTY_UNWHITELISTED_WEBVIEWS
        }
        if (disabledSystem != null) {
            return WebViewHealthStatus.Unusable(
                reason = "系统 WebView（${disabledSystem.packageName}）已被禁用，点下方「启用预装系统 WebView」打开系统应用详情启用即可",
                disabledPackageName = disabledSystem.packageName
            )
        }

        if (sdkInt >= Build.VERSION_CODES.O) {
            // API 26+: WebView.getCurrentWebViewPackage() == null means NO provider is activated!
            val inactiveInstalled = installedCandidates.firstOrNull { it.enabled }
            if (inactiveInstalled != null) {
                val pkg = inactiveInstalled.packageName
                val ver = inactiveInstalled.versionName.ifBlank { "未知版本" }
                val isThirdParty = pkg.lowercase() in THIRD_PARTY_UNWHITELISTED_WEBVIEWS
                val sysLabel = if (isHuaweiOrHonor) "华为/鸿蒙系统" else "当前系统"
                val reason = if (isThirdParty) {
                    "已安装 $pkg ($ver)，但${sysLabel} WebView 白名单未激活该第三方包，系统 WebView 仍无法加载；可尝试切换「系统 WebView 实现」或直接使用「无 WebView 极速网页模式」"
                } else {
                    "检测到 $pkg ($ver) 已安装，但系统当前未将其激活为有效 WebView 实现；请打开「系统 WebView 实现」切换，或直接使用「无 WebView 极速网页模式」"
                }
                return WebViewHealthStatus.Unusable(
                    reason = reason,
                    installedInactivePackage = pkg,
                    isWhitelistBlocked = true
                )
            }
            return WebViewHealthStatus.Missing("当前手表未安装且未激活系统 WebView 组件")
        }

        // Android 7.0 / 7.1 (API 24-25) fallback
        val enabledCompat = installedCandidates.firstOrNull { it.enabled }
        return if (enabledCompat != null) {
            val compatKey = "${enabledCompat.packageName}@${enabledCompat.versionName.ifBlank { "未知版本" }}"
            if (priorRuntimeFailure != null && priorRuntimeFailure.first == compatKey) {
                WebViewHealthStatus.Unusable(
                    reason = "Android 7 检测到 ${enabledCompat.packageName}，但实际初始化 WebView 失败（${priorRuntimeFailure.second}）；已自动切换至自带原生浏览器",
                    installedInactivePackage = enabledCompat.packageName,
                    isWhitelistBlocked = true
                )
            } else {
                evaluatePackage(enabledCompat.packageName, enabledCompat.versionName)
            }
        } else {
            WebViewHealthStatus.Missing("当前手表未安装系统 WebView 组件")
        }
    }

    suspend fun inspectAsync(context: Context): WebViewHealthStatus = withContext(Dispatchers.IO) {
        inspect(context.applicationContext)
    }

    fun inspect(context: Context): WebViewHealthStatus {
        val evaluated = runCatching {
            // WebView.getCurrentWebViewPackage() requires API 26 (Android 8.0);
            // Android 7.0 / 7.1 (API 24-25) safely probes installed WebView & Chrome providers via PackageManager.
            val activePkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { WebView.getCurrentWebViewPackage() }.getOrNull()
            } else {
                null
            }
            val installedCandidates = if (activePkgInfo != null) {
                emptyList()
            } else {
                val candidates = listOf(
                    "com.huawei.webview",
                    "com.huawei.webview.beta",
                    "com.google.android.webview",
                    "com.android.chrome",
                    "com.android.webview",
                    "com.heytap.webview",
                    "com.oppo.webview",
                    "org.bromite.webview",
                    "org.cromite.webview"
                )
                val pm = context.packageManager
                buildList {
                    for (cand in candidates) {
                        val info = runCatching {
                            @Suppress("DEPRECATION")
                            pm.getPackageInfo(cand, 0)
                        }.getOrNull() ?: continue
                        val enabled = runCatching {
                            val state = pm.getApplicationEnabledSetting(cand)
                            state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
                                state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                        }.getOrDefault(true)
                        add(
                            InstalledProviderCandidate(
                                packageName = info.packageName,
                                versionName = info.versionName.orEmpty(),
                                enabled = enabled
                            )
                        )
                    }
                }
            }
            val failureRecord = runtimeInitFailure.get()
            val evaluatedResult = evaluateProviderState(
                sdkInt = Build.VERSION.SDK_INT,
                activePackageName = activePkgInfo?.packageName,
                activeVersionName = activePkgInfo?.versionName,
                installedCandidates = installedCandidates,
                isHuaweiOrHonor = ApkInstallerHelper.isHuaweiOrHonorDevice(),
                priorRuntimeFailure = failureRecord
            )
            // If system upgraded/switched to a different active WebView provider, clear stale runtime failure
            if (evaluatedResult.isReady && failureRecord != null) {
                runtimeInitFailure.set(null)
            }
            evaluatedResult
        }.getOrElse { err ->
            WebViewHealthStatus.Unusable("检测 WebView 异常：${err.message ?: err.javaClass.simpleName}")
        }

        _statusFlow.value = evaluated
        val (hasValidCached, cachedInfo) = describeCachedApk(context)
        val restoredCheckpoint = if (activeDownloadJob?.isActive != true) {
            readCheckpoint(resolveMetaFile(context), resolvePartFile(context))
        } else null
        val hasPartial = restoredCheckpoint != null && restoredCheckpoint.downloadedBytes > 0L
        val cur = _installProgressFlow.value

        if (evaluated.isReady) {
            if (cur.stage == WebViewInstallStage.WAITING_INSTALL_CONFIRM ||
                cur.stage == WebViewInstallStage.SYSTEM_STORE_OPENED ||
                cur.stage == WebViewInstallStage.NEEDS_INSTALL_PERMISSION ||
                cur.stage == WebViewInstallStage.FAILED ||
                cur.stage == WebViewInstallStage.PAUSED
            ) {
                cleanupCachedApk(context)
                autoHealCounter.set(0)
                failedInstallSourceUrls.clear()
                _installProgressFlow.value = WebViewInstallProgress(
                    stage = WebViewInstallStage.INSTALLED,
                    percent = 100,
                    message = "WebView 已就绪，组件已自动恢复",
                    lastActionLog = "系统 WebView 校验通过并生效",
                    hasCachedApk = false,
                    hasPartialDownload = false
                )
            } else if (cur.hasCachedApk != hasValidCached || cur.cachedApkInfo != cachedInfo) {
                _installProgressFlow.value = cur.copy(
                    hasCachedApk = hasValidCached,
                    cachedApkInfo = cachedInfo,
                    hasPartialDownload = hasPartial
                )
            }
        } else if (cur.stage == WebViewInstallStage.IDLE && hasPartial && !hasValidCached) {
            val pct = if (restoredCheckpoint.totalBytes > 0L) {
                ((restoredCheckpoint.downloadedBytes * 100L) / restoredCheckpoint.totalBytes).toInt().coerceIn(0, 100)
            } else 0
            val progressText = if (restoredCheckpoint.totalBytes > 0L) {
                "检测到上次未完成的 WebView 下载：$pct% (${formatMb(restoredCheckpoint.downloadedBytes)} / ${formatMb(restoredCheckpoint.totalBytes)})，可继续断点续传"
            } else {
                "检测到上次未完成的 WebView 下载（已保存 ${formatMb(restoredCheckpoint.downloadedBytes)}），可继续断点续传"
            }
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.PAUSED,
                percent = pct,
                downloadedBytes = restoredCheckpoint.downloadedBytes,
                totalBytes = restoredCheckpoint.totalBytes,
                message = progressText,
                hasCachedApk = false,
                hasPartialDownload = true,
                cachedApkInfo = cachedInfo
            )
        } else if (cur.hasCachedApk != hasValidCached || cur.hasPartialDownload != hasPartial || cur.cachedApkInfo != cachedInfo) {
            _installProgressFlow.value = cur.copy(
                hasCachedApk = hasValidCached,
                hasPartialDownload = hasPartial,
                cachedApkInfo = cachedInfo
            )
        }
        return evaluated
    }

    /**
     * Called by [ApkInstallerHelper] when PackageInstaller.Session finishes asynchronously.
     * Runs on [downloadScope] (`Dispatchers.IO`) so BroadcastReceiver.onReceive NEVER blocks the
     * main thread with PackageManager IPC or APK disk inspection.
     */
    fun onSessionInstallCallback(context: Context, event: ApkInstallerHelper.ApkInstallCallbackEvent) {
        val appCtx = context.applicationContext
        downloadScope.launch {
            if (event.isSuccess) {
                val status = inspect(appCtx)
                autoHealCounter.set(0)
                failedInstallSourceUrls.clear()
                if (status.isReady) {
                    cleanupCachedApk(appCtx)
                    _installProgressFlow.value = WebViewInstallProgress(
                        stage = WebViewInstallStage.INSTALLED,
                        percent = 100,
                        message = "WebView 安装成功，组件已自动恢复",
                        lastActionLog = "应用内流式安装成功",
                        hasCachedApk = false,
                        hasPartialDownload = false,
                        serviceRunning = false
                    )
                } else {
                    val (hasValid, info) = describeCachedApk(appCtx)
                    val inactiveReason = (status as? WebViewHealthStatus.Unusable)
                        ?.takeIf { it.isWhitelistBlocked }
                        ?.reason
                    _installProgressFlow.value = WebViewInstallProgress(
                        stage = if (inactiveReason != null) WebViewInstallStage.FAILED else WebViewInstallStage.SYSTEM_STORE_OPENED,
                        percent = 100,
                        message = if (inactiveReason != null) {
                            "安装包（${event.packageName.ifBlank { "SystemWebView" }}）已安装，但系统白名单未激活（可直接使用无 WebView 极速模式）"
                        } else {
                            "安装包（${event.packageName.ifBlank { "SystemWebView" }}）已安装完成；若仍未生效请点「重新检测」或前往系统 WebView 设置切换"
                        },
                        errorReason = inactiveReason,
                        lastActionLog = if (inactiveReason != null) "已安装但未被系统 WebView 白名单激活" else "APK 已安装，等待系统切换启用",
                        hasCachedApk = hasValid,
                        cachedApkInfo = info,
                        serviceRunning = false
                    )
                }
                return@launch
            }

            // Autonomous self-healing: if the downloaded APK itself proved unusable/corrupt/incompatible,
            // automatically delete the bad source file and re-download + reinstall!
            val currentAttempt = autoHealCounter.get()
            if (shouldAutoHealOnInstallFailure(event.status, currentAttempt)) {
                val nextAttempt = autoHealCounter.incrementAndGet()
                if (lastDownloadedSourceUrl.isNotBlank()) {
                    failedInstallSourceUrls.add(lastDownloadedSourceUrl)
                }
                deleteLocalSourceFiles(appCtx)
                val healLog = "安装包不可用（${event.readableMessage}）→ 已自动删除损坏源文件，开始第 $nextAttempt/$MAX_AUTO_HEAL_ATTEMPTS 次重新下载安装"
                _installProgressFlow.value = _installProgressFlow.value.copy(
                    stage = WebViewInstallStage.DOWNLOADING,
                    percent = 0,
                    message = healLog,
                    errorReason = null,
                    autoHealAttempt = nextAttempt,
                    lastActionLog = healLog,
                    hasCachedApk = false,
                    hasPartialDownload = false
                )
                withContext(Dispatchers.Main) {
                    WebViewDownloadService.startAutonomous(
                        context = appCtx,
                        overrideDownloadUrl = lastOverrideMirrorUrl,
                        forceRedownload = true
                    )
                }
                return@launch
            }

            val (hasValid, info) = describeCachedApk(appCtx)
            _installProgressFlow.value = _installProgressFlow.value.copy(
                stage = WebViewInstallStage.FAILED,
                message = "应用内流式安装未成功（可切换安装通道或删源重下）",
                errorReason = event.readableMessage,
                lastActionLog = "安装失败：${event.readableMessage}",
                hasCachedApk = hasValid,
                cachedApkInfo = info,
                serviceRunning = false
            )
        }
    }

    suspend fun onResumeCheckAndRecoverAsync(context: Context): WebViewHealthStatus =
        withContext(Dispatchers.IO) { onResumeCheckAndRecover(context.applicationContext) }

    fun onResumeCheckAndRecover(context: Context): WebViewHealthStatus {
        val status = inspect(context)
        if (status.isReady) {
            return status
        }
        val cur = _installProgressFlow.value
        val apk = getCachedApkIfValid(context)
        if (cur.stage == WebViewInstallStage.NEEDS_INSTALL_PERMISSION && apk != null) {
            if (canInstallPackages(context)) {
                launchApkInstaller(context, apk, ApkInstallerHelper.InstallStrategy.AUTO)
            } else {
                val readablePath = cur.exportedApkPath?.takeIf { it.isNotBlank() }
                    ?: ApkInstallerHelper.ensureReadableLocalApkPath(context, apk, WEBVIEW_APK_NAME)
                val guidance = ApkInstallerHelper.buildNoInstallPermissionGuidance(
                    localApkPath = readablePath,
                    isHuaweiOrHonor = ApkInstallerHelper.isHuaweiOrHonorDevice(),
                    hasDedicatedSettingsUi = ApkInstallerHelper.hasDedicatedUnknownSourcesSettings(context)
                )
                _installProgressFlow.value = cur.copy(
                    stage = WebViewInstallStage.NEEDS_INSTALL_PERMISSION,
                    exportedApkPath = readablePath,
                    message = "无未知来源安装权限，本地 APK 路径：$readablePath",
                    errorReason = guidance,
                    hasCachedApk = true
                )
            }
        } else if (cur.stage == WebViewInstallStage.WAITING_INSTALL_CONFIRM &&
            System.currentTimeMillis() - lastInstallLaunchMs > 2500L
        ) {
            val readablePath = cur.exportedApkPath?.takeIf { it.isNotBlank() }
                ?: apk?.let { ApkInstallerHelper.ensureReadableLocalApkPath(context, it, WEBVIEW_APK_NAME) }
            val inactiveNote = (status as? WebViewHealthStatus.Unusable)
                ?.takeIf { it.isWhitelistBlocked }
                ?.reason
            _installProgressFlow.value = cur.copy(
                stage = WebViewInstallStage.FAILED,
                exportedApkPath = readablePath,
                message = if (inactiveNote != null) {
                    "已安装第三方包但系统未激活（可直接使用无 WebView 极速模式）"
                } else {
                    "尚未检测到系统 WebView 生效（安装包已保留，免重下）"
                },
                errorReason = inactiveNote
                    ?: "若未弹出系统安装框或华为手表拦截了本次通道，本地 APK 路径：${readablePath ?: "Download/WatchReader/$WEBVIEW_APK_NAME"}",
                hasCachedApk = apk != null
            )
        }
        return status
    }

    /**
     * Tries to open Android's system "WebView implementation" picker (`ACTION_WEBVIEW_SETTINGS`)
     * so users who installed a WebView package can check whether the ROM allows activating it.
     */
    fun tryOpenWebViewImplementationSettings(context: Context): SystemInstallEntryResult {
        val intent = Intent("android.settings.WEBVIEW_SETTINGS").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val opened = runCatching {
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                true
            } else {
                false
            }
        }.getOrDefault(false)
        return if (opened) {
            SystemInstallEntryResult(true, "已打开系统「WebView 实现」设置，请切换可用实现后返回")
        } else {
            SystemInstallEntryResult(false, "当前鸿蒙/手表系统未开放「WebView 实现」切换页，请直接使用「无 WebView 极速网页模式」")
        }
    }

    fun markUserDeclined() {
        pauseDownload()
        _installProgressFlow.value = _installProgressFlow.value.copy(
            stage = WebViewInstallStage.DECLINED,
            message = "已切换为纯文本展示与复制模式（可随时进入 WebView 独立页下载安装）"
        )
    }

    fun resetInstallState() {
        _installProgressFlow.value = _installProgressFlow.value.copy(
            stage = if (_installProgressFlow.value.hasPartialDownload) WebViewInstallStage.PAUSED else WebViewInstallStage.IDLE,
            errorReason = null
        )
    }

    fun pauseDownload(): Boolean {
        val handle = activeControlHandle ?: return false
        handle.requestPause()
        return true
    }

    fun cancelDownload(context: Context? = null) {
        activeControlHandle?.requestCancel()
        activeControlHandle = null
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        autoHealCounter.set(0)
        if (context != null) {
            clearPartialFiles(context.applicationContext)
        }
        _installProgressFlow.value = _installProgressFlow.value.copy(
            stage = WebViewInstallStage.IDLE,
            percent = 0,
            downloadedBytes = 0L,
            totalBytes = -1L,
            message = "已取消下载并清理临时文件",
            errorReason = null,
            hasPartialDownload = false,
            serviceRunning = false
        )
    }

    fun tryOpenSystemWebViewInstallEntry(context: Context): SystemInstallEntryResult {
        val currentStatus = _statusFlow.value
        if (currentStatus is WebViewHealthStatus.Unusable && !currentStatus.disabledPackageName.isNullOrBlank()) {
            if (ApkInstallerHelper.openAppDetailsSettings(context, currentStatus.disabledPackageName)) {
                _installProgressFlow.value = _installProgressFlow.value.copy(
                    stage = WebViewInstallStage.SYSTEM_STORE_OPENED,
                    message = "已打开预装 WebView（${currentStatus.disabledPackageName}）应用信息，请点击「启用」后返回",
                    errorReason = null
                )
                return SystemInstallEntryResult(true, "已打开预装 WebView 启用页面")
            }
        }

        val pm = context.packageManager
        val isHuawei = ApkInstallerHelper.isHuaweiOrHonorDevice()

        val candidates = buildList {
            if (isHuawei) {
                add("华为应用市场 WebView" to Intent(Intent.ACTION_VIEW, Uri.parse("appmarket://details?id=com.huawei.webview")))
                add("应用商店华为 WebView" to Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.huawei.webview")))
            }
            add("应用商店 WebView 页面" to Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.webview")))
            add("系统 WebView 实现设置" to Intent("android.settings.WEBVIEW_SETTINGS"))
            add("应用商店搜索 WebView" to Intent(Intent.ACTION_VIEW, Uri.parse("market://search?q=WebView")))
        }

        for ((label, intent) in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = runCatching { intent.resolveActivity(pm) }.getOrNull()
            if (resolved != null) {
                val started = runCatching {
                    context.startActivity(intent)
                    true
                }.getOrDefault(false)
                if (started) {
                    _installProgressFlow.value = _installProgressFlow.value.copy(
                        stage = WebViewInstallStage.SYSTEM_STORE_OPENED,
                        message = "已打开「$label」，完成安装/启用后返回本页将自动恢复",
                        errorReason = null
                    )
                    return SystemInstallEntryResult(true, "已打开$label")
                }
            }
        }
        return SystemInstallEntryResult(false, "当前手表无系统应用商店入口，将改用自主服务下载安装")
    }

    /**
     * Entry invoked by [WebViewDownloadService] to run the autonomous check -> reuse-if-valid /
     * delete-if-corrupt -> download -> verify -> install workflow in the background.
     */
    internal fun runAutonomousFromService(
        context: Context,
        overrideDownloadUrl: String? = null,
        forceRedownload: Boolean = false,
        strategy: ApkInstallerHelper.InstallStrategy = ApkInstallerHelper.InstallStrategy.AUTO,
        onFinished: () -> Unit = {}
    ) {
        val appCtx = context.applicationContext
        lastOverrideMirrorUrl = overrideDownloadUrl?.trim()?.ifBlank { null }
        if (activeDownloadJob?.isActive == true) {
            return
        }
        activeDownloadJob = downloadScope.launch {
            _installProgressFlow.value = _installProgressFlow.value.copy(serviceRunning = true)
            try {
                if (forceRedownload) {
                    deleteLocalSourceFiles(appCtx)
                    _installProgressFlow.value = _installProgressFlow.value.copy(
                        lastActionLog = "已删除旧源文件，准备重新下载并安装",
                        serviceRunning = true
                    )
                }
                downloadAndInstallWebView(
                    context = appCtx,
                    overrideDownloadUrl = overrideDownloadUrl,
                    strategy = strategy,
                    skipReuseCheck = forceRedownload
                )
            } finally {
                _installProgressFlow.value = _installProgressFlow.value.copy(serviceRunning = false)
                onFinished()
            }
        }
    }

    fun startDownloadAndInstall(
        context: Context,
        overrideDownloadUrl: String? = null,
        strategy: ApkInstallerHelper.InstallStrategy = ApkInstallerHelper.InstallStrategy.AUTO
    ) {
        autoHealCounter.set(0)
        failedInstallSourceUrls.clear()
        WebViewDownloadService.startAutonomous(
            context = context,
            overrideDownloadUrl = overrideDownloadUrl,
            forceRedownload = false
        )
    }

    fun forceDeleteAndRedownload(
        context: Context,
        overrideDownloadUrl: String? = null
    ) {
        autoHealCounter.set(0)
        failedInstallSourceUrls.clear()
        cancelDownload(context)
        WebViewDownloadService.startAutonomous(
            context = context,
            overrideDownloadUrl = overrideDownloadUrl,
            forceRedownload = true
        )
    }

    fun retryInstallCachedApk(
        context: Context,
        strategy: ApkInstallerHelper.InstallStrategy = ApkInstallerHelper.InstallStrategy.AUTO
    ): Boolean {
        val appCtx = context.applicationContext
        val rawFile = resolveInstallerApkFile(appCtx)
        if (!rawFile.exists()) return false
        val check = ApkInstallerHelper.inspectApkCompatibility(appCtx, rawFile, MIN_VALID_APK_BYTES)
        if (!check.valid) {
            // Corrupt/unusable local APK -> automatically delete & trigger redownload-and-install!
            deleteLocalSourceFiles(appCtx)
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.DOWNLOADING,
                percent = 0,
                message = "检测到本地安装包不可用（${check.errorReason ?: "包体损坏"}），已自动删除源文件并重新下载安装",
                lastActionLog = "本地包校验失败，自动删源重下",
                hasCachedApk = false
            )
            WebViewDownloadService.startAutonomous(
                context = appCtx,
                overrideDownloadUrl = lastOverrideMirrorUrl,
                forceRedownload = true
            )
            return true
        }
        ensurePermissionAndLaunchInstall(appCtx, rawFile, strategy)
        return true
    }

    suspend fun retryInstallCachedApkAsync(
        context: Context,
        strategy: ApkInstallerHelper.InstallStrategy
    ): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val rawFile = resolveInstallerApkFile(appCtx)
        if (!rawFile.exists()) return@withContext false
        val check = ApkInstallerHelper.inspectApkCompatibility(appCtx, rawFile, MIN_VALID_APK_BYTES)
        if (!check.valid) {
            deleteLocalSourceFiles(appCtx)
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.DOWNLOADING,
                percent = 0,
                message = "检测到本地安装包不可用（${check.errorReason ?: "包体损坏"}），已自动删除源文件并重新下载安装",
                lastActionLog = "本地包校验失败，自动删源重下",
                hasCachedApk = false
            )
            withContext(Dispatchers.Main) {
                WebViewDownloadService.startAutonomous(
                    context = appCtx,
                    overrideDownloadUrl = lastOverrideMirrorUrl,
                    forceRedownload = true
                )
            }
            return@withContext true
        }
        withContext(Dispatchers.Main) {
            ensurePermissionAndLaunchInstall(appCtx, rawFile, strategy)
        }
        true
    }

    suspend fun exportCachedApkForManualInstallAsync(context: Context): Result<File> =
        withContext(Dispatchers.IO) { exportCachedApkForManualInstall(context.applicationContext) }

    fun exportCachedApkForManualInstall(context: Context): Result<File> {
        val appCtx = context.applicationContext
        val apk = getCachedApkIfValid(appCtx)
            ?: return Result.failure(IllegalStateException("尚未下载可用的 WebView 安装包，请先启动自主下载"))
        val res = ApkInstallerHelper.exportApkForManualInstall(appCtx, apk, WEBVIEW_APK_NAME)
        res.onSuccess { exported ->
            _installProgressFlow.value = _installProgressFlow.value.copy(
                exportedApkPath = exported.absolutePath,
                message = "已导出安装包到：${exported.absolutePath}，可在手表「文件管理」点击安装",
                lastActionLog = "已导出 APK 供文件管理手动安装",
                errorReason = null,
                hasCachedApk = true
            )
        }.onFailure { err ->
            _installProgressFlow.value = _installProgressFlow.value.copy(
                errorReason = "导出失败：${err.message ?: "存储不可写"}"
            )
        }
        return res
    }

    suspend fun downloadAndInstallWebView(
        context: Context,
        overrideDownloadUrl: String? = null,
        strategy: ApkInstallerHelper.InstallStrategy = ApkInstallerHelper.InstallStrategy.AUTO,
        skipReuseCheck: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        activeDownloadJob = coroutineContext[Job]
        lastOverrideMirrorUrl = overrideDownloadUrl?.trim()?.ifBlank { null }

        val (abiLabel, defaultUrl) = resolveDownloadAssetForAbis(Build.SUPPORTED_ABIS)
        val allCandidates = buildList {
            resolveCustomMirrorUrl(overrideDownloadUrl, Build.SUPPORTED_ABIS)?.let { add(it) }
            add(defaultUrl)
            resolveFallbackDownloadUrl(abiLabel)?.let { add(it) }
        }.distinct()
        // Prioritize URLs that haven't already produced an incompatible APK in this heal cycle
        val candidateUrls = (allCandidates.filter { it !in failedInstallSourceUrls } + allCandidates).distinct()

        val dir = resolveInstallerDir(appCtx)
        val partFile = resolvePartFile(appCtx)
        val metaFile = resolveMetaFile(appCtx)
        val finalApk = resolveInstallerApkFile(appCtx)

        // Autonomous self-check on existing local file:
        // - If already downloaded & valid -> install directly without re-downloading!
        // - If already downloaded & UNUSABLE -> delete bad source file and re-download!
        if (!skipReuseCheck) {
            val decision = evaluateLocalApkAndDecide(finalApk, partFile) { file ->
                ApkInstallerHelper.inspectApkCompatibility(appCtx, file, MIN_VALID_APK_BYTES).valid
            }
            when (decision) {
                LocalWebViewApkDecision.USE_EXISTING_VALID -> {
                    val (_, info) = describeCachedApk(appCtx)
                    pendingInstallApk = finalApk
                    _installProgressFlow.value = _installProgressFlow.value.copy(
                        message = "已检测到本地可用的 WebView 安装包，直接进入安装（免重下）",
                        lastActionLog = "本地已有可用包，直接复用安装",
                        hasCachedApk = true,
                        cachedApkInfo = info,
                        errorReason = null
                    )
                    withContext(Dispatchers.Main) {
                        ensurePermissionAndLaunchInstall(appCtx, finalApk, strategy)
                    }
                    return@withContext
                }
                LocalWebViewApkDecision.DELETE_AND_REDOWNLOAD -> {
                    deleteLocalSourceFiles(appCtx)
                    _installProgressFlow.value = _installProgressFlow.value.copy(
                        message = "检测到本地已下载安装包不可用，已自动删除损坏源文件并重新下载安装...",
                        lastActionLog = "本地源文件损坏/不兼容 → 已自动删除并重下",
                        hasCachedApk = false,
                        hasPartialDownload = false,
                        errorReason = null
                    )
                }
                LocalWebViewApkDecision.RESUME_PARTIAL,
                LocalWebViewApkDecision.FRESH_DOWNLOAD -> Unit
            }
        }

        val existingPartialLen = if (partFile.exists()) partFile.length() else 0L
        if (existingPartialLen == 0L && dir.usableSpace in 1L until MIN_FREE_SPACE_BYTES) {
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.FAILED,
                message = "手表剩余存储不足（需至少 120MB）",
                errorReason = "当前可用空间约 ${formatMb(dir.usableSpace)}，请先在「存储管理」清理缓存后重试",
                hasCachedApk = false,
                hasPartialDownload = false
            )
            return@withContext
        }

        val savedMeta = readCheckpoint(metaFile, partFile)
        val control = DownloadControlHandle()
        activeControlHandle = control

        _installProgressFlow.value = _installProgressFlow.value.copy(
            stage = WebViewInstallStage.DOWNLOADING,
            percent = if (savedMeta != null && savedMeta.totalBytes > 0L) {
                ((savedMeta.downloadedBytes * 100L) / savedMeta.totalBytes).toInt().coerceIn(0, 100)
            } else 0,
            downloadedBytes = existingPartialLen,
            totalBytes = savedMeta?.totalBytes ?: -1L,
            message = if (existingPartialLen > 0L) {
                "自主服务正在断点续传 SystemWebView ($abiLabel)..."
            } else {
                "自主服务正在下载开源 SystemWebView ($abiLabel)..."
            },
            errorReason = null,
            serviceRunning = true,
            hasPartialDownload = existingPartialLen > 0L
        )

        try {
            var completedFile: File? = null
            var completedFromUrl = ""
            var lastFailureMsg: String? = null

            for ((idx, targetUrl) in candidateUrls.withIndex()) {
                val checkpointForUrl = if (savedMeta != null && savedMeta.url == targetUrl) {
                    savedMeta
                } else {
                    if (idx > 0 && partFile.exists()) {
                        clearPartialFiles(appCtx)
                    }
                    ResumableCheckpoint(url = targetUrl)
                }

                if (idx > 0) {
                    _installProgressFlow.value = _installProgressFlow.value.copy(
                        stage = WebViewInstallStage.DOWNLOADING,
                        percent = 0,
                        activeSourceUrl = targetUrl,
                        message = "上一个源不可用，自主服务已自动删源并切换备用源 ($abiLabel)...",
                        lastActionLog = "自动切换备用下载源（第 ${idx + 1}/${candidateUrls.size} 源）"
                    )
                } else {
                    _installProgressFlow.value = _installProgressFlow.value.copy(activeSourceUrl = targetUrl)
                }

                val stagedOutput = resolveVerifiedFile(appCtx)
                if (stagedOutput.exists()) stagedOutput.delete()

                val outcome = ResumableHttpDownloader.download(
                    url = targetUrl,
                    destFile = stagedOutput,
                    tempFile = partFile,
                    checkpoint = checkpointForUrl,
                    headers = mapOf("User-Agent" to "WatchReader/2.5 (Android ${Build.VERSION.RELEASE}; $abiLabel)"),
                    control = control,
                    onProgress = { progress ->
                        writeCheckpoint(
                            metaFile,
                            ResumableCheckpoint(
                                url = targetUrl,
                                etag = progress.etag,
                                lastModified = progress.lastModified,
                                totalBytes = progress.totalBytes,
                                downloadedBytes = progress.downloadedBytes
                            )
                        )
                        val prefix = when {
                            progress.fellBackToRestart -> "不支持续传，从头下载："
                            progress.resumedFromBytes > 0L -> "断点续传 WebView："
                            else -> "自主下载 WebView："
                        }
                        val progressText = if (progress.totalBytes > 0L) {
                            "$prefix${progress.percent}% (${formatMb(progress.downloadedBytes)} / ${formatMb(progress.totalBytes)})"
                        } else {
                            "${prefix}已下载 ${formatMb(progress.downloadedBytes)}"
                        }
                        _installProgressFlow.value = _installProgressFlow.value.copy(
                            stage = WebViewInstallStage.DOWNLOADING,
                            percent = progress.percent,
                            downloadedBytes = progress.downloadedBytes,
                            totalBytes = progress.totalBytes,
                            message = progressText,
                            activeSourceUrl = targetUrl,
                            serviceRunning = true,
                            hasPartialDownload = true
                        )
                    }
                )

                when (outcome) {
                    is ResumableDownloadOutcome.Paused -> {
                        writeCheckpoint(
                            metaFile,
                            ResumableCheckpoint(
                                url = targetUrl,
                                etag = outcome.etag,
                                lastModified = outcome.lastModified,
                                totalBytes = outcome.totalBytes,
                                downloadedBytes = outcome.downloadedBytes
                            )
                        )
                        val pct = if (outcome.totalBytes > 0L) {
                            ((outcome.downloadedBytes * 100L) / outcome.totalBytes).toInt().coerceIn(0, 100)
                        } else 0
                        val pausedMsg = if (outcome.totalBytes > 0L) {
                            "已暂停下载：$pct% (${formatMb(outcome.downloadedBytes)} / ${formatMb(outcome.totalBytes)})，临时文件已保留"
                        } else {
                            "已暂停下载：已保存 ${formatMb(outcome.downloadedBytes)}，临时文件已保留"
                        }
                        _installProgressFlow.value = _installProgressFlow.value.copy(
                            stage = WebViewInstallStage.PAUSED,
                            percent = pct,
                            downloadedBytes = outcome.downloadedBytes,
                            totalBytes = outcome.totalBytes,
                            message = pausedMsg,
                            lastActionLog = "手动暂停，已保留断点临时文件",
                            hasCachedApk = finalApk.exists(),
                            hasPartialDownload = outcome.tempFile.exists() && outcome.tempFile.length() > 0L,
                            serviceRunning = false
                        )
                        return@withContext
                    }

                    ResumableDownloadOutcome.Cancelled -> {
                        clearPartialFiles(appCtx)
                        _installProgressFlow.value = _installProgressFlow.value.copy(
                            stage = WebViewInstallStage.IDLE,
                            percent = 0,
                            message = "已取消下载并清理临时文件",
                            lastActionLog = "用户取消下载",
                            hasCachedApk = finalApk.exists(),
                            hasPartialDownload = false,
                            serviceRunning = false
                        )
                        return@withContext
                    }

                    is ResumableDownloadOutcome.Failed -> {
                        val keptPartial = outcome.tempFile.exists() && outcome.tempFile.length() > 0L
                        if (keptPartial) {
                            writeCheckpoint(
                                metaFile,
                                ResumableCheckpoint(
                                    url = targetUrl,
                                    etag = outcome.etag,
                                    lastModified = outcome.lastModified,
                                    totalBytes = outcome.totalBytes,
                                    downloadedBytes = outcome.downloadedBytes
                                )
                            )
                        }
                        lastFailureMsg = outcome.errorMessage
                        if (keptPartial) {
                            val pct = if (outcome.totalBytes > 0L) {
                                ((outcome.downloadedBytes * 100L) / outcome.totalBytes).toInt().coerceIn(0, 100)
                            } else 0
                            _installProgressFlow.value = _installProgressFlow.value.copy(
                                stage = WebViewInstallStage.FAILED,
                                percent = pct,
                                downloadedBytes = outcome.downloadedBytes,
                                totalBytes = outcome.totalBytes,
                                message = "下载中断（已保留 ${formatMb(outcome.downloadedBytes)}，点击继续可断点续传）",
                                errorReason = outcome.errorMessage,
                                lastActionLog = "下载中断：${outcome.errorMessage}",
                                hasCachedApk = finalApk.exists(),
                                hasPartialDownload = true,
                                serviceRunning = false
                            )
                            return@withContext
                        }
                    }

                    is ResumableDownloadOutcome.Completed -> {
                        _installProgressFlow.value = _installProgressFlow.value.copy(
                            stage = WebViewInstallStage.VERIFYING,
                            percent = 100,
                            downloadedBytes = outcome.totalBytes,
                            totalBytes = outcome.totalBytes,
                            message = "正在校验 WebView 安装包完整性与系统兼容性..."
                        )
                        val compat = ApkInstallerHelper.inspectApkCompatibility(
                            appCtx,
                            outcome.destFile,
                            MIN_VALID_APK_BYTES
                        )
                        if (!compat.valid) {
                            // Downloaded package is unusable -> DELETE source file and continue to next source!
                            outcome.destFile.delete()
                            clearPartialFiles(appCtx)
                            failedInstallSourceUrls.add(targetUrl)
                            lastFailureMsg = compat.errorReason ?: "下载的安装包校验未通过"
                            _installProgressFlow.value = _installProgressFlow.value.copy(
                                lastActionLog = "下载包校验不可用（$lastFailureMsg）→ 已自动删除源文件"
                            )
                            continue
                        }
                        completedFile = outcome.destFile
                        completedFromUrl = targetUrl
                        break
                    }
                }
            }

            if (completedFile == null) {
                _installProgressFlow.value = _installProgressFlow.value.copy(
                    stage = WebViewInstallStage.FAILED,
                    message = "WebView 下载或校验失败（已清理损坏源文件）",
                    errorReason = lastFailureMsg ?: "所有 WebView 下载源均不可用",
                    hasCachedApk = false,
                    hasPartialDownload = partFile.exists() && partFile.length() > 0L,
                    serviceRunning = false
                )
                return@withContext
            }

            if (finalApk.exists()) finalApk.delete()
            if (!completedFile.renameTo(finalApk)) {
                completedFile.copyTo(finalApk, overwrite = true)
                completedFile.delete()
            }
            clearPartialFiles(appCtx)
            val savedLocal = ApkInstallerHelper.saveApkToReadableLocalDir(
                context = appCtx,
                sourceApk = finalApk,
                fileName = WEBVIEW_APK_NAME
            ).getOrNull()
            pendingInstallApk = savedLocal?.appExternalFile ?: finalApk
            lastDownloadedSourceUrl = completedFromUrl
            val (_, info) = describeCachedApk(appCtx)
            _installProgressFlow.value = _installProgressFlow.value.copy(
                hasCachedApk = true,
                hasPartialDownload = false,
                cachedApkInfo = info,
                exportedApkPath = savedLocal?.primaryDisplayPath ?: _installProgressFlow.value.exportedApkPath,
                lastActionLog = if (savedLocal != null) {
                    "安装包校验可用，已保存至 ${savedLocal.primaryDisplayPath} 并拉起安装"
                } else {
                    "安装包校验可用，自动拉起安装"
                }
            )

            withContext(Dispatchers.Main) {
                ensurePermissionAndLaunchInstall(appCtx, pendingInstallApk ?: finalApk, strategy)
            }
        } catch (ce: CancellationException) {
            val kept = partFile.exists() && partFile.length() > 0L
            _installProgressFlow.value = _installProgressFlow.value.copy(
                stage = if (kept) WebViewInstallStage.PAUSED else WebViewInstallStage.IDLE,
                downloadedBytes = if (kept) partFile.length() else 0L,
                message = if (kept) "下载已暂停并保留进度，点击可继续续传" else "已取消下载",
                hasCachedApk = finalApk.exists(),
                hasPartialDownload = kept,
                serviceRunning = false
            )
        } finally {
            activeControlHandle = null
            activeDownloadJob = null
        }
    }

    /**
     * Pure-JVM testable replica of the autonomous check -> reuse-if-valid / delete-corrupt ->
     * multi-source download & validate loop so unit tests can prove every self-healing path
     * against live local HTTP servers without Android Context.
     */
    internal fun runAutonomousHealDownloadForTest(
        workDir: File,
        candidateUrls: List<String>,
        apkValidator: (File) -> Boolean
    ): AutonomousHealTestResult {
        workDir.mkdirs()
        val finalApk = File(workDir, WEBVIEW_APK_NAME)
        val partFile = File(workDir, WEBVIEW_PART_NAME)
        val metaFile = File(workDir, WEBVIEW_META_NAME)
        val stagedFile = File(workDir, WEBVIEW_VERIFIED_NAME)
        val logs = mutableListOf<String>()
        var deletedCorrupt = false

        when (evaluateLocalApkAndDecide(finalApk, partFile, apkValidator)) {
            LocalWebViewApkDecision.USE_EXISTING_VALID -> {
                logs.add("USE_EXISTING_VALID")
                return AutonomousHealTestResult(
                    success = true,
                    usedExistingValid = true,
                    deletedCorruptSource = false,
                    finalFile = finalApk,
                    chosenUrl = "",
                    actionLog = logs
                )
            }
            LocalWebViewApkDecision.DELETE_AND_REDOWNLOAD -> {
                finalApk.delete()
                partFile.delete()
                metaFile.delete()
                stagedFile.delete()
                deletedCorrupt = true
                logs.add("DELETED_CORRUPT_LOCAL_SOURCE")
            }
            LocalWebViewApkDecision.RESUME_PARTIAL -> logs.add("RESUME_PARTIAL")
            LocalWebViewApkDecision.FRESH_DOWNLOAD -> logs.add("FRESH_DOWNLOAD")
        }

        var lastErr: String? = null
        for (url in candidateUrls) {
            if (stagedFile.exists()) stagedFile.delete()
            val checkpoint = readCheckpoint(metaFile, partFile)?.takeIf { it.url == url }
                ?: ResumableCheckpoint(url = url)
            val outcome = ResumableHttpDownloader.download(
                url = url,
                destFile = stagedFile,
                tempFile = partFile,
                checkpoint = checkpoint
            )
            when (outcome) {
                is ResumableDownloadOutcome.Completed -> {
                    if (apkValidator(outcome.destFile)) {
                        if (finalApk.exists()) finalApk.delete()
                        if (!outcome.destFile.renameTo(finalApk)) {
                            outcome.destFile.copyTo(finalApk, overwrite = true)
                            outcome.destFile.delete()
                        }
                        partFile.delete()
                        metaFile.delete()
                        logs.add("DOWNLOADED_AND_VERIFIED:$url")
                        return AutonomousHealTestResult(
                            success = true,
                            usedExistingValid = false,
                            deletedCorruptSource = deletedCorrupt,
                            finalFile = finalApk,
                            chosenUrl = url,
                            actionLog = logs
                        )
                    } else {
                        outcome.destFile.delete()
                        partFile.delete()
                        metaFile.delete()
                        deletedCorrupt = true
                        lastErr = "下载的安装包校验不可用，已自动删除源文件"
                        logs.add("DELETED_UNUSABLE_DOWNLOAD:$url")
                    }
                }
                is ResumableDownloadOutcome.Failed -> {
                    lastErr = outcome.errorMessage
                    logs.add("DOWNLOAD_FAILED:$url:${outcome.errorMessage}")
                }
                is ResumableDownloadOutcome.Paused -> {
                    lastErr = "下载已暂停"
                    logs.add("PAUSED:$url")
                }
                ResumableDownloadOutcome.Cancelled -> {
                    lastErr = "下载已取消"
                    logs.add("CANCELLED:$url")
                }
            }
        }
        return AutonomousHealTestResult(
            success = false,
            usedExistingValid = false,
            deletedCorruptSource = deletedCorrupt,
            finalFile = null,
            chosenUrl = "",
            actionLog = logs,
            errorReason = lastErr ?: "所有候选源均失败"
        )
    }

    private fun ensurePermissionAndLaunchInstall(
        context: Context,
        apkFile: File,
        strategy: ApkInstallerHelper.InstallStrategy
    ) {
        if (!canInstallPackages(context)) {
            val readablePath = ApkInstallerHelper.ensureReadableLocalApkPath(context, apkFile, WEBVIEW_APK_NAME)
            val hasDedicated = ApkInstallerHelper.hasDedicatedUnknownSourcesSettings(context)
            val isHuawei = ApkInstallerHelper.isHuaweiOrHonorDevice()
            val guidance = ApkInstallerHelper.buildNoInstallPermissionGuidance(
                localApkPath = readablePath,
                isHuaweiOrHonor = isHuawei,
                hasDedicatedSettingsUi = hasDedicated
            )
            val openedDedicated = if (hasDedicated) {
                ApkInstallerHelper.tryOpenDedicatedUnknownSourcesSettings(context)
            } else false
            _installProgressFlow.value = _installProgressFlow.value.copy(
                stage = WebViewInstallStage.NEEDS_INSTALL_PERMISSION,
                percent = 100,
                exportedApkPath = readablePath,
                message = if (openedDedicated) {
                    "请在系统设置中允许「腕阅」安装未知应用，返回后将自动继续；本地 APK：$readablePath"
                } else {
                    "无未知来源安装权限，本地 APK 已保存至：$readablePath"
                },
                errorReason = if (openedDedicated) null else guidance,
                lastActionLog = if (openedDedicated) "已打开安装授权设置" else "无未知来源安装权限，已保留本地 APK 路径",
                hasCachedApk = true,
                hasPartialDownload = false,
                serviceRunning = false
            )
            return
        }
        launchApkInstaller(context, apkFile, strategy)
    }

    private fun canInstallPackages(context: Context): Boolean {
        return ApkInstallerHelper.canRequestPackageInstalls(context)
    }

    private fun launchApkInstaller(
        context: Context,
        apkFile: File,
        strategy: ApkInstallerHelper.InstallStrategy
    ) {
        lastInstallLaunchMs = System.currentTimeMillis()
        val result = ApkInstallerHelper.launchApkInstall(
            context = context,
            apkFile = apkFile,
            installTag = ApkInstallerHelper.TAG_WEBVIEW,
            strategy = strategy
        )
        if (result.launched) {
            _installProgressFlow.value = _installProgressFlow.value.copy(
                stage = WebViewInstallStage.WAITING_INSTALL_CONFIRM,
                percent = 100,
                message = "已启动${result.method}，请在弹窗中确认安装；若包不可用将自动删源重下",
                errorReason = null,
                hasCachedApk = true,
                hasPartialDownload = false
            )
        } else {
            _installProgressFlow.value = _installProgressFlow.value.copy(
                stage = WebViewInstallStage.FAILED,
                message = "无法启动系统安装器（安装包已保留，可切换通道或导出手动安装）",
                errorReason = result.errorReason ?: "系统限制应用内安装 APK",
                hasCachedApk = true,
                hasPartialDownload = false
            )
        }
    }

    private fun cleanupCachedApk(context: Context) {
        pendingInstallApk = null
        runCatching {
            resolveInstallerApkFile(context).delete()
            clearPartialFiles(context)
            File(context.cacheDir, LEGACY_CACHE_DIR).deleteRecursively()
        }
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1fMB", mb)
    }
}
