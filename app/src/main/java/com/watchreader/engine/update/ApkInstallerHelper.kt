package com.watchreader.engine.update

import android.app.PendingIntent
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.FileProvider
import com.watchreader.engine.web.WebViewHealthManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale

/**
 * Multi-tier APK installer resilient across Huawei Watch 2 (API 26), Huawei Watch Kids (API 27-30),
 * Huawei Watch 3/4/4 Pro Android-APK runtime (API 29-31), OPPO ColorOS Watch, and Wear OS.
 *
 * Key Huawei compatibility fixes (v2.4.1):
 * - PackageInstaller.Session now binds to [ApkInstallStatusReceiver] which immediately handles
 *   STATUS_PENDING_USER_ACTION (launching Intent.EXTRA_INTENT system confirmation dialog) and
 *   surfaces exact STATUS_SUCCESS / STATUS_FAILURE_* diagnostics instead of stalling silently.
 * - Huawei/Honor Android 9+ devices default to PackageInstaller.Session first (Binder FD streaming,
 *   zero FileProvider URI parsing rejections), with Intent tiers as automatic and manual fallbacks.
 * - Intent tiers set ClipData, explicit grantUriPermission on every resolved installer package,
 *   and full MIME type on ACTION_INSTALL_PACKAGE, using persistent filesDir/apk_installer/ storage.
 */
object ApkInstallerHelper {

    const val TAG_WEBVIEW = "webview"
    const val TAG_APP_UPDATE = "app_update"
    const val TAG_BROWSER_APK = "browser_apk"
    const val PUBLIC_SUBDIR = "WatchReader"
    private val UNSAFE_FILE_CHARS = Regex("""[\\/:*?"<>|\u0000-\u001F]""")

    data class ApkSaveResult(
        val fileName: String,
        val sizeBytes: Long,
        val primaryDisplayPath: String,
        val publicDownloadSaved: Boolean,
        val publicDisplayPath: String?,
        val appExternalFile: File?
    )

    data class SavedApkEntry(
        val file: File,
        val fileName: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
        val locationLabel: String,
        val displayPath: String
    )

    enum class InstallStrategy {
        AUTO,
        PREFER_SESSION,
        PREFER_INTENT
    }

    data class InstallLaunchResult(
        val launched: Boolean,
        val method: String,
        val errorReason: String? = null
    )

    data class ApkCompatibilityCheck(
        val valid: Boolean,
        val packageName: String = "",
        val versionName: String = "",
        val minSdkVersion: Int = 0,
        val errorReason: String? = null
    )

    data class ApkInstallCallbackEvent(
        val tag: String,
        val status: Int,
        val packageName: String,
        val readableMessage: String,
        val rawMessage: String,
        val timestampMs: Long = System.currentTimeMillis()
    ) {
        val isSuccess: Boolean get() = status == PackageInstaller.STATUS_SUCCESS
        val isPendingUserAction: Boolean get() = status == PackageInstaller.STATUS_PENDING_USER_ACTION
    }

    private val _lastCallbackEvent = MutableStateFlow<ApkInstallCallbackEvent?>(null)
    val lastCallbackEvent: StateFlow<ApkInstallCallbackEvent?> = _lastCallbackEvent.asStateFlow()

    fun isHuaweiOrHonorDevice(
        manufacturer: String = Build.MANUFACTURER,
        brand: String = Build.BRAND
    ): Boolean {
        return manufacturer.contains("huawei", ignoreCase = true) ||
            brand.contains("huawei", ignoreCase = true) ||
            manufacturer.contains("honor", ignoreCase = true) ||
            brand.contains("honor", ignoreCase = true)
    }

    /**
     * Pure strategy selector (unit-tested):
     * - Huawei/Honor API 28+: SESSION first (bypasses FileProvider URI parsing errors on HarmonyOS/EMUI),
     *   then ACTION_VIEW, then ACTION_INSTALL_PACKAGE.
     * - Standard Android / Wear OS / Huawei Watch 2 (API 26-27): ACTION_VIEW -> ACTION_INSTALL_PACKAGE -> SESSION.
     */
    fun selectTierOrder(
        isHuaweiOrHonor: Boolean,
        sdkInt: Int,
        strategy: InstallStrategy = InstallStrategy.AUTO
    ): List<String> {
        return when (strategy) {
            InstallStrategy.PREFER_SESSION -> listOf("SESSION", "ACTION_VIEW", "ACTION_INSTALL_PACKAGE")
            InstallStrategy.PREFER_INTENT -> listOf("ACTION_VIEW", "ACTION_INSTALL_PACKAGE", "SESSION")
            InstallStrategy.AUTO -> {
                if (isHuaweiOrHonor && sdkInt >= Build.VERSION_CODES.P) {
                    listOf("SESSION", "ACTION_VIEW", "ACTION_INSTALL_PACKAGE")
                } else {
                    listOf("ACTION_VIEW", "ACTION_INSTALL_PACKAGE", "SESSION")
                }
            }
        }
    }

