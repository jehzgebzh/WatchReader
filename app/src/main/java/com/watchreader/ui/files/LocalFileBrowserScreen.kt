package com.watchreader.ui.files

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchreader.ui.components.Text
import com.watchreader.ui.components.WatchOverlayEntrance
import com.watchreader.ui.components.watchTactilePress
import com.watchreader.data.prefs.ReaderPreferences
import com.watchreader.data.prefs.ReaderSettings
import com.watchreader.data.repo.BookRepository
import com.watchreader.engine.crown.CrownEventBus
import com.watchreader.engine.device.WatchPerfProfile
import com.watchreader.engine.update.ApkInstallerHelper
import com.watchreader.engine.update.WatchUpdateManager
import com.watchreader.ui.bookshelf.CompactActionPill
import com.watchreader.ui.components.IosTactileCard
import com.watchreader.ui.theme.WatchPalette
import com.watchreader.ui.theme.rememberScreenShapeSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private enum class BrowserTab(val title: String, val subtitle: String) {
    STORAGE("手表存储根目录", "/sdcard 全部文件夹"),
    DOWNLOAD("下载目录", "Download 文件夹"),
    SAVED_APKS("已存安装包", "本地 APK 目录（免权限可读）"),
    MEDIA_INDEX("公共媒体书库", "系统索引到的 TXT / EPUB"),
    APP_BOOKS("应用专属书库", "免权限目录（ADB / 传书）")
}

private data class FileEntryItem(
    val key: String,
    val displayName: String,
    val file: File? = null,
    val contentUri: Uri? = null,
    val isDirectory: Boolean,
    val isSupportedBook: Boolean,
    val isApk: Boolean = false,
    val formatTag: String,
    val sizeText: String,
    val subtitleNote: String = ""
)

