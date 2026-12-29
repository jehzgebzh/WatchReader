package com.watchreader.ui.update

import androidx.compose.animation.animateContentSize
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import com.watchreader.ui.components.watchTactilePress
import com.watchreader.BuildConfig
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.crown.CrownHaptics
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.update.ApkInstallerHelper
import com.watchreader.engine.update.UpdateStage
import com.watchreader.engine.update.WatchUpdateManager
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosCapsuleSwitch
import com.watchreader.ui.components.IosProgressBar
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Watch-side Autonomous Online Update screen:
 * - Read-only consumer: detects, downloads, triple-verifies (size + SHA-256 + package/version/cert),
 *   and installs releases published by the PC unified publisher without requiring the PC to stay online.
 * - Trackable status & explicit failure diagnostics; failures never crash or corrupt user data.
 */
@Composable
fun AppUpdateScreen(
    readerPreferences: ReaderPreferences,
    onOpenWifiAssistant: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val updateState by WatchUpdateManager.stateFlow.collectAsStateWithLifecycle()
    val shapeSpec = rememberScreenShapeSpec(settings)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    var showConfigOverlay by remember { mutableStateOf(false) }
    var savedApks by remember { mutableStateOf<List<ApkInstallerHelper.SavedApkEntry>>(emptyList()) }
    var localActionNotice by remember { mutableStateOf<String?>(null) }
    var signerShort by remember { mutableStateOf("读取中...") }

    suspend fun refreshSavedApks() {
        savedApks = withContext(Dispatchers.IO) {
            ApkInstallerHelper.listSavedLocalApks(context)
        }
    }

    // Load signer fingerprint, restore paused OTA checkpoint, and scan local APKs off main thread
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val signer = WatchUpdateManager.getInstalledAppSignerSha256(context)
                ?.take(12)
                ?.uppercase()
                ?.chunked(2)
                ?.joinToString(":")
                ?: "未知"
            WatchUpdateManager.restorePausedStateIfPresent(context)
            val apks = ApkInstallerHelper.listSavedLocalApks(context)
            withContext(Dispatchers.Main) {
                signerShort = signer
                savedApks = apks
            }
        }
    }

    LaunchedEffect(updateState.stage, updateState.savedApkPath) {
        if (updateState.stage == UpdateStage.SAVED_LOCAL ||
            updateState.stage == UpdateStage.WAITING_INSTALL_CONFIRM ||
            updateState.stage == UpdateStage.UP_TO_DATE ||
            !updateState.savedApkPath.isNullOrBlank()
        ) {
            refreshSavedApks()
        }
    }

    // Auto-resume installation after unknown-sources permission grant
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                WatchUpdateManager.onResumeCheckAndContinue(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { event ->
                    if (showConfigOverlay) 0f
                    else latestSettings.applyCrownDirection(event.deltaPixels) * latestSettings.crownScrollSpeed
                },
                onFrameDelta = { delta ->
                    listState.dispatchRawDelta(delta)
                }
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
                        text = "线上自主更新",
                        color = WatchPalette.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    CompactActionPill(text = "返回", onClick = onBack)
                }
            }

            item(key = "current_version") {
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "当前版本：v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})",
                        color = WatchPalette.TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "包名：${BuildConfig.APPLICATION_ID} · 证书：$signerShort...",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "更新源：${settings.updateManifestUrl.ifBlank { "未配置（点下方或 Wi-Fi 助手设置）" }}",
                        color = if (settings.updateManifestUrl.isBlank()) WatchPalette.AccentAmber else WatchPalette.AccentBlue,
                        fontSize = 9.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    ExpandableChangelogBox(
                        title = "本版更新 v${BuildConfig.VERSION_NAME}",
                        changelog = WatchUpdateManager.CURRENT_VERSION_CHANGELOG,
                        defaultExpanded = false
                    )
                }
            }

            // Trackable update status & action card
            item(key = "status_card") {
                val glow = when (updateState.stage) {
                    UpdateStage.UPDATE_AVAILABLE -> WatchPalette.AccentBlue
                    UpdateStage.UP_TO_DATE, UpdateStage.SAVED_LOCAL -> WatchPalette.AccentGreen
                    UpdateStage.PAUSED, UpdateStage.NEEDS_INSTALL_PERMISSION -> WatchPalette.AccentAmber
                    UpdateStage.FAILED -> WatchPalette.DangerRed
                    UpdateStage.DOWNLOADING, UpdateStage.VERIFYING -> WatchPalette.AccentPurple
                    else -> null
                }
                IosTactileCard(accentGlow = glow, modifier = Modifier.fillMaxWidth()) {
                    val stageBadge = when (updateState.stage) {
                        UpdateStage.IDLE -> "就绪"
                        UpdateStage.CHECKING -> "检测中..."
                        UpdateStage.UP_TO_DATE -> "已是最新"
                        UpdateStage.UPDATE_AVAILABLE -> "发现新版本"
                        UpdateStage.DOWNLOADING -> "下载中 ${updateState.percent}%"
                        UpdateStage.PAUSED -> "已暂停 ${updateState.percent}%"
                        UpdateStage.VERIFYING -> "三重校验中..."
                        UpdateStage.SAVED_LOCAL -> "已存本地"
                        UpdateStage.NEEDS_INSTALL_PERMISSION -> "无安装权限"
                        UpdateStage.WAITING_INSTALL_CONFIRM -> "等待系统安装"
                        UpdateStage.FAILED -> "更新失败"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "更新状态",
                            color = WatchPalette.TextSecondary,
                            fontSize = 10.sp
                        )
                        Text(
                            text = stageBadge,
                            color = glow ?: WatchPalette.TextPrimary,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    if (updateState.statusMessage.isNotBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = updateState.statusMessage,
                            color = WatchPalette.TextPrimary,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp
                        )
                    }

                    if (!updateState.errorReason.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = "失败原因：${updateState.errorReason}",
                            color = WatchPalette.DangerRed,
                            fontSize = 9.5.sp,
                            lineHeight = 13.5.sp
                        )
                    }

                    if (!updateState.savedApkPath.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "本地保存路径：${updateState.savedApkPath}",
                            color = WatchPalette.AccentGreen,
                            fontSize = 9.5.sp,
                            lineHeight = 13.5.sp
                        )
                    }

                    val remote = updateState.manifest
                    if (remote != null) {
                        if (updateState.stage != UpdateStage.UP_TO_DATE) {
                            Spacer(modifier = Modifier.height(5.dp))
                            val mb = if (remote.sizeBytes > 0L) {
                                String.format(Locale.US, "%.2fMB", remote.sizeBytes / (1024.0 * 1024.0))
                            } else "未知大小"
                            Text(
                                text = "新版本：v${remote.versionName} (c${remote.versionCode}) · $mb",
                                color = WatchPalette.AccentBlue,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (remote.changelog.isNotBlank()) {
                            Spacer(modifier = Modifier.height(5.dp))
                            ExpandableChangelogBox(
                                title = if (updateState.stage == UpdateStage.UP_TO_DATE) {
                                    "最新说明 v${remote.versionName}"
                                } else {
                                    "v${remote.versionName} 更新内容"
                                },
                                changelog = remote.changelog,
                                defaultExpanded = false
                            )
                        }
                    }

                    if (updateState.stage == UpdateStage.DOWNLOADING || updateState.stage == UpdateStage.VERIFYING) {
                        Spacer(modifier = Modifier.height(6.dp))
                        key(updateState.stage) {
                            IosProgressBar(
                                progress = (updateState.percent / 100f).coerceIn(0.05f, 1f),
                                color = WatchPalette.AccentBlue
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            if (updateState.stage == UpdateStage.DOWNLOADING) {
                                CompactActionPill(
                                    text = "暂停下载（保留断点）",
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = { WatchUpdateManager.pauseDownload() }
                                )
                            }
                            CompactActionPill(
                                text = "取消并清理临时文件",
                                danger = true,
                                modifier = Modifier.fillMaxWidth(),
                                onClick = { WatchUpdateManager.cancelDownload(context) }
                            )
                        }
                    } else {
                        if (updateState.stage == UpdateStage.PAUSED || (updateState.stage == UpdateStage.FAILED && updateState.downloadedBytes > 0L)) {
                            Spacer(modifier = Modifier.height(6.dp))
                            IosProgressBar(
                                progress = (updateState.percent / 100f).coerceIn(0.03f, 1f),
                                color = if (updateState.stage == UpdateStage.PAUSED) WatchPalette.AccentAmber else WatchPalette.DangerRed
                            )
                        }
                        Spacer(modifier = Modifier.height(7.dp))
                        if (updateState.stage == UpdateStage.NEEDS_INSTALL_PERMISSION) {
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                if (!updateState.savedApkPath.isNullOrBlank()) {
                                    Text(
                                        text = "已保存本地 APK（文件管理 / 无线 ADB 可直接读取）：\n${updateState.savedApkPath}",
                                        color = WatchPalette.AccentAmber,
                                        fontSize = 9.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        lineHeight = 13.5.sp
                                    )
                                }
                                CompactActionPill(
                                    text = "打开应用设置检查安装权限",
                                    accent = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    onClick = {
                                        val opened = ApkInstallerHelper.tryOpenUnknownSourcesSettings(context)
                                        localActionNotice = if (opened) {
                                            "若鸿蒙 4 设置内无「允许未知应用」开关，请按上方本地 APK 路径手动/ADB 安装"
                                        } else {
                                            "当前系统无授权页，本地 APK 路径：${updateState.savedApkPath.orEmpty()}"
                                        }
                                    }
                                )
                                if (WatchUpdateManager.hasReadyVerifiedApk(context)) {
                                    CompactActionPill(
                                        text = "仍尝试调起系统安装器",
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = { WatchUpdateManager.retryInstallWithAlternateStrategy(context) }
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(5.dp))
                        } else if (remote != null && (updateState.stage == UpdateStage.UPDATE_AVAILABLE ||
                                updateState.stage == UpdateStage.PAUSED ||
                                updateState.stage == UpdateStage.SAVED_LOCAL ||
                                updateState.stage == UpdateStage.UP_TO_DATE ||
                                updateState.stage == UpdateStage.FAILED)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                if (updateState.stage != UpdateStage.UP_TO_DATE && updateState.stage != UpdateStage.SAVED_LOCAL) {
                                    CompactActionPill(
                                        text = when {
                                            updateState.stage == UpdateStage.PAUSED ->
                                                "继续下载并安装（断点续传 ${updateState.percent}%）"
                                            updateState.stage == UpdateStage.FAILED && updateState.downloadedBytes > 0L ->
                                                "继续 / 重试下载并安装"
                                            updateState.stage == UpdateStage.FAILED ->
                                                "重试下载并安装"
                                            else -> "下载校验并自主安装"
                                        },
                                        accent = true,
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = {
                                            if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                                            WatchUpdateManager.startDownloadVerifyAndInstall(context, remote)
                                        }
                                    )
                                }
                                if (updateState.stage != UpdateStage.SAVED_LOCAL) {
                                    CompactActionPill(
                                        text = if (updateState.stage == UpdateStage.UP_TO_DATE) {
                                            "下载当前版本 APK 到本地保存"
                                        } else {
                                            "仅下载保存安装包到本地目录"
                                        },
                                        accent = updateState.stage == UpdateStage.UP_TO_DATE,
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = {
                                            if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                                            WatchUpdateManager.startDownloadAndSaveOnly(context, remote)
                                        }
                                    )
                                } else {
                                    CompactActionPill(
                                        text = "立即安装已保存的安装包",
                                        accent = true,
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = {
                                            if (latestSettings.crownHapticsEnabled) CrownHaptics.tickPageTurn(context)
                                            WatchUpdateManager.startDownloadVerifyAndInstall(context, remote)
                                        }
                                    )
                                }
                                if (WatchUpdateManager.hasReadyVerifiedApk(context) &&
                                    (updateState.stage == UpdateStage.FAILED ||
                                        updateState.stage == UpdateStage.SAVED_LOCAL ||
                                        updateState.stage == UpdateStage.WAITING_INSTALL_CONFIRM)
                                ) {
                                    CompactActionPill(
                                        text = "切换系统安装器重试",
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = { WatchUpdateManager.retryInstallWithAlternateStrategy(context) }
                                    )
                                }
                                if (updateState.stage == UpdateStage.PAUSED || updateState.downloadedBytes > 0L && updateState.stage != UpdateStage.SAVED_LOCAL) {
                                    CompactActionPill(
                                        text = "取消并清理临时文件",
                                        danger = true,
                                        modifier = Modifier.fillMaxWidth(),
                                        onClick = { WatchUpdateManager.cancelDownload(context) }
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(5.dp))
                        }
                        CompactActionPill(
                            text = if (updateState.stage == UpdateStage.CHECKING) "检测中..." else "立即检测更新",
                            accent = updateState.stage != UpdateStage.UPDATE_AVAILABLE,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                if (updateState.stage != UpdateStage.CHECKING) {
                                    scope.launch {
                                        WatchUpdateManager.checkForUpdate(
                                            context = context,
                                            manifestUrl = latestSettings.updateManifestUrl,
                                            silent = false
                                        )
                                    }
                                }
                            }
                        )
                    }
                }
            }

            item(key = "saved_local_apks") {
                IosTactileCard(
                    accentGlow = if (savedApks.isNotEmpty()) WatchPalette.AccentGreen else null,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "本地已保存安装包 (${savedApks.size})",
                            color = WatchPalette.TextPrimary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                        CompactActionPill(
                            text = "刷新",
                            onClick = {
                                scope.launch {
                                    refreshSavedApks()
                                    localActionNotice = "已刷新本地目录（共 ${savedApks.size} 个安装包）"
                                }
                            }
                        )
                    }
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "保存目录：Download/WatchReader/（同步备份至应用外部目录，手表文件管理器与本应用「本地文件」均可直接读取）",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.sp,
                        lineHeight = 13.sp
                    )
                    if (!localActionNotice.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = localActionNotice.orEmpty(),
                            color = WatchPalette.AccentGreen,
                            fontSize = 9.5.sp,
                            lineHeight = 13.sp
                        )
                    }
                    if (savedApks.isEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "暂无已保存安装包，检测更新后可点击「仅下载保存安装包到本地目录」自动落盘。",
                            color = WatchPalette.TextSecondary,
                            fontSize = 9.5.sp,
                            lineHeight = 13.5.sp
                        )
                    } else {
                        Spacer(modifier = Modifier.height(6.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            savedApks.forEach { apk ->
                                val sizeMb = String.format(Locale.US, "%.2fMB", apk.sizeBytes / (1024.0 * 1024.0))
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(WatchPalette.SurfaceDark)
                                        .border(0.6.dp, WatchPalette.GlassBorderSubtle, RoundedCornerShape(9.dp))
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Text(
                                        text = apk.fileName,
                                        color = WatchPalette.TextPrimary,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "$sizeMb · ${apk.locationLabel}",
                                        color = WatchPalette.AccentBlue,
                                        fontSize = 9.sp
                                    )
                                    Text(
                                        text = apk.displayPath,
                                        color = WatchPalette.TextSecondary,
                                        fontSize = 8.5.sp,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        CompactActionPill(
                                            text = "安装",
                                            accent = true,
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                val res = WatchUpdateManager.installSavedLocalApk(context, apk.file)
                                                localActionNotice = if (res.launched) {
                                                    "已调起${res.method}：${apk.fileName}"
                                                } else {
                                                    res.errorReason ?: "调起安装失败"
                                                }
                                            }
                                        )
                                        CompactActionPill(
                                            text = "删除",
                                            danger = true,
                                            modifier = Modifier.weight(1f),
                                            onClick = {
                                                scope.launch {
                                                    val ok = withContext(Dispatchers.IO) {
                                                        ApkInstallerHelper.deleteSavedApkEverywhere(context, apk)
                                                    }
                                                    refreshSavedApks()
                                                    localActionNotice = if (ok) {
                                                        "已删除：${apk.fileName}"
                                                    } else {
                                                        "删除失败或文件已被移除"
                                                    }
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item(key = "auto_check") {
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "启动时自主检测更新",
                                color = WatchPalette.TextPrimary,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "无需电脑在线，自动拉取 latest.json",
                                color = WatchPalette.TextSecondary,
                                fontSize = 9.sp
                            )
                        }
                        IosCapsuleSwitch(
                            checked = settings.autoCheckUpdates,
                            onCheckedChange = { checked ->
                                scope.launch { readerPreferences.updateAutoCheckUpdates(checked) }
                            }
                        )
                    }
                }
            }

            item(key = "config_actions") {
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    CompactActionPill(
                        text = "配置线上更新地址",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { showConfigOverlay = true }
                    )
                    CompactActionPill(
                        text = "通过 Wi-Fi 助手配置",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = onOpenWifiAssistant
                    )
                }
            }

            item(key = "security_note") {
                IosTactileCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "三重校验保护机制",
                        color = WatchPalette.AccentGreen,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "由电脑端正式签名并自检发包；手表端下载后独立复验文件大小、SHA-256、包名、版本号与同证书签名，校验失败自动中止且不破坏现有书架与进度。",
                        color = WatchPalette.TextSecondary,
                        fontSize = 9.5.sp,
                        lineHeight = 13.5.sp
                    )
                }
            }
        }

        if (showConfigOverlay) {
            WatchOverlayEntrance(
                entranceKey = "update_url_config_overlay",
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
                UpdateUrlConfigOverlay(
                    initialUrl = settings.updateManifestUrl,
                    shapeSpec = shapeSpec,
                    onSave = { newUrl ->
                        scope.launch {
                            readerPreferences.updateManifestUrl(newUrl)
                            showConfigOverlay = false
                            if (newUrl.isNotBlank()) {
                                WatchUpdateManager.checkForUpdate(context, newUrl, silent = false)
                            }
                        }
                    },
                    onCancel = { showConfigOverlay = false }
                )
            }
        }
    }
}

