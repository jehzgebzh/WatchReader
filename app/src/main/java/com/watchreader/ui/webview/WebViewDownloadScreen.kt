package com.watchreader.ui.webview

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.ui.components.Text
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.update.ApkInstallerHelper
import com.watchreader.engine.web.WebViewDownloadService
import com.watchreader.engine.web.WebViewHealthManager
import com.watchreader.engine.web.WebViewHealthStatus
import com.watchreader.engine.web.WebViewInstallStage
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosProgressBar
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Standalone dedicated WebView download & autonomous self-healing service screen:
 * - Inspects system WebView health + local downloaded APK validity on entry and ON_RESUME.
 * - Drives [WebViewDownloadService] autonomously in the background:
 *   - If local APK is downloaded & valid -> installs directly (zero re-download).
 *   - If local APK or freshly downloaded APK is corrupt/unusable -> deletes bad source file and
 *     automatically re-downloads & re-installs (with mirror fallback & pause/resume support).
 * - Preserves Huawei-compatible Session install, Intent fallback, and Downloads/ manual export.
 */
@Composable
fun WebViewDownloadScreen(
    readerPreferences: ReaderPreferences,
    onOpenWifiAssistant: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val webViewStatus by WebViewHealthManager.statusFlow.collectAsStateWithLifecycle()
    val progress by WebViewHealthManager.installProgressFlow.collectAsStateWithLifecycle()
    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    val (abiLabel, defaultDownloadUrl) = remember {
        WebViewHealthManager.resolveDownloadAssetForAbis(Build.SUPPORTED_ABIS)
    }

    var toastMessage by remember { mutableStateOf<String?>(null) }
    var canInstallUnknownSources by remember { mutableStateOf(true) }
    var showMirrorEditor by remember { mutableStateOf(false) }
    var mirrorInput by remember(settings.webviewDownloadUrl) {
        mutableStateOf(settings.webviewDownloadUrl)
    }

    LaunchedEffect(Unit) {
        canInstallUnknownSources = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            ApkInstallerHelper.canRequestPackageInstalls(context)
        }
        WebViewHealthManager.inspectAsync(context)
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    canInstallUnknownSources = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        ApkInstallerHelper.canRequestPackageInstalls(context)
                    }
                    val recovered = WebViewHealthManager.onResumeCheckAndRecoverAsync(context)
                    if (recovered.isReady &&
                        WebViewHealthManager.installProgressFlow.value.stage == WebViewInstallStage.INSTALLED
                    ) {
                        toastMessage = "WebView 已安装并生效"
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(toastMessage) {
        if (toastMessage != null) {
            delay(3200L)
            toastMessage = null
        }
    }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { event ->
                    latestSettings.applyCrownDirection(event.deltaPixels) * latestSettings.crownScrollSpeed
                },
                onFrameDelta = { delta -> listState.dispatchRawDelta(delta) }
            )
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack)
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = shapeSpec.listHorizontalDp,
                end = shapeSpec.listHorizontalDp,
                top = shapeSpec.listVerticalEdgeDp,
                bottom = shapeSpec.listVerticalEdgeDp + 22.dp
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "WebView 下载",
                        color = WatchPalette.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }
            }

            // Card 1: Current System WebView Health
            item(key = "system_status") {
                val (statusTitle, statusDesc, glowColor) = when (val st = webViewStatus) {
                    is WebViewHealthStatus.Available -> Triple(
                        "系统 WebView 已就绪",
                        "包名：${st.packageName}\n版本：${st.versionName} · 架构：$abiLabel · API ${Build.VERSION.SDK_INT}",
                        WatchPalette.AccentGreen
                    )
                    is WebViewHealthStatus.Outdated -> Triple(
                        "系统 WebView 版本过低 (v${st.majorVersion})",
                        "当前 ${st.packageName} (${st.versionName}) 低于建议 v${st.minRequiredMajor} · 架构：$abiLabel",
                        WatchPalette.AccentAmber
                    )
                    is WebViewHealthStatus.Unusable -> Triple(
                        if (st.isWhitelistBlocked) {
                            "第三方 WebView 未被系统激活"
                        } else {
                            "系统 WebView 暂不可用"
                        },
                        "${st.reason}\n架构：$abiLabel · API ${Build.VERSION.SDK_INT}",
                        if (st.isWhitelistBlocked) WatchPalette.AccentAmber else WatchPalette.DangerRed
                    )
                    is WebViewHealthStatus.Missing -> Triple(
                        "未检测到系统 WebView",
                        "${st.reason}\n架构：$abiLabel · API ${Build.VERSION.SDK_INT}",
                        WatchPalette.AccentAmber
                    )
                    WebViewHealthStatus.Unknown -> Triple(
                        "正在检测系统 WebView...",
                        "架构：$abiLabel · API ${Build.VERSION.SDK_INT}",
                        WatchPalette.AccentBlue
                    )
                }

                IosTactileCard(accentGlow = glowColor, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = statusTitle,
                        color = glowColor,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = statusDesc,
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.sp,
                        lineHeight = 14.sp
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    val disabledPkg = (webViewStatus as? WebViewHealthStatus.Unusable)?.disabledPackageName
                    val whitelistBlocked = (webViewStatus as? WebViewHealthStatus.Unusable)?.isWhitelistBlocked == true
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (!disabledPkg.isNullOrBlank()) {
                            CompactActionPill(
                                text = "启用预装系统 WebView",
                                accent = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    val res = WebViewHealthManager.tryOpenSystemWebViewInstallEntry(context)
                                    toastMessage = res.message
                                }
                            )
                        }
                        if (whitelistBlocked) {
                            CompactActionPill(
                                text = "打开系统「WebView 实现」设置",
                                accent = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    val res = WebViewHealthManager.tryOpenWebViewImplementationSettings(context)
                                    toastMessage = res.message
                                }
                            )
                        }
                        CompactActionPill(
                            text = "重新检测系统 WebView",
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                scope.launch {
                                    val st = WebViewHealthManager.inspectAsync(context)
                                    toastMessage = when {
                                        st.isReady -> "检测通过：系统 WebView 已激活可用"
                                        st is WebViewHealthStatus.Unusable && st.isWhitelistBlocked ->
                                            "第三方包未被系统白名单激活，已启用无 WebView 极速网页模式"
                                        else -> "当前仍缺少已激活的系统 WebView"
                                    }
                                }
                            }
                        )
                    }
                }
            }

            // Card 2: Autonomous Background Service & Self-Healing Download / Install Control
            item(key = "autonomous_service") {
                val stageColor = when (progress.stage) {
                    WebViewInstallStage.INSTALLED -> WatchPalette.AccentGreen
                    WebViewInstallStage.DOWNLOADING, WebViewInstallStage.VERIFYING -> WatchPalette.AccentBlue
                    WebViewInstallStage.PAUSED -> WatchPalette.AccentAmber
                    WebViewInstallStage.FAILED -> WatchPalette.DangerRed
                    else -> WatchPalette.AccentBlue
                }
                val stageBadge = when {
                    progress.stage == WebViewInstallStage.DOWNLOADING -> "自主下载中 ${progress.percent}%"
                    progress.stage == WebViewInstallStage.VERIFYING -> "校验安装包..."
                    progress.stage == WebViewInstallStage.PAUSED -> "已暂停 ${progress.percent}%"
                    progress.stage == WebViewInstallStage.WAITING_INSTALL_CONFIRM -> "等待确认安装"
                    progress.stage == WebViewInstallStage.NEEDS_INSTALL_PERMISSION -> "等待授权"
                    progress.stage == WebViewInstallStage.INSTALLED -> "已就绪"
                    progress.stage == WebViewInstallStage.FAILED -> "需处理"
                    progress.serviceRunning -> "服务运行中"
                    else -> "待命"
                }

                IosTactileCard(accentGlow = stageColor, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "自主下载安装服务",
                            color = WatchPalette.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = stageBadge,
                            color = stageColor,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "后台自主执行：已下载且可用直接安装；若包损坏或不可用自动删除源文件并重新下载安装，支持暂停与断点续传。",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        lineHeight = 13.5.sp
                    )

                    if (progress.cachedApkInfo.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "本地包：${progress.cachedApkInfo}",
                            color = if (progress.hasCachedApk) WatchPalette.AccentGreen else WatchPalette.AccentAmber,
                            fontSize = 9.5.sp,
                            lineHeight = 13.5.sp
                        )
                    }

                    if (progress.message.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = progress.message,
                            color = WatchPalette.TextPrimary,
                            fontSize = 10.sp,
                            lineHeight = 14.sp
                        )
                    }

                    if (progress.lastActionLog.isNotBlank()) {
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = "服务记录：${progress.lastActionLog}",
                            color = WatchPalette.AccentBlue,
                            fontSize = 9.5.sp,
                            lineHeight = 13.sp
                        )
                    }

                    if (!progress.errorReason.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = "原因：${progress.errorReason}",
                            color = WatchPalette.DangerRed,
                            fontSize = 9.5.sp,
                            lineHeight = 13.sp
                        )
                    }

                    if (!progress.exportedApkPath.isNullOrBlank() &&
                        (progress.stage == WebViewInstallStage.NEEDS_INSTALL_PERMISSION ||
                            !canInstallUnknownSources)
                    ) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "本地 APK 路径（鸿蒙 4 无权限时可直接读取/ADB 安装）：\n${progress.exportedApkPath}",
                            color = WatchPalette.AccentAmber,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            lineHeight = 13.5.sp
                        )
                    }

                    if (progress.stage == WebViewInstallStage.DOWNLOADING ||
                        progress.stage == WebViewInstallStage.VERIFYING ||
                        progress.stage == WebViewInstallStage.PAUSED ||
                        (progress.stage == WebViewInstallStage.FAILED && progress.hasPartialDownload)
                    ) {
                        Spacer(modifier = Modifier.height(6.dp))
                        IosProgressBar(
                            progress = (progress.percent / 100f).coerceIn(0.04f, 1f),
                            color = stageColor
                        )
                    }

                    Spacer(modifier = Modifier.height(7.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (progress.stage == WebViewInstallStage.DOWNLOADING ||
                            progress.stage == WebViewInstallStage.VERIFYING
                        ) {
                            if (progress.stage == WebViewInstallStage.DOWNLOADING) {
                                CompactActionPill(
                                    text = "暂停下载（保留断点）",
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        WebViewDownloadService.pause(context)
                                        toastMessage = "已暂停下载并保留断点"
                                    }
                                )
                            }
                            CompactActionPill(
                                text = "取消下载并清理临时文件",
                                danger = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    WebViewDownloadService.cancel(context)
                                    toastMessage = "已取消并清理临时文件"
                                }
                            )
                        } else {
                            if (progress.stage == WebViewInstallStage.PAUSED ||
                                (progress.stage == WebViewInstallStage.FAILED && progress.hasPartialDownload)
                            ) {
                                CompactActionPill(
                                    text = "继续下载（断点续传 ${progress.percent}%）",
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                                        WebViewDownloadService.startAutonomous(
                                            context = context,
                                            overrideDownloadUrl = latestSettings.webviewDownloadUrl,
                                            forceRedownload = false
                                        )
                                    }
                                )
                                CompactActionPill(
                                    text = "取消并清理断点临时文件",
                                    danger = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        WebViewDownloadService.cancel(context)
                                        toastMessage = "已清理断点临时文件"
                                    }
                                )
                            } else {
                                CompactActionPill(
                                    text = if (progress.hasCachedApk) {
                                        "自主服务：复用可用包直接安装"
                                    } else {
                                        "启动自主服务：下载校验并安装"
                                    },
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                                        WebViewDownloadService.startAutonomous(
                                            context = context,
                                            overrideDownloadUrl = latestSettings.webviewDownloadUrl,
                                            forceRedownload = false
                                        )
                                        toastMessage = "已启动 WebView 自主下载安装服务"
                                    }
                                )
                            }

                            if (progress.hasCachedApk) {
                                CompactActionPill(
                                    text = "流式安装已下载包（华为推荐）",
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        scope.launch {
                                            WebViewHealthManager.retryInstallCachedApkAsync(
                                                context,
                                                ApkInstallerHelper.InstallStrategy.PREFER_SESSION
                                            )
                                        }
                                    }
                                )
                                CompactActionPill(
                                    text = "改用系统安装器安装（免重下）",
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        scope.launch {
                                            WebViewHealthManager.retryInstallCachedApkAsync(
                                                context,
                                                ApkInstallerHelper.InstallStrategy.PREFER_INTENT
                                            )
                                        }
                                    }
                                )
                                CompactActionPill(
                                    text = "导出 APK 到下载目录手动安装",
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        scope.launch {
                                            WebViewHealthManager.exportCachedApkForManualInstallAsync(context)
                                                .onSuccess { toastMessage = "已导出到：${it.name}，可在文件管理点击安装" }
                                                .onFailure { toastMessage = it.message ?: "导出失败" }
                                        }
                                    }
                                )
                            }

                            CompactActionPill(
                                text = "删除本地源文件并重新下载安装",
                                danger = progress.hasCachedApk || progress.hasPartialDownload,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    WebViewHealthManager.forceDeleteAndRedownload(
                                        context = context,
                                        overrideDownloadUrl = latestSettings.webviewDownloadUrl
                                    )
                                    toastMessage = "已删除本地源文件，开始重新下载安装"
                                }
                            )

                            CompactActionPill(
                                text = "从系统应用商店 / 设置安装",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    val res = WebViewHealthManager.tryOpenSystemWebViewInstallEntry(context)
                                    toastMessage = res.message
                                }
                            )
                        }

                        if (!progress.exportedApkPath.isNullOrBlank()) {
                            Text(
                                text = "已导出路径：${progress.exportedApkPath}",
                                color = WatchPalette.AccentGreen,
                                fontSize = 9.sp,
                                lineHeight = 12.5.sp
                            )
                        }
                    }
                }
            }

            // Card 3: Configurable Mirror Source URL
            item(key = "mirror_source") {
                val activeMirror = WebViewHealthManager.resolveCustomMirrorUrl(
                    settings.webviewDownloadUrl,
                    Build.SUPPORTED_ABIS
                ) ?: defaultDownloadUrl

                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "WebView 下载源配置",
                        color = WatchPalette.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = if (settings.webviewDownloadUrl.isBlank()) {
                            "当前：官方开源源（$abiLabel）\n$activeMirror"
                        } else {
                            "当前：自定义镜像源\n$activeMirror"
                        },
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        lineHeight = 13.5.sp,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    if (showMirrorEditor) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(WatchPalette.PureBlack)
                                .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(10.dp))
                                .padding(horizontal = 9.dp, vertical = 8.dp)
                        ) {
                            if (mirrorInput.isEmpty()) {
                                Text(
                                    text = "输入 http(s) APK 链接，支持 {abi}",
                                    color = WatchPalette.TextSecondary.copy(alpha = 0.65f),
                                    fontSize = 10.sp
                                )
                            }
                            BasicTextField(
                                value = mirrorInput,
                                onValueChange = { mirrorInput = it },
                                singleLine = true,
                                textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.sp),
                                cursorBrush = SolidColor(WatchPalette.AccentBlue),
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Spacer(modifier = Modifier.height(5.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            CompactActionPill(
                                text = "保存自定义下载源",
                                accent = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    val clean = mirrorInput.trim()
                                    if (clean.isNotEmpty() &&
                                        !(clean.startsWith("http://", true) || clean.startsWith("https://", true))
                                    ) {
                                        toastMessage = "请输入 http:// 或 https:// 开头的有效地址"
                                    } else {
                                        scope.launch {
                                            readerPreferences.updateWebViewDownloadUrl(clean)
                                            showMirrorEditor = false
                                            toastMessage = if (clean.isBlank()) "已恢复默认官方源" else "已保存自定义下载源"
                                        }
                                    }
                                }
                            )
                            CompactActionPill(
                                text = "恢复默认开源源",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    scope.launch {
                                        mirrorInput = ""
                                        readerPreferences.updateWebViewDownloadUrl("")
                                        showMirrorEditor = false
                                        toastMessage = "已恢复默认开源 WebView 下载源"
                                    }
                                }
                            )
                            CompactActionPill(
                                text = "收起编辑",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { showMirrorEditor = false }
                            )
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            CompactActionPill(
                                text = "修改自定义 WebView 镜像源",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { showMirrorEditor = true }
                            )
                            CompactActionPill(
                                text = "用手机 Wi-Fi 助手配置镜像源",
                                modifier = Modifier.fillMaxWidth(),
                                onClick = onOpenWifiAssistant
                            )
                        }
                    }
                }
            }
        }

        if (!toastMessage.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(
                        top = shapeSpec.listVerticalEdgeDp,
                        start = shapeSpec.modalHorizontalDp,
                        end = shapeSpec.modalHorizontalDp
                    )
                    .clip(RoundedCornerShape(10.dp))
                    .background(WatchPalette.AccentGreen.copy(alpha = 0.94f))
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            ) {
                Text(
                    text = toastMessage.orEmpty(),
                    color = WatchPalette.PureBlack,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2
                )
            }
        }
    }
}