@Composable
fun LocalFileBrowserScreen(
    bookRepository: BookRepository,
    readerPreferences: ReaderPreferences,
    onOpenBook: (Long) -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val lifecycleOwner = LocalLifecycleOwner.current

    val settings by readerPreferences.settingsFlow.collectAsStateWithLifecycle(initialValue = ReaderSettings())
    val latestSettings by rememberUpdatedState(settings)
    val shapeSpec = rememberScreenShapeSpec(settings)
    val lowSpec = WatchPerfProfile.current.isLowSpecSmoothMode

    val externalStorageRoot = remember { Environment.getExternalStorageDirectory() }
    val downloadDir = remember {
        File(externalStorageRoot, Environment.DIRECTORY_DOWNLOADS).takeIf { it.exists() }
            ?: File(externalStorageRoot, "Download")
    }
    val appBooksDir = remember { bookRepository.adbImportBooksDir }
    val savedApksDir = remember(context) { ApkInstallerHelper.getAppExternalReadableApkDir(context) }
    val hasDocPicker = remember { hasSystemDocumentPicker(context) }
    var pendingConfirmFile by remember { mutableStateOf<FileEntryItem?>(null) }
    var pendingApkFile by remember { mutableStateOf<FileEntryItem?>(null) }

    var activeTab by remember {
        mutableStateOf(
            if (hasExternalStorageAccess(context) && externalStorageRoot.exists()) {
                BrowserTab.STORAGE
            } else {
                BrowserTab.APP_BOOKS
            }
        )
    }
    var currentDir by remember {
        mutableStateOf(
            if (hasExternalStorageAccess(context) && externalStorageRoot.exists()) {
                externalStorageRoot
            } else {
                appBooksDir
            }
        )
    }
    var onlyBooksFilter by remember { mutableStateOf(true) }
    var refreshToken by remember { mutableIntStateOf(0) }
    var hasStoragePerm by remember { mutableStateOf(hasExternalStorageAccess(context)) }
    var entries by remember { mutableStateOf<List<FileEntryItem>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    // Re-check storage permission whenever returning from system Settings
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val nowHasPerm = hasExternalStorageAccess(context)
            if (nowHasPerm != hasStoragePerm) {
                hasStoragePerm = nowHasPerm
                refreshToken++
            }
        }
    }

    val storagePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val anyGranted = results.values.any { it }
        hasStoragePerm = anyGranted || hasExternalStorageAccess(context)
        refreshToken++
        if (!hasStoragePerm) {
            statusMessage = if (hasDocPicker) {
                "存储权限被拒，可使用「系统选书」或「应用专属书库」"
            } else {
                "存储权限被拒，请先授权或浏览「应用专属书库」"
            }
            isError = true
        } else {
            statusMessage = "已获得存储读写权限"
            isError = false
        }
    }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                statusMessage = "正在导入文件..."
                isError = false
                runCatching { bookRepository.importFromContentUri(uri) }
                    .onSuccess { book ->
                        statusMessage = "已导入：${book.title}"
                        onOpenBook(book.id)
                    }
                    .onFailure { err ->
                        statusMessage = "导入失败：${err.message ?: "格式不支持"}"
                        isError = true
                    }
            }
        }
    }

    // Load directory or MediaStore listing off the main thread
    LaunchedEffect(activeTab, currentDir, onlyBooksFilter, refreshToken) {
        isLoading = true
        entries = withContext(Dispatchers.IO) {
            when (activeTab) {
                BrowserTab.MEDIA_INDEX -> queryMediaStoreBooks(context)
                BrowserTab.SAVED_APKS -> querySavedLocalApks(context)
                else -> listDirectoryEntries(currentDir, onlyBooksFilter)
            }
        }
        isLoading = false
    }

    // Crown scrolling support inside file browser
    LaunchedEffect(listState, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            CrownEventBus.collectCoalescedScrollDeltas(
                transform = { raw ->
                    val s = latestSettings
                    s.applyCrownDirection(raw.deltaPixels) * s.crownScrollSpeed.coerceIn(4f, 24f)
                },
                onFrameDelta = { delta -> listState.dispatchRawDelta(delta) }
            )
        }
    }

    fun requestStoragePermission() {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val allFilesIntents = listOf(
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                ),
                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}")
                )
            )
            var opened = false
            for (intent in allFilesIntents) {
                if (runCatching { intent.resolveActivity(pm) != null }.getOrDefault(false)) {
                    opened = runCatching { context.startActivity(intent); true }.getOrDefault(false)
                    if (opened) break
                }
            }
            if (!opened && Build.VERSION.SDK_INT <= 32) {
                storagePermLauncher.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
            } else if (!opened) {
                statusMessage = "当前手表系统无全盘授权页，可使用「应用专属书库」或 Wi-Fi 传书"
                isError = true
            }
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // Android 7.0-9 (API 24-28): request both READ & WRITE in one dialog so public Download/WatchReader saves succeed
            storagePermLauncher.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        } else {
            storagePermLauncher.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
        }
    }

    // Index of the "file_section_header" item inside LazyColumn so clicking a directory jumps right to files
    val fileSectionIndex = remember(hasStoragePerm, hasDocPicker, activeTab) {
        // 0: title, 1..5: quick tabs, optional filter, optional perm, optional docPicker -> section header
        var idx = 1 + BrowserTab.entries.size
        if (activeTab != BrowserTab.MEDIA_INDEX && activeTab != BrowserTab.SAVED_APKS) idx++
        if (!hasStoragePerm) idx++
        if (hasDocPicker) idx++
        idx
    }

    fun switchTab(tab: BrowserTab) {
        activeTab = tab
        statusMessage = null
        when (tab) {
            BrowserTab.STORAGE -> {
                currentDir = externalStorageRoot
                if (!hasStoragePerm) {
                    statusMessage = "访问手表根目录需先点「授权访问手表存储」"
                    isError = false
                }
            }
            BrowserTab.DOWNLOAD -> {
                currentDir = downloadDir
                if (!hasStoragePerm) {
                    statusMessage = "访问下载目录需先点「授权访问手表存储」"
                    isError = false
                }
            }
            BrowserTab.SAVED_APKS -> {
                currentDir = savedApksDir
            }
            BrowserTab.MEDIA_INDEX -> {
                if (!hasStoragePerm) {
                    statusMessage = "检索媒体书库需先点「授权访问手表存储」"
                    isError = false
                }
            }
            BrowserTab.APP_BOOKS -> {
                currentDir = appBooksDir
            }
        }
        refreshToken++
        scope.launch {
            if (lowSpec) {
                listState.scrollToItem(fileSectionIndex)
            } else {
                listState.animateScrollToItem(fileSectionIndex)
            }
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
                bottom = shapeSpec.listVerticalEdgeDp + 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 0. Top header row
            item(key = "title_row") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "本地文件",
                        color = WatchPalette.TextPrimary,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Box(
                        modifier = Modifier
                            .watchTactilePress(lowSpec = lowSpec, onClick = onBack)
                            .clip(RoundedCornerShape(10.dp))
                            .background(WatchPalette.SurfaceElevated)
                            .padding(horizontal = 12.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = "返回",
                            color = WatchPalette.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // 1..4. Quick root directories stacked vertically, full-width, large readable text
            items(BrowserTab.entries, key = { "tab_${it.name}" }) { tab ->
                val selected = activeTab == tab
                FullWidthMenuCard(
                    title = tab.title,
                    subtitle = tab.subtitle,
                    selected = selected,
                    onClick = { switchTab(tab) }
                )
            }

            // Filter toggle (stacked full-width)
            if (activeTab != BrowserTab.MEDIA_INDEX && activeTab != BrowserTab.SAVED_APKS) {
                item(key = "filter_toggle") {
                    FullWidthMenuCard(
                        title = if (onlyBooksFilter) "当前筛选：书籍 + APK 安装包" else "当前筛选：显示全部文件",
                        subtitle = "点击切换文件过滤方式",
                        selected = onlyBooksFilter,
                        onClick = { onlyBooksFilter = !onlyBooksFilter }
                    )
                }
            }

            // Storage permission request button (stacked full-width when needed)
            if (!hasStoragePerm) {
                item(key = "perm_btn") {
                    FullWidthMenuCard(
                        title = "授权访问手表存储",
                        subtitle = "允许读取下载目录与本地书籍",
                        selected = true,
                        onClick = { requestStoragePermission() }
                    )
                }
            }

            // System file picker (shown whenever device has DocumentsUI, even if storage perm denied)
            if (hasDocPicker) {
                item(key = "doc_picker_btn") {
                    FullWidthMenuCard(
                        title = "打开系统文件选择器",
                        subtitle = "无需全盘权限直接选书导入",
                        selected = !hasStoragePerm,
                        onClick = {
                            runCatching {
                                documentPickerLauncher.launch(
                                    arrayOf("text/plain", "application/epub+zip", "*/*")
                                )
                            }.onFailure {
                                statusMessage = "无法拉起系统文件选择器"
                                isError = true
                            }
                        }
                    )
                }
            }

            // File list section header & current path
            item(key = "file_section_header") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "文件列表（${entries.size}项）",
                        color = WatchPalette.AccentBlue,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = when (activeTab) {
                            BrowserTab.MEDIA_INDEX -> "位置：系统 MediaStore 公共 TXT/EPUB"
                            BrowserTab.SAVED_APKS -> "位置：Download/WatchReader/ & 本地免权限安装包目录"
                            else -> formatShortPath(currentDir.absolutePath, externalStorageRoot.absolutePath)
                        },
                        color = WatchPalette.TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    )
                    if (statusMessage != null) {
                        WatchOverlayEntrance(
                            entranceKey = statusMessage,
                            applyScale = false,
                            slideFromTop = false,
                            lowSpec = lowSpec
                        ) {
                            Text(
                                text = statusMessage.orEmpty(),
                                color = if (isError) WatchPalette.DangerRed else WatchPalette.AccentGreen,
                                fontSize = 13.sp,
                                lineHeight = 18.sp
                            )
                        }
                    }
                }
            }

            // Up one directory button (full-width, big font)
            val parent = currentDir.parentFile
            if (activeTab != BrowserTab.MEDIA_INDEX &&
                activeTab != BrowserTab.SAVED_APKS &&
                parent != null &&
                currentDir.absolutePath != "/" &&
                currentDir.absolutePath != externalStorageRoot.absolutePath
            ) {
                item(key = "parent_dir") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .watchTactilePress(lowSpec = lowSpec) {
                                currentDir = parent
                                statusMessage = null
                            }
                            .clip(RoundedCornerShape(12.dp))
                            .background(WatchPalette.SurfaceElevated)
                            .padding(horizontal = 12.dp, vertical = 11.dp)
                    ) {
                        Text(
                            text = "↩ 返回上级目录",
                            color = WatchPalette.AccentBlue,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            when {
                isLoading -> {
                    item(key = "loading") {
                        Text(
                            text = "正在读取目录...",
                            color = WatchPalette.TextSecondary,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(vertical = 12.dp)
                        )
                    }
                }

                entries.isEmpty() -> {
                    item(key = "empty") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(WatchPalette.SurfaceDark)
                                .padding(12.dp)
                        ) {
                            Text(
                                text = when {
                                    activeTab == BrowserTab.SAVED_APKS -> {
                                        "暂无已保存的 APK 安装包，可在「线上自主更新」点击「仅下载保存安装包到本地目录」或在「WebView 下载」保存安装包。"
                                    }
                                    !hasStoragePerm && activeTab != BrowserTab.APP_BOOKS -> {
                                        if (hasDocPicker) {
                                            "尚未获取存储权限，请向上滑动点「打开系统文件选择器」或「授权访问手表存储」。"
                                        } else {
                                            "尚未获取存储权限，请向上滑动点「授权访问手表存储」，或选择「已存安装包 / 应用专属书库」。"
                                        }
                                    }
                                    activeTab == BrowserTab.MEDIA_INDEX -> {
                                        "系统媒体库暂未扫描到公共 TXT/EPUB 文件，可切换到「手表存储根目录」或「应用专属书库」查找。"
                                    }
                                    onlyBooksFilter -> {
                                        "此目录下暂无文件夹、书籍或 APK 安装包，可切换上方筛选查看全部文件。"
                                    }
                                    else -> "当前目录为空。"
                                },
                                color = WatchPalette.TextSecondary,
                                fontSize = 13.sp,
                                lineHeight = 19.sp
                            )
                        }
                    }
                }

                else -> {
                    items(items = entries, key = { it.key }) { item ->
                        FileRowCard(
                            item = item,
                            onClick = {
                                when {
                                    item.isDirectory && item.file != null -> {
                                        currentDir = item.file
                                        statusMessage = null
                                        scope.launch {
                                            listState.scrollToItem(fileSectionIndex)
                                        }
                                    }
                                    item.isApk && item.file != null -> {
                                        pendingApkFile = item
                                    }
                                    item.isSupportedBook && item.file != null -> {
                                        pendingConfirmFile = item
                                    }
                                    item.isSupportedBook && item.contentUri != null -> {
                                        scope.launch {
                                            statusMessage = "正在导入：${item.displayName}"
                                            isError = false
                                            runCatching { bookRepository.importFromContentUri(item.contentUri) }
                                                .onSuccess { book ->
                                                    statusMessage = "已导入：${book.title}"
                                                    onOpenBook(book.id)
                                                }
                                                .onFailure { err ->
                                                    statusMessage = "导入失败：${err.message ?: "无法读取"}"
                                                    isError = true
                                                }
                                        }
                                    }
                                    else -> {
                                        statusMessage = "支持直接导入 TXT/EPUB 书籍或安装 APK 安装包"
                                        isError = true
                                    }
                                }
                            }
                        )
                    }
                }
            }
        }

        // Interactive Add-to-Bookshelf (auto-split) vs Delete confirmation overlay (#12)
        val confirmItem = pendingConfirmFile
        if (confirmItem != null && confirmItem.file != null) {
            WatchOverlayEntrance(
                entranceKey = "confirm_book_${confirmItem.key}",
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.94f))
                    .padding(
                        horizontal = shapeSpec.modalHorizontalDp,
                        vertical = shapeSpec.modalVerticalDp
                    ),
                contentAlignment = Alignment.Center
            ) {
                IosTactileCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = "是否加入书架？",
                        color = WatchPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "${confirmItem.displayName} (${confirmItem.formatTag} · ${confirmItem.sizeText})",
                        color = WatchPalette.AccentBlue,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "加入书架将自动智能分章；选择不添加则会删除该文件。",
                        color = WatchPalette.TextSecondary,
                        fontSize = 10.sp,
                        lineHeight = 14.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    CompactActionPill(
                        text = "加入书架（自动分章）",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val f = confirmItem.file
                            pendingConfirmFile = null
                            scope.launch {
                                statusMessage = "正在智能分章导入：${f.name}"
                                isError = false
                                runCatching { bookRepository.importPickedFile(f) }
                                    .onSuccess { book ->
                                        statusMessage = "已入架：${book.title}（${book.totalChapters}章）"
                                        onOpenBook(book.id)
                                    }
                                    .onFailure { err ->
                                        statusMessage = "导入失败：${err.message ?: "无法解析"}"
                                        isError = true
                                    }
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(5.dp))
                    CompactActionPill(
                        text = "不添加并删除源文件",
                        danger = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val f = confirmItem.file
                            pendingConfirmFile = null
                            val deleted = runCatching { f.delete() }.getOrDefault(false)
                            statusMessage = if (deleted) "已删除文件：${f.name}" else "无权删除该路径下的文件"
                            isError = !deleted
                            refreshToken++
                        }
                    )
                    Spacer(modifier = Modifier.height(5.dp))
                    CompactActionPill(
                        text = "取消",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { pendingConfirmFile = null }
                    )
                }
            }
            }
        }

        // Interactive APK Install / Export / Delete overlay for locally saved APK packages
        val apkItem = pendingApkFile
        if (apkItem != null && apkItem.file != null) {
            val hasInstallPerm = remember(apkItem.key) {
                ApkInstallerHelper.canRequestPackageInstalls(context)
            }
            val isHuawei = remember { ApkInstallerHelper.isHuaweiOrHonorDevice() }
            val hasDedicatedToggle = remember(apkItem.key) {
                ApkInstallerHelper.hasDedicatedUnknownSourcesSettings(context)
            }
            WatchOverlayEntrance(
                entranceKey = "confirm_apk_${apkItem.key}",
                lowSpec = lowSpec,
                modifier = Modifier.fillMaxSize()
            ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(WatchPalette.PureBlack.copy(alpha = 0.94f))
                    .padding(
                        horizontal = shapeSpec.modalHorizontalDp,
                        vertical = shapeSpec.modalVerticalDp
                    ),
                contentAlignment = Alignment.Center
            ) {
                IosTactileCard(
                    accentGlow = if (hasInstallPerm) WatchPalette.AccentGreen else WatchPalette.AccentAmber,
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = "本地安装包",
                        color = WatchPalette.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "${apkItem.displayName} (${apkItem.sizeText})",
                        color = WatchPalette.AccentGreen,
                        fontSize = 11.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "本地 APK 路径：${apkItem.file.absolutePath}",
                        color = if (hasInstallPerm) WatchPalette.TextSecondary else WatchPalette.AccentAmber,
                        fontSize = 9.5.sp,
                        fontWeight = if (hasInstallPerm) FontWeight.Normal else FontWeight.SemiBold,
                        lineHeight = 13.5.sp
                    )
                    if (!hasInstallPerm) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = ApkInstallerHelper.buildNoInstallPermissionGuidance(
                                localApkPath = apkItem.file.absolutePath,
                                isHuaweiOrHonor = isHuawei,
                                hasDedicatedSettingsUi = hasDedicatedToggle
                            ),
                            color = WatchPalette.DangerRed,
                            fontSize = 9.5.sp,
                            lineHeight = 13.5.sp
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    CompactActionPill(
                        text = if (hasInstallPerm) "直接安装此 APK" else "尝试安装（无权限将提示本地路径）",
                        accent = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val f = apkItem.file
                            pendingApkFile = null
                            val res = WatchUpdateManager.installSavedLocalApk(context, f)
                            statusMessage = if (res.launched) {
                                "已调起${res.method}：${f.name}"
                            } else {
                                res.errorReason ?: "无未知来源安装权限，本地 APK 路径：${f.absolutePath}"
                            }
                            isError = !res.launched
                        }
                    )
                    Spacer(modifier = Modifier.height(5.dp))
                    CompactActionPill(
                        text = "切换系统安装器安装",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val f = apkItem.file
                            pendingApkFile = null
                            val alt = if (ApkInstallerHelper.isHuaweiOrHonorDevice()) {
                                ApkInstallerHelper.InstallStrategy.PREFER_INTENT
                            } else {
                                ApkInstallerHelper.InstallStrategy.PREFER_SESSION
                            }
                            val res = WatchUpdateManager.installSavedLocalApk(
                                context = context,
                                apkFile = f,
                                strategy = alt,
                                bypassPermissionGate = true
                            )
                            statusMessage = if (res.launched) {
                                "已切换至${res.method}：${f.name}"
                            } else {
                                "切换安装器失败：${res.errorReason ?: "本地路径：${f.absolutePath}"}"
                            }
                            isError = !res.launched
                        }
                    )
                    Spacer(modifier = Modifier.height(5.dp))
                    CompactActionPill(
                        text = "同步保存到 Download/WatchReader",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val f = apkItem.file
                            pendingApkFile = null
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    ApkInstallerHelper.saveApkToReadableLocalDir(context, f, f.name)
                                }
                                res.onSuccess { saved ->
                                    statusMessage = "已保存到：${saved.primaryDisplayPath}"
                                    isError = false
                                }.onFailure { err ->
                                    statusMessage = "保存失败：${err.message ?: "存储不可写"}"
                                    isError = true
                                }
                                refreshToken++
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(5.dp))
                    CompactActionPill(
                        text = "删除此安装包",
                        danger = true,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val f = apkItem.file
                            pendingApkFile = null
                            scope.launch {
                                val deleted = withContext(Dispatchers.IO) {
                                    ApkInstallerHelper.deleteSavedApkEverywhere(
                                        context,
                                        ApkInstallerHelper.SavedApkEntry(
                                            file = f,
                                            fileName = f.name,
                                            sizeBytes = f.length(),
                                            lastModifiedMs = f.lastModified(),
                                            locationLabel = apkItem.subtitleNote,
                                            displayPath = f.absolutePath
                                        )
                                    )
                                }
                                statusMessage = if (deleted) "已删除安装包：${f.name}" else "无权删除该安装包"
                                isError = !deleted
                                refreshToken++
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(5.dp))
                    CompactActionPill(
                        text = "取消",
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { pendingApkFile = null }
                    )
                }
            }
            }
        }
    }
}

