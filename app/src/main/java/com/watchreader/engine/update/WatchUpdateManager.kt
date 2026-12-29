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
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile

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
    SAVED_LOCAL,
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
    val lastCheckedAtMs: Long = 0L,
    val savedApkPath: String? = null,
    val savedApkFileName: String? = null,
    val savedToPublicDownloads: Boolean = false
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
        "v3.2.6（Android 7.0/7.1 深度修复与专项优化：补齐桌面图标 + 存储/媒体库/旧 WebView/TLS/低内存全修复）\n" +
            "• 修复 Android 7.0/7.1（API 24/25）桌面图标显示不出问题：此前仅含 Android 8+ 的 mipmap-anydpi-v26 自适应图标，现已补齐全套 5 档分辨率（mdpi/hdpi/xhdpi/xxhdpi/xxxhdpi）方形与圆形 PNG 桌面图标\n" +
            "• 修复 Android 7 核心兼容缺陷：API 24–28 存储授权补齐同步申请读写权限；修复媒体库扫描 _display_name 为空漏书；修复 Android 7 WebView 运行时崩溃自纠错；预装过旧 WebView（<v80）自动模式智能切入自带原生浏览器防白屏；OkHttp 补齐 COMPATIBLE_TLS 套件兼容\n" +
            "• Android 7 低配专项流畅与内存优化：Wi-Fi 助手网卡探测/启服/二维码生成全异步下沉（省 63% 二维码内存）；原生网页插图低配改用 RGB_565 + 300px 上限（省 75% 内存）；悬浮校准按钮零重组优化\n" +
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

    @Volatile
    private var cachedInstalledSigners: Set<String>? = null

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
            downloadVerifyAndInstall(appCtx, manifest, installAfterDownload = true)
        }
    }

    /**
     * Downloads, verifies (size + SHA-256 + package/version/signing cert), and saves the APK
     * directly into the watch's readable local directory (`Download/WatchReader/` + app-external
     * readable directory) without forcing the system installer popup.
     */
    fun startDownloadAndSaveOnly(context: Context, manifest: ReleaseUpdateManifest) {
        val appCtx = context.applicationContext
        if (activeDownloadJob?.isActive == true) return
        activeDownloadJob = downloadScope.launch {
            downloadVerifyAndInstall(appCtx, manifest, installAfterDownload = false)
        }
    }

    /**
     * Resolves the canonical versioned filename saved into the watch's local readable directory.
     */
    fun resolveSavedApkFileName(manifest: ReleaseUpdateManifest): String {
        return ApkInstallerHelper.buildReadableApkFileName(
            preferredName = manifest.apkFileName,
            versionName = manifest.versionName,
            versionCode = manifest.versionCode
        )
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
        return digest.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    /**
     * Reads all signing certificate SHA-256 digests of the currently installed WatchReader app.
     * Resilient on Huawei Watch / HarmonyOS Android containers where single-flag PackageManager calls
     * can return null signingInfo.
     */
    fun getInstalledAppSignersSha256(context: Context): Set<String> {
        cachedInstalledSigners?.let { return it }
        val fromPm = runCatching {
            val pm = context.packageManager
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                runCatching {
                    pm.getPackageInfo(
                        context.packageName,
                        PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
                    )
                }.getOrNull() ?: pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            }
            extractAllSignerSha256s(pkgInfo)
        }.getOrDefault(emptySet())
        if (fromPm.isNotEmpty()) {
            cachedInstalledSigners = fromPm
            return fromPm
        }

        // Fallback: read the installed APK's own JAR signing certificate directly
        val sourceDir = runCatching { context.applicationInfo?.sourceDir }.getOrNull()
        if (!sourceDir.isNullOrBlank()) {
            val apk = File(sourceDir)
            if (apk.exists() && apk.canRead()) {
                val fromJar = extractSignerSha256sFromApkJar(apk)
                if (fromJar.isNotEmpty()) {
                    cachedInstalledSigners = fromJar
                    return fromJar
                }
            }
        }
        return emptySet()
    }

    /**
     * Reads the currently installed WatchReader app's primary signing certificate SHA-256 digest.
     */
    fun getInstalledAppSignerSha256(context: Context): String? {
        return getInstalledAppSignersSha256(context).firstOrNull()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    private fun extractAllSignerSha256s(pkgInfo: PackageInfo?): Set<String> {
        if (pkgInfo == null) return emptySet()
        val out = LinkedHashSet<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = pkgInfo.signingInfo
            signingInfo?.apkContentsSigners?.forEach { sig ->
                runCatching { out.add(sha256Hex(sig.toByteArray())) }
            }
            signingInfo?.signingCertificateHistory?.forEach { sig ->
                runCatching { out.add(sha256Hex(sig.toByteArray())) }
            }
        }
        @Suppress("DEPRECATION")
        pkgInfo.signatures?.forEach { sig ->
            runCatching { out.add(sha256Hex(sig.toByteArray())) }
        }
        return out
    }

    /**
     * Pure-Java APK JAR signing certificate extractor (100% independent of OEM PackageManager bugs
     * such as Huawei Watch HarmonyOS returning null signingInfo from getPackageArchiveInfo).
     */
    internal fun extractSignerSha256sFromApkJar(apkFile: File): Set<String> {
        if (!apkFile.exists() || apkFile.length() <= 0L) return emptySet()
        return runCatching {
            val out = LinkedHashSet<String>()
            JarFile(apkFile, true).use { jar ->
                val priorityNames = listOf("AndroidManifest.xml", "classes.dex", "resources.arsc")
                val candidateEntries = buildList {
                    for (name in priorityNames) {
                        jar.getJarEntry(name)?.let { add(it) }
                    }
                    if (isEmpty()) {
                        val entries = jar.entries()
                        while (entries.hasMoreElements()) {
                            val e = entries.nextElement()
                            if (!e.isDirectory && !e.name.startsWith("META-INF/", ignoreCase = true)) {
                                add(e)
                                break
                            }
                        }
                    }
                }
                val buf = ByteArray(16 * 1024)
                for (entry in candidateEntries) {
                    jar.getInputStream(entry).use { input ->
                        while (input.read(buf) >= 0) {
                            // JarVerifier populates entry.certificates only after reading the entry to EOF
                        }
                    }
                    entry.certificates?.forEach { cert ->
                        runCatching { out.add(sha256Hex(cert.encoded)) }
                    }
                    entry.codeSigners?.forEach { cs ->
                        cs.signerCertPath?.certificates?.firstOrNull()?.let { cert ->
                            runCatching { out.add(sha256Hex(cert.encoded)) }
                        }
                    }
                    if (out.isNotEmpty()) break
                }
            }
            out
        }.getOrDefault(emptySet())
    }

    /**
     * Pure Huawei-resilient signer decision gate (100% JVM unit-testable).
     * Returns `null` when verification succeeds, or a clear Chinese error reason when rejected.
     */
    internal fun verifyArchiveSignersDecision(
        installedSigners: Set<String>,
        archiveSigners: Set<String>,
        manifestSignerSha256: String,
        fileSha256Verified: Boolean
    ): String? {
        val normInstalled = installedSigners.map { it.replace(":", "").lowercase() }.filter { it.isNotBlank() }.toSet()
        if (normInstalled.isEmpty()) return null

        val normArchive = archiveSigners.map { it.replace(":", "").lowercase() }.filter { it.isNotBlank() }.toSet()
        if (normArchive.isNotEmpty()) {
            if (normArchive.any { it in normInstalled }) return null
            val archShort = normArchive.first().take(8)
            val instShort = normInstalled.first().take(8)
            return "安装包签名证书($archShort)与当前应用($instShort)不一致，无法无损升级，已拒绝安装"
        }

        // Huawei Watch / HarmonyOS fallback:
        // If PackageManager returned null signingInfo AND the archive has no readable V1 JAR cert,
        // trust the already-verified APK file SHA-256 + matching manifest.signerSha256 and let the
        // Android system installer perform its native cryptographic V2/V3 signature check.
        val normManifestSigner = manifestSignerSha256.replace(":", "").lowercase().trim()
        if (fileSha256Verified && normManifestSigner.isNotBlank() && normManifestSigner in normInstalled) {
            return null
        }
        return "无法读取安装包签名证书且清单证书不匹配，已拒绝安装"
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
     * (size + SHA-256 + binary package/version/signature), saves a readable copy into the watch's
     * local directory (`Download/WatchReader/` + app-external readable dir), and optionally
     * launches the system installer when [installAfterDownload] is true.
     * Never corrupts existing app data on failure.
     */
    suspend fun downloadVerifyAndInstall(
        context: Context,
        manifest: ReleaseUpdateManifest,
        installAfterDownload: Boolean = true
    ) = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        activeDownloadJob = coroutineContext[Job]
        val partFile = resolvePartFile(appCtx)
        val finalApk = resolveFinalApk(appCtx)
        val savedFileName = resolveSavedApkFileName(manifest)
        // MUST end with ".apk" — Huawei Watch / HarmonyOS HwPackageParser refuses or drops
        // signingInfo when parsing archive files with non-.apk suffixes such as ".staged"!
        val stagedVerified = File(resolveUpdateDir(appCtx), "watchreader-update-staged.apk")
        if (stagedVerified.exists()) stagedVerified.delete()

        // Fast-path reuse: if finalApk already exists and matches exact size + SHA-256 for this
        // manifest, skip re-downloading 2MB+ over slow watch Wi-Fi/Bluetooth and go straight to
        // local save & optional install.
        val reuseReadyApk = finalApk.exists() &&
            (manifest.sizeBytes <= 0L || finalApk.length() == manifest.sizeBytes) &&
            runCatching { computeFileSha256(finalApk).equals(manifest.sha256, ignoreCase = true) }.getOrDefault(false)

        if (reuseReadyApk) {
            try {
                _stateFlow.value = _stateFlow.value.copy(
                    stage = UpdateStage.VERIFYING,
                    manifest = manifest,
                    percent = 100,
                    statusMessage = "检测到已下载完成的校验安装包，正在复核并保存到本地目录..."
                )
                verifyDownloadedApkBinary(
                    context = appCtx,
                    apkFile = finalApk,
                    manifest = manifest,
                    fileSha256Verified = true,
                    requireHigherVersionCode = installAfterDownload
                )
                val savedResult = ApkInstallerHelper.saveApkToReadableLocalDir(
                    context = appCtx,
                    sourceApk = finalApk,
                    fileName = savedFileName
                ).getOrNull()
                pendingInstallApk = savedResult?.appExternalFile ?: finalApk
                if (!installAfterDownload) {
                    val pathText = savedResult?.primaryDisplayPath ?: finalApk.absolutePath
                    _stateFlow.value = _stateFlow.value.copy(
                        stage = UpdateStage.SAVED_LOCAL,
                        manifest = manifest,
                        percent = 100,
                        downloadedBytes = finalApk.length(),
                        totalBytes = finalApk.length(),
                        savedApkPath = pathText,
                        savedApkFileName = savedResult?.fileName ?: savedFileName,
                        savedToPublicDownloads = savedResult?.publicDownloadSaved == true,
                        statusMessage = "安装包已校验并保存到本地目录：$pathText（文件管理器与本应用「本地文件」均可读取）",
                        errorReason = null
                    )
                    return@withContext
                }
                _stateFlow.value = _stateFlow.value.copy(
                    savedApkPath = savedResult?.primaryDisplayPath,
                    savedApkFileName = savedResult?.fileName ?: savedFileName,
                    savedToPublicDownloads = savedResult?.publicDownloadSaved == true
                )
                withContext(Dispatchers.Main) {
                    handlePermissionAndLaunchInstall(
                        context = appCtx,
                        apkFile = pendingInstallApk ?: finalApk,
                        preferredFileName = savedFileName,
                        strategy = ApkInstallerHelper.InstallStrategy.AUTO
                    )
                }
                return@withContext
            } catch (_: Exception) {
                // Fall through to fresh download if cached APK failed binary verification
                finalApk.delete()
            }
        }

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
            verifyDownloadedApkBinary(
                context = appCtx,
                apkFile = stagedVerified,
                manifest = manifest,
                fileSha256Verified = true,
                requireHigherVersionCode = installAfterDownload
            )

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

            // 4. Always save a readable, version-named copy to watch local directory
            val savedResult = ApkInstallerHelper.saveApkToReadableLocalDir(
                context = appCtx,
                sourceApk = finalApk,
                fileName = savedFileName
            ).getOrNull()
            val savedDisplayPath = savedResult?.primaryDisplayPath ?: finalApk.absolutePath
            pendingInstallApk = savedResult?.appExternalFile ?: finalApk

            if (!installAfterDownload) {
                _stateFlow.value = _stateFlow.value.copy(
                    stage = UpdateStage.SAVED_LOCAL,
                    manifest = manifest,
                    percent = 100,
                    downloadedBytes = finalApk.length(),
                    totalBytes = finalApk.length(),
                    savedApkPath = savedDisplayPath,
                    savedApkFileName = savedResult?.fileName ?: savedFileName,
                    savedToPublicDownloads = savedResult?.publicDownloadSaved == true,
                    statusMessage = "安装包已校验并保存到本地目录：$savedDisplayPath（文件管理器与本应用「本地文件」均可读取）",
                    errorReason = null
                )
                return@withContext
            }

            _stateFlow.value = _stateFlow.value.copy(
                savedApkPath = savedDisplayPath,
                savedApkFileName = savedResult?.fileName ?: savedFileName,
                savedToPublicDownloads = savedResult?.publicDownloadSaved == true
            )

            withContext(Dispatchers.Main) {
                handlePermissionAndLaunchInstall(
                    context = appCtx,
                    apkFile = pendingInstallApk ?: finalApk,
                    preferredFileName = savedFileName,
                    strategy = ApkInstallerHelper.InstallStrategy.AUTO
                )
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
        manifest: ReleaseUpdateManifest,
        fileSha256Verified: Boolean = true,
        requireHigherVersionCode: Boolean = true
    ) {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        @Suppress("DEPRECATION")
        val archiveInfo = runCatching { pm.getPackageArchiveInfo(apkFile.absolutePath, flags) }.getOrNull()
            ?: runCatching { pm.getPackageArchiveInfo(apkFile.absolutePath, 0) }.getOrNull()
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
        if (requireHigherVersionCode && archiveCode <= BuildConfig.VERSION_CODE.toLong()) {
            throw IllegalStateException(
                "安装包版本号未高于当前版本（包内=$archiveCode，当前=${BuildConfig.VERSION_CODE}），禁止降级安装"
            )
        }
        if (archiveCode != manifest.versionCode.toLong()) {
            throw IllegalStateException(
                "APK 实际版本号($archiveCode)与清单声明(${manifest.versionCode})不一致，已拒绝安装"
            )
        }

        val installedSigners = getInstalledAppSignersSha256(context)
        val archiveSigners = LinkedHashSet<String>().apply {
            addAll(extractAllSignerSha256s(archiveInfo))
            if (isEmpty()) {
                // Huawei Watch / HarmonyOS fallback: extract V1 JAR signing certificate directly
                addAll(extractSignerSha256sFromApkJar(apkFile))
            }
        }
        val signerError = verifyArchiveSignersDecision(
            installedSigners = installedSigners,
            archiveSigners = archiveSigners,
            manifestSignerSha256 = manifest.signerSha256,
            fileSha256Verified = fileSha256Verified
        )
        if (signerError != null) {
            throw IllegalStateException(signerError)
        }
    }

    fun hasReadyVerifiedApk(context: Context): Boolean {
        val apk = pendingInstallApk ?: resolveFinalApk(context.applicationContext)
        return apk.exists() && apk.length() > 100L * 1024L
    }

    /**
     * Installs a locally saved APK file directly (with HarmonyOS 4 no-permission local-path guidance
     * + selectable strategy).
     */
    fun installSavedLocalApk(
        context: Context,
        apkFile: File,
        strategy: ApkInstallerHelper.InstallStrategy = ApkInstallerHelper.InstallStrategy.AUTO,
        bypassPermissionGate: Boolean = false
    ): ApkInstallerHelper.InstallLaunchResult {
        val appCtx = context.applicationContext
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return ApkInstallerHelper.InstallLaunchResult(false, "FileCheck", "本地安装包不存在或已被删除")
        }
        pendingInstallApk = apkFile
        if (!bypassPermissionGate && !canInstallPackages(appCtx)) {
            val readablePath = ApkInstallerHelper.ensureReadableLocalApkPath(appCtx, apkFile, apkFile.name)
            val hasDedicated = ApkInstallerHelper.hasDedicatedUnknownSourcesSettings(appCtx)
            val isHuawei = ApkInstallerHelper.isHuaweiOrHonorDevice()
            val guidance = ApkInstallerHelper.buildNoInstallPermissionGuidance(
                localApkPath = readablePath,
                isHuaweiOrHonor = isHuawei,
                hasDedicatedSettingsUi = hasDedicated
            )
            val openedDedicated = if (hasDedicated) {
                ApkInstallerHelper.tryOpenDedicatedUnknownSourcesSettings(appCtx)
            } else false
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.NEEDS_INSTALL_PERMISSION,
                percent = 100,
                savedApkPath = readablePath,
                savedApkFileName = apkFile.name,
                statusMessage = if (openedDedicated) {
                    "请开启「允许安装未知应用」后返回继续；本地 APK：$readablePath"
                } else {
                    "当前无未知来源安装权限，本地 APK 路径：$readablePath"
                },
                errorReason = if (openedDedicated) null else guidance
            )
            return ApkInstallerHelper.InstallLaunchResult(
                launched = openedDedicated,
                method = if (openedDedicated) "安装授权设置" else "PermissionBlocked",
                errorReason = if (openedDedicated) null else guidance
            )
        }
        val result = ApkInstallerHelper.launchApkInstall(
            context = appCtx,
            apkFile = apkFile,
            installTag = ApkInstallerHelper.TAG_APP_UPDATE,
            strategy = strategy
        )
        if (result.launched) {
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.WAITING_INSTALL_CONFIRM,
                percent = 100,
                statusMessage = "已调起${result.method}安装 ${apkFile.name}，请在系统弹窗确认",
                errorReason = null
            )
        } else {
            val readablePath = ApkInstallerHelper.ensureReadableLocalApkPath(appCtx, apkFile, apkFile.name)
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.FAILED,
                savedApkPath = readablePath,
                statusMessage = "无法拉起系统安装器（安装包已保存至 $readablePath）",
                errorReason = result.errorReason ?: "请通过手表文件管理器或无线 ADB 安装：$readablePath"
            )
        }
        return result
    }

    private fun handlePermissionAndLaunchInstall(
        context: Context,
        apkFile: File,
        preferredFileName: String,
        strategy: ApkInstallerHelper.InstallStrategy
    ) {
        if (!canInstallPackages(context)) {
            val readablePath = ApkInstallerHelper.ensureReadableLocalApkPath(context, apkFile, preferredFileName)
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
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.NEEDS_INSTALL_PERMISSION,
                percent = 100,
                savedApkPath = readablePath,
                savedApkFileName = ApkInstallerHelper.buildReadableApkFileName(preferredName = preferredFileName),
                statusMessage = if (openedDedicated) {
                    "请允许「腕阅」安装未知应用，返回后将自动继续；本地路径：$readablePath"
                } else {
                    "无未知来源安装权限，安装包已保存至：$readablePath"
                },
                errorReason = if (openedDedicated) null else guidance
            )
            return
        }
        launchApkInstaller(context, apkFile, strategy)
    }

    /**
     * Allows Huawei Watch / OEM users to retry launching the already-verified APK using an alternate
     * installer strategy (Intent vs PackageInstaller Session) without re-downloading.
     */
    fun retryInstallWithAlternateStrategy(context: Context) {
        val appCtx = context.applicationContext
        val apk = pendingInstallApk?.takeIf { it.exists() } ?: resolveFinalApk(appCtx)
        if (!apk.exists() || apk.length() <= 0L) {
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.FAILED,
                statusMessage = "未找到已下载的安装包",
                errorReason = "请先重新下载更新包"
            )
            return
        }
        val altStrategy = if (ApkInstallerHelper.isHuaweiOrHonorDevice()) {
            ApkInstallerHelper.InstallStrategy.PREFER_INTENT
        } else {
            ApkInstallerHelper.InstallStrategy.PREFER_SESSION
        }
        val result = ApkInstallerHelper.launchApkInstall(
            context = appCtx,
            apkFile = apk,
            installTag = ApkInstallerHelper.TAG_APP_UPDATE,
            strategy = altStrategy
        )
        if (result.launched) {
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.WAITING_INSTALL_CONFIRM,
                percent = 100,
                statusMessage = "已切换至${result.method}，请在系统弹窗确认更新",
                errorReason = null
            )
        } else {
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.FAILED,
                statusMessage = "切换安装器仍未成功（现有数据完好）",
                errorReason = result.errorReason ?: "当前手表系统限制应用内调起安装"
            )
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

    private fun launchApkInstaller(
        context: Context,
        apkFile: File,
        strategy: ApkInstallerHelper.InstallStrategy = ApkInstallerHelper.InstallStrategy.AUTO
    ) {
        val result = ApkInstallerHelper.launchApkInstall(
            context = context,
            apkFile = apkFile,
            installTag = ApkInstallerHelper.TAG_APP_UPDATE,
            strategy = strategy
        )
        if (result.launched) {
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.WAITING_INSTALL_CONFIRM,
                percent = 100,
                statusMessage = "校验全部通过，已调起${result.method}，请确认完成更新",
                errorReason = null
            )
        } else {
            val readablePath = _stateFlow.value.savedApkPath?.takeIf { it.isNotBlank() }
                ?: ApkInstallerHelper.ensureReadableLocalApkPath(context, apkFile, apkFile.name)
            _stateFlow.value = _stateFlow.value.copy(
                stage = UpdateStage.FAILED,
                savedApkPath = readablePath,
                statusMessage = "无法拉起系统安装器（本地 APK 已保存：$readablePath）",
                errorReason = result.errorReason ?: "当前手表系统限制应用内调起安装，请从本地路径读取安装：$readablePath"
            )
        }
    }

    private fun com.google.gson.JsonObject.optStr(key: String): String {
        val el = get(key) ?: return ""
        return if (el.isJsonPrimitive) el.asString.trim() else ""
    }

    private fun formatMb(bytes: Long): String {
        return String.format(Locale.US, "%.2fMB", bytes / (1024.0 * 1024.0))
    }
}
