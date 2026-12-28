package com.watchreader.engine.web

import android.content.Context
import android.content.Intent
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
        val disabledPackageName: String? = null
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

data class WebViewInstallProgress(
    val stage: WebViewInstallStage = WebViewInstallStage.IDLE,
    val percent: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val message: String = "",
    val errorReason: String? = null,
    val hasCachedApk: Boolean = false,
    val hasPartialDownload: Boolean = false,
    val exportedApkPath: String? = null
)

data class SystemInstallEntryResult(
    val launched: Boolean,
    val message: String
)

/**
 * Centralized WebView health detection, guided installation (System Store / Settings -> In-App
 * resumable APK download & Huawei-resilient multi-tier install), pause/resume checkpoint recovery,
 * cached-APK retry, manual file export, and safe plain-text fallback signaling.
 */
object WebViewHealthManager {

    const val MIN_RECOMMENDED_MAJOR_VERSION = 80
    private const val WEBVIEW_INSTALLER_DIR = "apk_installer"
    private const val LEGACY_CACHE_DIR = "webview_installer"
    private const val WEBVIEW_APK_NAME = "SystemWebView.apk"
    private const val WEBVIEW_PART_NAME = "$WEBVIEW_APK_NAME.part"
    private const val WEBVIEW_META_NAME = "$WEBVIEW_APK_NAME.meta.json"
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
    }

    fun getCachedApkIfValid(context: Context): File? {
        val mem = pendingInstallApk
        if (mem != null && mem.exists() && mem.length() >= MIN_VALID_APK_BYTES) return mem
        val persisted = resolveInstallerApkFile(context)
        if (persisted.exists() && persisted.length() >= MIN_VALID_APK_BYTES) {
            pendingInstallApk = persisted
            return persisted
        }
        return null
    }

    fun inspect(context: Context): WebViewHealthStatus {
        val evaluated = runCatching {
            val pkgInfo = WebView.getCurrentWebViewPackage()
            if (pkgInfo != null) {
                evaluatePackage(pkgInfo.packageName, pkgInfo.versionName)
            } else {
                val candidates = listOf(
                    "com.huawei.webview",
                    "com.huawei.webview.beta",
                    "com.google.android.webview",
                    "com.android.webview",
                    "com.heytap.webview",
                    "com.oppo.webview",
                    "org.bromite.webview",
                    "org.cromite.webview"
                )
                val pm = context.packageManager
                var found: WebViewHealthStatus? = null
                for (cand in candidates) {
                    val info = runCatching {
                        @Suppress("DEPRECATION")
                        pm.getPackageInfo(cand, 0)
                    }.getOrNull()
                    if (info != null) {
                        val enabled = runCatching {
                            pm.getApplicationEnabledSetting(cand) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
                                pm.getApplicationEnabledSetting(cand) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                        }.getOrDefault(true)
                        found = if (!enabled) {
                            WebViewHealthStatus.Unusable(
                                reason = "系统 WebView（$cand）已被禁用，点下方「启用预装 WebView」打开系统应用详情启用即可",
                                disabledPackageName = cand
                            )
                        } else {
                            evaluatePackage(info.packageName, info.versionName)
                        }
                        break
                    }
                }
                found ?: WebViewHealthStatus.Missing("当前手表未安装系统 WebView 组件")
            }
        }.getOrElse { err ->
            WebViewHealthStatus.Unusable("检测 WebView 异常：${err.message ?: err.javaClass.simpleName}")
        }

        _statusFlow.value = evaluated
        val hasCached = getCachedApkIfValid(context) != null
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
                _installProgressFlow.value = WebViewInstallProgress(
                    stage = WebViewInstallStage.INSTALLED,
                    percent = 100,
                    message = "WebView 已就绪，页面已自动恢复",
                    hasCachedApk = false,
                    hasPartialDownload = false
                )
            }
        } else if (cur.stage == WebViewInstallStage.IDLE && hasPartial && !hasCached) {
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
                hasPartialDownload = true
            )
        } else if (cur.hasCachedApk != hasCached || cur.hasPartialDownload != hasPartial) {
            _installProgressFlow.value = cur.copy(
                hasCachedApk = hasCached,
                hasPartialDownload = hasPartial
            )
        }
        return evaluated
    }

    fun onSessionInstallCallback(context: Context, event: ApkInstallerHelper.ApkInstallCallbackEvent) {
        val hasCached = getCachedApkIfValid(context) != null
        if (event.isSuccess) {
            val status = inspect(context)
            if (status.isReady) {
                cleanupCachedApk(context)
                _installProgressFlow.value = WebViewInstallProgress(
                    stage = WebViewInstallStage.INSTALLED,
                    percent = 100,
                    message = "WebView 安装成功，页面已自动恢复",
                    hasCachedApk = false,
                    hasPartialDownload = false
                )
            } else {
                _installProgressFlow.value = WebViewInstallProgress(
                    stage = WebViewInstallStage.SYSTEM_STORE_OPENED,
                    percent = 100,
                    message = "安装包（${event.packageName.ifBlank { "SystemWebView" }}）已安装完成；若仍未生效请点「重新检测」或前往系统 WebView 设置切换",
                    hasCachedApk = hasCached
                )
            }
        } else {
            _installProgressFlow.value = _installProgressFlow.value.copy(
                stage = WebViewInstallStage.FAILED,
                message = "应用内流式安装未成功（安装包已缓存，无需重新下载）",
                errorReason = event.readableMessage,
                hasCachedApk = hasCached
            )
        }
    }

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
                _installProgressFlow.value = cur.copy(
                    stage = WebViewInstallStage.FAILED,
                    message = "未授予「安装未知应用」权限（安装包已保留，授权后可直接重试安装）",
                    errorReason = "请在系统设置中允许「腕阅」安装未知应用后点击重试安装",
                    hasCachedApk = true
                )
            }
        } else if (cur.stage == WebViewInstallStage.WAITING_INSTALL_CONFIRM &&
            System.currentTimeMillis() - lastInstallLaunchMs > 2500L
        ) {
            _installProgressFlow.value = cur.copy(
                stage = WebViewInstallStage.FAILED,
                message = "尚未检测到 WebView 生效（安装包已保留，免重下）",
                errorReason = "若未弹出系统安装框或华为手表拦截了本次通道，请点击下方「改用系统安装器安装」或「导出 APK 手动安装」",
                hasCachedApk = apk != null
            )
        }
        return status
    }

    fun markUserDeclined() {
        pauseDownload()
        _installProgressFlow.value = _installProgressFlow.value.copy(
            stage = WebViewInstallStage.DECLINED,
            message = "已切换为纯文本展示与复制模式（可随时继续下载或安装 WebView）"
        )
    }

    fun resetInstallState() {
        _installProgressFlow.value = _installProgressFlow.value.copy(
            stage = if (_installProgressFlow.value.hasPartialDownload) WebViewInstallStage.PAUSED else WebViewInstallStage.IDLE,
            errorReason = null
        )
    }

    /**
     * Pauses an active WebView download immediately while keeping `.part` and checkpoint metadata.
     */
    fun pauseDownload(): Boolean {
        val handle = activeControlHandle ?: return false
        handle.requestPause()
        return true
    }

    /**
     * Cancels an active or paused WebView download and deletes its temporary `.part` and metadata.
     */
    fun cancelDownload(context: Context? = null) {
        activeControlHandle?.requestCancel()
        activeControlHandle = null
        activeDownloadJob?.cancel()
        activeDownloadJob = null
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
            hasPartialDownload = false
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
        return SystemInstallEntryResult(false, "当前手表无系统应用商店入口，将改用应用内下载安装")
    }

    fun startDownloadAndInstall(
        context: Context,
        overrideDownloadUrl: String? = null,
        strategy: ApkInstallerHelper.InstallStrategy = ApkInstallerHelper.InstallStrategy.AUTO
    ) {
        val appCtx = context.applicationContext
        if (activeDownloadJob?.isActive == true) return
        activeDownloadJob = downloadScope.launch {
            downloadAndInstallWebView(appCtx, overrideDownloadUrl, strategy)
        }
    }

    fun retryInstallCachedApk(
        context: Context,
        strategy: ApkInstallerHelper.InstallStrategy = ApkInstallerHelper.InstallStrategy.AUTO
    ): Boolean {
        val appCtx = context.applicationContext
        val apk = getCachedApkIfValid(appCtx) ?: return false
        val check = ApkInstallerHelper.inspectApkCompatibility(appCtx, apk, MIN_VALID_APK_BYTES)
        if (!check.valid) {
            apk.delete()
            pendingInstallApk = null
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.FAILED,
                message = "本地缓存安装包无效，请重新下载",
                errorReason = check.errorReason,
                hasCachedApk = false
            )
            return false
        }
        ensurePermissionAndLaunchInstall(appCtx, apk, strategy)
        return true
    }

    fun exportCachedApkForManualInstall(context: Context): Result<File> {
        val appCtx = context.applicationContext
        val apk = getCachedApkIfValid(appCtx)
            ?: return Result.failure(IllegalStateException("尚未下载 WebView 安装包，请先点击应用内下载"))
        val res = ApkInstallerHelper.exportApkForManualInstall(appCtx, apk, WEBVIEW_APK_NAME)
        res.onSuccess { exported ->
            _installProgressFlow.value = _installProgressFlow.value.copy(
                exportedApkPath = exported.absolutePath,
                message = "已导出安装包到：${exported.absolutePath}，可在手表「文件管理」点击安装",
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
        strategy: ApkInstallerHelper.InstallStrategy = ApkInstallerHelper.InstallStrategy.AUTO
    ) = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        activeDownloadJob = coroutineContext[Job]
        val (abiLabel, defaultUrl) = resolveDownloadAssetForAbis(Build.SUPPORTED_ABIS)
        val candidateUrls = buildList {
            resolveCustomMirrorUrl(overrideDownloadUrl, Build.SUPPORTED_ABIS)?.let { add(it) }
            add(defaultUrl)
            resolveFallbackDownloadUrl(abiLabel)?.let { add(it) }
        }.distinct()

        val dir = resolveInstallerDir(appCtx)
        val partFile = resolvePartFile(appCtx)
        val metaFile = resolveMetaFile(appCtx)
        val finalApk = resolveInstallerApkFile(appCtx)

        // Reuse already completed & verified APK immediately unless custom URL explicitly given
        if (overrideDownloadUrl.isNullOrBlank() &&
            finalApk.exists() &&
            ApkInstallerHelper.inspectApkCompatibility(appCtx, finalApk, MIN_VALID_APK_BYTES).valid
        ) {
            pendingInstallApk = finalApk
            withContext(Dispatchers.Main) {
                ensurePermissionAndLaunchInstall(appCtx, finalApk, strategy)
            }
            return@withContext
        }

        val existingPartialLen = if (partFile.exists()) partFile.length() else 0L
        if (existingPartialLen == 0L && dir.usableSpace in 1L until MIN_FREE_SPACE_BYTES) {
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.FAILED,
                message = "手表剩余存储不足（需至少 120MB）",
                errorReason = "当前可用空间约 ${formatMb(dir.usableSpace)}，请先在「存储管理」清理缓存后重试",
                hasCachedApk = finalApk.exists(),
                hasPartialDownload = false
            )
            return@withContext
        }

        val savedMeta = readCheckpoint(metaFile, partFile)
        val control = DownloadControlHandle()
        activeControlHandle = control

        _installProgressFlow.value = WebViewInstallProgress(
            stage = WebViewInstallStage.DOWNLOADING,
            percent = if (savedMeta != null && savedMeta.totalBytes > 0L) {
                ((savedMeta.downloadedBytes * 100L) / savedMeta.totalBytes).toInt().coerceIn(0, 100)
            } else 0,
            downloadedBytes = existingPartialLen,
            totalBytes = savedMeta?.totalBytes ?: -1L,
            message = if (existingPartialLen > 0L) {
                "正在断点续传 SystemWebView ($abiLabel)..."
            } else {
                "正在连接开源 SystemWebView ($abiLabel)..."
            },
            hasPartialDownload = existingPartialLen > 0L
        )

        try {
            var completedFile: File? = null
            var lastFailureMsg: String? = null

            for ((idx, targetUrl) in candidateUrls.withIndex()) {
                // If switching to a different mirror URL than what the .part came from, clear mismatched .part
                val checkpointForUrl = if (savedMeta != null && savedMeta.url == targetUrl) {
                    savedMeta
                } else {
                    if (idx > 0 && partFile.exists()) {
                        clearPartialFiles(appCtx)
                    }
                    ResumableCheckpoint(url = targetUrl)
                }

                if (idx > 0) {
                    _installProgressFlow.value = WebViewInstallProgress(
                        stage = WebViewInstallStage.DOWNLOADING,
                        percent = 0,
                        message = "当前源不兼容或不可用，自动切换备用下载源 ($abiLabel)..."
                    )
                }

                val stagedOutput = File(dir, "$WEBVIEW_APK_NAME.verified")
                if (stagedOutput.exists()) stagedOutput.delete()

                val outcome = ResumableHttpDownloader.download(
                    url = targetUrl,
                    destFile = stagedOutput,
                    tempFile = partFile,
                    checkpoint = checkpointForUrl,
                    headers = mapOf("User-Agent" to "WatchReader/2.4 (Android ${Build.VERSION.RELEASE}; $abiLabel)"),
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
                            else -> "正在下载 WebView："
                        }
                        val progressText = if (progress.totalBytes > 0L) {
                            "$prefix${progress.percent}% (${formatMb(progress.downloadedBytes)} / ${formatMb(progress.totalBytes)})"
                        } else {
                            "${prefix}已下载 ${formatMb(progress.downloadedBytes)}"
                        }
                        _installProgressFlow.value = WebViewInstallProgress(
                            stage = WebViewInstallStage.DOWNLOADING,
                            percent = progress.percent,
                            downloadedBytes = progress.downloadedBytes,
                            totalBytes = progress.totalBytes,
                            message = progressText,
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
                        _installProgressFlow.value = WebViewInstallProgress(
                            stage = WebViewInstallStage.PAUSED,
                            percent = pct,
                            downloadedBytes = outcome.downloadedBytes,
                            totalBytes = outcome.totalBytes,
                            message = pausedMsg,
                            hasCachedApk = finalApk.exists(),
                            hasPartialDownload = outcome.tempFile.exists() && outcome.tempFile.length() > 0L
                        )
                        return@withContext
                    }

                    ResumableDownloadOutcome.Cancelled -> {
                        clearPartialFiles(appCtx)
                        _installProgressFlow.value = WebViewInstallProgress(
                            stage = WebViewInstallStage.IDLE,
                            percent = 0,
                            message = "已取消下载并清理临时文件",
                            hasCachedApk = finalApk.exists(),
                            hasPartialDownload = false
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
                        // If we already have partial progress from this URL, stop here so user can resume from breakpoint
                        if (keptPartial) {
                            val pct = if (outcome.totalBytes > 0L) {
                                ((outcome.downloadedBytes * 100L) / outcome.totalBytes).toInt().coerceIn(0, 100)
                            } else 0
                            _installProgressFlow.value = WebViewInstallProgress(
                                stage = WebViewInstallStage.FAILED,
                                percent = pct,
                                downloadedBytes = outcome.downloadedBytes,
                                totalBytes = outcome.totalBytes,
                                message = "下载中断（已保留 ${formatMb(outcome.downloadedBytes)}，点击继续可断点续传）",
                                errorReason = outcome.errorMessage,
                                hasCachedApk = finalApk.exists(),
                                hasPartialDownload = true
                            )
                            return@withContext
                        }
                    }

                    is ResumableDownloadOutcome.Completed -> {
                        _installProgressFlow.value = WebViewInstallProgress(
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
                            outcome.destFile.delete()
                            clearPartialFiles(appCtx)
                            lastFailureMsg = compat.errorReason ?: "下载的安装包校验未通过"
                            continue
                        }
                        completedFile = outcome.destFile
                        break
                    }
                }
            }

            if (completedFile == null) {
                _installProgressFlow.value = WebViewInstallProgress(
                    stage = WebViewInstallStage.FAILED,
                    message = "WebView 下载失败，已保持纯文本与复制模式可用",
                    errorReason = lastFailureMsg ?: "所有 WebView 下载源均失败",
                    hasCachedApk = finalApk.exists(),
                    hasPartialDownload = partFile.exists() && partFile.length() > 0L
                )
                return@withContext
            }

            if (finalApk.exists()) finalApk.delete()
            if (!completedFile.renameTo(finalApk)) {
                completedFile.copyTo(finalApk, overwrite = true)
                completedFile.delete()
            }
            clearPartialFiles(appCtx)
            pendingInstallApk = finalApk

            withContext(Dispatchers.Main) {
                ensurePermissionAndLaunchInstall(appCtx, finalApk, strategy)
            }
        } catch (ce: CancellationException) {
            // Preserve partial file if paused/background cancelled unexpectedly
            val kept = partFile.exists() && partFile.length() > 0L
            _installProgressFlow.value = WebViewInstallProgress(
                stage = if (kept) WebViewInstallStage.PAUSED else WebViewInstallStage.IDLE,
                downloadedBytes = if (kept) partFile.length() else 0L,
                message = if (kept) "下载已暂停并保留进度，点击可继续续传" else "已取消下载",
                hasCachedApk = finalApk.exists(),
                hasPartialDownload = kept
            )
        } finally {
            activeControlHandle = null
            activeDownloadJob = null
        }
    }

    private fun ensurePermissionAndLaunchInstall(
        context: Context,
        apkFile: File,
        strategy: ApkInstallerHelper.InstallStrategy
    ) {
        if (!canInstallPackages(context)) {
            val openedSettings = ApkInstallerHelper.tryOpenUnknownSourcesSettings(context)
            if (openedSettings) {
                _installProgressFlow.value = WebViewInstallProgress(
                    stage = WebViewInstallStage.NEEDS_INSTALL_PERMISSION,
                    percent = 100,
                    message = "请在系统设置中允许「腕阅」安装未知应用，返回后将自动继续安装",
                    hasCachedApk = true,
                    hasPartialDownload = false
                )
                return
            }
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
                message = "已启动${result.method}，请在弹窗中确认安装；若未弹出可点下方切换安装通道",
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
        return String.format("%.1fMB", mb)
    }
}
