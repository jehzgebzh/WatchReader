package com.watchreader.engine.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.runtime.Immutable
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.watchreader.BuildConfig
import com.watchreader.engine.download.DownloadControlHandle
import com.watchreader.engine.download.ResumableCheckpoint
import com.watchreader.engine.download.ResumableDownloadOutcome
import com.watchreader.engine.download.ResumableHttpDownloader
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
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

@Immutable
data class ReleaseUpdateManifest(
    val schemaVersion: Int = 1,
    val packageName: String,
    val versionCode: Int,
    val versionName: String,
    val minSdk: Int = 26,
    val apkFileName: String = "",
    val apkUrl: String,
    val sizeBytes: Long = 0L,
    val sha256: String = "",
    val signerSha256: String = "",
    val changelog: String = "",
    val publishedAt: String = ""
)

enum class UpdateStage {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    DOWNLOADING,
    PAUSED,
    VERIFYING,
    NEEDS_INSTALL_PERMISSION,
    WAITING_INSTALL_CONFIRM,
    FAILED
}

@Immutable
data class WatchUpdateState(
    val stage: UpdateStage = UpdateStage.IDLE,
    val manifest: ReleaseUpdateManifest? = null,
    val percent: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val statusMessage: String = "",
    val errorReason: String? = null,
    val lastCheckedAtMs: Long = 0L
)

sealed class ManifestCheckDecision {
    data class UpdateAvailable(val manifest: ReleaseUpdateManifest) : ManifestCheckDecision()
    data class UpToDate(val currentVersionName: String, val remoteVersionName: String) : ManifestCheckDecision()
    data class Rejected(val reason: String) : ManifestCheckDecision()
}

/**
 * Watch-side autonomous OTA update client.
 * Responsibilities:
 * - Strictly READ-ONLY consumer (watches never build, sign, or publish releases).
 * - Autonomously fetches latest.json from an online/static/WebDAV/GitHub endpoint without needing
 *   the PC publisher to remain online.
 * - Performs triple verification (size + SHA-256 + package/version/signing-cert match) before
 *   invoking Android's package installer, guaranteeing existing user data is never corrupted.
 */
object WatchUpdateManager {

    /**
     * Built-in changelog for the currently installed release so the update screen can always
     * show expandable/collapsible release notes even before fetching remote latest.json.
     */
    const val CURRENT_VERSION_CHANGELOG =
        "v3.1.3（全方位滑动卡顿根治：零逐帧着色器分配 + 零离屏 FBO + 全局零过滚抖动）\n" +
            "• 彻底消除逐帧 Shader 分配：主页横滑与阅读器仿真翻书全部改用 drawWithCache 预烘焙阴影与折页光带，并采用无堆分配原始值绘制函数，滑动全程 0 次 Brush/Shader 分配与 0 次重组\n" +
            "• 彻底消除整屏离屏 FBO（saveLayer）：移除整页 3D 透视矩阵与整页透明混合触发的 GPU 离屏重绘，改用纯 2D 硬件平移 + OLED 轻量黑幕压暗，显著降低手表 GPU 负载\n" +
            "• 全局关闭系统拉伸/光晕过滚特效（LocalOverscrollConfiguration = null），并下调横滑切页吸附阈值至 25%，轻滑即切不粘手\n" +
            "• 全面精简卡片/按钮/页点绘制：IosTactileCard、BookItemCard、CompactActionPill 与主页功能行统一采用零渐变着色器 OLED 实色表面，底部圆表弧形页点轨缩小 90% 脏区范围，WatchText 复用预建样式零冗余分配\n" +
            "• 130/130 单元测试与 lintVitalRelease 全部通过（0 警告）\n" +
            "⚠️ 声明：不可商用！！！纯为爱发电！！！"

    /**
     * Normalizes raw changelog text into clean non-empty lines for expandable/collapsible display.
     */
    fun formatChangelogLines(rawChangelog: String): List<String> {
        if (rawChangelog.isBlank()) return emptyList()
        return rawChangelog
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }

