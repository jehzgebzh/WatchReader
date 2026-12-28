package com.watchreader.engine.web

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder

/**
 * Autonomous background service driving WebView download, integrity/compatibility validation,
 * auto-delete-and-redownload self-healing on corrupt/unusable packages, and Huawei-compatible
 * installation even if the user navigates away from [com.watchreader.ui.webview.WebViewDownloadScreen].
 */
class WebViewDownloadService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START_AUTONOMOUS
        val overrideUrl = intent?.getStringExtra(EXTRA_OVERRIDE_URL)
        val forceRedownload = intent?.getBooleanExtra(EXTRA_FORCE_REDOWNLOAD, false) ?: false

        when (action) {
            ACTION_PAUSE -> {
                WebViewHealthManager.pauseDownload()
                stopSelf(startId)
            }
            ACTION_CANCEL -> {
                WebViewHealthManager.cancelDownload(applicationContext)
                stopSelf(startId)
            }
            ACTION_START_AUTONOMOUS -> {
                WebViewHealthManager.runAutonomousFromService(
                    context = applicationContext,
                    overrideDownloadUrl = overrideUrl,
                    forceRedownload = forceRedownload,
                    onFinished = { stopSelf(startId) }
                )
            }
        }
        return START_NOT_STICKY
    }

    companion object {
        const val ACTION_START_AUTONOMOUS = "com.watchreader.action.WEBVIEW_START_AUTONOMOUS"
        const val ACTION_PAUSE = "com.watchreader.action.WEBVIEW_PAUSE"
        const val ACTION_CANCEL = "com.watchreader.action.WEBVIEW_CANCEL"
        const val EXTRA_OVERRIDE_URL = "extra_override_url"
        const val EXTRA_FORCE_REDOWNLOAD = "extra_force_redownload"

        /**
         * Starts [WebViewDownloadService] safely; if restricted by Android background execution
         * limits on a specific watch ROM, transparently falls back to WebViewHealthManager's
         * application-scoped coroutine so autonomous download never fails to start.
         */
        fun startAutonomous(
            context: Context,
            overrideDownloadUrl: String? = null,
            forceRedownload: Boolean = false
        ) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, WebViewDownloadService::class.java).apply {
                action = ACTION_START_AUTONOMOUS
                putExtra(EXTRA_OVERRIDE_URL, overrideDownloadUrl.orEmpty())
                putExtra(EXTRA_FORCE_REDOWNLOAD, forceRedownload)
            }
            val started = runCatching {
                appCtx.startService(intent) != null
            }.getOrDefault(false)
            if (!started) {
                WebViewHealthManager.runAutonomousFromService(
                    context = appCtx,
                    overrideDownloadUrl = overrideDownloadUrl,
                    forceRedownload = forceRedownload,
                    onFinished = {}
                )
            }
        }

        fun pause(context: Context) {
            WebViewHealthManager.pauseDownload()
        }

        fun cancel(context: Context) {
            WebViewHealthManager.cancelDownload(context.applicationContext)
            runCatching {
                context.applicationContext.stopService(
                    Intent(context.applicationContext, WebViewDownloadService::class.java)
                )
            }
        }
    }
}