@Composable
private fun FullWidthMenuCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .watchTactilePress(onClick = onClick)
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (selected) WatchPalette.AccentBlue.copy(alpha = 0.22f)
                else WatchPalette.SurfaceDark
            )
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(
            text = title,
            color = if (selected) WatchPalette.AccentBlue else WatchPalette.TextPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = subtitle,
            color = WatchPalette.TextSecondary,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun FileRowCard(
    item: FileEntryItem,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .watchTactilePress(onClick = onClick)
            .clip(RoundedCornerShape(12.dp))
            .background(WatchPalette.SurfaceDark)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(
            text = if (item.isDirectory) "📁 ${item.displayName}" else item.displayName,
            color = if (item.isDirectory || item.isSupportedBook || item.isApk) {
                WatchPalette.TextPrimary
            } else {
                WatchPalette.TextSecondary
            },
            fontSize = 15.sp,
            lineHeight = 20.sp,
            fontWeight = if (item.isSupportedBook || item.isDirectory || item.isApk) FontWeight.Medium else FontWeight.Normal,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = when {
                    item.isDirectory -> "文件夹 · 点击进入"
                    item.subtitleNote.isNotBlank() -> "${item.sizeText} · ${item.subtitleNote}"
                    else -> item.sizeText
                },
                color = WatchPalette.TextSecondary,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = if (item.isDirectory) "打开" else item.formatTag,
                color = when {
                    item.isApk -> WatchPalette.AccentAmber
                    item.isSupportedBook -> WatchPalette.AccentGreen
                    item.isDirectory -> WatchPalette.AccentBlue
                    else -> WatchPalette.TextSecondary
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(5.dp))
                    .background(WatchPalette.SurfaceElevated)
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            )
        }
    }
}

