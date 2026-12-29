package com.watchreader.ui.links

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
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
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.ui.components.WatchToastBanner
import com.watchreader.ui.components.watchTactilePress
import com.watchreader.data.prefs.CustomLinkMemo
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.update.ApkInstallerHelper
import com.watchreader.engine.web.WebViewHealthManager
import com.watchreader.engine.web.WebViewHealthStatus
import com.watchreader.engine.web.WebViewInstallProgress
import com.watchreader.engine.web.WebViewInstallStage
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosProgressBar
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Blank user-managed Link Memo page with WebView health detection & graceful fallback:
 * - Starts completely empty with zero pre-populated third-party URLs.
 * - Pure display & clipboard copy only (never auto-jumps inside the app).
 * - Checks system WebView availability on entry & on ON_RESUME:
 *   - If missing or outdated, actively guides download/install (system entry first, then in-app
 *     APK download/install with live progress & explicit failure diagnostics) and auto-recovers
 *     once installation completes.
 *   - If the user declines or installation fails, degrades cleanly to pure-text display & copy
 *     mode with zero crashes and zero blank screens.
 */
@Composable
fun CustomLinksScreen(
    readerPreferences: ReaderPreferences,
    onOpenWifiAssistant: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val memos by readerPreferences.customLinkMemosFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val webViewStatus by WebViewHealthManager.statusFlow.collectAsStateWithLifecycle()
    val installProgress by WebViewHealthManager.installProgressFlow.collectAsStateWithLifecycle()
    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    var showAddOverlay by remember { mutableStateOf(false) }
    var toastMessage by remember { mutableStateOf<String?>(null) }

    // Initial check on entering Link Memo page (off main thread)
    LaunchedEffect(Unit) {
        WebViewHealthManager.inspectAsync(context)
    }

    // Automatic recovery check whenever returning from System Store / Package Installer / Settings
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    val recovered = WebViewHealthManager.onResumeCheckAndRecoverAsync(context)
                    if (recovered.isReady &&
                        WebViewHealthManager.installProgressFlow.value.stage == WebViewInstallStage.INSTALLED
                    ) {
                        toastMessage = "WebView 已就绪，页面已自动恢复"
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
                    if (!showAddOverlay) {
                        latestSettings.applyCrownDirection(event.deltaPixels) * latestSettings.crownScrollSpeed
                    } else 0f
                },
                onFrameDelta = { delta -> listState.dispatchRawDelta(delta) }
            )
        }
    }

    fun copyToClipboard(label: String, text: String, feedback: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
        if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
        toastMessage = feedback
    }

    fun triggerPreferredInstall() {
        val sysResult = WebViewHealthManager.tryOpenSystemWebViewInstallEntry(context)
        if (sysResult.launched) {
            toastMessage = sysResult.message
        } else {
            toastMessage = "无系统商店入口，开始应用内下载 WebView..."
            WebViewHealthManager.startDownloadAndInstall(
                context = context,
                overrideDownloadUrl = latestSettings.webviewDownloadUrl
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
                bottom = shapeSpec.listVerticalEdgeDp + 18.dp
            ),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "链接备忘 (${memos.size})",
                        color = WatchPalette.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }
            }

            // WebView availability detection, guided download/install, auto-recovery & fallback banner
            if (webViewStatus.needsAction) {
                item(key = "webview_guard") {
                    WebViewInstallGuideCard(
                        status = webViewStatus,
                        progress = installProgress,
                        onSystemInstallFirst = { triggerPreferredInstall() },
                        onDirectInAppDownload = {
                            WebViewHealthManager.startDownloadAndInstall(
                                context = context,
                                overrideDownloadUrl = latestSettings.webviewDownloadUrl
                            )
                        },
                        onRetrySessionInstall = {
                            val ok = WebViewHealthManager.retryInstallCachedApk(
                                context = context,
                                strategy = ApkInstallerHelper.InstallStrategy.PREFER_SESSION
                            )
                            if (!ok) {
                                WebViewHealthManager.startDownloadAndInstall(
                                    context = context,
                                    overrideDownloadUrl = latestSettings.webviewDownloadUrl,
                                    strategy = ApkInstallerHelper.InstallStrategy.PREFER_SESSION
                                )
                            }
                        },
                        onRetryIntentInstall = {
                            scope.launch {
                                val ok = WebViewHealthManager.retryInstallCachedApkAsync(
                                    context = context,
                                    strategy = ApkInstallerHelper.InstallStrategy.PREFER_INTENT
                                )
                                if (!ok) {
                                    WebViewHealthManager.startDownloadAndInstall(
                                        context = context,
                                        overrideDownloadUrl = latestSettings.webviewDownloadUrl,
                                        strategy = ApkInstallerHelper.InstallStrategy.PREFER_INTENT
                                    )
                                }
                            }
                        },
                        onExportApkManual = {
                            scope.launch {
                                WebViewHealthManager.exportCachedApkForManualInstallAsync(context)
                                    .onSuccess { file ->
                                        toastMessage = "已导出：${file.name}（请在文件管理点击安装）"
                                    }
                                    .onFailure { err ->
                                        toastMessage = err.message ?: "导出失败"
                                    }
                            }
                        },
                        onPauseDownload = { WebViewHealthManager.pauseDownload() },
                        onCancelDownload = { WebViewHealthManager.cancelDownload(context) },
                        onDeclineUsePlainText = {
                            WebViewHealthManager.markUserDeclined()
                            toastMessage = "已降级为纯文本展示与复制模式"
                        },
                        onReopenPrompt = { WebViewHealthManager.resetInstallState() },
                        onRecheck = {
                            scope.launch {
                                val st = WebViewHealthManager.inspectAsync(context)
                                toastMessage = if (st.isReady) {
                                    "检测通过：WebView 已恢复可用"
                                } else {
                                    "仍未检测到已激活的系统 WebView，保持纯文本模式"
                                }
                            }
                        }
                    )
                }
            } else if (installProgress.stage == WebViewInstallStage.INSTALLED) {
                item(key = "webview_recovered") {
                    IosTactileCard(accentGlow = WatchPalette.AccentGreen, modifier = Modifier.fillMaxWidth()) {
                        val verText = (webViewStatus as? WebViewHealthStatus.Available)?.versionName.orEmpty()
                        Text(
                            text = "WebView 已安装并自动恢复",
                            color = WatchPalette.AccentGreen,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "当前组件版本：${verText.ifBlank { "已就绪" }}，页面已恢复完整能力。",
                            color = WatchPalette.TextSecondary,
                            fontSize = 9.5.sp
                        )
                    }
                }
            }

            item(key = "notice") {
                val statusTag = when (val st = webViewStatus) {
                    is WebViewHealthStatus.Available ->
                        if (st.majorVersion > 0) "WebView v${st.majorVersion} 就绪" else "WebView 就绪"
                    is WebViewHealthStatus.Missing, is WebViewHealthStatus.Outdated, is WebViewHealthStatus.Unusable ->
                        "纯文本降级模式"
                    WebViewHealthStatus.Unknown -> "检测组件中..."
                }
                val tagColor = if (webViewStatus.isReady) WatchPalette.AccentGreen else WatchPalette.AccentAmber

                IosTactileCard(accentGlow = WatchPalette.AccentAmber, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "纯展示与复制（不跳转）",
                            color = WatchPalette.AccentAmber,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = statusTag,
                            color = tagColor,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "默认空白，仅保存你自行录入或从手机备忘录导入的网址与备注；点击复制转发，绝不在应用内自动跳转。",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        lineHeight = 13.5.sp
                    )
                }
            }

            item(key = "actions") {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    CompactActionPill(
                        text = "+ 在手表添加链接备忘",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { showAddOverlay = true }
                    )
                    CompactActionPill(
                        text = "用 Wi-Fi 助手导入手机备忘录",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenWifiAssistant
                    )
                }
            }

            if (memos.isEmpty()) {
                item(key = "empty") {
                    IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = "暂无链接备忘",
                            color = WatchPalette.TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = "点「+ 添加链接」手动录入，或点「Wi-Fi 导备忘录」用手机/电脑导入小米/华为/OPPO/vivo/三星/苹果备忘录。",
                            color = WatchPalette.TextSecondary,
                            fontSize = 10.sp,
                            lineHeight = 14.sp
                        )
                    }
                }
            } else {
                items(memos, key = { it.id }) { memo ->
                    MemoLinkCard(
                        memo = memo,
                        onCopyUrl = {
                            copyToClipboard(memo.title, memo.url, "已复制链接")
                        },
                        onCopyAll = {
                            val full = buildString {
                                append("【").append(memo.title).append("】\n")
                                append(memo.url)
                                if (memo.note.isNotBlank()) {
                                    append("\n说明：").append(memo.note)
                                }
                            }
                            copyToClipboard(memo.title, full, "已复制名称、链接与说明")
                        },
                        onDelete = {
                            scope.launch {
                                readerPreferences.deleteCustomLinkMemo(memo.id)
                                toastMessage = "已删除：${memo.title}"
                            }
                        }
                    )
                }
            }
        }

        if (!toastMessage.isNullOrBlank()) {
            WatchToastBanner(
                text = toastMessage.orEmpty(),
                isAccent = true,
                slideFromTop = true,
                lowSpec = lowSpec,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(
                        top = shapeSpec.listVerticalEdgeDp,
                        start = shapeSpec.modalHorizontalDp,
                        end = shapeSpec.modalHorizontalDp
                    )
            )
        }

        if (showAddOverlay) {
            WatchOverlayEntrance(
                entranceKey = "add_link_memo_overlay",
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
                AddLinkMemoOverlay(
                    shapeSpec = shapeSpec,
                    onSave = { title, url, note ->
                        scope.launch {
                            runCatching {
                                readerPreferences.addCustomLinkMemo(title, url, note)
                            }.onSuccess { saved ->
                                showAddOverlay = false
                                toastMessage = "已保存：${saved.title}"
                            }.onFailure { err ->
                                toastMessage = err.message ?: "保存失败"
                            }
                        }
                    },
                    onCancel = { showAddOverlay = false }
                )
            }
        }
    }
}

