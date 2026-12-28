package com.watchreader.engine.web

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.webkit.WebView
import com.watchreader.engine.update.ApkInstallerHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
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
        val reason: String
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
    val errorReason: String? = null
)

data class SystemInstallEntryResult(
    val launched: Boolean,
    val message: String
)

/**
 * Centralized WebView health detection, guided installation (System Store / Settings -> In-App APK
 * download & FileProvider install), progress tracking, automatic resume recovery, and safe
 * plain-text fallback signaling for watches without GMS or WebView.
 */
object WebViewHealthManager {

    const val MIN_RECOMMENDED_MAJOR_VERSION = 80
    private const val WEBVIEW_INSTALLER_DIR = "webview_installer"
    private const val WEBVIEW_APK_NAME = "SystemWebView.apk"
    private const val MIN_VALID_APK_BYTES = 512L * 1024L // 512 KB sanity floor

    // Live-verified official open-source SystemWebView APK releases by CPU ABI (HTTP 200 confirmed):
    // Bromite provides compact watch-friendly builds for arm (53MB), arm64 (99MB), and x86 (59MB);
    // Cromite serves as secondary mirror for arm64-v8a.
    private const val BROMITE_BASE = "https://github.com/bromite/bromite/releases/latest/download"
    private const val CROMITE_BASE = "https://github.com/uazo/cromite/releases/latest/download"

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
                // (includes Huawei WebView on Huawei Android watches)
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
                            WebViewHealthStatus.Unusable("系统 WebView（$cand）已被禁用，请在系统设置中启用或重新安装")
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
        if (evaluated.isReady) {
            val cur = _installProgressFlow.value.stage
            if (cur == WebViewInstallStage.WAITING_INSTALL_CONFIRM ||
                cur == WebViewInstallStage.SYSTEM_STORE_OPENED ||
                cur == WebViewInstallStage.NEEDS_INSTALL_PERMISSION
            ) {
                cleanupCachedApk(context)
                _installProgressFlow.value = WebViewInstallProgress(
                    stage = WebViewInstallStage.INSTALLED,
                    percent = 100,
                    message = "WebView 已就绪，页面已自动恢复"
                )
            }
        }
        return evaluated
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
        val currentStage = _installProgressFlow.value.stage
        val apk = pendingInstallApk
        if (currentStage == WebViewInstallStage.NEEDS_INSTALL_PERMISSION && apk != null && apk.exists()) {
            if (canInstallPackages(context)) {
                launchApkInstaller(context, apk)
            } else {
                _installProgressFlow.value = WebViewInstallProgress(
                    stage = WebViewInstallStage.FAILED,
                    message = "未授予「安装未知应用」权限，已降级为纯文本与复制模式",
                    errorReason = "权限未授予，可在系统设置中开启后重试"
                )
            }
        } else if (currentStage == WebViewInstallStage.WAITING_INSTALL_CONFIRM) {
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.FAILED,
                message = "尚未检测到可用 WebView，已自动降级为纯文本展示与复制模式",
                errorReason = "可能取消了系统安装，或当前手表系统限制替换系统 WebView"
            )
        }
        return status
    }

    /**
     * Marks that the user explicitly declined installation, cleanly degrading to plain-text mode.
     */
    fun markUserDeclined() {
        cancelDownload()
        _installProgressFlow.value = WebViewInstallProgress(
            stage = WebViewInstallStage.DECLINED,
            message = "已切换为纯文本展示与复制模式（可随时重新安装 WebView）"
        )
    }

    fun resetInstallState() {
        cancelDownload()
        _installProgressFlow.value = WebViewInstallProgress(stage = WebViewInstallStage.IDLE)
    }

    fun cancelDownload() {
        activeDownloadJob?.cancel()
        activeDownloadJob = null
    }

    /**
     * Priority 1: Launches official system app store or system WebView settings if present on the watch.
     * Prioritizes Huawei AppGallery / Huawei WebView on Huawei & Honor Android watches.
     */
    fun tryOpenSystemWebViewInstallEntry(context: Context): SystemInstallEntryResult {
        val pm = context.packageManager
        val isHuawei = Build.MANUFACTURER.contains("huawei", ignoreCase = true) ||
            Build.BRAND.contains("huawei", ignoreCase = true) ||
            Build.MANUFACTURER.contains("honor", ignoreCase = true)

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
                    _installProgressFlow.value = WebViewInstallProgress(
                        stage = WebViewInstallStage.SYSTEM_STORE_OPENED,
                        message = "已打开「$label」，完成安装/启用后返回本页将自动恢复"
                    )
                    return SystemInstallEntryResult(true, "已打开$label")
                }
            }
        }
        return SystemInstallEntryResult(false, "当前手表无系统应用商店入口，将改用应用内下载安装")
    }

    /**
     * Priority 2: Streams official open-source SystemWebView APK inside the app with live progress,
     * validates the APK integrity, requests unknown-sources permission if needed, and invokes installer.
     */
    suspend fun downloadAndInstallWebView(
        context: Context,
        overrideDownloadUrl: String? = null
    ) = withContext(Dispatchers.IO) {
        activeDownloadJob = coroutineContext[Job]
        val (abiLabel, defaultUrl) = resolveDownloadAssetForAbis(Build.SUPPORTED_ABIS)
        val candidateUrls = buildList {
            resolveCustomMirrorUrl(overrideDownloadUrl, Build.SUPPORTED_ABIS)?.let { add(it) }
            add(defaultUrl)
            resolveFallbackDownloadUrl(abiLabel)?.let { add(it) }
        }.distinct()

        val dir = File(context.cacheDir, WEBVIEW_INSTALLER_DIR).apply { mkdirs() }
        val tmpFile = File(dir, "$WEBVIEW_APK_NAME.part")
        val finalApk = File(dir, WEBVIEW_APK_NAME)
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
                        message = "主源不可用，自动切换备用下载源 ($abiLabel)..."
                    )
                }
                try {
                    val req = Request.Builder()
                        .url(targetUrl)
                        .header("User-Agent", "WatchReader/2.1 (Android; $abiLabel)")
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

            // Verify APK magic header & package metadata before passing to system installer
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.VERIFYING,
                percent = 100,
                message = "正在校验 WebView 安装包完整性..."
            )
            if (!isValidApkFile(context, tmpFile)) {
                tmpFile.delete()
                throw IllegalStateException("下载的文件校验失败（非有效 APK 安装包），请检查网络后重试")
            }

            if (finalApk.exists()) finalApk.delete()
            if (!tmpFile.renameTo(finalApk)) {
                tmpFile.copyTo(finalApk, overwrite = true)
                tmpFile.delete()
            }
            pendingInstallApk = finalApk

            withContext(Dispatchers.Main) {
                if (!canInstallPackages(context)) {
                    val openedSettings = ApkInstallerHelper.tryOpenUnknownSourcesSettings(context)
                    if (openedSettings) {
                        _installProgressFlow.value = WebViewInstallProgress(
                            stage = WebViewInstallStage.NEEDS_INSTALL_PERMISSION,
                            percent = 100,
                            message = "请在系统设置中允许「腕阅」安装应用，返回后将自动继续安装"
                        )
                    } else {
                        // Some stripped watch ROMs (e.g. Huawei Watch 2/3) omit unknown-sources UI;
                        // attempt multi-tier installer directly instead of dead-ending.
                        launchApkInstaller(context, finalApk)
                    }
                } else {
                    launchApkInstaller(context, finalApk)
                }
            }
        } catch (ce: CancellationException) {
            tmpFile.delete()
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.DECLINED,
                message = "已取消下载，当前使用纯文本展示与复制模式"
            )
        } catch (e: Exception) {
            tmpFile.delete()
            val readableErr = when (e) {
                is UnknownHostException -> "网络未连接或无法访问下载源域名（无外网环境建议通过电脑/Wi-Fi 手动安装 WebView）"
                is SocketTimeoutException -> "下载超时，手表当前网络较慢或受限"
                else -> e.message ?: "下载或安装流程异常"
            }
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.FAILED,
                message = "WebView 下载失败，已保持纯文本与复制模式可用",
                errorReason = readableErr
            )
        } finally {
            activeDownloadJob = null
        }
    }

    private fun canInstallPackages(context: Context): Boolean {
        return ApkInstallerHelper.canRequestPackageInstalls(context)
    }

    private fun launchApkInstaller(context: Context, apkFile: File) {
        val result = ApkInstallerHelper.launchApkInstall(context, apkFile)
        if (result.launched) {
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.WAITING_INSTALL_CONFIRM,
                percent = 100,
                message = "已调起系统安装器（${result.method}），请确认安装；完成后返回本页将自动恢复"
            )
        } else {
            _installProgressFlow.value = WebViewInstallProgress(
                stage = WebViewInstallStage.FAILED,
                message = "无法启动系统安装器，已降级为纯文本与复制模式",
                errorReason = result.errorReason ?: "系统限制应用内安装 APK"
            )
        }
    }

    private fun isValidApkFile(context: Context, file: File): Boolean {
        if (!file.exists() || file.length() < MIN_VALID_APK_BYTES) return false
        val header = ByteArray(4)
        val read = runCatching { file.inputStream().use { it.read(header) } }.getOrDefault(0)
        if (read < 4 || header[0] != 0x50.toByte() || header[1] != 0x4B.toByte()) {
            return false
        }
        val archiveInfo = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        }.getOrNull()
        return archiveInfo != null && !archiveInfo.packageName.isNullOrBlank()
    }

    private fun cleanupCachedApk(context: Context) {
        pendingInstallApk = null
        runCatching {
            File(context.cacheDir, WEBVIEW_INSTALLER_DIR).deleteRecursively()
        }
    }

    private fun formatMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format("%.1fMB", mb)
    }
}
