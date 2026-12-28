package com.watchreader.engine.web

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.webkit.WebView
import com.watchreader.engine.update.ApkInstallerHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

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
    val exportedApkPath: String? = null
)

data class SystemInstallEntryResult(
    val launched: Boolean,
    val message: String
)

/**
 * Centralized WebView health detection, guided installation (System Store / Settings -> In-App APK
 * download & Huawei-resilient multi-tier install), progress tracking, automatic resume recovery,
 * cached-APK retry, manual file export, and safe plain-text fallback signaling.
 */
object WebViewHealthManager {

    const val MIN_RECOMMENDED_MAJOR_VERSION = 80
    private const val WEBVIEW_INSTALLER_DIR = "apk_installer"
    private const val LEGACY_CACHE_DIR = "webview_installer"
    private const val WEBVIEW_APK_NAME = "SystemWebView.apk"
    private const val MIN_VALID_APK_BYTES = 512L * 1024L // 512 KB sanity floor
    private const val MIN_FREE_SPACE_BYTES = 120L * 1024L * 1024L // 120 MB free floor

    // Live-verified official open-source SystemWebView APK releases by CPU ABI (HTTP 200 confirmed):
    // Bromite provides compact watch-friendly builds for arm (53MB), arm64 (99MB), and x86 (59MB);
    // Cromite serves as secondary mirror for arm64-v8a.
    private const val BROMITE_BASE = "https://github.com/bromite/bromite/releases/latest/download"
    private const val CROMITE_BASE = "https://github.com/uazo/cromite/releases/latest/download"

    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val _statusFlow = MutableStateFlow<WebViewHealthStatus>(WebViewHealthStatus.Unknown)
    val statusFlow: StateFlow<WebViewHealthStatus> = _statusFlow.asStateFlow()

    private val _installProgressFlow = MutableStateFlow(WebViewInstallProgress())
    val installProgressFlow: StateFlow<WebViewInstallProgress> = _installProgressFlow.asStateFlow()

    @Volatile
    private var activeDownloadJob: Job? = null

    @Volatile
    private var pendingInstallApk: File? = null

    @Volatile
    private var lastInstallLaunchMs: Long = 0L

    /**
     * Pure version parser for unit tests and runtime inspection (e.g. "124.0.6367.82" -> 124).
     */
    fun parseMajorVersion(versionName: String?): Int {
        val raw = versionName?.trim().orEmpty()
        if (raw.isEmpty()) return 0
        val leadingDigits = Regex("""^(\d+)""").find(raw)?.groupValues?.getOrNull(1)
        return leadingDigits?.toIntOrNull() ?: 0
    }

    /**
     * Pure evaluator separating classification logic from Android framework calls for unit tests.
     */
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
     * Picks live-verified open-source SystemWebView APK asset URLs for the watch's CPU ABI list
     * (primary compact build + fallback mirror where available).
     */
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

    /**
     * Resolves a user-configured custom WebView APK mirror URL or template.
     * Supports direct http(s) APK links as well as `{abi}` (`arm` / `arm64` / `x86`) and
     * `{abiFull}` (`armeabi-v7a` / `arm64-v8a` / `x86_64` / `x86`) placeholders.
     */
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

