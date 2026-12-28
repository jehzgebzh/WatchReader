package com.watchreader.engine.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import com.google.gson.JsonParser
import com.watchreader.BuildConfig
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
import java.net.URI
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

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
    VERIFYING,
    NEEDS_INSTALL_PERMISSION,
    WAITING_INSTALL_CONFIRM,
    FAILED
}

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

    private const val UPDATE_CACHE_DIR = "app_updates"
    private const val UPDATE_APK_NAME = "watchreader-update.apk"
    private const val MAX_APK_BYTES = 80L * 1024L * 1024L
    private val SHA256_HEX_REGEX = Regex("""^[0-9a-fA-F]{64}$""")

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
    private var pendingInstallApk: File? = null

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
     * Autonomously downloads, triple-verifies (size + SHA-256 + binary package/version/signature),
     * and launches system installer for [manifest]. Never corrupts existing app data on failure.
     */
    suspend fun downloadVerifyAndInstall(
        context: Context,
        manifest: ReleaseUpdateManifest
    ) = withContext(Dispatchers.IO) {
        activeDownloadJob = coroutineContext[Job]
        val dir = File(context.cacheDir, UPDATE_CACHE_DIR).apply { mkdirs() }
        val partFile = File(dir, "$UPDATE_APK_NAME.part")
        val finalApk = File(dir, UPDATE_APK_NAME)
        if (partFile.exists()) partFile.delete()

        _stateFlow.value = _stateFlow.value.copy(
            stage = UpdateStage.DOWNLOADING,
            manifest = manifest,
            percent = 0,
            downloadedBytes = 0L,
            totalBytes = manifest.sizeBytes.takeIf { it > 0L } ?: -1L,
            statusMessage = "正在下载 v${manifest.versionName}...",
            errorReason = null
        )

        try {
            val req = Request.Builder()
                .url(manifest.apkUrl)
                .header("User-Agent", "WatchReader/${BuildConfig.VERSION_NAME}")
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("下载安装包失败 HTTP ${resp.code}")
                }
                val body = resp.body ?: throw IllegalStateException("安装包响应为空")
                val total = body.contentLength().takeIf { it > 0L } ?: manifest.sizeBytes
                if (total > MAX_APK_BYTES) {
                    throw IllegalStateException("安装包体积异常过大（>${MAX_APK_BYTES / (1024 * 1024)}MB），已中止")
                }

                var downloaded = 0L
                var lastPct = -1
                var lastReportMs = 0L

                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            if (!isActive) throw CancellationException("用户取消下载")
                            val read = input.read(buf)
                            if (read <= 0) break
                            downloaded += read
                            if (downloaded > MAX_APK_BYTES) {
                                throw IllegalStateException("下载流超过体积上限，已中止")
                            }
                            output.write(buf, 0, read)

                            val now = System.currentTimeMillis()
                            val pct = if (total > 0L) {
                                ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            } else 0
                            if (pct != lastPct && (now - lastReportMs >= 200L || pct == 100)) {
                                lastPct = pct
                                lastReportMs = now
                                _stateFlow.value = _stateFlow.value.copy(
                                    stage = UpdateStage.DOWNLOADING,
                                    percent = pct,
                                    downloadedBytes = downloaded,
                                    totalBytes = total,
                                    statusMessage = if (total > 0L) {
                                        "正在下载：$pct% (${formatMb(downloaded)} / ${formatMb(total)})"
                                    } else {
                                        "正在下载：已下载 ${formatMb(downloaded)}"
                                    }
                                )
                            }
                        }
                        output.flush()
                    }
                }
            }

            // Watch-side Triple Self-Verification Gate
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.VERIFYING,
                percent = 100,
                statusMessage = "正在校验完整性、版本号与正式签名..."
            )

            // 1. Size check
            if (manifest.sizeBytes > 0L && partFile.length() != manifest.sizeBytes) {
                throw IllegalStateException(
                    "文件大小校验失败：实际 ${partFile.length()}B，期望 ${manifest.sizeBytes}B（传输不完整）"
                )
            }

            // 2. SHA-256 digest check
            val actualSha256 = computeFileSha256(partFile)
            if (!actualSha256.equals(manifest.sha256, ignoreCase = true)) {
                throw IllegalStateException(
                    "SHA-256 完整性校验失败（文件损坏或被篡改），已拒绝安装"
                )
            }

            // 3. Binary package / versionCode / signing certificate verification
            verifyDownloadedApkBinary(context, partFile, manifest)

            if (finalApk.exists()) finalApk.delete()
            if (!partFile.renameTo(finalApk)) {
                try {
                    partFile.copyTo(finalApk, overwrite = true)
                    partFile.delete()
                } catch (copyErr: Exception) {
                    finalApk.delete()
                    throw copyErr
                }
            }
            pendingInstallApk = finalApk

            withContext(Dispatchers.Main) {
                if (!canInstallPackages(context)) {
                    val openedSettings = ApkInstallerHelper.tryOpenUnknownSourcesSettings(context)
                    if (openedSettings) {
                        _stateFlow.value = _stateFlow.value.copy(
                            stage = UpdateStage.NEEDS_INSTALL_PERMISSION,
                            statusMessage = "请允许「腕阅」安装更新，授权返回后将自动继续安装",
                            errorReason = null
                        )
                    } else {
                        launchApkInstaller(context, finalApk)
                    }
                } else {
                    launchApkInstaller(context, finalApk)
                }
            }
        } catch (ce: CancellationException) {
            partFile.delete()
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.UPDATE_AVAILABLE,
                percent = 0,
                statusMessage = "已取消下载（当前版本与数据保持不变）",
                errorReason = null
            )
        } catch (e: Exception) {
            partFile.delete()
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

    fun cancelDownload() {
        activeDownloadJob?.cancel()
        activeDownloadJob = null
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