private fun hasSystemDocumentPicker(context: Context): Boolean {
    return runCatching {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        intent.resolveActivity(context.packageManager) != null
    }.getOrDefault(false)
}

private fun hasExternalStorageAccess(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager() ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
    } else {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }
}

@Suppress("DEPRECATION")
private fun queryMediaStoreBooks(context: Context): List<FileEntryItem> {
    val result = mutableListOf<FileEntryItem>()
    val uri = MediaStore.Files.getContentUri("external")
    val includeLegacyData = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
    val projection = if (includeLegacyData) {
        arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.SIZE
        )
    } else {
        arrayOf(
            MediaStore.Files.FileColumns._ID,
            MediaStore.Files.FileColumns.DISPLAY_NAME,
            MediaStore.Files.FileColumns.SIZE
        )
    }
    // Android 7.0/7.1 (API 24-25) MediaStore often leaves _display_name NULL for scanned .txt/.epub files
    // and only populates _data; match both columns so legacy watches never miss local books.
    val selection = if (includeLegacyData) {
        "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.txt' OR " +
            "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.TXT' OR " +
            "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.epub' OR " +
            "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.EPUB' OR " +
            "${MediaStore.Files.FileColumns.DATA} LIKE '%.txt' OR " +
            "${MediaStore.Files.FileColumns.DATA} LIKE '%.TXT' OR " +
            "${MediaStore.Files.FileColumns.DATA} LIKE '%.epub' OR " +
            "${MediaStore.Files.FileColumns.DATA} LIKE '%.EPUB'"
    } else {
        "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.txt' OR " +
            "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.TXT' OR " +
            "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.epub' OR " +
            "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE '%.EPUB'"
    }
    val sortOrder = "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC"

    runCatching {
        context.contentResolver.query(uri, projection, selection, null, sortOrder)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
            val nameCol = cursor.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
            val dataCol = if (includeLegacyData) cursor.getColumnIndex(MediaStore.Files.FileColumns.DATA) else -1
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.SIZE)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val rawDisplayName = if (nameCol >= 0) cursor.getString(nameCol).orEmpty() else ""
                val dataPath = if (dataCol >= 0) cursor.getString(dataCol).orEmpty() else ""
                val name = rawDisplayName.ifBlank {
                    dataPath.substringAfterLast('/').substringAfterLast('\\')
                }.trim()
                if (name.isBlank()) continue
                val size = cursor.getLong(sizeCol).coerceAtLeast(0L)
                val ext = name.substringAfterLast('.', "").uppercase(Locale.US)
                val itemUri = ContentUris.withAppendedId(uri, id)
                val directFile = dataPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.exists() && it.canRead() }
                result.add(
                    FileEntryItem(
                        key = "media_$id",
                        displayName = name,
                        file = directFile,
                        contentUri = itemUri,
                        isDirectory = false,
                        isSupportedBook = ext == "TXT" || ext == "EPUB",
                        formatTag = ext.ifBlank { "BOOK" },
                        sizeText = formatFileSize(size)
                    )
                )
            }
        }
    }
    return result
}

