package com.watchreader.engine.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build

/**
 * Receives asynchronous PackageInstaller.Session commit callbacks so that:
 * 1. STATUS_PENDING_USER_ACTION immediately launches the system confirmation Activity (CRITICAL on
 *    Huawei Watch 3/4/Kids AOSP/HarmonyOS Android containers where Session installs otherwise stall).
 * 2. STATUS_SUCCESS and STATUS_FAILURE_* propagate exact human-readable results back to
 *    WebViewHealthManager, WatchUpdateManager, and browser APK installers.
 */
class ApkInstallStatusReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        ApkInstallerHelper.handleSessionCallbackIntent(context, intent)
    }

    companion object {
        const val ACTION_INSTALL_STATUS = "com.watchreader.ACTION_INSTALL_STATUS"
        const val EXTRA_INSTALL_TAG = "com.watchreader.EXTRA_INSTALL_TAG"
        const val EXTRA_TARGET_PACKAGE = "com.watchreader.EXTRA_TARGET_PACKAGE"

        @Suppress("DEPRECATION")
        fun extractConfirmIntent(intent: Intent): Intent? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
        }
    }
}