    private fun resolveInstallerApkFile(context: Context): File {
        val dir = File(context.filesDir, WEBVIEW_INSTALLER_DIR).apply { mkdirs() }
        return File(dir, WEBVIEW_APK_NAME)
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

    /**
     * Inspects system WebView availability safely without ever crashing on stripped watch ROMs.
     */
    fun inspect(context: Context): WebViewHealthStatus {
        val evaluated = runCatching {
            val pkgInfo = WebView.getCurrentWebViewPackage()
            if (pkgInfo != null) {
                evaluatePackage(pkgInfo.packageName, pkgInfo.versionName)
            } else {
                // Secondary fallback check for vendor-specific & open-source WebView packages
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
        val cur = _installProgressFlow.value
        if (evaluated.isReady) {
            if (cur.stage == WebViewInstallStage.WAITING_INSTALL_CONFIRM ||
                cur.stage == WebViewInstallStage.SYSTEM_STORE_OPENED ||
                cur.stage == WebViewInstallStage.NEEDS_INSTALL_PERMISSION ||
                cur.stage == WebViewInstallStage.FAILED
            ) {
                cleanupCachedApk(context)
                _installProgressFlow.value = WebViewInstallProgress(
                    stage = WebViewInstallStage.INSTALLED,
                    percent = 100,
                    message = "WebView 已就绪，页面已自动恢复",
                    hasCachedApk = false
                )
            }
        } else if (cur.hasCachedApk != hasCached) {
            _installProgressFlow.value = cur.copy(hasCachedApk = hasCached)
        }
        return evaluated
    }

    /**
     * Called by [ApkInstallerHelper] when PackageInstaller.Session finishes asynchronously.
     */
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
                    hasCachedApk = false
                )
            } else {
                // APK installed (e.g. org.bromite.webview), but watch ROM may require selecting it
                // in WebView settings or reopening the app.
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

    /**
     * Called on ON_RESUME to automatically resume pending APK installation (after unknown-sources
     * grant) or automatically detect newly installed WebView and recover the page.
     */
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
            // Do NOT destroy cached APK: allow instant retry via Session / Intent / File Manager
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
        cancelDownload()
        _installProgressFlow.value = _installProgressFlow.value.copy(
            stage = WebViewInstallStage.DECLINED,
            message = "已切换为纯文本展示与复制模式（可随时重新安装 WebView）"
        )
    }

    fun resetInstallState() {
        cancelDownload()
        _installProgressFlow.value = _installProgressFlow.value.copy(
            stage = WebViewInstallStage.IDLE,
            errorReason = null
        )
    }

    fun cancelDownload() {
        activeDownloadJob?.cancel()
        activeDownloadJob = null
    }

    /**
     * Priority 1: Launches official system app store, disabled package settings, or WebView settings.
     */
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
                add(
                    "华为应用市场 WebView" to Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("appmarket://details?id=com.huawei.webview")
                    )
                )
                add(
                    "应用商店华为 WebView" to Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("market://details?id=com.huawei.webview")
                    )
                )
            }
            add(
                "应用商店 WebView 页面" to Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=com.google.android.webview")
                )
            )
            add("系统 WebView 实现设置" to Intent("android.settings.WEBVIEW_SETTINGS"))
            add(
                "应用商店搜索 WebView" to Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("market://search?q=WebView")
                )
            )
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

    /**
     * Launches WebView APK download + install on an application-scoped coroutine so leaving the page
     * or dimming the watch screen never cancels an in-progress download.
     */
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

    /**
     * Retries installing an already downloaded & verified WebView APK without re-downloading.
     */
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

    /**
     * Exports cached WebView APK to public Download/WatchReader/ so Huawei Watch users can tap it
     * directly in the watch's File Manager if the ROM blocks third-party installer launches.
     */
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

    /**
     * Priority 2: Streams official open-source SystemWebView APK inside the app with live progress,
     * validates APK magic + manifest + minSdkVersion, requests unknown-sources permission if needed,
     * and invokes Huawei-compatible multi-tier installer.
     */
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

        val dir = File(appCtx.filesDir, WEBVIEW_INSTALLER_DIR).apply { mkdirs() }
        val tmpFile = File(dir, "$WEBVIEW_APK_NAME.part")
        val finalApk = File(dir, WEBVIEW_APK_NAME)

        // Reuse valid cached APK immediately unless user explicitly provided a custom mirror URL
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

        if (dir.usableSpace in 1L until MIN_FREE_SPACE_BYTES) {
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.FAILED,
                message = "手表剩余存储不足（需至少 120MB）",
                errorReason = "当前可用空间约 ${formatMb(dir.usableSpace)}，请先在「存储管理」清理缓存后重试",
                hasCachedApk = finalApk.exists()
            )
            return@withContext
        }

        if (tmpFile.exists()) tmpFile.delete()

        _installProgressFlow.value = WebViewInstallProgress(
            stage = WebViewInstallStage.DOWNLOADING,
            percent = 0,
            message = "正在连接开源 SystemWebView ($abiLabel)..."
        )

        try {
            var downloadedOk = false
            var lastDownloadErr: Exception? = null
            for ((idx, targetUrl) in candidateUrls.withIndex()) {
                if (tmpFile.exists()) tmpFile.delete()
                if (idx > 0) {
                    _installProgressFlow.value = WebViewInstallProgress(
                        stage = WebViewInstallStage.DOWNLOADING,
                        percent = 0,
                        message = "当前源不兼容或不可用，自动切换备用下载源 ($abiLabel)..."
                    )
                }
                try {
                    val req = Request.Builder()
                        .url(targetUrl)
                        .header("User-Agent", "WatchReader/2.4 (Android ${Build.VERSION.RELEASE}; $abiLabel)")
                        .build()

                    downloadClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            throw IllegalStateException("服务器返回 HTTP ${resp.code}，无法下载安装包")
                        }
                        val body = resp.body ?: throw IllegalStateException("服务器返回空响应体")
                        val total = body.contentLength()
                        var downloaded = 0L
                        var lastReportedPct = -1
                        var lastReportMs = 0L

                        body.byteStream().use { input ->
                            FileOutputStream(tmpFile).use { output ->
                                val buf = ByteArray(32 * 1024)
                                while (true) {
                                    if (!isActive) throw CancellationException("用户取消下载")
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    output.write(buf, 0, read)
                                    downloaded += read

                                    val now = System.currentTimeMillis()
                                    val pct = if (total > 0L) {
                                        ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                                    } else {
                                        -1
                                    }
                                    if (pct != lastReportedPct && (now - lastReportMs >= 250L || pct == 100)) {
                                        lastReportedPct = pct
                                        lastReportMs = now
                                        val progressText = if (total > 0L) {
                                            "正在下载 WebView：$pct% (${formatMb(downloaded)} / ${formatMb(total)})"
                                        } else {
                                            "正在下载 WebView：已下载 ${formatMb(downloaded)}"
                                        }
                                        _installProgressFlow.value = WebViewInstallProgress(
                                            stage = WebViewInstallStage.DOWNLOADING,
                                            percent = pct.coerceAtLeast(0),
                                            downloadedBytes = downloaded,
                                            totalBytes = total,
                                            message = progressText
                                        )
                                    }
                                }
                                output.flush()
                            }
                        }
                    }

                    // Validate APK magic, manifest & minSdk compatibility before finalizing
                    _installProgressFlow.value = WebViewInstallProgress(
                        stage = WebViewInstallStage.VERIFYING,
                        percent = 100,
                        message = "正在校验 WebView 安装包完整性与系统兼容性..."
                    )
                    val compat = ApkInstallerHelper.inspectApkCompatibility(appCtx, tmpFile, MIN_VALID_APK_BYTES)
                    if (!compat.valid) {
                        tmpFile.delete()
                        throw IllegalStateException(compat.errorReason ?: "下载的安装包校验未通过")
                    }

                    downloadedOk = true
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (ex: Exception) {
                    lastDownloadErr = ex
                }
            }
            if (!downloadedOk) {
                throw lastDownloadErr ?: IllegalStateException("所有 WebView 下载源均失败")
            }

            if (finalApk.exists()) finalApk.delete()
            if (!tmpFile.renameTo(finalApk)) {
                tmpFile.copyTo(finalApk, overwrite = true)
                tmpFile.delete()
            }
            pendingInstallApk = finalApk

            withContext(Dispatchers.Main) {
                ensurePermissionAndLaunchInstall(appCtx, finalApk, strategy)
            }
        } catch (ce: CancellationException) {
            tmpFile.delete()
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.DECLINED,
                message = "已取消下载，当前使用纯文本展示与复制模式",
                hasCachedApk = finalApk.exists()
            )
        } catch (e: Exception) {
            tmpFile.delete()
            val readableErr = when (e) {
                is UnknownHostException -> "网络未连接或无法访问下载源域名（无外网环境可在 Wi-Fi 助手配置自定义国内镜像源）"
                is SocketTimeoutException -> "下载超时，手表当前网络较慢或受限"
                else -> e.message ?: "下载或安装流程异常"
            }
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.FAILED,
                message = "WebView 下载失败，已保持纯文本与复制模式可用",
                errorReason = readableErr,
                hasCachedApk = finalApk.exists()
            )
        } finally {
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
                    hasCachedApk = true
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
                hasCachedApk = true
            )
        } else {
            _installProgressFlow.value = _installProgressFlow.value.copy(
                stage = WebViewInstallStage.FAILED,
                message = "无法启动系统安装器（安装包已保留，可切换通道或导出手动安装）",
                errorReason = result.errorReason ?: "系统限制应用内安装 APK",
                hasCachedApk = true
            )
        }
    }

    private fun cleanupCachedApk(context: Context) {
        pendingInstallApk = null
        runCatching {
            File(context.filesDir, WEBVIEW_INSTALLER_DIR).resolve(WEBVIEW_APK_NAME).delete()
            File(context.cacheDir, LEGACY_CACHE_DIR).deleteRecursively()
        }
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format("%.1fMB", mb)
    }
}