@Composable
private fun UpdateUrlConfigOverlay(
    initialUrl: String,
    shapeSpec: com.watchreader.ui.theme.ScreenShapeSpec,
    onSave: (String) -> Unit,
    onCancel: () -> Unit
) {
    var urlInput by remember { mutableStateOf(initialUrl) }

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
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "配置线上更新地址",
                    color = WatchPalette.TextPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                )
                CompactActionPill(text = "取消", onClick = onCancel)
            }
            Text(
                text = "填入电脑端发包后生成的 latest.json 线上地址（支持静态托管 / GitHub Release / WebDAV / NAS）：",
                color = WatchPalette.TextSecondary,
                fontSize = 9.5.sp,
                lineHeight = 13.sp
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(9.dp))
                    .background(WatchPalette.SurfaceDark)
                    .border(0.8.dp, WatchPalette.BevelBorderBrush, RoundedCornerShape(9.dp))
                    .padding(horizontal = 8.dp, vertical = 8.dp)
            ) {
                if (urlInput.isEmpty()) {
                    Text(
                        text = "https://.../latest.json",
                        color = WatchPalette.TextSecondary.copy(alpha = 0.65f),
                        fontSize = 10.5.sp
                    )
                }
                BasicTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    singleLine = true,
                    textStyle = TextStyle(color = WatchPalette.TextPrimary, fontSize = 11.sp),
                    cursorBrush = SolidColor(WatchPalette.AccentBlue),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                CompactActionPill(
                    text = "保存地址并立即检测",
                    accent = true,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onSave(urlInput.trim()) }
                )
                CompactActionPill(
                    text = "恢复官方默认更新源",
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { onSave(ReaderPreferences.DEFAULT_UPDATE_MANIFEST_URL) }
                )
            }
        }
    }
}