    /**
     * Pure translator turning Android PackageInstaller failure codes & raw messages into clear,
     * actionable Chinese explanations for watch users.
     */
    fun formatSessionFailureReason(
        status: Int,
        rawMessage: String?,
        isWebViewApk: Boolean = false
    ): String {
        val raw = rawMessage?.trim().orEmpty()
        val upper = raw.uppercase()
        return when {
            status == PackageInstaller.STATUS_FAILURE_ABORTED || upper.contains("ABORT") ->
                "安装已取消（系统未确认或被中断）"
            status == PackageInstaller.STATUS_FAILURE_STORAGE || upper.contains("INSUFFICIENT_STORAGE") ->
                "手表存储空间不足，请先在「存储管理」清理缓存后重试"
            status == PackageInstaller.STATUS_FAILURE_CONFLICT ||
                upper.contains("UPDATE_INCOMPATIBLE") ||
                upper.contains("CONFLICTING_PROVIDER") ->
                if (isWebViewApk) {
                    "与手表预装系统 WebView 签名冲突，建议优先从华为应用市场更新或在系统应用管理中启用预装 WebView"
                } else {
                    "安装包与设备已有同名应用签名冲突，无法覆盖安装"
                }
            status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ||
                upper.contains("NO_MATCHING_ABIS") ||
                upper.contains("OLDER_SDK") ->
                if (isWebViewApk) {
                    "当前 WebView 安装包与手表 CPU 架构或系统版本不兼容（可在 Wi-Fi 助手更换自定义 WebView 镜像源）"
                } else {
                    "安装包与当前手表系统版本或 CPU 架构不兼容"
                }
            status == PackageInstaller.STATUS_FAILURE_BLOCKED ||
                upper.contains("USER_RESTRICTED") ||
                upper.contains("BLOCKED") ->
                if (isWebViewApk) {
                    "华为手表系统安全策略拦截了应用内安装，可点击下方「切换系统安装器」或「导出 APK 手动安装」"
                } else {
                    "手表系统策略限制应用内直接安装，请尝试「切换系统安装器」或到文件管理手动安装"
                }
            status == PackageInstaller.STATUS_FAILURE_INVALID || upper.contains("PARSE") ->
                "安装包文件损坏或解析失败，建议重新下载后安装"
            raw.isNotBlank() ->
                "系统安装返回错误：$raw"
            else ->
                "系统安装未成功（错误码 $status），可尝试切换系统安装器或导出 APK 手动安装"
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
    }

    /**
     * Checks whether the watch ROM actually exposes Android's dedicated "Install unknown apps"
     * settings screen (`ACTION_MANAGE_UNKNOWN_APP_SOURCES`).
     * HarmonyOS 4 watches typically strip this screen while keeping generic App Details.
     */
    fun hasDedicatedUnknownSourcesSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        )
        return runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
    }

    /**
     * Pure JVM-testable detector for watches (especially Huawei HarmonyOS 4) where the app has no
     * unknown-sources install permission and the ROM provides no dedicated permission toggle UI.
     */
    fun isUnknownSourcesBlockedWithoutSettings(
        canRequestInstalls: Boolean,
        hasDedicatedSettingsUi: Boolean
    ): Boolean = !canRequestInstalls && !hasDedicatedSettingsUi

    /**
     * Pure JVM-testable user-facing guidance when unknown-sources install permission is missing.
     * Always includes the exact readable local APK path so HarmonyOS 4 users immediately know where
     * to read or install the saved package.
     */
    fun buildNoInstallPermissionGuidance(
        localApkPath: String,
        isHuaweiOrHonor: Boolean,
        hasDedicatedSettingsUi: Boolean
    ): String {
        val cleanPath = localApkPath.trim().ifBlank { "/sdcard/Download/$PUBLIC_SUBDIR/" }
        return when {
            isHuaweiOrHonor && !hasDedicatedSettingsUi ->
                "鸿蒙/华为手表系统限制「不允许安装未知来源应用」，已将安装包保存至本地路径：$cleanPath（可通过文件管理或无线 ADB 安装）"
            !hasDedicatedSettingsUi ->
                "当前手表系统无未知来源安装权限开关，已将安装包保存至本地路径：$cleanPath（请通过文件管理或 ADB 安装）"
            else ->
                "请先开启「允许安装未知应用」后返回继续；本地安装包路径：$cleanPath"
        }
    }

    /**
     * Ensures [apkFile] is mirrored to the watch's readable local directory and returns a clear,
     * user-readable absolute path (preferring `/sdcard/Download/WatchReader/<name>` when saved to
     * public Downloads, otherwise the permission-free app-external file path).
     */
    fun ensureReadableLocalApkPath(
        context: Context,
        apkFile: File,
        preferredFileName: String = apkFile.name
    ): String {
        val appCtx = context.applicationContext
        val cleanName = buildReadableApkFileName(preferredName = preferredFileName)
        val saved = saveApkToReadableLocalDir(appCtx, apkFile, cleanName).getOrNull()
        return when {
            saved?.publicDownloadSaved == true -> {
                val pubDir = getPublicDownloadsWatchReaderDir()
                if (pubDir != null) File(pubDir, saved.fileName).absolutePath
                else "/sdcard/Download/$PUBLIC_SUBDIR/${saved.fileName}"
            }
            saved?.appExternalFile != null -> saved.appExternalFile.absolutePath
            else -> apkFile.absolutePath
        }
    }

    /**
     * Opens ONLY Android's dedicated "Install unknown apps" toggle screen (never silently falling
     * back to a generic App Details screen that lacks the toggle on HarmonyOS 4 watches).
     */
    fun tryOpenDedicatedUnknownSourcesSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val intent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    fun openAppDetailsSettings(context: Context, packageName: String): Boolean {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            if (intent.resolveActivity(context.packageManager) != null) {
                context.startActivity(intent)
                true
            } else {
                false
            }
        }.getOrDefault(false)
    }

    /**
     * Opens the system unknown-sources permission page safely across stripped watch ROMs.
     * Returns true if a settings screen was launched; false if the watch ROM provides no such UI.
     */
    fun tryOpenUnknownSourcesSettings(context: Context): Boolean {
        val pm = context.packageManager
        val candidates = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                add(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    )
                )
            }
            add(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                )
            )
        }
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { intent.resolveActivity(pm) != null }.getOrDefault(false)) {
                if (runCatching { context.startActivity(intent); true }.getOrDefault(false)) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Validates an APK's ZIP header, manifest readability, package name, and minSdkVersion before
     * handing it to the system installer.
     */
    fun inspectApkCompatibility(context: Context, apkFile: File, minSizeBytes: Long = 100L * 1024L): ApkCompatibilityCheck {
        if (!apkFile.exists() || apkFile.length() < minSizeBytes) {
            return ApkCompatibilityCheck(false, errorReason = "安装包不完整或文件过小")
        }
        val header = ByteArray(4)
        val read = runCatching { apkFile.inputStream().use { it.read(header) } }.getOrDefault(0)
        if (read < 4 || header[0] != 0x50.toByte() || header[1] != 0x4B.toByte()) {
            return ApkCompatibilityCheck(false, errorReason = "下载的文件不是有效的 APK 压缩包（非 PK 包头）")
        }
        @Suppress("DEPRECATION")
        val archiveInfo = runCatching {
            context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
        }.getOrNull()
        if (archiveInfo == null || archiveInfo.packageName.isNullOrBlank()) {
            return ApkCompatibilityCheck(false, errorReason = "APK 清单解析失败，安装包可能已损坏")
        }
        val minSdk = runCatching { archiveInfo.applicationInfo?.minSdkVersion ?: 0 }.getOrDefault(0)
        if (minSdk > Build.VERSION.SDK_INT) {
            return ApkCompatibilityCheck(
                valid = false,
                packageName = archiveInfo.packageName,
                versionName = archiveInfo.versionName.orEmpty(),
                minSdkVersion = minSdk,
                errorReason = "该安装包最低要求 Android API $minSdk，当前手表为 API ${Build.VERSION.SDK_INT}，版本不兼容"
            )
        }
        return ApkCompatibilityCheck(
            valid = true,
            packageName = archiveInfo.packageName,
            versionName = archiveInfo.versionName.orEmpty(),
            minSdkVersion = minSdk
        )
    }

    /**
     * Launches APK installation using an adaptive multi-tier chain.
     */
    fun launchApkInstall(
        context: Context,
        apkFile: File,
        installTag: String = TAG_APP_UPDATE,
        strategy: InstallStrategy = InstallStrategy.AUTO
    ): InstallLaunchResult {
        if (!apkFile.exists() || apkFile.length() <= 0L) {
            return InstallLaunchResult(false, "FileCheck", "安装包文件不存在或为空")
        }
        val tierOrder = selectTierOrder(
            isHuaweiOrHonor = isHuaweiOrHonorDevice(),
            sdkInt = Build.VERSION.SDK_INT,
            strategy = strategy
        )
        val errors = mutableListOf<String>()

        for (tier in tierOrder) {
            val res = when (tier) {
                "SESSION" -> launchViaPackageInstallerSession(context, apkFile, installTag)
                "ACTION_VIEW" -> launchViaViewIntent(context, apkFile)
                "ACTION_INSTALL_PACKAGE" -> launchViaInstallPackageIntent(context, apkFile)
                else -> InstallLaunchResult(false, tier, "未知安装模式")
            }
            if (res.launched) return res
            res.errorReason?.takeIf { it.isNotBlank() }?.let { errors.add("${res.method}: $it") }
        }

        return InstallLaunchResult(
            launched = false,
            method = tierOrder.joinToString("->"),
            errorReason = errors.lastOrNull() ?: "当前手表系统限制应用内调起安装，可尝试导出 APK 后在文件管理手动安装"
        )
    }

    private fun resolveFileProviderUri(context: Context, apkFile: File): Result<Uri> {
        // Attempt direct FileProvider URI first; if apkFile sits outside configured roots,
        // stage a clean copy inside filesDir/apk_installer/ which is declared in file_paths.xml.
        val direct = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        }
        if (direct.isSuccess) return direct

        return runCatching {
            val stageDir = File(context.filesDir, "apk_installer").apply { mkdirs() }
            val staged = File(stageDir, apkFile.name.ifBlank { "staged_install.apk" })
            if (staged.absolutePath != apkFile.absolutePath) {
                apkFile.copyTo(staged, overwrite = true)
            }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", staged)
        }
    }

    private fun grantUriToResolvers(context: Context, intent: Intent, contentUri: Uri) {
        runCatching {
            @Suppress("DEPRECATION")
            val resolvers = context.packageManager.queryIntentActivities(
                intent,
                PackageManager.MATCH_DEFAULT_ONLY
            )
            for (info in resolvers) {
                val pkg = info.activityInfo?.packageName ?: continue
                context.grantUriPermission(pkg, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    private fun launchViaViewIntent(context: Context, apkFile: File): InstallLaunchResult {
        val contentUri = resolveFileProviderUri(context, apkFile).getOrElse { err ->
            return InstallLaunchResult(false, "ACTION_VIEW", "无法生成安装 URI：${err.message}")
        }
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("apk", contentUri)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        grantUriToResolvers(context, intent, contentUri)
        val hasHandler = runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
        if (!hasHandler) {
            return InstallLaunchResult(false, "ACTION_VIEW", "系统未找到默认 APK 查看安装器")
        }
        return runCatching {
            context.startActivity(intent)
            InstallLaunchResult(launched = true, method = "系统安装器(ACTION_VIEW)")
        }.getOrElse { err ->
            InstallLaunchResult(false, "ACTION_VIEW", err.message ?: "无法打开系统安装器")
        }
    }

    @Suppress("DEPRECATION")
    private fun launchViaInstallPackageIntent(context: Context, apkFile: File): InstallLaunchResult {
        val contentUri = resolveFileProviderUri(context, apkFile).getOrElse { err ->
            return InstallLaunchResult(false, "ACTION_INSTALL_PACKAGE", "无法生成安装 URI：${err.message}")
        }
        val intent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("apk", contentUri)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            putExtra(Intent.EXTRA_INSTALLER_PACKAGE_NAME, context.packageName)
        }
        grantUriToResolvers(context, intent, contentUri)
        val hasHandler = runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
        if (!hasHandler) {
            return InstallLaunchResult(false, "ACTION_INSTALL_PACKAGE", "系统未找到兼容包安装器")
        }
        return runCatching {
            context.startActivity(intent)
            InstallLaunchResult(launched = true, method = "兼容安装器(INSTALL_PACKAGE)")
        }.getOrElse { err ->
            InstallLaunchResult(false, "ACTION_INSTALL_PACKAGE", err.message ?: "兼容安装器拉起失败")
        }
    }

    private fun launchViaPackageInstallerSession(
        context: Context,
        apkFile: File,
        installTag: String
    ): InstallLaunchResult {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val targetPkg = runCatching {
            pm.getPackageArchiveInfo(apkFile.absolutePath, 0)?.packageName.orEmpty()
        }.getOrDefault("")

        return runCatching {
            val installer = pm.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setSize(apkFile.length())
                if (targetPkg.isNotBlank()) {
                    setAppPackageName(targetPkg)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
            }
            val sessionId = installer.createSession(params)
            try {
                installer.openSession(sessionId).use { session ->
                    apkFile.inputStream().use { input ->
                        session.openWrite("watchreader_pkg.apk", 0L, apkFile.length()).use { output ->
                            input.copyTo(output, bufferSize = 32 * 1024)
                            session.fsync(output)
                        }
                    }
                    val callbackIntent = Intent(context.applicationContext, ApkInstallStatusReceiver::class.java).apply {
                        action = ApkInstallStatusReceiver.ACTION_INSTALL_STATUS
                        putExtra(ApkInstallStatusReceiver.EXTRA_INSTALL_TAG, installTag)
                        putExtra(ApkInstallStatusReceiver.EXTRA_TARGET_PACKAGE, targetPkg)
                    }
                    val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                    } else {
                        PendingIntent.FLAG_UPDATE_CURRENT
                    }
                    val pending = PendingIntent.getBroadcast(
                        context.applicationContext,
                        sessionId,
                        callbackIntent,
                        flags
                    )
                    session.commit(pending.intentSender)
                }
            } catch (err: Exception) {
                runCatching { installer.abandonSession(sessionId) }
                throw err
            }
            InstallLaunchResult(launched = true, method = "应用内流式安装(Session)")
        }.getOrElse { err ->
            InstallLaunchResult(
                launched = false,
                method = "PackageInstaller.Session",
                errorReason = err.message ?: "流式安装提交失败"
            )
        }
    }

    /**
     * Handles PackageInstaller.Session status callbacks delivered to [ApkInstallStatusReceiver]
     * or [com.watchreader.MainActivity].
     */
    fun handleSessionCallbackIntent(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
        if (status == Int.MIN_VALUE) return

        val rawMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
        val tag = intent.getStringExtra(ApkInstallStatusReceiver.EXTRA_INSTALL_TAG).orEmpty()
        val pkg = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
            ?: intent.getStringExtra(ApkInstallStatusReceiver.EXTRA_TARGET_PACKAGE).orEmpty()

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmIntent = ApkInstallStatusReceiver.extractConfirmIntent(intent)
            if (confirmIntent != null) {
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val started = runCatching {
                    context.startActivity(confirmIntent)
                    true
                }.getOrDefault(false)
                if (!started) {
                    val failEvt = ApkInstallCallbackEvent(
                        tag = tag,
                        status = PackageInstaller.STATUS_FAILURE_BLOCKED,
                        packageName = pkg,
                        readableMessage = "手表系统拦截了确认弹窗，请点击「改用系统安装器」或「导出 APK 手动安装」",
                        rawMessage = "confirm_intent_launch_failed"
                    )
                    dispatchCallbackEvent(context, failEvt)
                }
            }
            return
        }

        val readable = if (status == PackageInstaller.STATUS_SUCCESS) {
            "安装成功"
        } else {
            formatSessionFailureReason(
                status = status,
                rawMessage = rawMessage,
                isWebViewApk = tag == TAG_WEBVIEW
            )
        }
        val evt = ApkInstallCallbackEvent(
            tag = tag,
            status = status,
            packageName = pkg,
            readableMessage = readable,
            rawMessage = rawMessage
        )
        dispatchCallbackEvent(context, evt)
    }

    private fun dispatchCallbackEvent(context: Context, evt: ApkInstallCallbackEvent) {
        _lastCallbackEvent.value = evt
        when (evt.tag) {
            TAG_WEBVIEW -> WebViewHealthManager.onSessionInstallCallback(context, evt)
            TAG_APP_UPDATE -> WatchUpdateManager.onSessionInstallCallback(evt)
        }
    }

    /**
     * Builds a clean, version-identifiable `.apk` filename suitable for watch local storage.
     */
    fun buildReadableApkFileName(
        preferredName: String = "",
        versionName: String = "",
        versionCode: Int = 0
    ): String {
        val raw = preferredName.trim().substringAfterLast('/').substringAfterLast('\\')
        val sanitized = UNSAFE_FILE_CHARS.replace(raw, "_").trim('.').trim()
        val base = when {
            sanitized.isNotBlank() && sanitized.lowercase(Locale.US) != "watchreader-update.apk" -> {
                if (sanitized.endsWith(".apk", ignoreCase = true)) sanitized else "$sanitized.apk"
            }
            versionName.isNotBlank() && versionCode > 0 -> {
                val safeVer = UNSAFE_FILE_CHARS.replace(versionName.trim(), "_")
                "WatchReader-v${safeVer}-code${versionCode}.apk"
            }
            versionName.isNotBlank() -> {
                val safeVer = UNSAFE_FILE_CHARS.replace(versionName.trim(), "_")
                "WatchReader-v${safeVer}.apk"
            }
            else -> "WatchReader_Install.apk"
        }
        return if (base.endsWith(".apk", ignoreCase = true)) base else "$base.apk"
    }

    /**
     * App-specific external readable directory:
     * `/sdcard/Android/data/com.watchreader/files/Download/WatchReader/`
     * Readable by watch file managers, ADB, and WatchReader itself with ZERO storage permissions.
     */
    fun getAppExternalReadableApkDir(context: Context): File {
        val extDownloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        val dir = if (extDownloads != null) {
            File(extDownloads, PUBLIC_SUBDIR)
        } else {
            File(context.filesDir, "apk_installer")
        }
        dir.mkdirs()
        return dir
    }

    /**
     * Public shared downloads directory `/sdcard/Download/WatchReader/`.
     */
    @Suppress("DEPRECATION")
    fun getPublicDownloadsWatchReaderDir(): File? {
        return runCatching {
            val pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (pub != null) File(pub, PUBLIC_SUBDIR) else null
        }.getOrNull()
    }

    /**
     * Pure JVM-testable saver that copies [sourceApk] to public and/or app-external directories,
     * verifying exact byte length so corrupted partial copies are deleted immediately.
     */
    internal fun saveApkToDirectoriesForTest(
        sourceApk: File,
        fileName: String,
        publicDir: File?,
        appExternalDir: File?
    ): ApkSaveResult {
        if (!sourceApk.exists() || sourceApk.length() <= 0L) {
            throw IllegalStateException("本地安装包不存在，请重新下载")
        }
        val cleanName = buildReadableApkFileName(preferredName = fileName)
        val expectedLen = sourceApk.length()
        var savedPublic: File? = null
        var savedAppExt: File? = null
        var lastErr: Exception? = null

        if (appExternalDir != null) {
            try {
                if (!appExternalDir.exists()) appExternalDir.mkdirs()
                val dest = File(appExternalDir, cleanName)
                if (dest.absolutePath != sourceApk.absolutePath) {
                    copyFileAtomically(sourceApk, dest)
                }
                if (dest.exists() && dest.length() == expectedLen) {
                    savedAppExt = dest
                }
            } catch (e: Exception) {
                lastErr = e
            }
        }

        if (publicDir != null) {
            try {
                if (!publicDir.exists()) publicDir.mkdirs()
                val dest = File(publicDir, cleanName)
                if (dest.absolutePath != sourceApk.absolutePath) {
                    copyFileAtomically(sourceApk, dest)
                }
                if (dest.exists() && dest.length() == expectedLen) {
                    savedPublic = dest
                }
            } catch (e: Exception) {
                lastErr = e
            }
        }

        if (savedPublic == null && savedAppExt == null) {
            throw lastErr ?: IllegalStateException("无法写入本地安装包目录")
        }
        val publicPath = savedPublic?.absolutePath
        val primary = publicPath ?: savedAppExt!!.absolutePath
        return ApkSaveResult(
            fileName = cleanName,
            sizeBytes = expectedLen,
            primaryDisplayPath = primary,
            publicDownloadSaved = savedPublic != null,
            publicDisplayPath = publicPath,
            appExternalFile = savedAppExt ?: savedPublic
        )
    }

    private fun copyFileAtomically(source: File, dest: File) {
        val tmp = File(dest.parentFile, ".${dest.name}.tmp")
        try {
            source.inputStream().use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                    output.flush()
                }
            }
            if (tmp.length() != source.length()) {
                tmp.delete()
                throw IllegalStateException("复制后文件大小不一致")
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    /**
     * Writes an APK to Android 10+ public `Download/WatchReader/` via MediaStore.Downloads
     * with ZERO runtime storage permissions required.
     */
    private fun saveApkViaMediaStoreDownloads(
        context: Context,
        sourceApk: File,
        cleanName: String
    ): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_SUBDIR/"

        // Remove any stale MediaStore entry with identical display name inside Download/WatchReader/
        runCatching {
            val sel = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
                "(${MediaStore.MediaColumns.RELATIVE_PATH}=? OR ${MediaStore.MediaColumns.RELATIVE_PATH}=?)"
            val args = arrayOf(cleanName, relPath, "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_SUBDIR")
            resolver.delete(collection, sel, args)
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, cleanName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/vnd.android.package-archive")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: return null
        return try {
            var written = 0L
            resolver.openOutputStream(uri, "w")?.use { output ->
                sourceApk.inputStream().use { input ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val r = input.read(buf)
                        if (r <= 0) break
                        output.write(buf, 0, r)
                        written += r
                    }
                    output.flush()
                }
            } ?: throw IllegalStateException("无法打开 MediaStore 输出流")

            if (written != sourceApk.length()) {
                runCatching { resolver.delete(uri, null, null) }
                return null
            }
            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
            "Download/$PUBLIC_SUBDIR/$cleanName"
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    /**
     * Saves a downloaded APK into user-readable local watch directories so it can be read
     * both inside WatchReader ("本地文件 / 线上更新") and via the watch's File Manager / ADB:
     * 1. Public `Download/WatchReader/<fileName>` (direct write on Android 7-9 / MANAGE_EXTERNAL_STORAGE,
     *    or permission-free `MediaStore.Downloads` on Android 10-14).
     * 2. App-external `Android/data/com.watchreader/files/Download/WatchReader/<fileName>` (always
     *    accessible as a direct File with zero permissions).
     */
    fun saveApkToReadableLocalDir(
        context: Context,
        sourceApk: File,
        fileName: String = sourceApk.name
    ): Result<ApkSaveResult> = runCatching {
        if (!sourceApk.exists() || sourceApk.length() <= 0L) {
            throw IllegalStateException("本地安装包不存在，请重新下载")
        }
        val appCtx = context.applicationContext
        val cleanName = buildReadableApkFileName(preferredName = fileName)
        val expectedLen = sourceApk.length()

        // 1. Always keep a direct File copy in permission-free app-external Download/WatchReader/
        val appExtDir = getAppExternalReadableApkDir(appCtx)
        var appExtFile: File? = null
        runCatching {
            val dest = File(appExtDir, cleanName)
            if (dest.absolutePath != sourceApk.absolutePath) {
                copyFileAtomically(sourceApk, dest)
            }
            if (dest.exists() && dest.length() == expectedLen) {
                appExtFile = dest
            }
        }

        // 2. Also publish to public Download/WatchReader/ (direct write first, then MediaStore on API 29+)
        var publicDisplayPath: String? = null
        val publicDir = getPublicDownloadsWatchReaderDir()
        if (publicDir != null) {
            runCatching {
                if (!publicDir.exists()) publicDir.mkdirs()
                val pubDest = File(publicDir, cleanName)
                if (pubDest.absolutePath != sourceApk.absolutePath) {
                    copyFileAtomically(sourceApk, pubDest)
                }
                if (pubDest.exists() && pubDest.length() == expectedLen) {
                    publicDisplayPath = "Download/$PUBLIC_SUBDIR/$cleanName"
                }
            }
        }
        if (publicDisplayPath == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            publicDisplayPath = runCatching {
                saveApkViaMediaStoreDownloads(appCtx, sourceApk, cleanName)
            }.getOrNull()
        }

        if (publicDisplayPath == null && appExtFile == null) {
            throw IllegalStateException("无法写入本地安装包目录，请检查手表存储空间")
        }
        val primaryDisplay = publicDisplayPath ?: appExtFile!!.absolutePath
        ApkSaveResult(
            fileName = cleanName,
            sizeBytes = expectedLen,
            primaryDisplayPath = primaryDisplay,
            publicDownloadSaved = publicDisplayPath != null,
            publicDisplayPath = publicDisplayPath,
            appExternalFile = appExtFile
        )
    }

    /**
     * Pure JVM-testable directory scanner returning readable `.apk` files sorted newest-first,
     * deduplicated by lowercase filename (preferring earlier higher-priority directories).
     */
    internal fun scanSavedApksInDirectories(
        dirsWithLabels: List<Pair<File, String>>
    ): List<SavedApkEntry> {
        val seenNames = LinkedHashSet<String>()
        val results = mutableListOf<SavedApkEntry>()
        for ((dir, label) in dirsWithLabels) {
            if (!dir.exists() || !dir.isDirectory) continue
            val files = runCatching { dir.listFiles() }.getOrNull().orEmpty()
            for (f in files) {
                if (!f.isFile) continue
                val name = f.name
                if (name.startsWith(".") || !name.endsWith(".apk", ignoreCase = true)) continue
                if (name.contains("-staged.apk", ignoreCase = true)) continue
                if (f.length() <= 0L) continue
                val key = name.lowercase(Locale.US)
                if (!seenNames.add(key)) continue
                results.add(
                    SavedApkEntry(
                        file = f,
                        fileName = name,
                        sizeBytes = f.length(),
                        lastModifiedMs = f.lastModified(),
                        locationLabel = label,
                        displayPath = f.absolutePath
                    )
                )
            }
        }
        return results.sortedByDescending { it.lastModifiedMs }
    }

    /**
     * Lists all readable locally saved `.apk` packages on the watch across public Download/WatchReader,
     * app-external Download/WatchReader, and internal apk_installer fallback.
     */
    fun listSavedLocalApks(context: Context): List<SavedApkEntry> {
        val appCtx = context.applicationContext
        val dirs = buildList {
            getPublicDownloadsWatchReaderDir()?.let { add(it to "公共下载目录") }
            add(getAppExternalReadableApkDir(appCtx) to "本地安装包目录")
            add(File(appCtx.filesDir, "apk_installer") to "应用暂存目录")
        }
        return scanSavedApksInDirectories(dirs)
    }

    /**
     * Deletes a saved APK from all mirrored local watch locations (including MediaStore entry on API 29+).
     */
    fun deleteSavedApkEverywhere(context: Context, entry: SavedApkEntry): Boolean {
        val appCtx = context.applicationContext
        var deletedAny = false
        val targets = buildList {
            add(entry.file)
            getPublicDownloadsWatchReaderDir()?.let { add(File(it, entry.fileName)) }
            add(File(getAppExternalReadableApkDir(appCtx), entry.fileName))
            add(File(File(appCtx.filesDir, "apk_installer"), entry.fileName))
        }.distinctBy { it.absolutePath }

        for (t in targets) {
            if (t.exists() && runCatching { t.delete() }.getOrDefault(false)) {
                deletedAny = true
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_SUBDIR/"
                val sel = "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND " +
                    "(${MediaStore.MediaColumns.RELATIVE_PATH}=? OR ${MediaStore.MediaColumns.RELATIVE_PATH}=?)"
                val args = arrayOf(entry.fileName, relPath, "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_SUBDIR")
                if (appCtx.contentResolver.delete(collection, sel, args) > 0) {
                    deletedAny = true
                }
            }
        }
        return deletedAny
    }

    /**
     * Exports a verified APK to a user-visible directory so Huawei Watch users can also install it
     * directly via the watch's built-in File Manager if the ROM blocks third-party installer popups.
     */
    fun exportApkForManualInstall(
        context: Context,
        apkFile: File,
        exportFileName: String = apkFile.name.ifBlank { "WatchReader_Install.apk" }
    ): Result<File> = runCatching {
        val saved = saveApkToReadableLocalDir(context, apkFile, exportFileName).getOrThrow()
        val pubFile = getPublicDownloadsWatchReaderDir()?.let { File(it, saved.fileName) }
        when {
            pubFile != null && pubFile.exists() && pubFile.length() == saved.sizeBytes -> pubFile
            saved.appExternalFile != null && saved.appExternalFile.exists() -> saved.appExternalFile
            else -> apkFile
        }
    }
}