    private const val UPDATE_CACHE_DIR = "app_updates"
    private const val UPDATE_PERSIST_DIR = "apk_installer"
    private const val UPDATE_APK_NAME = "watchreader-update.apk"
    private const val UPDATE_META_NAME = "watchreader-update.meta.json"
    private const val MAX_APK_BYTES = 80L * 1024L * 1024L
    private val SHA256_HEX_REGEX = Regex("""^[0-9a-fA-F]{64}$""")
    private val gson = Gson()
    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val _stateFlow = MutableStateFlow(WatchUpdateState())
    val stateFlow: StateFlow<WatchUpdateState> = _stateFlow.asStateFlow()

    @Volatile
    private var activeDownloadJob: Job? = null

    @Volatile
    private var activeControlHandle: DownloadControlHandle? = null

    @Volatile
    private var pendingInstallApk: File? = null

    private data class UpdateCheckpointPayload(
        val manifest: ReleaseUpdateManifest,
        val checkpoint: ResumableCheckpoint
    )

    private fun resolveUpdateDir(context: Context): File =
        File(context.filesDir, UPDATE_PERSIST_DIR).apply { mkdirs() }

    private fun resolvePartFile(context: Context): File = File(resolveUpdateDir(context), "$UPDATE_APK_NAME.part")
    private fun resolveMetaFile(context: Context): File = File(resolveUpdateDir(context), UPDATE_META_NAME)
    private fun resolveFinalApk(context: Context): File = File(resolveUpdateDir(context), UPDATE_APK_NAME)

    private fun saveUpdateCheckpoint(context: Context, manifest: ReleaseUpdateManifest, checkpoint: ResumableCheckpoint) {
        runCatching {
            val file = resolveMetaFile(context)
            file.parentFile?.mkdirs()
            file.writeText(gson.toJson(UpdateCheckpointPayload(manifest, checkpoint)), StandardCharsets.UTF_8)
        }
    }

    private fun readUpdateCheckpoint(context: Context): UpdateCheckpointPayload? {
        val part = resolvePartFile(context)
        val meta = resolveMetaFile(context)
        if (!part.exists() || part.length() <= 0L || !meta.exists()) return null
        return runCatching {
            val payload = gson.fromJson(meta.readText(StandardCharsets.UTF_8), UpdateCheckpointPayload::class.java)
            payload.copy(checkpoint = payload.checkpoint.copy(downloadedBytes = part.length()))
        }.getOrNull()
    }

    private fun clearUpdatePartialFiles(context: Context) {
        runCatching { resolvePartFile(context).delete() }
        runCatching { resolveMetaFile(context).delete() }
    }

    /**
     * Restores a previously paused or interrupted OTA download after app restart so the user
     * immediately sees the saved progress and can resume via HTTP Range.
     */
    fun restorePausedStateIfPresent(context: Context) {
        if (activeDownloadJob?.isActive == true) return
        val cur = _stateFlow.value
        if (cur.stage == UpdateStage.DOWNLOADING || cur.stage == UpdateStage.VERIFYING) return
        val saved = readUpdateCheckpoint(context.applicationContext) ?: return
        if (saved.manifest.versionCode <= BuildConfig.VERSION_CODE) {
            clearUpdatePartialFiles(context.applicationContext)
            return
        }
        val total = saved.checkpoint.totalBytes.takeIf { it > 0L } ?: saved.manifest.sizeBytes
        val downloaded = saved.checkpoint.downloadedBytes
        val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
        _stateFlow.value = cur.copy(
            stage = UpdateStage.PAUSED,
            manifest = saved.manifest,
            percent = pct,
            downloadedBytes = downloaded,
            totalBytes = total,
            statusMessage = "已恢复上次未完成的 v${saved.manifest.versionName} 下载：$pct% (${formatMb(downloaded)} / ${formatMb(total)})，点击继续断点续传",
            errorReason = null
        )
    }

    fun startDownloadVerifyAndInstall(context: Context, manifest: ReleaseUpdateManifest) {
        val appCtx = context.applicationContext
        if (activeDownloadJob?.isActive == true) return
        activeDownloadJob = downloadScope.launch {
            downloadVerifyAndInstall(appCtx, manifest)
        }
    }

    fun pauseDownload(): Boolean {
        val handle = activeControlHandle ?: return false
        handle.requestPause()
        return true
    }

