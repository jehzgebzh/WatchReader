package com.watchreader.engine.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File

/**
 * Multi-tier APK installer resilient across OPPO ColorOS Watch, standard Wear OS,
 * Huawei Watch 2 (Android 8.0 / API 26), Huawei Watch Kids (8.1-11), and
 * Huawei Watch 3/4/4 Pro Android-APK runtime (API 29-31).
 */
object ApkInstallerHelper {

    data class InstallLaunchResult(
        val launched: Boolean,
        val method: String,
        val errorReason: String? = null
    )

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
        } else {
            true
        }
    }

    /**
     * Opens the system unknown-sources permission page safely across stripped watch ROMs.
     * Returns true if a settings screen was launched; false if the watch ROM provides no such UI
     * (in which case callers can attempt direct PackageInstaller launch instead of dead-ending).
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
     * Launches APK installation using a 3-tier fallback chain:
     * 1. ACTION_VIEW + FileProvider URI (standard Android 9-14)
     * 2. ACTION_INSTALL_PACKAGE + FileProvider URI (reliable on Huawei Watch 2 / Android 8.0)
     * 3. PackageInstaller.Session streaming commit (reliable on restricted Huawei AOSP 10-12 ROMs)
     */
    @Suppress("DEPRECATION")
    fun launchApkInstall(context: Context, apkFile: File): InstallLaunchResult {
        val pm = context.packageManager
        val contentUri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
        }.getOrElse { err ->
            return InstallLaunchResult(
                launched = false,
                method = "FileProvider",
                errorReason = "无法生成安装 URI：${err.message}"
            )
        }

        // Tier 1: Standard ACTION_VIEW package installer
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (runCatching { viewIntent.resolveActivity(pm) != null }.getOrDefault(false)) {
            val ok = runCatching {
                context.startActivity(viewIntent)
                true
            }.getOrDefault(false)
            if (ok) {
                return InstallLaunchResult(launched = true, method = "ACTION_VIEW")
            }
        }

        // Tier 2: Legacy ACTION_INSTALL_PACKAGE (key fallback for Huawei Watch 2 Android 8.0 API 26)
        val installPkgIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            data = contentUri
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            putExtra(Intent.EXTRA_INSTALLER_PACKAGE_NAME, context.packageName)
        }
        if (runCatching { installPkgIntent.resolveActivity(pm) != null }.getOrDefault(false)) {
            val ok = runCatching {
                context.startActivity(installPkgIntent)
                true
            }.getOrDefault(false)
            if (ok) {
                return InstallLaunchResult(launched = true, method = "ACTION_INSTALL_PACKAGE")
            }
        }

        // Tier 3: PackageInstaller Session API (works on Huawei AOSP ROMs where Intent installer is hidden)
        val sessionResult = runCatching {
            val installer = pm.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                apkFile.inputStream().use { input ->
                    session.openWrite("watchreader_pkg", 0L, apkFile.length()).use { output ->
                        input.copyTo(output, bufferSize = 32 * 1024)
                        session.fsync(output)
                    }
                }
                val callbackIntent = Intent(context, com.watchreader.MainActivity::class.java).apply {
                    action = "com.watchreader.ACTION_INSTALL_STATUS"
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pending = PendingIntent.getActivity(context, sessionId, callbackIntent, flags)
                session.commit(pending.intentSender)
            }
            InstallLaunchResult(launched = true, method = "PackageInstaller.Session")
        }.getOrElse { err ->
            InstallLaunchResult(
                launched = false,
                method = "PackageInstaller.Session",
                errorReason = err.message ?: "当前手表系统限制应用内调起安装"
            )
        }
        return sessionResult
    }
}