@Composable
private fun WebViewInstallGuideCard(
    status: WebViewHealthStatus,
    progress: WebViewInstallProgress,
    onSystemInstallFirst: () -> Unit,
    onDirectInAppDownload: () -> Unit,
    onRetrySessionInstall: () -> Unit,
    onRetryIntentInstall: () -> Unit,
    onExportApkManual: () -> Unit,
    onPauseDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDeclineUsePlainText: () -> Unit,
    onReopenPrompt: () -> Unit,
    onRecheck: () -> Unit
) {
    // Compact collapsed chip if user declined install, keeping pure-text list front and center
    if (progress.stage == WebViewInstallStage.DECLINED) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .watchTactilePress(onClick = onReopenPrompt)
                .clip(RoundedCornerShape(12.dp))
                .background(WatchPalette.SurfaceDark)
                .border(0.8.dp, WatchPalette.AccentAmber.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                .padding(horizontal = 10.dp, vertical = 7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "纯文本降级模式（缺WebView）",
                    color = WatchPalette.AccentAmber,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "安装 ›",
                    color = WatchPalette.AccentBlue,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        return
    }

    val headline = when (status) {
        is WebViewHealthStatus.Missing -> "检测到手表缺少 WebView"
        is WebViewHealthStatus.Outdated -> "系统 WebView 版本过低 (v${status.majorVersion})"
        is WebViewHealthStatus.Unusable -> "系统 WebView 暂不可用"
        else -> "WebView 组件检查"
    }
    val detail = when (status) {
        is WebViewHealthStatus.Missing -> status.reason
        is WebViewHealthStatus.Outdated ->
            "当前 ${status.versionName} 低于建议版本 v${status.minRequiredMajor}，建议升级以保证网页能力。"
        is WebViewHealthStatus.Unusable -> status.reason
        else -> ""
    }

    IosTactileCard(
        accentGlow = if (progress.stage == WebViewInstallStage.FAILED) WatchPalette.DangerRed else WatchPalette.AccentAmber,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = headline,
            color = if (progress.stage == WebViewInstallStage.FAILED) WatchPalette.DangerRed else WatchPalette.AccentAmber,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = detail,
            color = WatchPalette.TextSecondary,
            fontSize = 9.5.sp,
            lineHeight = 13.5.sp
        )

        if (progress.message.isNotBlank()) {
            Spacer(modifier = Modifier.height(5.dp))
            Text(
                text = progress.message,
                color = WatchPalette.TextPrimary,
                fontSize = 10.sp,
                lineHeight = 13.5.sp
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

        if (progress.stage == WebViewInstallStage.DOWNLOADING || progress.stage == WebViewInstallStage.VERIFYING) {
            Spacer(modifier = Modifier.height(6.dp))
            IosProgressBar(
                progress = (progress.percent / 100f).coerceIn(0.05f, 1f),
                color = WatchPalette.AccentBlue
            )
            Spacer(modifier = Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (progress.stage == WebViewInstallStage.DOWNLOADING) {
                    CompactActionPill(
                        text = "暂停下载（保留断点）",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onPauseDownload
                    )
                }
                CompactActionPill(
                    text = "取消下载并清理临时文件",
                    danger = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onCancelDownload
                )
            }
        } else {
            if (progress.stage == WebViewInstallStage.PAUSED || (progress.stage == WebViewInstallStage.FAILED && progress.hasPartialDownload)) {
                Spacer(modifier = Modifier.height(5.dp))
                IosProgressBar(
                    progress = (progress.percent / 100f).coerceIn(0.03f, 1f),
                    color = if (progress.stage == WebViewInstallStage.PAUSED) WatchPalette.AccentAmber else WatchPalette.DangerRed
                )
            }
            Spacer(modifier = Modifier.height(7.dp))
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                val disabledPkg = (status as? WebViewHealthStatus.Unusable)?.disabledPackageName
                if (progress.stage == WebViewInstallStage.PAUSED || (progress.stage == WebViewInstallStage.FAILED && progress.hasPartialDownload)) {
                    CompactActionPill(
                        text = "继续下载 WebView（断点续传 ${progress.percent}%）",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onDirectInAppDownload
                    )
                    CompactActionPill(
                        text = "取消并清理临时文件",
                        danger = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onCancelDownload
                    )
                }
                CompactActionPill(
                    text = if (!disabledPkg.isNullOrBlank()) {
                        "启用系统预装 WebView"
                    } else {
                        "引导安装系统 WebView"
                    },
                    accent = progress.stage != WebViewInstallStage.PAUSED && !progress.hasPartialDownload,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onSystemInstallFirst
                )
                if (progress.hasCachedApk) {
                    CompactActionPill(
                        text = "流式安装已下载包（华为推荐）",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onRetrySessionInstall
                    )
                    CompactActionPill(
                        text = "改用系统安装器安装（免重下）",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onRetryIntentInstall
                    )
                    CompactActionPill(
                        text = "导出 APK 到下载目录手动安装",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onExportApkManual
                    )
                } else if (progress.stage != WebViewInstallStage.PAUSED && !progress.hasPartialDownload) {
                    CompactActionPill(
                        text = "应用内直接下载并安装（华为兼容）",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onDirectInAppDownload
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
                CompactActionPill(
                    text = "重新检测组件状态",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onRecheck
                )
                CompactActionPill(
                    text = "暂不安装（纯文本查看与复制）",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = onDeclineUsePlainText
                )
            }
        }
    }
}

@Composable
private fun MemoLinkCard(
    memo: CustomLinkMemo,
    onCopyUrl: () -> Unit,
    onCopyAll: () -> Unit,
    onDelete: () -> Unit
) {
    IosTactileCard(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = memo.title,
            color = WatchPalette.TextPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = memo.url,
            color = WatchPalette.AccentBlue,
            fontSize = 10.sp,
            lineHeight = 13.sp,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )
        if (memo.note.isNotBlank()) {
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = memo.note,
                color = WatchPalette.TextSecondary,
                fontSize = 10.sp,
                lineHeight = 13.5.sp,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            CompactActionPill(
                text = "复制链接",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = onCopyUrl
            )
            CompactActionPill(
                text = "复制标题、链接与说明转发",
                modifier = Modifier.fillMaxWidth(),
                onClick = onCopyAll
            )
            CompactActionPill(
                text = "删除此备忘",
                danger = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = onDelete
            )
        }
    }
}

@Composable
private fun AddLinkMemoOverlay(
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec,
    onSave: (title: String, url: String, note: String) -> Unit,
    onCancel: () -> Unit
) {
    var title by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(WatchPalette.PureBlack.copy(alpha = 0.96f))
            .padding(
                horizontal = shapeSpec.listHorizontalDp,
                vertical = shapeSpec.listVerticalEdgeDp
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "添加链接备忘",
                    color = WatchPalette.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold
                )
                CompactActionPill(text = "取消", onClick = onCancel)
            }

            MemoInputField(
                label = "名称（可选）",
                value = title,
                placeholder = "例如：我的个人书库",
                onValueChange = { title = it }
            )
            MemoInputField(
                label = "网址链接（必填）",
                value = url,
                placeholder = "https://...",
                onValueChange = { url = it }
            )
            MemoInputField(
                label = "说明 / 备注（可选）",
                value = note,
                placeholder = "用途说明或注意事项",
                onValueChange = { note = it }
            )

            CompactActionPill(
                text = "保存到备忘页",
                accent = true,
                modifier = Modifier.fillMaxWidth(),
                onClick = {
                    if (url.isNotBlank()) onSave(title, url, note)
                }
            )
        }
    }
}

@Composable
private fun MemoInputField(
    label: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            color = WatchPalette.TextSecondary,
            fontSize = 9.5.sp
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(9.dp))
                .background(WatchPalette.SurfaceDark)
                .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(9.dp))
                .padding(horizontal = 8.dp, vertical = 7.dp)
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    color = WatchPalette.TextSecondary.copy(alpha = 0.65f),
                    fontSize = 11.sp
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.sp),
                cursorBrush = SolidColor(WatchPalette.AccentBlue),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