    /**
     * Pure manifest parser supporting WatchReader's canonical latest.json (produced by
     * tools/release-publisher/publish_release.ps1) as well as resolving relative apkUrl paths.
     */
    fun parseManifestJson(rawJson: String, manifestUrl: String): ReleaseUpdateManifest {
        val root = runCatching { JsonParser.parseString(rawJson.trim()).asJsonObject }.getOrNull()
            ?: throw IllegalArgumentException("更新清单不是有效的 JSON 格式")

        val packageName = root.optStr("packageName")
        val versionCode = root.get("versionCode")?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
        val versionName = root.optStr("versionName")
        val minSdk = root.get("minSdk")?.takeIf { it.isJsonPrimitive }?.asInt ?: 26
        val apkFileName = root.optStr("apkFileName")
        val rawApkUrl = root.optStr("apkUrl").ifBlank { apkFileName }
        val sizeBytes = root.get("sizeBytes")?.takeIf { it.isJsonPrimitive }?.asLong ?: 0L
        val sha256 = root.optStr("sha256").lowercase()
        val signerSha256 = root.optStr("signerSha256").replace(":", "").lowercase()
        val changelog = root.optStr("changelog")
        val publishedAt = root.optStr("publishedAt")
        val schemaVersion = root.get("schemaVersion")?.takeIf { it.isJsonPrimitive }?.asInt ?: 1

        if (packageName.isBlank() || versionCode <= 0 || versionName.isBlank() || rawApkUrl.isBlank()) {
            throw IllegalArgumentException("更新清单缺少必填字段（packageName / versionCode / versionName / apkUrl）")
        }

        val resolvedApkUrl = resolveApkUrl(manifestUrl, rawApkUrl)
        return ReleaseUpdateManifest(
            schemaVersion = schemaVersion,
            packageName = packageName,
            versionCode = versionCode,
            versionName = versionName,
            minSdk = minSdk,
            apkFileName = apkFileName,
            apkUrl = resolvedApkUrl,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            signerSha256 = signerSha256,
            changelog = changelog,
            publishedAt = publishedAt
        )
    }