private fun querySavedLocalApks(context: Context): List<FileEntryItem> {
    return ApkInstallerHelper.listSavedLocalApks(context).map { entry ->
        FileEntryItem(
            key = "saved_apk_${entry.file.absolutePath}",
            displayName = entry.fileName,
            file = entry.file,
            isDirectory = false,
            isSupportedBook = false,
            isApk = true,
            formatTag = "APK",
            sizeText = formatFileSize(entry.sizeBytes),
            subtitleNote = entry.locationLabel
        )
    }
}

private fun listDirectoryEntries(dir: File, onlyBooks: Boolean): List<FileEntryItem> {
    if (!dir.exists() || !dir.isDirectory) return emptyList()
    val raw = runCatching { dir.listFiles() }.getOrNull().orEmpty()
    val result = mutableListOf<FileEntryItem>()

    for (f in raw) {
        if (f.name.startsWith(".")) continue
        if (f.isDirectory) {
            result.add(
                FileEntryItem(
                    key = f.absolutePath,
                    displayName = f.name,
                    file = f,
                    isDirectory = true,
                    isSupportedBook = false,
                    formatTag = "目录",
                    sizeText = ""
                )
            )
        } else if (f.isFile) {
            val ext = f.extension.uppercase(Locale.US)
            val supported = ext == "TXT" || ext == "EPUB"
            val isApk = ext == "APK"
            if (onlyBooks && !supported && !isApk) continue
            result.add(
                FileEntryItem(
                    key = f.absolutePath,
                    displayName = f.name,
                    file = f,
                    isDirectory = false,
                    isSupportedBook = supported,
                    isApk = isApk,
                    formatTag = ext.ifBlank { "文件" },
                    sizeText = formatFileSize(f.length())
                )
            )
        }
    }

    return result.sortedWith(
        compareByDescending<FileEntryItem> { it.isDirectory }
            .thenByDescending { it.isSupportedBook || it.isApk }
            .thenBy { it.displayName.lowercase(Locale.ROOT) }
    )
}

private fun formatFileSize(bytes: Long): String {
    return when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024f)
        else -> String.format(Locale.US, "%.2f MB", bytes / (1024f * 1024f))
    }
}

private fun formatShortPath(fullPath: String, rootPath: String): String {
    return if (fullPath.startsWith(rootPath)) {
        val rel = fullPath.removePrefix(rootPath)
        if (rel.isEmpty()) "位置：手表存储/" else "位置：手表存储$rel"
    } else {
        "位置：$fullPath"
    }
}