/**
 * Reusable watch-friendly collapsible/expandable update changelog card:
 * - Collapsed: shows a concise 2-line preview with an "展开 ▼" pill so small watch screens stay clean.
 * - Expanded: reveals every bullet line of the release notes with a "收起 ▲" toggle.
 */
@Composable
fun ExpandableChangelogBox(
    title: String,
    changelog: String,
    defaultExpanded: Boolean = false,
    modifier: Modifier = Modifier
) {
    val lines = remember(changelog) { WatchUpdateManager.formatChangelogLines(changelog) }
    if (lines.isEmpty()) return
    var expanded by remember(changelog, defaultExpanded) { mutableStateOf(defaultExpanded) }
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    Column(
        modifier = modifier
            .fillMaxWidth()
            .watchTactilePress(lowSpec = lowSpec) { expanded = !expanded }
            .clip(RoundedCornerShape(10.dp))
            .background(WatchPalette.SurfaceDark)
            .border(0.7.dp, WatchPalette.GlassBorderSubtle, RoundedCornerShape(10.dp))
            .then(if (lowSpec) Modifier else Modifier.animateContentSize())
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                color = WatchPalette.AccentBlue,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(WatchPalette.AccentBlue.copy(alpha = 0.18f))
                    .border(0.6.dp, WatchPalette.AccentBlue.copy(alpha = 0.55f), RoundedCornerShape(7.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = if (expanded) "收起 ▲" else "展开 ▼",
                    color = WatchPalette.AccentBlue,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
        }

        if (expanded) {
            lines.forEach { line ->
                Text(
                    text = line,
                    color = WatchPalette.TextPrimary,
                    fontSize = 9.5.sp,
                    lineHeight = 13.5.sp
                )
            }
            Text(
                text = "点击收起更新内容 ▲",
                color = WatchPalette.TextSecondary,
                fontSize = 8.5.sp
            )
        } else {
            val preview = remember(lines) { lines.take(2).joinToString("\n") }
            Text(
                text = preview,
                color = WatchPalette.TextSecondary,
                fontSize = 9.5.sp,
                lineHeight = 13.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (lines.size > 2 || preview.length > 42) {
                Text(
                    text = "共 ${lines.size} 条更新 · 点击展开全部 ▼",
                    color = WatchPalette.AccentBlue,
                    fontSize = 8.5.sp
                )
            }
        }
    }
}