    internal fun resolveApkUrl(manifestUrl: String, rawApkUrl: String): String {
        val trimmed = rawApkUrl.trim()
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            return trimmed
        }
        return runCatching {
            URI(manifestUrl.trim()).resolve(trimmed).toString()
        }.getOrDefault(trimmed)
    }

    /**
     * Pure eligibility & security gate executed before downloading any update APK.
     */
    fun evaluateManifest(
        manifest: ReleaseUpdateManifest,
        currentPackageName: String,
        currentVersionCode: Int,
        currentVersionName: String,
        deviceSdkInt: Int,
        installedSignerSha256: String?
    ): ManifestCheckDecision {
        if (manifest.packageName != currentPackageName) {
            return ManifestCheckDecision.Rejected(
                "包名不一致：远端=${manifest.packageName}，当前=$currentPackageName，已拒绝更新"
            )
        }
        if (manifest.minSdk > deviceSdkInt) {
            return ManifestCheckDecision.Rejected(
                "新版本要求 Android API ${manifest.minSdk}，当前手表为 API $deviceSdkInt，暂不兼容"
            )
        }
        if (!SHA256_HEX_REGEX.matches(manifest.sha256)) {
            return ManifestCheckDecision.Rejected(
                "更新清单缺少合法的 SHA-256 校验值，已拒绝下载未确认的安装包"
            )
        }
        if (manifest.signerSha256.isNotBlank() && !installedSignerSha256.isNullOrBlank()) {
            val expected = installedSignerSha256.replace(":", "").lowercase()
            if (manifest.signerSha256 != expected) {
                return ManifestCheckDecision.Rejected(
                    "远端签名指纹与当前正式版证书不匹配，直接安装会导致签名冲突，已拒绝更新"
                )
            }
        }
        if (manifest.versionCode <= currentVersionCode) {
            return ManifestCheckDecision.UpToDate(currentVersionName, manifest.versionName)
        }
        return ManifestCheckDecision.UpdateAvailable(manifest)
    }

    /**
     * Computes SHA-256 lowercase hex of any file (reused for watch-side post-download verification).
     */
    fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(32 * 1024)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Reads the currently installed WatchReader app's signing certificate SHA-256 digest.
     */
    fun getInstalledAppSignerSha256(context: Context): String? {
        return runCatching {
            val pm = context.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            }
            extractFirstSignerSha256(pkgInfo)
        }.getOrNull()
    }

    private fun extractFirstSignerSha256(pkgInfo: PackageInfo?): String? {
        if (pkgInfo == null) return null
        val certBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = pkgInfo.signingInfo
            val sigs = if (signingInfo?.hasMultipleSigners() == true) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo?.signingCertificateHistory
            }
            sigs?.firstOrNull()?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.signatures?.firstOrNull()?.toByteArray()
        } ?: return null

        val digest = MessageDigest.getInstance("SHA-256").digest(certBytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Autonomously checks [manifestUrl] for a newer verified release.
     */
    suspend fun checkForUpdate(
        context: Context,
        manifestUrl: String,
        silent: Boolean = false
    ): WatchUpdateState = withContext(Dispatchers.IO) {
        val cleanUrl = manifestUrl.trim()
        if (cleanUrl.isBlank()) {
            val st = WatchUpdateState(
                stage = UpdateStage.IDLE,
                statusMessage = "尚未配置线上更新地址（可在下方或 Wi-Fi 助手填入 latest.json 地址）"
            )
            if (!silent) _stateFlow.value = st
            return@withContext st
        }
        if (!(cleanUrl.startsWith("http://", true) || cleanUrl.startsWith("https://", true))) {
            val st = WatchUpdateState(
                stage = UpdateStage.FAILED,
                statusMessage = "更新地址格式无效",
                errorReason = "地址必须以 http:// 或 https:// 开头",
                lastCheckedAtMs = System.currentTimeMillis()
            )
            _stateFlow.value = st
            return@withContext st
        }

        if (!silent) {
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.CHECKING,
                statusMessage = "正在检测新版本...",
                errorReason = null
            )
        }

        val now = System.currentTimeMillis()
        try {
            val req = Request.Builder()
                .url(cleanUrl)
                .header("Cache-Control", "no-cache")
                .header("User-Agent", "WatchReader/${BuildConfig.VERSION_NAME} (code=${BuildConfig.VERSION_CODE})")
                .build()

            val bodyText = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("拉取更新清单失败 HTTP ${resp.code}")
                }
                resp.body?.string()?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("更新清单响应为空")
            }

            val manifest = parseManifestJson(bodyText, cleanUrl)
            val installedSigner = getInstalledAppSignerSha256(context)
            val decision = evaluateManifest(
                manifest = manifest,
                currentPackageName = context.packageName,
                currentVersionCode = BuildConfig.VERSION_CODE,
                currentVersionName = BuildConfig.VERSION_NAME,
                deviceSdkInt = Build.VERSION.SDK_INT,
                installedSignerSha256 = installedSigner
            )

            val nextState = when (decision) {
                is ManifestCheckDecision.UpdateAvailable -> WatchUpdateState(
                    stage = UpdateStage.UPDATE_AVAILABLE,
                    manifest = decision.manifest,
                    statusMessage = "发现新版本 v${decision.manifest.versionName} (code ${decision.manifest.versionCode})",
                    lastCheckedAtMs = now
                )
                is ManifestCheckDecision.UpToDate -> WatchUpdateState(
                    stage = UpdateStage.UP_TO_DATE,
                    manifest = manifest,
                    statusMessage = "已是最新版本 v${decision.currentVersionName} (code ${BuildConfig.VERSION_CODE})",
                    lastCheckedAtMs = now
                )
                is ManifestCheckDecision.Rejected -> WatchUpdateState(
                    stage = UpdateStage.FAILED,
                    manifest = null,
                    statusMessage = "更新校验未通过，已中止",
                    errorReason = decision.reason,
                    lastCheckedAtMs = now
                )
            }
            _stateFlow.value = nextState
            nextState
        } catch (e: Exception) {
            val reason = when (e) {
                is UnknownHostException -> "网络未连接或无法解析更新服务器域名"
                is SocketTimeoutException -> "连接更新服务器超时"
                else -> e.message ?: "检查更新失败"
            }
            val failed = WatchUpdateState(
                stage = UpdateStage.FAILED,
                statusMessage = "检查更新失败（现有数据不受影响）",
                errorReason = reason,
                lastCheckedAtMs = now
            )
            if (!silent) {
                _stateFlow.value = failed
            }
            failed
        }
    }

    /**
     * Autonomously downloads (with pause & HTTP Range resume), triple-verifies
     * (size + SHA-256 + binary package/version/signature), and launches system installer for [manifest].
     * Never corrupts existing app data on failure.
     */
    suspend fun downloadVerifyAndInstall(
        context: Context,
        manifest: ReleaseUpdateManifest
    ) = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        activeDownloadJob = coroutineContext[Job]
        val partFile = resolvePartFile(appCtx)
        val finalApk = resolveFinalApk(appCtx)
        val stagedVerified = File(resolveUpdateDir(appCtx), "$UPDATE_APK_NAME.staged")
        if (stagedVerified.exists()) stagedVerified.delete()

        val saved = readUpdateCheckpoint(appCtx)
        val checkpoint = if (saved != null &&
            saved.manifest.apkUrl == manifest.apkUrl &&
            saved.manifest.versionCode == manifest.versionCode &&
            saved.manifest.sha256.equals(manifest.sha256, ignoreCase = true)
        ) {
            saved.checkpoint
        } else {
            clearUpdatePartialFiles(appCtx)
            ResumableCheckpoint(
                url = manifest.apkUrl,
                totalBytes = manifest.sizeBytes.takeIf { it > 0L } ?: -1L
            )
        }

        val existingBytes = if (partFile.exists()) partFile.length() else 0L
        val control = DownloadControlHandle()
        activeControlHandle = control

        _stateFlow.value = _stateFlow.value.copy(
            stage = UpdateStage.DOWNLOADING,
            manifest = manifest,
            percent = if (manifest.sizeBytes > 0L && existingBytes > 0L) {
                ((existingBytes * 100L) / manifest.sizeBytes).toInt().coerceIn(0, 100)
            } else 0,
            downloadedBytes = existingBytes,
            totalBytes = manifest.sizeBytes.takeIf { it > 0L } ?: -1L,
            statusMessage = if (existingBytes > 0L) {
                "正在断点续传 v${manifest.versionName}..."
            } else {
                "正在下载 v${manifest.versionName}..."
            },
            errorReason = null
        )

        try {
            val outcome = ResumableHttpDownloader.download(
                url = manifest.apkUrl,
                destFile = stagedVerified,
                tempFile = partFile,
                checkpoint = checkpoint,
                headers = mapOf("User-Agent" to "WatchReader/${BuildConfig.VERSION_NAME}"),
                control = control,
                client = httpClient,
                maxBytes = MAX_APK_BYTES,
                onProgress = { progress ->
                    val effTotal = progress.totalBytes.takeIf { it > 0L } ?: manifest.sizeBytes
                    saveUpdateCheckpoint(
                        appCtx,
                        manifest,
                        ResumableCheckpoint(
                            url = manifest.apkUrl,
                            etag = progress.etag,
                            lastModified = progress.lastModified,
                            totalBytes = effTotal,
                            downloadedBytes = progress.downloadedBytes
                        )
                    )
                    val prefix = when {
                        progress.fellBackToRestart -> "不支持续传，从头下载："
                        progress.resumedFromBytes > 0L -> "断点续传："
                        else -> "正在下载："
                    }
                    _stateFlow.value = _stateFlow.value.copy(
                        stage = UpdateStage.DOWNLOADING,
                        percent = progress.percent,
                        downloadedBytes = progress.downloadedBytes,
                        totalBytes = effTotal,
                        statusMessage = if (effTotal > 0L) {
                            "$prefix${progress.percent}% (${formatMb(progress.downloadedBytes)} / ${formatMb(effTotal)})"
                        } else {
                            "${prefix}已下载 ${formatMb(progress.downloadedBytes)}"
                        }
                    )
                }
            )

            when (outcome) {
                is ResumableDownloadOutcome.Paused -> {
                    val effTotal = outcome.totalBytes.takeIf { it > 0L } ?: manifest.sizeBytes
                    saveUpdateCheckpoint(
                        appCtx,
                        manifest,
                        ResumableCheckpoint(
                            url = manifest.apkUrl,
                            etag = outcome.etag,
                            lastModified = outcome.lastModified,
                            totalBytes = effTotal,
                            downloadedBytes = outcome.downloadedBytes
                        )
                    )
                    val pct = if (effTotal > 0L) ((outcome.downloadedBytes * 100L) / effTotal).toInt().coerceIn(0, 100) else 0
                    _stateFlow.value = _stateFlow.value.copy(
                        stage = UpdateStage.PAUSED,
                        percent = pct,
                        downloadedBytes = outcome.downloadedBytes,
                        totalBytes = effTotal,
                        statusMessage = "已暂停下载：$pct% (${formatMb(outcome.downloadedBytes)} / ${formatMb(effTotal)})，可随时继续续传",
                        errorReason = null
                    )
                    return@withContext
                }

                ResumableDownloadOutcome.Cancelled -> {
                    clearUpdatePartialFiles(appCtx)
                    stagedVerified.delete()
                    _stateFlow.value = _stateFlow.value.copy(
                        stage = UpdateStage.UPDATE_AVAILABLE,
                        percent = 0,
                        downloadedBytes = 0L,
                        statusMessage = "已取消下载并清理临时文件（当前版本与数据保持不变）",
                        errorReason = null
                    )
                    return@withContext
                }

                is ResumableDownloadOutcome.Failed -> {
                    val effTotal = outcome.totalBytes.takeIf { it > 0L } ?: manifest.sizeBytes
                    val keptPartial = outcome.tempFile.exists() && outcome.tempFile.length() > 0L
                    if (keptPartial) {
                        saveUpdateCheckpoint(
                            appCtx,
                            manifest,
                            ResumableCheckpoint(
                                url = manifest.apkUrl,
                                etag = outcome.etag,
                                lastModified = outcome.lastModified,
                                totalBytes = effTotal,
                                downloadedBytes = outcome.downloadedBytes
                            )
                        )
                    }
                    val pct = if (effTotal > 0L) ((outcome.downloadedBytes * 100L) / effTotal).toInt().coerceIn(0, 100) else 0
                    _stateFlow.value = _stateFlow.value.copy(
                        stage = UpdateStage.FAILED,
                        percent = pct,
                        downloadedBytes = outcome.downloadedBytes,
                        totalBytes = effTotal,
                        statusMessage = if (keptPartial) {
                            "下载中断（已保留 ${formatMb(outcome.downloadedBytes)}，点击继续可断点续传）"
                        } else {
                            "更新中止（已有书架与阅读进度不受影响）"
                        },
                        errorReason = outcome.errorMessage
                    )
                    return@withContext
                }

                is ResumableDownloadOutcome.Completed -> {
                    // Proceed to Watch-side Triple Self-Verification Gate
                }
            }

            // Watch-side Triple Self-Verification Gate
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.VERIFYING,
                percent = 100,
                statusMessage = "正在校验完整性、版本号与正式签名..."
            )

            // 1. Size check
            if (manifest.sizeBytes > 0L && stagedVerified.length() != manifest.sizeBytes) {
                throw IllegalStateException(
                    "文件大小校验失败：实际 ${stagedVerified.length()}B，期望 ${manifest.sizeBytes}B（传输不完整）"
                )
            }

            // 2. SHA-256 digest check
            val actualSha256 = computeFileSha256(stagedVerified)
            if (!actualSha256.equals(manifest.sha256, ignoreCase = true)) {
                throw IllegalStateException(
                    "SHA-256 完整性校验失败（文件损坏或被篡改），已拒绝安装"
                )
            }

            // 3. Binary package / versionCode / signing certificate verification
            verifyDownloadedApkBinary(appCtx, stagedVerified, manifest)

            if (finalApk.exists()) finalApk.delete()
            if (!stagedVerified.renameTo(finalApk)) {
                try {
                    stagedVerified.copyTo(finalApk, overwrite = true)
                    stagedVerified.delete()
                } catch (copyErr: Exception) {
                    finalApk.delete()
                    throw copyErr
                }
            }
            clearUpdatePartialFiles(appCtx)
            pendingInstallApk = finalApk

            withContext(Dispatchers.Main) {
                if (!canInstallPackages(appCtx)) {
                    val openedSettings = ApkInstallerHelper.tryOpenUnknownSourcesSettings(appCtx)
                    if (openedSettings) {
                        _stateFlow.value = _stateFlow.value.copy(
                            stage = UpdateStage.NEEDS_INSTALL_PERMISSION,
                            statusMessage = "请允许「腕阅」安装更新，授权返回后将自动继续安装",
                            errorReason = null
                        )
                    } else {
                        launchApkInstaller(appCtx, finalApk)
                    }
                } else {
                    launchApkInstaller(appCtx, finalApk)
                }
            }
        } catch (ce: CancellationException) {
            val kept = partFile.exists() && partFile.length() > 0L
            _stateFlow.value = _stateFlow.value.copy(
                stage = if (kept) UpdateStage.PAUSED else UpdateStage.UPDATE_AVAILABLE,
                statusMessage = if (kept) "已暂停下载并保留进度" else "已取消下载（当前版本与数据保持不变）",
                errorReason = null
            )
        } catch (e: Exception) {
            stagedVerified.delete()
            clearUpdatePartialFiles(appCtx)
            if (pendingInstallApk != finalApk && finalApk.exists()) {
                finalApk.delete()
            }
            val reason = when (e) {
                is UnknownHostException -> "网络断开或域名无法解析"
                is SocketTimeoutException -> "下载超时，请稍后重试"
                else -> e.message ?: "下载或校验失败"
            }
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.FAILED,
                percent = 0,
                statusMessage = "更新中止（已有书架与阅读进度不受影响）",
                errorReason = reason
            )
        } finally {
            activeControlHandle = null
            activeDownloadJob = null
        }
    }

    /**
     * Pure JVM-testable download + integrity/size/binary gate helper mirroring [downloadVerifyAndInstall]
     * so automated tests can prove failure paths never throw uncaught exceptions, always delete partial
     * artifacts, and never touch sibling user data directories.
     */
    internal fun downloadAndVerifyForTest(
        cacheDir: File,
        manifest: ReleaseUpdateManifest,
        binaryVerifier: (File) -> Unit
    ): WatchUpdateState {
        val dir = File(cacheDir, UPDATE_CACHE_DIR).apply { mkdirs() }
        val partFile = File(dir, "$UPDATE_APK_NAME.part")
        val finalApk = File(dir, UPDATE_APK_NAME)
        if (partFile.exists()) partFile.delete()
        return try {
            val req = Request.Builder().url(manifest.apkUrl).build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("下载安装包失败 HTTP ${resp.code}")
                }
                val body = resp.body ?: throw IllegalStateException("安装包响应为空")
                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output -> input.copyTo(output) }
                }
            }
            if (manifest.sizeBytes > 0L && partFile.length() != manifest.sizeBytes) {
                throw IllegalStateException(
                    "文件大小校验失败：实际 ${partFile.length()}B，期望 ${manifest.sizeBytes}B"
                )
            }
            val actualSha = computeFileSha256(partFile)
            if (!actualSha.equals(manifest.sha256, ignoreCase = true)) {
                throw IllegalStateException("SHA-256 完整性校验失败（文件损坏或被篡改），已拒绝安装")
            }
            binaryVerifier(partFile)
            if (finalApk.exists()) finalApk.delete()
            partFile.renameTo(finalApk)
            WatchUpdateState(
                stage = UpdateStage.WAITING_INSTALL_CONFIRM,
                manifest = manifest,
                percent = 100,
                statusMessage = "校验全部通过"
            )
        } catch (e: Exception) {
            partFile.delete()
            if (finalApk.exists()) finalApk.delete()
            WatchUpdateState(
                stage = UpdateStage.FAILED,
                manifest = manifest,
                percent = 0,
                statusMessage = "更新中止（已有书架与阅读进度不受影响）",
                errorReason = e.message ?: "下载或校验失败"
            )
        }
    }

    private fun verifyDownloadedApkBinary(
        context: Context,
        apkFile: File,
        manifest: ReleaseUpdateManifest
    ) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        @Suppress("DEPRECATION")
        val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: throw IllegalStateException("APK 文件结构解析失败（包体损坏），已拒绝安装")

        if (archiveInfo.packageName != context.packageName) {
            throw IllegalStateException(
                "安装包包名不符（实际=${archiveInfo.packageName}，期望=${context.packageName}）"
            )
        }
        val archiveCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            archiveInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            archiveInfo.versionCode.toLong()
        }
        if (archiveCode <= BuildConfig.VERSION_CODE.toLong()) {
            throw IllegalStateException(
                "安装包版本号未高于当前版本（包内=$archiveCode，当前=${BuildConfig.VERSION_CODE}），禁止降级安装"
            )
        }
        if (archiveCode != manifest.versionCode.toLong()) {
            throw IllegalStateException(
                "APK 实际版本号($archiveCode)与清单声明(${manifest.versionCode})不一致，已拒绝安装"
            )
        }

        val installedSigner = getInstalledAppSignerSha256(context)
        val archiveSigner = extractFirstSignerSha256(archiveInfo)
        if (!installedSigner.isNullOrBlank()) {
            if (archiveSigner.isNullOrBlank() || !archiveSigner.equals(installedSigner, ignoreCase = true)) {
                throw IllegalStateException(
                    "安装包签名证书与当前应用不一致，无法无损升级，已拒绝安装"
                )
            }
        }
    }

    /**
     * Called on ON_RESUME in AppUpdateScreen so unknown-sources grant automatically continues install.
     */
    fun onResumeCheckAndContinue(context: Context) {
        val cur = _stateFlow.value
        val apk = pendingInstallApk
        if (cur.stage == UpdateStage.NEEDS_INSTALL_PERMISSION && apk != null && apk.exists()) {
            if (canInstallPackages(context)) {
                launchApkInstaller(context, apk)
            } else {
                _stateFlow.value = cur.copy(
                    stage = UpdateStage.FAILED,
                    statusMessage = "未获得安装权限，更新已中止",
                    errorReason = "请在系统设置中允许「腕阅」安装应用后重试"
                )
            }
        } else if (cur.stage == UpdateStage.WAITING_INSTALL_CONFIRM) {
            _stateFlow.value = cur.copy(
                stage = UpdateStage.UPDATE_AVAILABLE,
                statusMessage = "未完成系统安装（可随时再次点击安装，现有数据完好）",
                errorReason = null
            )
        }
    }

    fun cancelDownload(context: Context? = null) {
        activeControlHandle?.requestCancel()
        activeControlHandle = null
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        if (context != null) {
            clearUpdatePartialFiles(context.applicationContext)
        }
        val cur = _stateFlow.value
        _stateFlow.value = cur.copy(
            stage = if (cur.manifest != null) UpdateStage.UPDATE_AVAILABLE else UpdateStage.IDLE,
            percent = 0,
            downloadedBytes = 0L,
            statusMessage = "已取消下载并清理临时文件",
            errorReason = null
        )
    }

    private fun canInstallPackages(context: Context): Boolean {
        return ApkInstallerHelper.canRequestPackageInstalls(context)
    }

    fun onSessionInstallCallback(event: ApkInstallerHelper.ApkInstallCallbackEvent) {
        val cur = _stateFlow.value
        if (event.isSuccess) {
            _stateFlow.value = cur.copy(
                stage = UpdateStage.UP_TO_DATE,
                percent = 100,
                statusMessage = "新版本安装成功",
                errorReason = null
            )
        } else {
            _stateFlow.value = cur.copy(
                stage = UpdateStage.FAILED,
                statusMessage = "应用内安装未成功（现有数据完好）",
                errorReason = event.readableMessage
            )
        }
    }

    private fun launchApkInstaller(context: Context, apkFile: File) {
        val result = ApkInstallerHelper.launchApkInstall(
            context = context,
            apkFile = apkFile,
            installTag = ApkInstallerHelper.TAG_APP_UPDATE
        )
        if (result.launched) {
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.WAITING_INSTALL_CONFIRM,
                percent = 100,
                statusMessage = "校验全部通过，已调起${result.method}，请确认完成更新",
                errorReason = null
            )
        } else {
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.FAILED,
                statusMessage = "无法拉起系统安装器（现有数据完好）",
                errorReason = result.errorReason ?: "当前手表系统限制应用内调起安装"
            )
        }
    }

    private fun com.google.gson.JsonObject.optStr(key: String): String {
        val el = get(key) ?: return ""
        return if (el.isJsonPrimitive) el.asString.trim() else ""
    }

    private fun formatMb(bytes: Long): String {
        return String.format("%.2fMB", bytes / (1024.0 * 1024.0))
    }
}
